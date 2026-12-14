// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Process-local ownership of one actual guest launch and its startup observations. */
final class B1Session {
    private static final long MISSING = Long.MIN_VALUE;
    private static final Pattern REVISION = Pattern.compile("-[0-9]+-g([0-9a-f]+)(?:-dirty)?$");
    private static volatile long appObservedUs = MISSING;
    private static B1Session pending, active, completed, failedLaunch;
    private static final android.os.Handler DIAGNOSTICS_TIMER = new android.os.Handler(android.os.Looper.getMainLooper());
    private static Device setupDevice;
    private static String setupAttemptId;
    private static boolean setupRefused;

    enum Marker {
        ANDROID_PROCESS_START_OBSERVED("android_process_start_observed"),
        ACTIVITY_CREATE("activity_create"),
        GUEST_LAUNCH_REQUESTED("guest_launch_requested"),
        GUEST_CHILD_STARTED("guest_child_started"),
        SURFACE_READY("surface_ready"),
        FIRST_GUEST_FRAME_RECEIVED("first_guest_frame_received"),
        FIRST_FRAME_PRESENTED("first_frame_presented");

        final String field;

        Marker(String field) { this.field = field; }
    }

    static long nowUs() { return System.nanoTime() / 1000; }

    static String revisionOf(String versionName) {
        Matcher revision = versionName == null ? null : REVISION.matcher(versionName);
        return revision != null && revision.find() ? revision.group(1) : null;
    }

    static void appObserved(long atUs) { appObservedUs = atUs; }

    /** MainActivity and its PanelView share these observations across their UI and boot threads. */
    static final class ActivityStart {
        final long createdUs = nowUs();
        private long surfaceUs = MISSING;
        private B1Session session;
        private boolean foreground;

        synchronized void foreground(boolean visible) {
            foreground = visible;
            if (session != null) session.foreground(this, visible);
        }

        synchronized void observe(B1Session next) {
            if (session != null && session != next) session.foreground(this, false);
            session = next;
            if (next != null) {
                next.foreground(this, foreground);
                next.mark(Marker.ACTIVITY_CREATE, createdUs);
                if (surfaceUs != MISSING) next.mark(Marker.SURFACE_READY, surfaceUs);
            }
        }

        synchronized void surfaceCreated(long atUs) {
            surfaceUs = atUs;
            if (session != null) session.mark(Marker.SURFACE_READY, atUs);
        }

        synchronized void surfaceDestroyed() {
            surfaceUs = MISSING;
            if (session != null) session.animationWindow(0, android.os.SystemClock.uptimeMillis());
        }

        synchronized boolean animationWindow(long untilMs, long nowMs) {
            return session != null && session.animationWindow(untilMs, nowMs);
        }

        synchronized void animationRefresh(int millihz) {
            if (session != null) session.animationRefresh(millihz);
        }

        synchronized void animationEvent(B1Stats.Id id, B1Stats.Reason reason, long count) {
            if (session != null) session.animationEvent(id, reason, count);
        }

        synchronized void panelConversion(boolean dirty, long us) {
            if (session != null) session.panelConversion(dirty, us);
        }

        synchronized void frameRates(int guestHz, int requestedHz, int actualMillihz) {
            if (session != null) session.frameRates(guestHz, requestedHz, actualMillihz);
        }
    }

    /** The completed setup probe handed off at Start, consumed once by the next matching launch. */
    static synchronized void setupHandoff(Device device, String attemptId, boolean refused) {
        setupDevice = device;
        setupAttemptId = attemptId;
        setupRefused = refused;
    }

    void bindSetupProbe(Device device) {
        synchronized (B1Session.class) {
            setupProbeAttemptId = setupDevice == device ? setupAttemptId : null;
            setupProbeRefused = setupProbeAttemptId != null && setupRefused;
            setupDevice = null;
            setupAttemptId = null;
            setupRefused = false;
        }
    }

