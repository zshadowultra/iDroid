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

    static void appObserved(long atUs) { appObservedUs = atUs; }

    /** MainActivity and its PanelView share these observations across their UI and boot threads. */
    static final class ActivityStart {
        final long createdUs = nowUs();
        private long surfaceUs = MISSING;
        private B1Session session;

        synchronized void observe(B1Session next) {
            session = next;
            if (next != null) {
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
        }
        session.mark(Marker.GUEST_CHILD_STARTED, childStartedUs);
        session.boot = boot;
        session.child = child;
        session.port = port;
        active = session;
        pending = null;
    }

    static synchronized B1Session forBoot(BootStats boot, int port) {
        return active != null && active.boot == boot && active.port == port ? active : null;
    }

    static synchronized void launchFailed(B1Session session, String reason) {
        session.finish(reason);
        session.nativeMetrics.discard();
        failedLaunch = session;
        pending = null;
    }

    static synchronized void exited(B1Session session) {
        if (active != session) return;
        session.finish("guest_child_exit_observed");
        retainCompleted(session);
        active = null;
    }

    private static void retainCompleted(B1Session session) {
        if (completed != null) completed.nativeMetrics.discard();
        completed = session;
    }

    static synchronized Timeline[] snapshots() {
        return new Timeline[] { snapshot(active), snapshot(completed), snapshot(pending), snapshot(failedLaunch) };
    }

    private static Timeline snapshot(B1Session session) {
        return session == null ? null : session.snapshot();
    }

    final UUID launchId = UUID.randomUUID();
    final B1NativeMetrics nativeMetrics;
    private String setupProbeAttemptId;
    private boolean setupProbeRefused;
    private boolean gpuAttempted;
    final long buildVersionCode;
    final String buildVersionName, buildRevision;
    private ClockCalibration clock;
    private final B1Stats stats = B1Stats.create(launchId);
    final B1Input input;
    private final long[] markers = new long[Marker.values().length];
    private BootStats boot;
    private Process child;
    private int port;
    private String endReason;
    private volatile boolean firstFrameReceived;
    private boolean homeMarkerEligible;
    private long animationStartMs = MISSING;
    private long animationEndMs;

    private B1Session(Context context, long requestedUs) {
        long versionCode = -1;
        String versionName = null;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            versionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            versionName = info.versionName;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
        buildVersionCode = versionCode;
        buildVersionName = versionName;
        Matcher revision = versionName == null ? null : REVISION.matcher(versionName);
        buildRevision = revision != null && revision.find() ? revision.group(1) : null;
        java.util.Arrays.fill(markers, MISSING);
        mark(Marker.ANDROID_PROCESS_START_OBSERVED, appObservedUs);
        mark(Marker.GUEST_LAUNCH_REQUESTED, requestedUs);
        nativeMetrics = B1NativeMetrics.open(context, launchId);
        B1Animation.initialize(stats);
        input = new B1Input(stats);
    }

    private synchronized void mark(Marker marker, long atUs) {
        if (endReason == null && markers[marker.ordinal()] == MISSING) markers[marker.ordinal()] = atUs;
    }

    void panelFrameReceived() {
        if (firstFrameReceived || !child.isAlive()) return;
        mark(Marker.FIRST_GUEST_FRAME_RECEIVED, nowUs());
        firstFrameReceived = true;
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
        metric.addCounter(nowUs());
        metric.recordEligible();
        metric.recordObserved();
        metric.coverage(B1Stats.State.ESTIMATED, B1Stats.Reason.HOME_READY_MARKER_PROXY);
    }

    synchronized void gpuRuntimeAttempt() { gpuAttempted = true; }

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
        input.close(nowUs());
        endReason = reason;
    }

    private synchronized Timeline snapshot() {
        B1Stats copy;
        B1Input.Response inputResponse;
        synchronized (input) {
            copy = stats.mutableCopy();
            inputResponse = input.snapshotResponse();
        }
        if (animationStartMs != MISSING) recordAnimationDuration(copy, android.os.SystemClock.uptimeMillis());
        return new Timeline(this, markers.clone(), endReason, copy.readOnlyView(), inputResponse);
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
        final B1NativeMetrics nativeMetrics;
        private final long[] markers;

        private Timeline(B1Session session, long[] markers, String endReason, B1Stats stats,
                         B1Input.Response inputResponse) {
            boolean started = markers[Marker.GUEST_CHILD_STARTED.ordinal()] != MISSING;
            sessionId = started ? session.launchId : null;
            launchRequestId = started ? null : session.launchId;
            probeAttemptId = session.setupProbeAttemptId;
            setupProbeRefused = session.setupProbeRefused;
            probeRelationship = probeAttemptId == null ? "no_matching_setup_handoff" : "setup_preflight_handoff";
            this.endReason = endReason;
            buildVersionCode = session.buildVersionCode;
            buildVersionName = session.buildVersionName;
            buildRevision = session.buildRevision;
            clock = session.clock;
            clockState = clock == null ? B1Stats.State.UNAVAILABLE : B1Stats.State.MEASURED;
            clockReason = clock == null ? "native_clock_sample_unavailable" : "jni_monotonic_bracket";
            this.stats = stats;
            this.inputResponse = inputResponse;
            this.nativeMetrics = started ? session.nativeMetrics : null;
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
