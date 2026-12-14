// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static dev.idroid.panel.B1Stats.Id.*;
import static dev.idroid.panel.B1Stats.Reason.*;
import static dev.idroid.panel.B1Stats.State.*;

/** Synthetic evidence only. Exercises the production formatter, parent reader and ZIP entry writer. */
public final class ReportTest {
    private static final String VERSION = "1-2-gabc123";
    private static final B1Report.Identity BUILD = new B1Report.Identity(10, VERSION, "abc123", "synthetic", "fixture", "test", 36);
    private static final UUID SESSION = new UUID(1, 2), STALE = new UUID(1, 3);
    private static final long SECOND = 1_000_000, LAUNCH = SECOND, READY = 2 * SECOND, INTERACTION = 3 * SECOND;
    private static final long COMPLETE = INTERACTION + B1Phases.SUSTAINED_US;
    private static final String[] SECTIONS = {"identity", "coverage", "gpu_probe", "startup", "icons", "guest", "frames",
        "animation", "input", "memory", "gpu_runtime", "targets", "integrity"};
    private static final String[] TARGETS = {"cold_icon_population", "warm_icon_population", "gpu_frame_p50", "animation_rate",
        "input_to_present_p50", "steady_memory"};
    private static final String[] ORIGINAL_ENTRIES = {"gpu-probe.log", "gpu-host.log", "device.txt", "logcat.txt", "ikernel.log"};

    private final File root;
    private int fixtures;

    private ReportTest(File root) { this.root = root; }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void field(Map<String, String> fields, String key, String value) {
        check(value.equals(fields.get(key)), key + " expected " + value + ", got " + fields.get(key));
    }

    private static void contains(Map<String, String> fields, String key, String fragment) {
        check(fields.containsKey(key) && fields.get(key).contains(fragment), key + " did not contain " + fragment);
    }

    private static void absent(Map<String, String> fields, String key) {
        check(!fields.containsKey(key), "unexpected " + key);
    }

    private static Map<String, String> parse(String summary) {
        check(summary.getBytes(StandardCharsets.UTF_8).length <= 65_536, "summary exceeds cap");
        Map<String, String> fields = new LinkedHashMap<>();
        String section = null;
        int sections = 0;
        for (String row : summary.split("\n")) {
            if (row.startsWith("[")) {
                check(sections < SECTIONS.length, "extra section " + row);
                section = SECTIONS[sections++];
                check(row.equals("[" + section + "]"), "section order");
            } else {
                int eq = row.indexOf('=');
                check(section != null && eq > 0, "malformed key/value row");
                String key = section + '.' + row.substring(0, eq);
                check(fields.put(key, row.substring(eq + 1)) == null, "duplicate field " + key);
            }
        }
        check(sections == SECTIONS.length, "missing metric family");
        field(fields, "identity.b1p_version", "2");
        field(fields, "integrity.snapshot_scope", "stable_per_metric_no_common_native_android_cut");
        check(fields.containsKey("integrity.summary_truncated"), "missing final integrity fields");
        return fields;
    }

    private static void targets(Map<String, String> fields, String memoryResult) {
        for (String target : TARGETS) {
            String key = "targets." + target + '.';
            String result = target.equals("steady_memory") ? memoryResult : "inconclusive";
            field(fields, key + "eligible", Boolean.toString(result.equals("met") || result.equals("missed")));
            field(fields, key + "result", result);
            check(fields.containsKey(key + "target") && fields.containsKey(key + "reason"), "target evidence " + target);
        }
        field(fields, "targets.cold_icon_population.target", "10000000");
        field(fields, "targets.warm_icon_population.target", "3000000");
        field(fields, "targets.gpu_frame_p50.target", "16700");
        field(fields, "targets.animation_rate.target", "59");
        field(fields, "targets.input_to_present_p50.target", "50000");
        field(fields, "targets.steady_memory.target", "1835008");
    }