    static B1Session begin(Context context, ActivityStart activity, long requestedUs) {
        B1Session session = new B1Session(context, requestedUs);
        if (activity != null) activity.observe(session);
        synchronized (B1Session.class) { pending = session; }
        return session;
    }

    static synchronized void launched(B1Session session, BootStats boot, Process child, int port, long childStartedUs) {
        if (active != null) {
            active.finish("superseded_by_guest_launch");
            retainCompleted(active);
            active.persistSummary();
        }
        session.guestLaunched(child, childStartedUs);
        session.boot = boot;
        session.port = port;
        active = session;
        pending = null;
    }

    static synchronized void reusedByBoot() {
        if (active != null) active.warmAttached();
    }

    static synchronized B1Session forBoot(BootStats boot, int port) {
        return active != null && active.boot == boot && active.port == port ? active : null;
    }

    static synchronized void launchFailed(B1Session session, String reason) {
        session.finish(reason);
        session.nativeMetrics.discard();
        failedLaunch = session;
        pending = null;
        // Persist now, while the failure is fresh: a later boot or a cancelled share must
        // not be able to erase the only evidence of why this launch failed.
        session.persistSummary();
    }

    static synchronized void exited(B1Session session) {
        if (active != session) return;
        session.finish("guest_child_exit_observed");
        retainCompleted(session);
        active = null;
        session.persistSummary();
    }

    private static void retainCompleted(B1Session session) {
        if (completed != null) completed.nativeMetrics.discard();
        completed = session;
    }

    static Timeline[] snapshots() { return snapshots(null); }

    private static Timeline[] snapshots(ShareRequest request) {
        B1Session[] sessions;
        synchronized (B1Session.class) {
            sessions = request == null ? new B1Session[] { active, completed, pending, failedLaunch } : request.sessions;
        }
        Timeline[] result = new Timeline[sessions.length];
        for (int i = 0; i < sessions.length; i++) {
            if (sessions[i] != null) result[i] = sessions[i].snapshot(request);
        }
        return result;
    }

    /** Captures only small counter cuts on the requesting UI thread. */
    static synchronized ShareRequest requestShare() {
        return new ShareRequest(new B1Session[] { active, completed, pending, failedLaunch });
    }

    static final class ShareRequest {
        private final B1Session[] sessions;
        private final B1Phases.Cut[] starts;
        private final long requestedUs = nowUs();

        private ShareRequest(B1Session[] sessions) {
            this.sessions = sessions;
            starts = new B1Phases.Cut[sessions.length];
            for (int i = 0; i < sessions.length; i++) {
                if (sessions[i] != null) starts[i] = sessions[i].shareStart(requestedUs);
            }
        }

        B1Phases.Cut startFor(B1Session session) {
            for (int i = 0; i < sessions.length; i++) if (sessions[i] == session) return starts[i];
            return null;
        }

        Timeline capture(int slot) {
            return sessions[slot] == null ? null : sessions[slot].snapshot(this);
        }
    }

    final UUID launchId = UUID.randomUUID();
    private final Context appContext;
    private boolean summaryPersisted;
    final B1NativeMetrics nativeMetrics;
    private String setupProbeAttemptId;
    private boolean setupProbeRefused;
    private boolean gpuAttempted;
    private Process gpuChild;
    private final B1Memory memory;
    private final B1Phases phases = new B1Phases();
    private final Runnable diagnosticsTick = this::diagnosticsTick;
    private ActivityStart foregroundOwner;
    private long foregroundEpoch, nextMemoryForegroundUs;
    private boolean memoryInFlight, warmAttachment;
    private String lastMemoryFailure;
    private B1Phases.Interval lastExport;
    final long buildVersionCode;
    final String buildVersionName, buildRevision;
    private volatile ClockCalibration clock;
    private final B1Stats stats = B1Stats.create(launchId);
    final B1Input input;
    private final long[] markers = new long[Marker.values().length];
    private BootStats boot;
    private Process child;
    private int port;
    private String endReason;
    private volatile boolean firstFrameReceived;
    // CPU panel frame accounting, split by type (guarded by this).
    private long cpuFullReceived, cpuDirtyReceived, cpuFullInvalid, cpuDirtyInvalid;
    private final B1Stats.Metric cpuFullConversionUs = B1Stats.standaloneMetric();
    private final B1Stats.Metric cpuDirtyConversionUs = B1Stats.standaloneMetric();
    private int guestHz, requestedDisplayHz, actualDisplayMillihz;
    private final long[] displayAccountingBaseline = DisplayLink.frameAccounting();
    private boolean homeMarkerEligible;
    private long animationStartMs = MISSING;
    private long animationEndMs;

    private B1Session(Context context, long requestedUs) {
        appContext = context.getApplicationContext();
        long versionCode = -1;
        String versionName = null;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            versionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            versionName = info.versionName;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
        buildVersionCode = versionCode;
        buildVersionName = versionName;
        buildRevision = revisionOf(versionName);
        java.util.Arrays.fill(markers, MISSING);
        mark(Marker.ANDROID_PROCESS_START_OBSERVED, appObservedUs);
        mark(Marker.GUEST_LAUNCH_REQUESTED, requestedUs);
        nativeMetrics = B1NativeMetrics.open(context, launchId);
        B1Animation.initialize(stats);
        input = new B1Input(stats);
        memory = new B1Memory(context.getApplicationInfo().nativeLibraryDir);
    }

    private synchronized void guestLaunched(Process child, long atUs) {
        this.child = child;
        mark(Marker.GUEST_CHILD_STARTED, atUs);
        phases.launch(atUs, phaseCounters(atUs));
        scheduleDiagnostics();
    }

    private synchronized void warmAttached() { warmAttachment = true; }

    private synchronized void foreground(ActivityStart owner, boolean visible) {
        if (endReason != null) return;
        if (visible ? foregroundOwner == owner : foregroundOwner != owner) return;
        long now = nowUs();
        foregroundOwner = visible ? owner : null;
        foregroundEpoch++;
        phases.foreground(visible, now, phaseCounters(now));
        scheduleDiagnostics();
    }

    private B1Phases.Counters phaseCounters(long atUs) {
        synchronized (input) { return new B1Phases.Counters(atUs, stats); }
    }

    private void scheduleDiagnostics() {
        DIAGNOSTICS_TIMER.removeCallbacks(diagnosticsTick);
        if (!phases.collecting()) return;
        long waitUs = memoryInFlight ? Long.MAX_VALUE : Math.max(0, nextMemoryForegroundUs - phases.foregroundUs());
        waitUs = Math.min(waitUs, phases.remainingUs());
        if (waitUs != Long.MAX_VALUE) DIAGNOSTICS_TIMER.postDelayed(diagnosticsTick, (waitUs + 999) / 1000);
    }

    private synchronized void diagnosticsTick() {
        long now = nowUs();
        phases.advance(now, phaseCounters(now));
        if (!phases.collecting()) return;
        if (memoryInFlight || phases.foregroundUs() < nextMemoryForegroundUs) {
            scheduleDiagnostics();
            return;
        }
        memoryInFlight = true;
        long epoch = foregroundEpoch;
        // Share the existing background executor used for setup diagnostics.
        try {
            java.util.concurrent.ForkJoinPool.commonPool().execute(() -> collectMemory(epoch));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            memoryInFlight = false;
            lastMemoryFailure = "background_executor_rejected";
            memory.collectionFailed();
            nextMemoryForegroundUs = phases.foregroundUs() + B1Memory.PERIOD_US;
        }
        scheduleDiagnostics();
    }