    private static byte[] read(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        check(entry != null, "missing ZIP entry " + name);
        try (InputStream in = zip.getInputStream(entry); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) != -1;) bytes.write(buffer, 0, n);
            return bytes.toByteArray();
        }
    }

    private File folder() throws IOException { return Files.createTempDirectory(root.toPath(), "synthetic-").toFile(); }

    private Map<String, String> fixture(String name, File home, B1Report.Identity build,
                                       B1Session.Timeline session, B1Report.NativeReader nativeReader,
                                       String memoryResult) throws IOException {
        B1Probe.Snapshot probe = B1Probe.snapshot(home);
        String summary = B1Report.format(build, probe, slot -> slot == 0 ? session : null, nativeReader);
        File archive = new File(home, "synthetic-" + name + ".zip");
        for (String entry : ORIGINAL_ENTRIES) {
            if (entry.equals("device.txt") || entry.equals("logcat.txt")) continue;
            File file = new File(home, entry);
            if (!file.exists()) Files.write(file.toPath(), "synthetic fixture\n".getBytes(StandardCharsets.UTF_8));
        }
        LogShare.writeArchive(archive, home, "synthetic fixture\n", summary, probe, out -> {
            out.putNextEntry(new ZipEntry("logcat.txt"));
            out.write("synthetic fixture\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        });
        try (ZipFile zip = new ZipFile(archive)) {
            check(zip.size() == ORIGINAL_ENTRIES.length + 2, "ZIP entry count");
            for (String entry : ORIGINAL_ENTRIES) check(zip.getEntry(entry) != null, "legacy ZIP entry " + entry);
            byte[] childLog = read(zip, "gpu-probe.log");
            check(Arrays.equals(childLog, Files.readAllBytes(new File(home, "gpu-probe.log").toPath())),
                    "existing GPU log preserved independently of attempt evidence");
            byte[] parent = read(zip, B1Probe.PARENT_ENTRY);
            check(parent.length <= 16384 && Arrays.equals(parent, probe.archiveText().getBytes(StandardCharsets.UTF_8)),
                    "bounded parent entry shares snapshot");
            String archived = new String(read(zip, B1Report.ENTRY), StandardCharsets.UTF_8);
            check(summary.equals(archived), "summary ZIP round trip");
            Map<String, String> fields = parse(archived);
            targets(fields, memoryResult);
            fixtures++;
            return fields;
        }
    }

    private Map<String, String> fixture(String name, B1Session.Timeline session, B1Stats nativeStats) throws IOException {
        return fixture(name, folder(), BUILD, session, s -> source(nativeStats), "inconclusive");
    }

    private static B1NativeMetrics.Result source(B1Stats stats) {
        return new B1NativeMetrics.Result(stats, stats == null ? UNAVAILABLE : MEASURED,
                stats == null ? "synthetic_native_unavailable" : "stable_per_metric");
    }

    private static B1Stats nativeStats(UUID session) {
        B1Stats stats = B1Stats.create(session);
        stats.snapshotState(MEASURED);
        return stats;
    }

    private static void count(B1Stats stats, B1Stats.Id id, long n, B1Stats.Reason reason) {
        stats.metric(id).setGauge(n, reason);
    }

    private static void timing(B1Stats.Metric metric, long us, B1Stats.State state, B1Stats.Reason reason) {
        metric.coverage(state, reason);
        metric.recordEligible();
        metric.recordObserved();
        metric.recordDuration(us);
    }

    private static B1Phases.Counters cut(long at, B1Stats stats) { return new B1Phases.Counters(at, stats); }

    private static B1Phases phases(B1Stats stats, long readyAt) {
        B1Phases p = new B1Phases();
        p.foreground(true, LAUNCH, cut(LAUNCH, stats));
        p.launch(LAUNCH, cut(LAUNCH, stats));
        p.readiness(readyAt, "springboard_finishedstartup_marker_proxy", cut(readyAt, stats));
        return p;
    }

    private static B1Session.Timeline timeline(B1Stats stats, B1Input.Response response, B1Memory memory,
                                               B1Phases phases, long now, String attempt, String end, boolean launched) {
        long[] markers = new long[B1Session.Marker.values().length];
        Arrays.fill(markers, Long.MIN_VALUE);
        markers[B1Session.Marker.GUEST_LAUNCH_REQUESTED.ordinal()] = LAUNCH - 100;
        if (launched) markers[B1Session.Marker.GUEST_CHILD_STARTED.ordinal()] = LAUNCH;
        B1Phases.Snapshot phaseView = phases.snapshot(now, cut(now, stats), null, false);
        return new B1Session.Timeline(SESSION, markers, end, attempt, attempt != null, 10, VERSION, "abc123", null,
                stats.mutableCopy().readOnlyView(), response, memory.snapshot(phases.completedUs()), null, phaseView, null);
    }

    private static B1Session.Timeline timeline(B1Stats stats) {
        return timeline(stats, null, memory(), phases(stats, READY), READY, null, null, true);
    }

    private static B1Memory memory() { return new B1Memory("", 100, 0); }

    private static B1Memory.Sample sample(long active, boolean complete, long kib, String reason) {
        return new B1Memory.Sample(INTERACTION + active, 100, active, false, true, 3, 2, 0,
                complete ? 3 : 2, complete ? 3 : 2, 0, false, complete, reason, 0, kib, -1, B1Memory.ROLLUP, 0);
    }

    private B1Probe probe(File home, String output, B1Probe.State state, Boolean ended, Integer exit,
                          long versionCode, boolean cached) throws IOException {
        B1Probe probe = new B1Probe(new File(home, B1Probe.PARENT_ENTRY), Long.toString(versionCode), VERSION, 1, 1_000,
                error -> { throw new AssertionError(error); });
        B1Probe.Child child = probe.beforeLaunch(new Gpu.Attempt(Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES), 2_000);
        if (state != B1Probe.State.LAUNCH_FAILED) probe.started(child);
        if (output != null) {
            File log = new File(home, "gpu-probe.log");
            Files.write(log.toPath(), output.getBytes(StandardCharsets.UTF_8));
            probe.bindOutput(log, fd -> "synthetic-output");
        }
        Exception failure = state == B1Probe.State.LAUNCH_FAILED ? new IOException("synthetic launcher error") : null;
        probe.observe(child, state, state == B1Probe.State.TIMED_OUT ? state : null, 52_000, ended, exit, failure);
        probe.finish("REFUSED", state.label, 101_000);
        if (cached) probe.cached(Runnable::run);
        return probe;
    }

    private Map<String, String> probeFixture(String name, String output, B1Probe.State state, Boolean ended,
                                              Integer exit, boolean cached) throws IOException {
        File home = folder();
        B1Probe probe = probe(home, output, state, ended, exit, 10, cached);
        Map<String, String> report = fixture(name, home, BUILD, null, s -> source(null), "inconclusive");
        field(report, "gpu_probe.attempt_id", probe.attemptId());
        field(report, "gpu_probe.state", "measured");
        field(report, "gpu_probe.outcome", "refused");
        field(report, "gpu_probe.child.1.driver", "system");
        field(report, "gpu_probe.child.1.mode", "YES");
        field(report, "gpu_probe.child.1.adapt", "false");
        field(report, "gpu_probe.child.1.shim_requested", "false");
        field(report, "gpu_probe.child_attempted_count", "1");
        field(report, "gpu_probe.child_recorded_count", "1");
        field(report, "gpu_probe.child_omitted_count", "0");
        field(report, "gpu_probe.child.1.state", state.label);
        field(report, "gpu_probe.child.1.elapsed_us", "50");
        field(report, "gpu_probe.elapsed_us", "100");
        field(report, "gpu_probe.child.1.exit", exit == null ? "unavailable" : exit.toString());
        field(report, "gpu_probe.child.1.ended", ended == null ? "unknown" : ended ? "yes" : "no");
        return report;
    }

    private void probes() throws IOException {
        Map<String, String> launch = probeFixture("01-launch-failure", null, B1Probe.State.LAUNCH_FAILED, null, null, false);
        field(launch, "gpu_probe.child_started", "no");
        field(launch, "gpu_probe.detail_coverage", "not_exercised");
        B1Stats failedLaunch = B1Stats.create(SESSION);
        failedLaunch.metric(GUEST_PROCESS_START).coverage(INCOMPLETE, NO_OBSERVATIONS);
        Map<String, String> guestLaunch = fixture("01-guest-launch-failure", folder(), BUILD,
                timeline(failedLaunch, null, memory(), new B1Phases(), LAUNCH, null, "process_start_failed", false),
                s -> new B1NativeMetrics.Result(null, NOT_EXERCISED, "guest_child_not_started"), "not_exercised");
        field(guestLaunch, "identity.session_id", "unavailable");
        field(guestLaunch, "identity.active.launch_request_id", SESSION.toString());
        field(guestLaunch, "startup.guest_child_started.reason", "process_start_failed");
        field(guestLaunch, "startup.guest_process_start.counter", "unavailable");
        field(guestLaunch, "coverage.native.state", "not_exercised");
        Map<String, String> exit = probeFixture("02-no-output-exit", "", B1Probe.State.EXITED, true, 23, false);
        field(exit, "gpu_probe.child.1.process_state", "terminated");
        field(exit, "gpu_probe.detail_coverage", "unavailable");
        for (boolean ended : new boolean[]{true, false}) {
            Map<String, String> timeout = probeFixture("03-timeout-" + ended, null, B1Probe.State.TIMED_OUT,
                    ended, ended ? 0 : null, false);
            field(timeout, "gpu_probe.child.1.readiness", "timed_out");
            field(timeout, "gpu_probe.child.1.stuck", ended ? "no" : "yes");
        }
        Map<String, String> stage = probeFixture("04-init-stage", "gpu-host: stage=device_create begin\n"
                + "gpu-host: failed to create graphics device\n", B1Probe.State.EXITED, true, 1, false);
        field(stage, "gpu_probe.detail_coverage", "measured");
        contains(stage, "gpu_probe.detail_line.1", "failed to create graphics device");
        contains(stage, "gpu_probe.detail_line.3", "stage=device_create");
        String oversized = String.join("", Collections.nCopies(4096, "synthetic verbose log filler\n"));
        Map<String, String> floor = probeFixture("05-late-floor", oversized
                + "reims-vgpu: synthetic GPU below the runtime's floor: it lacks fixture support\n",
                B1Probe.State.EXITED, true, 1, false);
        field(floor, "gpu_probe.detail_coverage", "sampled");
        contains(floor, "gpu_probe.detail_line.1", "below the runtime's floor");
        Map<String, String> cached = probeFixture("06-cached-refusal", null, B1Probe.State.EXITED, true, 1, true);
        field(cached, "gpu_probe.cache_status", "cached_lookup_observed");
        field(cached, "gpu_probe.cached_lookup_count", "1");
        // Seven-child phone matrix: later chosen PanVK attempt and adapter stay represented.
        File sevenHome = folder();
        B1Probe seven = new B1Probe(new File(sevenHome, B1Probe.PARENT_ENTRY), "10", VERSION, 1, 1_000,
                error -> { throw new AssertionError(error); });
        Gpu.Attempt[] matrix = {
                new Gpu.Attempt(Gpu.Driver.TURNIP, false, false, Gpu.Probe.YES),
                new Gpu.Attempt(Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES),
                new Gpu.Attempt(Gpu.Driver.PANVK, false, false, Gpu.Probe.EXPERIMENTAL),
                new Gpu.Attempt(Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS),
                new Gpu.Attempt(Gpu.Driver.TURNIP, true, false, Gpu.Probe.SERVICES),
                new Gpu.Attempt(Gpu.Driver.SYSTEM, true, false, Gpu.Probe.SERVICES),
                new Gpu.Attempt(Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL)};
        for (int i = 0; i < matrix.length; i++) {
            B1Probe.Child child = seven.beforeLaunch(matrix[i], 2_000);
            seven.started(child);
            boolean last = i == matrix.length - 1;
            seven.observe(child, last ? B1Probe.State.READY : B1Probe.State.EXITED,
                    last ? B1Probe.State.READY : B1Probe.State.EXITED, 52_000, true, last ? null : 1, null);
        }
        seven.finish("EXPERIMENTAL", "host_ready", 101_000);
        Map<String, String> sevenReport = fixture("07-seven-children", sevenHome, BUILD, null,
                s -> source(null), "inconclusive");
        field(sevenReport, "gpu_probe.outcome", "experimental");
        field(sevenReport, "gpu_probe.child_attempted_count", "7");
        field(sevenReport, "gpu_probe.child_recorded_count", "7");
        field(sevenReport, "gpu_probe.child_omitted_count", "0");
        field(sevenReport, "gpu_probe.child.4.driver", "system");
        field(sevenReport, "gpu_probe.child.4.mode", "APPS");
        field(sevenReport, "gpu_probe.child.4.adapt", "true");
        field(sevenReport, "gpu_probe.child.4.shim_requested", "true");
        field(sevenReport, "gpu_probe.child.6.mode", "SERVICES");
        field(sevenReport, "gpu_probe.child.7.driver", "panvk");
        field(sevenReport, "gpu_probe.child.7.mode", "EXPERIMENTAL");
        field(sevenReport, "gpu_probe.child.7.state", "ready");
    }

    private void boundaries() throws IOException {
        B1Stats java = B1Stats.create(SESSION);
        B1Stats nativeStats = nativeStats(SESSION);
        File home = folder();
        String refusal = probe(home, null, B1Probe.State.EXITED, true, 23, 10, false).attemptId();
        java.recordGpuRuntimeSelection(false, false, false, true);
        long fiveMinutes = LAUNCH + 300 * SECOND;
        count(java, GUEST_UI_READY, fiveMinutes, HOME_READY_MARKER_PROXY);
        java.metric(GUEST_UI_READY).coverage(ESTIMATED, HOME_READY_MARKER_PROXY);
        count(nativeStats, GPU_SOFTWARE_FRAMES, 300, RENDERER_SELECTION_ONLY);
        timing(nativeStats.metric(FRAME_SOFTWARE_CPU_COMPOSITION_US), 2000, SAMPLED, SWAP_BOUNDARY_ONLY);
        B1Session.Timeline software = timeline(java, null, memory(), phases(java, fiveMinutes), fiveMinutes, refusal, null, true);
        Map<String, String> cpu = fixture("07-software-five-minute-ready-proxy", home, BUILD, software,
                s -> source(nativeStats), "inconclusive");
        field(cpu, "integrity.probe_session_join", "setup_preflight_handoff");
        field(cpu, "gpu_runtime.gpu_runtime_fallback_events.reason", "probe_refused");
        field(cpu, "gpu_runtime.gpu_software_frames.counter", "300");
        field(cpu, "frames.frame_software_cpu_composition_us.state", "sampled");
        field(cpu, "startup.guest_ui_ready.state", "estimated");
        field(cpu, "coverage.startup.observed_wall_span_us", "300000000");
        field(cpu, "icons.icon_population_complete_us.state", "unavailable");

        count(nativeStats, TRAP_DISPATCH, 750_000, DISPATCHER_RETURN_ONLY);
        count(nativeStats, HOSTLINK_REQUESTS, 7, PANEL_TRANSPORT_ONLY);
        Map<String, String> trap = fixture("08-trap-heavy", timeline(java), nativeStats);
        field(trap, "guest.trap_dispatch.counter", "750000");
        field(trap, "guest.trap_dispatch.state", "measured");
        field(trap, "guest.hostlink_requests.counter", "7");

        // Synthetic ground truth is 4 seconds queued and 2 ms decoding. Only file access reaches the v1 sources.
        timing(nativeStats.metric(ICONS_CACHE_FILE_OPEN_US), 150, MEASURED, ICONS_CACHE_FILE_ONLY);
        Map<String, String> icon = fixture("09-long-icon-queue-short-decode", timeline(java), nativeStats);
        field(icon, "icons.icon_queue_us.state", "unavailable");
        field(icon, "icons.icon_decode_us.state", "unavailable");
        contains(icon, "icons.icons_cache_file_open_us.durations", "1,150,150,150,");

        count(nativeStats, GPU_QUEUE_PUBLICATIONS, 90, CONTROL_RING_POST_ONLY);
        nativeStats.metric(GPU_HARDWARE_COMPLETIONS).coverage(INCOMPLETE, GPU_TIMESTAMP_SUBSET);
        nativeStats.metric(GPU_HARDWARE_SUBMIT_SUCCESS).coverage(UNAVAILABLE, VULKAN_SUBMISSION_UNOBSERVABLE);
        Map<String, String> gpu = fixture("10-queue-publication-missing-completion", timeline(java), nativeStats);
        field(gpu, "gpu_runtime.gpu_queue_publications.counter", "90");
        field(gpu, "gpu_runtime.gpu_hardware_completions.state", "incomplete");
        field(gpu, "gpu_runtime.gpu_hardware_completions.counter", "unavailable");
        field(gpu, "gpu_runtime.gpu_hardware_submit_success.state", "unavailable");

        // Synthetic ground truth is 20 displayed frames. Production sources see 100 produced and 80 posted.
        B1Animation.initialize(java);
        B1Animation.record(java, ANIMATION_ACTIVE, SECOND, ANDROID_BOOT_ANIMATION_ONLY);
        B1Animation.record(java, ANIMATION_FRAMES_PRODUCED, 100, ANDROID_BOOT_ANIMATION_ONLY);
        B1Animation.record(java, ANIMATION_FRAMES_SUBMITTED, 80, CANVAS_POST_ONLY);
        Map<String, String> animation = fixture("11-production-versus-display", timeline(java), nativeStats);
        field(animation, "animation.animation_frames_produced_rate_hz", "100.0");
        field(animation, "animation.animation_frames_submitted_rate_hz", "80.0");
        field(animation, "animation.animation_frames_displayed.state", "unavailable");
        field(animation, "animation.animation_frames_displayed_rate_hz", "unavailable");

        // Synthetic ground truth verifies a 110 ms response. v1 can export only the 1 ms delivery proxy.
        timing(nativeStats.metric(INPUT_SOCKET_TO_GUEST_QUEUE_US), 1000, SAMPLED, PANEL_DIGITIZER_QUEUE_ONLY);
        Map<String, String> delivery = fixture("12-quick-delivery-slow-verified-ground-truth", timeline(java), nativeStats);
        field(delivery, "input.input_socket_to_guest_queue_us.state", "sampled");
        contains(delivery, "input.input_socket_to_guest_queue_us.durations", "1,1000,1000,1000,");
        field(delivery, "input.input_event_to_present_us.state", "unavailable");
        check(B1Report.compare(50_000, false, 110_000L, 110_000L, true).equals("missed"), "confirmed ground-truth comparison");

        B1Stats.Metric proxy = B1Stats.standaloneMetric();
        timing(proxy, 20_000, ESTIMATED, NEXT_CPU_PANEL_FRAME_RECEIPT_ONLY);
        B1Input.Response response = new B1Input.Response(proxy.snapshot(), 0, 0, 4, 6);
        Map<String, String> next = fixture("13-next-frame-proxy", timeline(java, response, memory(), phases(java, READY), READY,
                null, null, true), nativeStats);
        field(next, "input.input_to_next_observed_frame_us.state", "estimated");
        field(next, "input.causal_unmatched", "1");
        field(next, "input.proxy_full_frames_received", "4");
        field(next, "input.proxy_dirty_frames_received", "6");
        // No frame accounting in this fixture: stages are unavailable, never zero.
        field(next, "frames.frame_accounting.cpu_dirty_received", "unavailable");
        field(next, "frames.frame_accounting.gpu_display_submitted", "unavailable");
        field(next, "frames.frame_accounting.surface_presented.state", "unavailable");
        field(next, "input.causal_matches.state", "unavailable");
    }

    private void phasesAndMemory() throws IOException {
        B1Stats java = B1Stats.create(SESSION);
        B1Phases phases = phases(java, READY);
        phases.gesture(new Object(), 0, true, false, INTERACTION, cut(INTERACTION, java));
        B1Memory samples = memory();
        samples.record(sample(SECOND, false, 200, "synthetic_partial_inventory"));
        Map<String, String> partial = fixture("14-partial-memory", timeline(java, null, samples, phases, INTERACTION + SECOND,
                null, null, true), null);
        field(partial, "memory.observed.full_pss_samples", "0");
        field(partial, "memory.observed.observed_peak_pss_kib", "200");
        contains(partial, "memory.sample.0", "synthetic_partial_inventory,0,incomplete");
        phases.finish(INTERACTION + 100 * SECOND, cut(INTERACTION + 100 * SECOND, java), "synthetic_interruption");
        Map<String, String> interrupted = fixture("15-interrupted", timeline(java, null, samples, phases, INTERACTION + 100 * SECOND,
                null, "synthetic_interruption", true), null);
        field(interrupted, "coverage.sustained.state", "incomplete");
        field(interrupted, "coverage.sustained_active_us", "100000000");
        field(interrupted, "memory.steady_full_pss.state", "incomplete");

        B1Phases complete = phases(java, READY);
        complete.gesture(new Object(), 0, true, false, INTERACTION, cut(INTERACTION, java));
        B1Memory full = memory();
        for (int i = 1; i <= 120; i++) full.record(sample(i * B1Memory.PERIOD_US, true, 1_500_000, "synthetic_full"));
        B1Session.Timeline completed = timeline(java, null, full, complete, COMPLETE, null, null, true);
        Map<String, String> done = fixture("16-complete", folder(), BUILD, completed, s -> source(null), "met");
        field(done, "coverage.sustained.state", "measured");
        field(done, "coverage.sustained_active_us", "600000000");
        field(done, "memory.steady_full_pss.state", "sampled");
        field(done, "memory.steady_full_pss.covered_periods", "24");
        field(done, "memory.steady_full_pss.median_kib", "1500000");
        field(done, "memory.steady_full_pss.p95_kib", "1500000");
        B1Memory clustered = memory();
        for (int i = 0; i < 24; i++) clustered.record(sample(B1Phases.SUSTAINED_US - SECOND + i, true, 1_500_000, "synthetic_cluster"));
        Map<String, String> sparse = fixture("16-complete-clustered-memory", timeline(java, null, clustered,
                complete, COMPLETE, null, null, true), null);
        field(sparse, "memory.steady_full_pss.state", "incomplete");
        field(sparse, "memory.steady_full_pss.samples", "24");
        field(sparse, "memory.steady_full_pss.covered_periods", "1");
    }

    private void staleAndPressure() throws IOException {
        File home = folder();
        B1Probe old = probe(home, null, B1Probe.State.EXITED, true, 23, 9, false);
        B1Stats java = B1Stats.create(SESSION);
        B1Stats stale = nativeStats(STALE);
        count(stale, TRAP_DISPATCH, 99, DISPATCHER_RETURN_ONLY);
        B1Session.Timeline session = timeline(java, null, memory(), phases(java, READY), READY, old.attemptId(), null, true);
        Map<String, String> rejected = fixture("17-stale-build-and-native", home, BUILD, session, s -> source(stale), "inconclusive");
        field(rejected, "integrity.probe_session_join", "stale_probe_build_rejected");
        field(rejected, "coverage.native.reason", "stale_native_session_rejected");
        field(rejected, "guest.trap_dispatch.state", "unavailable");
        absent(rejected, "guest.trap_dispatch.counter");
        probe(home, null, B1Probe.State.EXITED, true, 23, 10, false);
        Map<String, String> wrongAttempt = fixture("17-stale-attempt", home, BUILD, session, s -> source(null), "inconclusive");
        field(wrongAttempt, "integrity.probe_session_join", "stale_probe_attempt_rejected");

        B1Stats stats = nativeStats(SESSION);
        stats.metric(TRAP_DISPATCH).coverage(MEASURED, DISPATCHER_RETURN_ONLY);
        stats.metric(TRAP_DISPATCH).addCounter(Long.MAX_VALUE);
        stats.metric(TRAP_DISPATCH).addCounter(1);
        count(stats, FRAME_CORRELATION_OVERFLOW, 3, SWAP_BOUNDARY_ONLY);
        count(stats, RECORDS_DROPPED, 7, PARTIAL_SNAPSHOT);
        B1Memory large = memory();
        String oversized = String.join("", Collections.nCopies(2048, "界💡")) + "\n[injected]\nkey=value";
        for (int i = 0; i < 180; i++) large.record(sample(i * SECOND, false, 1024, oversized));
        B1Report.Identity huge = new B1Report.Identity(10, VERSION, "abc123", oversized, oversized, oversized, 36);
        B1Session.Timeline pressure = timeline(java, null, large, phases(java, READY), READY, null, null, true);
        Map<String, String> first = fixture("18-pressure-1", home, huge, pressure, s -> source(stats), "inconclusive");
        Map<String, String> second = fixture("18-pressure-2", home, huge, pressure, s -> source(stats), "inconclusive");
        field(first, "guest.trap_dispatch.counter", Long.toString(Long.MAX_VALUE));
        field(first, "guest.trap_dispatch.coverage", "0,0,0,1");
        field(first, "frames.frame_correlation_overflow.counter", "3");
        field(first, "integrity.records_dropped.counter", "7");
        field(first, "integrity.summary_truncated", "true");
        field(first, "integrity.metric_rows_omitted", "0");
        check(Integer.parseInt(first.get("integrity.optional_rows_omitted")) > 0, "optional rows omitted");
        for (Map.Entry<String, String> entry : first.entrySet()) {
            if (entry.getKey().startsWith("memory.sample."))
                check(entry.getValue().split(",", -1).length == 21, "bounded memory row keeps all columns");
        }
        check(first.equals(second) && stats.metric(TRAP_DISPATCH).saturated() == 1, "export must leave counters cumulative");

        Map<String, String> failed = fixture("source-failure", home, BUILD, pressure,
                s -> { throw new IllegalStateException("synthetic native reader failure"); }, "inconclusive");
        field(failed, "coverage.native.state", "unavailable");
        field(failed, "integrity.source_failures", "1");
        field(failed, "memory.observed.samples", "180");
        field(failed, "gpu_probe.outcome", "refused");
        Map<String, String> noRequest = parse(B1Report.capture(BUILD, B1Probe.snapshot(home), null));
        field(noRequest, "identity.active.reason", "session_snapshot_request_failed");
        field(noRequest, "integrity.source_failures", "1");
        field(noRequest, "gpu_probe.outcome", "refused");
        Map<String, String> partialRead = parse(B1Report.format(BUILD, B1Probe.snapshot(home), slot -> {
            if (slot == 0) throw new IllegalStateException("synthetic active session reader failure");
            return slot == 1 ? pressure : null;
        }, s -> source(stats)));
        field(partialRead, "identity.summary_slot", "previous");
        field(partialRead, "identity.active.reason", "session_snapshot_failed");
        field(partialRead, "guest.trap_dispatch.counter", Long.toString(Long.MAX_VALUE));
        field(partialRead, "integrity.source_failures", "1");
        Files.write(new File(home, B1Probe.PARENT_ENTRY).toPath(), new byte[16_385]);
        Map<String, String> oversizedParent = fixture("oversized-parent", home, BUILD, pressure, s -> source(stats), "inconclusive");
        field(oversizedParent, "gpu_probe.reason", "parent_record_oversized");
        field(oversizedParent, "guest.trap_dispatch.counter", Long.toString(Long.MAX_VALUE));

        B1Stats dense = nativeStats(SESSION);
        for (B1Stats.Id id : B1Stats.Id.values()) {
            B1Stats.Metric metric = dense.metric(id);
            metric.setGauge(Long.MAX_VALUE, PARTIAL_SNAPSHOT);
            metric.recordEligible();
            metric.recordObserved();
            metric.recordDuration(Long.MAX_VALUE);
        }
        Map<String, String> denseReport = fixture("18-dense-metrics", folder(), huge,
                timeline(dense, null, large, phases(dense, READY), READY, null, null, true),
                s -> source(dense), "inconclusive");
        field(denseReport, "integrity.metric_rows_omitted", "0");
        field(denseReport, "frames.frame_swap_begins.counter", Long.toString(Long.MAX_VALUE));
    }

    private void missingLogs() throws IOException {
        File home = folder();
        File archive = new File(home, "synthetic-no-log-files.zip");
        B1Probe.Snapshot probe = B1Probe.snapshot(home);
        String summary = B1Report.format(BUILD, probe, slot -> null, s -> source(null));
        LogShare.writeArchive(archive, home, "synthetic fixture\n", summary, probe, out -> {
            out.putNextEntry(new ZipEntry("logcat.txt"));
            out.closeEntry();
        });
        try (ZipFile zip = new ZipFile(archive)) {
            check(zip.size() == 4, "absent legacy files are skipped");
            field(parse(new String(read(zip, B1Report.ENTRY), StandardCharsets.UTF_8)), "gpu_probe.reason", probe.reason);
            check(new String(read(zip, B1Probe.PARENT_ENTRY), StandardCharsets.UTF_8).contains("state=unavailable\n"),
                    "parent evidence explains missing file");
            fixtures++;
        }
    }

    /** Plan package 2: summaries persist atomically with rotation, errors are recoverable. */
    private void diagnosticsStore() throws IOException {
        File home = folder();
        check(DiagnosticsStore.readLatest(home) == null, "no summary before first persist");
        check(DiagnosticsStore.readError(home) == null, "no error before first failure");
        DiagnosticsStore.persistSummary(home, "summary-one\n");
        check("summary-one\n".equals(DiagnosticsStore.readLatest(home)), "latest persisted");
        check(DiagnosticsStore.readPrevious(home) == null, "no previous after first persist");
        DiagnosticsStore.persistSummary(home, "summary-two\n");
        check("summary-two\n".equals(DiagnosticsStore.readLatest(home)), "latest rotated in");
        check("summary-one\n".equals(DiagnosticsStore.readPrevious(home)),
                "previous survives the next persist (next boot)");
        File dir = DiagnosticsStore.dir(home);
        String[] names = dir.list();
        check(names != null && names.length == 2, "atomic writes leave no temp files");
        // A crash that loses latest still recovers the previous summary.
        check(DiagnosticsStore.latestFile(home).delete(), "fixture removes latest");
        check("summary-one\n".equals(DiagnosticsStore.readLatest(home)), "latest falls back to previous");
        DiagnosticsStore.persistSummary(home, "summary-three\n");
        check("summary-three\n".equals(DiagnosticsStore.readLatest(home)), "persist after fallback");
        // Bounded: an oversized summary is truncated with a marker, never stored whole.
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 2 * DiagnosticsStore.MAX_SUMMARY_BYTES; i++) big.append('x');
        DiagnosticsStore.persistSummary(home, big.toString());
        String stored = DiagnosticsStore.readLatest(home);
        check(stored.getBytes(StandardCharsets.UTF_8).length <= DiagnosticsStore.MAX_SUMMARY_BYTES
                && stored.contains("[truncated:"), "oversized summary bounded with marker");
        check("summary-three\n".equals(DiagnosticsStore.readPrevious(home)), "rotation before truncation");
        // Collection errors: stage + message recorded, readable, cleared on success.
        DiagnosticsStore.recordError(home, "create_archive", "disk full\nsecond line");
        String error = DiagnosticsStore.readError(home);
        check(error != null && error.contains("stage=create_archive") && error.contains("disk full second line"),
                "last collection error recorded on one line");
        DiagnosticsStore.clearError(home);
        check(DiagnosticsStore.readError(home) == null, "error cleared after success");
        // Identity + memory coverage fields reach the summary itself.
        B1Report.Identity identity = new B1Report.Identity(10, VERSION, "abc123", "synthetic", "fixture",
                "test", 36, "dev.adroid", "arm64-v8a", "libgpuhost.so=missing,libikernel.so=present");
        Map<String, String> fields = parse(B1Report.format(identity, B1Probe.snapshot(home),
                slot -> null, s -> source(null)));
        field(fields, "identity.package", "dev.adroid");
        field(fields, "identity.abi", "arm64-v8a");
        contains(fields, "identity.components", "libgpuhost.so=missing");
        check(fields.containsKey("memory.coverage.state") || fields.containsKey("memory.state"),
                "memory coverage or unavailable state present");
        // The archive carries the persisted diagnostics beside the legacy entries.
        DiagnosticsStore.persistSummary(home, "archived-summary\n");
        DiagnosticsStore.recordError(home, "save_logs", "fixture");
        File archive = new File(home, "synthetic-diagnostics.zip");
        B1Probe.Snapshot probe = B1Probe.snapshot(home);
        LogShare.writeArchive(archive, home, "synthetic fixture\n", "summary\n", probe, out -> {
            out.putNextEntry(new ZipEntry("logcat.txt"));
            out.closeEntry();
        });
        try (ZipFile zip = new ZipFile(archive)) {
            check("archived-summary\n".equals(new String(
                    read(zip, "diagnostics/latest-summary.txt"), StandardCharsets.UTF_8)),
                    "archive carries latest summary");
            check(zip.getEntry("diagnostics/previous-summary.txt") != null, "archive carries previous");
            check(new String(read(zip, "diagnostics/last-collection-error.txt"), StandardCharsets.UTF_8)
                    .contains("stage=save_logs"), "archive carries last error");
            fixtures++;
        }
    }

    private static void invalidClassifications() {
        String report = B1Report.format(new B1Session.Timeline[4]);
        Map<String, String> fields = parse(report);
        targets(fields, "inconclusive");
        invalid(() -> targets(parse(report.replace("input_to_present_p50.eligible=false", "input_to_present_p50.eligible=true")),
                "inconclusive"));
        invalid(() -> targets(parse(report.replace("steady_memory.result=inconclusive", "steady_memory.result=met")), "inconclusive"));
        invalid(() -> parse(report.replace("[guest]", "[frames]")));
        check(B1Report.compare(16_700, false, 16_500L, 16_749L, true).equals("inconclusive"), "threshold straddle");
        check(B1Report.compare(59, true, 59L, 59L, true).equals("met"), "inclusive fps threshold");
    }

    private static void invalid(Runnable check) {
        try { check.run(); }
        catch (AssertionError expected) { return; }
        throw new AssertionError("invalid fixture classification was accepted");
    }

    public static void main(String[] args) throws IOException {
        ReportTest test = new ReportTest(new File(args[0]));
        test.probes();
        test.boundaries();
        test.phasesAndMemory();
        test.staleAndPressure();
        test.missingLogs();
        test.diagnosticsStore();
        invalidClassifications();
        System.out.println("B1-P synthetic ZIP fixtures passed (" + test.fixtures + " archives; invalid classifications rejected)");
    }
}