    private void collectMemory(long epoch) {
        try {
            long atUs, activeUs;
            boolean startup, sustained, gpuTried, gpuAlive;
            synchronized (this) {
                atUs = nowUs();
                phases.advance(atUs, phaseCounters(atUs));
                if (!phases.collecting() || epoch != foregroundEpoch) {
                    memory.collectionInterrupted();
                    return;
                }
                nextMemoryForegroundUs = phases.foregroundUs() + B1Memory.PERIOD_US;
                activeUs = phases.activeUs();
                startup = phases.startup.end == null;
                sustained = phases.sustained.start != null;
                gpuTried = gpuAttempted;
                gpuAlive = gpuChild != null && gpuChild.isAlive();
            }
            B1Memory.Sample sample = memory.collect(nativeMetrics, gpuTried, gpuAlive, atUs, activeUs, startup, sustained);
            synchronized (this) {
                long finishedUs = nowUs();
                phases.advance(finishedUs, phaseCounters(finishedUs));
                if (endReason == null && epoch == foregroundEpoch
                        && (!startup || finishedUs <= phases.startupEndUs())
                        && (!sustained || finishedUs <= phases.sustainedEndUs())) {
                    memory.record(sample);
                } else {
                    memory.collectionInterrupted();
                }
            }
        } catch (RuntimeException ignored) {
            synchronized (this) {
                lastMemoryFailure = "memory_collection_failed";
                memory.collectionFailed();
            }
        } finally {
            synchronized (this) {
                memoryInFlight = false;
                scheduleDiagnostics();
            }
        }
    }

    synchronized void panelGesture(Object connection, int finger, int phase, long atUs) {
        if (endReason != null || foregroundOwner == null) return;
        if (phases.interaction.end != null) return;
        if (phase == PanelLink.DOWN && finger != 0) return;
        B1Phases.Counters counters = phaseCounters(atUs);
        if (phase == PanelLink.DOWN && phases.startup.end == null) {
            // Locally consumed splash/wake touches never enter the connected panel queue.
            phases.readiness(atUs, "connected_panel_interaction_readiness_proxy", counters);
        }
        phases.gesture(connection, finger, phase == PanelLink.DOWN, phase == PanelLink.CANCEL, atUs, counters);
        scheduleDiagnostics();
    }

    synchronized void panelDisconnected(Object connection) {
        long now = nowUs();
        phases.disconnected(connection, now, phaseCounters(now));
    }

    private synchronized B1Phases.Cut shareStart(long atUs) {
        return new B1Phases.Cut(atUs, phaseCounters(nowUs()));
    }

    private synchronized void mark(Marker marker, long atUs) {
        if (endReason == null && markers[marker.ordinal()] == MISSING) markers[marker.ordinal()] = atUs;
    }

    void panelFrameReceived(boolean dirty) {
        synchronized (this) {
            if (dirty) cpuDirtyReceived++; else cpuFullReceived++;
        }
        if (!firstFrameReceived) observeFirstPanelFrame();
    }

    synchronized void panelFrameInvalid(boolean dirty) {
        if (dirty) cpuDirtyInvalid++; else cpuFullInvalid++;
    }

    /** Sampled bitmap conversion cost on the panel reader thread, by frame type. */
    synchronized void panelConversion(boolean dirty, long us) {
        if (endReason != null || us < 0) return;
        B1Stats.Metric metric = dirty ? cpuDirtyConversionUs : cpuFullConversionUs;
        metric.recordEligible();
        metric.recordDuration(us);
        metric.recordObserved();
        metric.coverage(B1Stats.State.SAMPLED, B1Stats.Reason.CANVAS_POST_ONLY);
    }

    /** Guest, requested Android and actual Android refresh, as last observed together. */
    synchronized void frameRates(int guest, int requested, int actualMillihz) {
        if (guest > 0) guestHz = guest;
        if (requested > 0) requestedDisplayHz = requested;
        if (actualMillihz > 0) actualDisplayMillihz = actualMillihz;
    }

    /** This session's slice of the process-cumulative native display accounting. */
    private long[] displayAccountingDelta() {
        long[] now = DisplayLink.frameAccounting();
        if (now == null || displayAccountingBaseline == null || now.length != 8) return null;
        long[] delta = new long[8];
        for (int i = 0; i < 7; i++) delta[i] = Math.max(0, now[i] - displayAccountingBaseline[i]);
        delta[7] = now[7];
        return delta;
    }

    private synchronized void observeFirstPanelFrame() {
        if (firstFrameReceived || endReason != null || !child.isAlive()) return;
        long now = nowUs();
        mark(Marker.FIRST_GUEST_FRAME_RECEIVED, now);
        firstFrameReceived = true;
        if (!homeMarkerEligible) phases.readiness(now, "first_cpu_panel_packet_readiness_proxy", phaseCounters(now));
    }

    synchronized void homeMarkerExpected(boolean ios, boolean cleared) {
        homeMarkerEligible = ios && cleared;
        stats.metric(B1Stats.Id.GUEST_UI_READY).coverage(
                homeMarkerEligible ? B1Stats.State.INCOMPLETE : B1Stats.State.UNAVAILABLE,
                homeMarkerEligible ? B1Stats.Reason.NO_OBSERVATIONS : B1Stats.Reason.BOUNDARY_UNOBSERVABLE);
    }

    synchronized void homeMarkerObserved() {
        if (!homeMarkerEligible || endReason != null || child == null || !child.isAlive()) return;
        B1Stats.Metric metric = stats.metric(B1Stats.Id.GUEST_UI_READY);
        if (metric.observed() != 0) return;
        long now = nowUs();
        metric.addCounter(now);
        metric.recordEligible();
        metric.recordObserved();
        metric.coverage(B1Stats.State.ESTIMATED, B1Stats.Reason.HOME_READY_MARKER_PROXY);
        phases.readiness(now, "springboard_finishedstartup_marker_proxy", phaseCounters(now));
    }

    synchronized void gpuRuntimeAttempt() { gpuAttempted = true; }

    synchronized void gpuChildStarted(Process process) { gpuChild = process; }

    synchronized void gpuRuntimeSelection(boolean requested, boolean hostReady) {
        stats.recordGpuRuntimeSelection(requested, hostReady, gpuAttempted, setupProbeRefused);
    }

    void calibrateClock() { clock = ClockCalibration.capture(); }

    synchronized void duration(B1Stats.Id id, long beginUs, long endUs) {
        if (endReason != null) return;
        B1Stats.Metric metric = stats.metric(id);
        if (endUs < beginUs) {
            metric.recordDrop();
            metric.coverage(B1Stats.State.INCOMPLETE, B1Stats.Reason.NO_OBSERVATIONS);
            return;
        }
        metric.recordDuration(endUs - beginUs);
        metric.recordObserved();
        metric.coverage(B1Stats.State.MEASURED, B1Stats.Reason.NONE);
    }

    synchronized void stageStarted(B1Stats.Id id) {
        if (endReason != null) return;
        B1Stats.Metric metric = stats.metric(id);
        metric.recordEligible();
        metric.coverage(B1Stats.State.INCOMPLETE, B1Stats.Reason.NO_OBSERVATIONS);
    }

    private synchronized boolean animationWindow(long untilMs, long nowMs) {
        if (endReason != null) return false;
        boolean active = untilMs > nowMs;
        if (animationStartMs != MISSING && (!active || nowMs >= animationEndMs)) {
            recordAnimationDuration(stats, nowMs);
            animationStartMs = MISSING;
        }
        if (active && animationStartMs == MISSING) {
            animationStartMs = nowMs;
            B1Animation.observeWindow(stats);
            B1Animation.record(stats, B1Stats.Id.ANIMATION_WINDOWS, 1, B1Stats.Reason.ANDROID_BOOT_ANIMATION_ONLY);
        }
        if (active) animationEndMs = untilMs;
        return active;
    }

    private void recordAnimationDuration(B1Stats into, long nowMs) {
        long us = Math.max(0, Math.min(nowMs, animationEndMs) - animationStartMs) * 1000;
        B1Animation.record(into, B1Stats.Id.ANIMATION_ACTIVE, us, B1Stats.Reason.ANDROID_BOOT_ANIMATION_ONLY);
    }

    private synchronized void animationRefresh(int millihz) {
        if (endReason == null && millihz > 0) stats.metric(B1Stats.Id.ANIMATION_REFRESH_MILLIHZ)
                .setGauge(millihz, B1Stats.Reason.ANDROID_BOOT_ANIMATION_ONLY);
    }

    private synchronized void animationEvent(B1Stats.Id id, B1Stats.Reason reason, long count) {
        if (endReason == null && animationStartMs != MISSING) B1Animation.record(stats, id, count, reason);
    }

    private synchronized void finish(String reason) {
        animationWindow(0, android.os.SystemClock.uptimeMillis());
        long now = nowUs();
        input.close(now);
        phases.finish(now, phaseCounters(now), reason);
        DIAGNOSTICS_TIMER.removeCallbacks(diagnosticsTick);
        foregroundOwner = null;
        endReason = reason;
    }

    /**
     * Atomically persists this session's summary (rotating the prior one to previous) once,
     * when the session ends. Synchronous on the ending thread: a background write could be
     * lost if the process is killed right after a failed launch. Failures are recorded as
     * the last collection error instead of disturbing boot or exit handling.
     */
    private void persistSummary() {
        synchronized (this) {
            if (summaryPersisted) return;
            summaryPersisted = true;
        }
        try {
            LogShare.captureSummary(appContext, requestShare());
        } catch (RuntimeException | LinkageError e) {
            try {
                DiagnosticsStore.recordError(Kernel.home(appContext), "persist_session_summary",
                        String.valueOf(e.getMessage()));
            } catch (RuntimeException ignored) { }
        }
    }

    private synchronized Timeline snapshot(ShareRequest request) {
        long atUs;
        B1Phases.Counters counters;
        B1Stats copy;
        B1Input.Response inputResponse;
        synchronized (input) {
            atUs = nowUs();
            counters = new B1Phases.Counters(atUs, stats);
            copy = stats.mutableCopy();
            inputResponse = input.snapshotResponse();
        }
        phases.advance(atUs, counters);
        if (animationStartMs != MISSING) recordAnimationDuration(copy, android.os.SystemClock.uptimeMillis());
        String memoryFailure = lastMemoryFailure;
        B1Memory.Snapshot memoryView = null;
        try { memoryView = memory.snapshot(phases.completedUs()); }
        catch (RuntimeException | LinkageError ignored) { memoryFailure = "memory_snapshot_failed"; }
        B1Phases.Cut exportStart = request == null ? null : request.startFor(this);
        if (exportStart != null) {
            lastExport = new B1Phases.Interval();
            lastExport.start(exportStart.atUs, exportStart.counters, "share_logs_requested");
            long doneUs = nowUs();
            lastExport.end(doneUs, phaseCounters(doneUs), "bounded_benchmark_snapshot_copied", true);
        }
        B1Phases.Snapshot phaseView = phases.snapshot(atUs, counters, lastExport, warmAttachment);
        FrameAccounting frames;
        synchronized (this) {
            frames = new FrameAccounting(cpuFullReceived, cpuDirtyReceived, cpuFullInvalid,
                    cpuDirtyInvalid, cpuFullConversionUs.snapshot(), cpuDirtyConversionUs.snapshot(),
                    guestHz, requestedDisplayHz, actualDisplayMillihz, displayAccountingDelta());
        }
        return new Timeline(this, markers.clone(), endReason, copy.readOnlyView(), inputResponse, memoryView,
                memoryFailure, phaseView, frames);
    }

    static final class ClockCalibration {
        final long javaBeforeNs, nativeMonotonicNs, javaAfterNs;

        private ClockCalibration(long before, long nativeNs, long after) {
            javaBeforeNs = before;
            nativeMonotonicNs = nativeNs;
            javaAfterNs = after;
        }

        static ClockCalibration capture() {
            if (!DisplayLink.LOADED) return null;
            long before = System.nanoTime();
            try {
                long nativeNs = nativeClockMonotonicNs();
                long after = System.nanoTime();
                return nativeNs < 0 || after < before ? null : new ClockCalibration(before, nativeNs, after);
            } catch (UnsatisfiedLinkError ignored) {
                return null;
            }
        }

        // Bounds of native minus Java. A bracket containing zero supports a common origin.
        long minOffsetNs() { return nativeMonotonicNs - javaAfterNs; }
        long maxOffsetNs() { return nativeMonotonicNs - javaBeforeNs; }
    }

    private static native long nativeClockMonotonicNs();

    /** One session's frame delivery stages. GPU stages are null where unobservable. */
    static final class FrameAccounting {
        final long cpuFullReceived, cpuDirtyReceived, cpuFullInvalid, cpuDirtyInvalid;
        final B1Stats.Metric cpuFullConversionUs, cpuDirtyConversionUs;
        final int guestHz, requestedDisplayHz, actualDisplayMillihz;
        /** received, eligible, skipped, invalid, no-layer, submitted, committed, commit-observable. */
        final long[] gpuDisplay;

        FrameAccounting(long cpuFullReceived, long cpuDirtyReceived, long cpuFullInvalid,
                        long cpuDirtyInvalid, B1Stats.Metric cpuFullConversionUs,
                        B1Stats.Metric cpuDirtyConversionUs, int guestHz, int requestedDisplayHz,
                        int actualDisplayMillihz, long[] gpuDisplay) {
            this.cpuFullReceived = cpuFullReceived;
            this.cpuDirtyReceived = cpuDirtyReceived;
            this.cpuFullInvalid = cpuFullInvalid;
            this.cpuDirtyInvalid = cpuDirtyInvalid;
            this.cpuFullConversionUs = cpuFullConversionUs;
            this.cpuDirtyConversionUs = cpuDirtyConversionUs;
            this.guestHz = guestHz;
            this.requestedDisplayHz = requestedDisplayHz;
            this.actualDisplayMillihz = actualDisplayMillihz;
            this.gpuDisplay = gpuDisplay;
        }
    }

    /** Stable reporting view. Marker values are microseconds and are null for missing evidence. */
    static final class Timeline {
        final UUID sessionId, launchRequestId;
        final String probeAttemptId;
        final boolean setupProbeRefused;
        final String probeRelationship, endReason, buildVersionName, buildRevision, clockReason;
        final B1Stats.State clockState;
        final long buildVersionCode;
        final ClockCalibration clock;
        final B1Stats.State gpuIngressState = B1Stats.State.UNAVAILABLE;
        final String gpuIngressReason = "gpu_frame_ingress_has_no_session_correlation";
        final B1Stats.State osProcessStartState = B1Stats.State.UNAVAILABLE;
        final String osProcessStartReason = "os_process_creation_not_observed";
        final B1Stats stats;
        final B1Input.Response inputResponse;
        final B1Memory.Snapshot memory;
        final String memoryFailure;
        final B1Phases.Snapshot phases;
        final B1NativeMetrics nativeMetrics;
        final FrameAccounting frames;
        private final long[] markers;

        private Timeline(B1Session session, long[] markers, String endReason, B1Stats stats,
                         B1Input.Response inputResponse, B1Memory.Snapshot memory, String memoryFailure,
                         B1Phases.Snapshot phases, FrameAccounting frames) {
            this(session.launchId, markers, endReason, session.setupProbeAttemptId, session.setupProbeRefused,
                    session.buildVersionCode, session.buildVersionName, session.buildRevision, session.clock,
                    stats, inputResponse, memory, memoryFailure, phases, session.nativeMetrics, frames);
        }

        Timeline(UUID launchId, long[] markers, String endReason, String probeAttemptId, boolean setupProbeRefused,
                 long buildVersionCode, String buildVersionName, String buildRevision, ClockCalibration clock,
                 B1Stats stats, B1Input.Response inputResponse, B1Memory.Snapshot memory, String memoryFailure,
                 B1Phases.Snapshot phases, B1NativeMetrics nativeMetrics) {
            this(launchId, markers, endReason, probeAttemptId, setupProbeRefused, buildVersionCode,
                    buildVersionName, buildRevision, clock, stats, inputResponse, memory, memoryFailure,
                    phases, nativeMetrics, null);
        }

        Timeline(UUID launchId, long[] markers, String endReason, String probeAttemptId, boolean setupProbeRefused,
                 long buildVersionCode, String buildVersionName, String buildRevision, ClockCalibration clock,
                 B1Stats stats, B1Input.Response inputResponse, B1Memory.Snapshot memory, String memoryFailure,
                 B1Phases.Snapshot phases, B1NativeMetrics nativeMetrics, FrameAccounting frames) {
            boolean started = markers[Marker.GUEST_CHILD_STARTED.ordinal()] != MISSING;
            sessionId = started ? launchId : null;
            launchRequestId = started ? null : launchId;
            this.probeAttemptId = probeAttemptId;
            this.setupProbeRefused = setupProbeRefused;
            probeRelationship = probeAttemptId == null ? "no_matching_setup_handoff" : "setup_preflight_handoff";
            this.endReason = endReason;
            this.buildVersionCode = buildVersionCode;
            this.buildVersionName = buildVersionName;
            this.buildRevision = buildRevision;
            this.clock = clock;
            clockState = clock == null ? B1Stats.State.UNAVAILABLE : B1Stats.State.MEASURED;
            clockReason = clock == null ? "native_clock_sample_unavailable" : "jni_monotonic_bracket";
            this.stats = stats;
            this.inputResponse = inputResponse;
            this.memory = memory;
            this.memoryFailure = memoryFailure;
            this.phases = phases;
            this.nativeMetrics = started ? nativeMetrics : null;
            this.frames = frames;
            this.markers = markers;
        }

        Double animationRate(B1Stats.Id stage) { return B1Animation.rate(stats, stage); }

        Long animationDifference(B1Stats.Id upstream, B1Stats.Id downstream) {
            boolean paired = upstream == B1Stats.Id.ANIMATION_FRAMES_PRODUCED
                    && downstream == B1Stats.Id.ANIMATION_FRAMES_SUBMITTED;
            return B1Animation.difference(stats, upstream, downstream, paired);
        }

        Long timestampUs(Marker marker) {
            long value = markers[marker.ordinal()];
            return value == MISSING ? null : value;
        }

        B1Stats.State state(Marker marker) {
            if (timestampUs(marker) != null) return B1Stats.State.MEASURED;
            if (marker == Marker.FIRST_FRAME_PRESENTED || marker == Marker.ANDROID_PROCESS_START_OBSERVED
                    || marker == Marker.ACTIVITY_CREATE) return B1Stats.State.UNAVAILABLE;
            if (sessionId == null && endReason != null && marker == Marker.FIRST_GUEST_FRAME_RECEIVED)
                return B1Stats.State.NOT_EXERCISED;
            return B1Stats.State.INCOMPLETE;
        }

        String reason(Marker marker) {
            if (timestampUs(marker) != null) {
                if (marker == Marker.ANDROID_PROCESS_START_OBSERVED) return "application_on_create_entry";
                if (marker == Marker.FIRST_GUEST_FRAME_RECEIVED) return "cpu_panel_packet_received";
                return "observed";
            }
            switch (marker) {
                case ANDROID_PROCESS_START_OBSERVED: return "application_on_create_not_observed";
                case ACTIVITY_CREATE: return "no_associated_activity_create";
                case GUEST_CHILD_STARTED: return endReason == null ? "child_start_not_observed" : endReason;
                case SURFACE_READY: return "no_associated_surface_callback";
                case FIRST_GUEST_FRAME_RECEIVED:
                    return sessionId == null ? "guest_child_not_started" : "no_cpu_panel_packet_observed";
                case FIRST_FRAME_PRESENTED: return "physical_presentation_unobservable";
                default: return "not_observed";
            }
        }
    }
}
