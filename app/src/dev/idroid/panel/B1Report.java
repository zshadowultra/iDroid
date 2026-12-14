// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;

import static dev.idroid.panel.B1Stats.Id.*;
import static dev.idroid.panel.B1Stats.State.*;

/** One bounded performance summary from independent, non-resetting snapshots. */
final class B1Report {
    static final String ENTRY = "b1-performance.txt";
    static final int MAX_BYTES = 65_536;
    private static final String[] SLOTS = {"active", "previous", "pending", "failed_launch"};
    private static final int MAX_SUMMARY_VALUE_BYTES = 256;
    private static final int INTEGRITY_TRAILER_BYTES = 256;
    private static final java.util.regex.Pattern CONTROL = java.util.regex.Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private enum Section { IDENTITY, COVERAGE, GPU_PROBE, STARTUP, ICONS, GUEST, FRAMES,
        ANIMATION, INPUT, MEMORY, GPU_RUNTIME, TARGETS, INTEGRITY }

    static final class Identity {
        final long code;
        final String name, revision, manufacturer, model, device;
        final int sdk;
        /** Package, primary ABI and component availability (name=present|missing, comma-joined). */
        final String packageName, abi, components;

        Identity(long code, String name, String revision, String manufacturer, String model, String device, int sdk) {
            this(code, name, revision, manufacturer, model, device, sdk, null, null, null);
        }

        Identity(long code, String name, String revision, String manufacturer, String model, String device, int sdk,
                 String packageName, String abi, String components) {
            this.code = code;
            this.name = name;
            this.revision = revision;
            this.manufacturer = manufacturer;
            this.model = model;
            this.device = device;
            this.sdk = sdk;
            this.packageName = packageName;
            this.abi = abi;
            this.components = components;
        }
    }

    private final Map<Section, StringBuilder> required = new EnumMap<>(Section.class);
    private final Map<Section, StringBuilder> metrics = new EnumMap<>(Section.class);
    private final Map<Section, StringBuilder> optional = new EnumMap<>(Section.class);
    private Section section;
    private int bytes, metricBytes, optionalBytes, valueClips, optionalOmitted, metricRowsOmitted, sourceFailures;
    private String probeJoin = "unavailable";

    static String capture(Identity identity, B1Probe.Snapshot probe, B1Session.ShareRequest request) {
        try {
            return format(identity, probe, request == null ? null : request::capture, B1Report::nativeSnapshot);
        } catch (RuntimeException | LinkageError ignored) {
            return format(identity, probe, null, B1Report::nativeSnapshot);
        }
    }

    private static B1NativeMetrics.Result nativeSnapshot(B1Session.Timeline session) {
        return session.nativeMetrics == null
                ? new B1NativeMetrics.Result(null, session.sessionId == null ? NOT_EXERCISED : UNAVAILABLE,
                        session.sessionId == null ? "guest_child_not_started" : "native_reader_unavailable")
                : session.nativeMetrics.snapshot();
    }

    interface NativeReader {
        B1NativeMetrics.Result read(B1Session.Timeline session);
    }

    static String format(B1Session.Timeline[] sessions) {
        return format(new Identity(-1, null, null, null, null, null, -1), null,
                slot -> sessions[slot], B1Report::nativeSnapshot);
    }

    static String format(Identity identity, B1Probe.Snapshot probe, IntFunction<B1Session.Timeline> read,
                         NativeReader nativeReader) {
        B1Report out = new B1Report();
        out.section = Section.IDENTITY;
        out.put("b1p_version", B1Stats.VERSION);
        out.put("build_version_code", value(identity.code));
        out.put("build_version_name", identity.name);
        out.put("build_revision", identity.revision);
        out.put("device_manufacturer", identity.manufacturer);
        out.put("device_model", identity.model);
        out.put("device", identity.device);
        out.put("android_sdk", value(identity.sdk));
        out.put("package", identity.packageName);
        out.put("abi", identity.abi);
        out.put("components", identity.components);
        B1Session.Timeline selected = null;
        String selectedSlot = null;
        if (read == null) out.sourceFailures++;
        for (int i = 0; i < SLOTS.length; i++) {
            String key = SLOTS[i] + '.';
            if (read == null) {
                out.state(key, UNAVAILABLE, "session_snapshot_request_failed");
                continue;
            }
            try {
                B1Session.Timeline timeline = read.apply(i);
                out.put(key + "state", timeline == null ? UNAVAILABLE : MEASURED);
                if (timeline != null) {
                    out.put(key + "session_id", timeline.sessionId);
                    out.put(key + "launch_request_id", timeline.launchRequestId);
                    out.put(key + "end_reason", timeline.endReason);
                    out.put(key + "build_version_code", value(timeline.buildVersionCode));
                    out.put(key + "build_version_name", timeline.buildVersionName);
                    out.put(key + "build_revision", timeline.buildRevision);
                    out.put(key + "setup_probe_attempt_id", timeline.probeAttemptId);
                    if (selected == null) {
                        selected = timeline;
                        selectedSlot = SLOTS[i];
                    }
                } else out.put(key + "reason", "no_matching_session_observed_in_this_app_process");
            } catch (RuntimeException | LinkageError ignored) {
                out.sourceFailures++;
                out.state(key, UNAVAILABLE, "session_snapshot_failed");
            }
        }
        out.put("session_id", selected == null ? null : selected.sessionId);
        out.put("summary_slot", selectedSlot);
        out.put("setup_probe_relationship", selected == null ? null : selected.probeRelationship);
        out.put("setup_probe_refused", selected == null || selected.probeAttemptId == null ? null : selected.setupProbeRefused);
        B1NativeMetrics.Result nativeResult = out.readNative(selected, nativeReader);
        B1Stats java = selected == null ? null : selected.stats;
        B1Stats nativeStats = nativeResult.stats;
        out.coverage(selected, nativeResult);
        out.section = Section.GPU_PROBE;
        try { out.probe(identity, probe, selected); }
        catch (RuntimeException | LinkageError ignored) { out.sourceFailures++; out.state("", UNAVAILABLE, "probe_snapshot_failed"); }
        out.section = Section.STARTUP;
        out.startup(selected);
        for (B1Stats.Id id : B1Stats.Id.values()) {
            out.section = family(id);
            boolean android = androidMetric(id);
            B1Stats source = android ? java : nativeStats;
            out.metric(label(id), source == null ? null : source.metric(id),
                    android ? "android_snapshot_unavailable" : nativeResult.reason, isTimestamp(id));
        }
        out.section = Section.ICONS;
        for (B1Stats.IconUnavailable id : B1Stats.IconUnavailable.values()) out.state(label(id) + '.', id.state(), id.reason());
        Double hitRate = null;
        try { if (nativeStats != null) hitRate = nativeStats.iconsCacheMetadataHitRate(); }
        catch (RuntimeException ignored) { out.sourceFailures++; }
        out.put("icons_cache_metadata_classified_hit_rate", hitRate);
        out.section = Section.ANIMATION;
        boolean activeAnimationObserved = java != null && java.metric(ANIMATION_ACTIVE).state() == MEASURED
                && java.metric(ANIMATION_ACTIVE).saturated() == 0;
        out.put("animation_active_us", activeAnimationObserved ? java.metric(ANIMATION_ACTIVE).counter() : null);
        for (B1Stats.Id id : new B1Stats.Id[]{ANIMATION_TICKS, ANIMATION_FRAMES_PRODUCED,
                ANIMATION_FRAMES_SUBMITTED, ANIMATION_FRAMES_COMPLETED, ANIMATION_FRAMES_DISPLAYED})
            out.put(label(id) + "_rate_hz", selected == null ? null : selected.animationRate(id));
        out.put("animation_produced_minus_submitted", selected == null ? null
                : selected.animationDifference(ANIMATION_FRAMES_PRODUCED, ANIMATION_FRAMES_SUBMITTED));
        out.section = Section.FRAMES;
        B1Session.FrameAccounting frames = selected == null ? null : selected.frames;
        out.put("frame_accounting.cpu_full_received", frames == null ? null : frames.cpuFullReceived);
        out.put("frame_accounting.cpu_dirty_received", frames == null ? null : frames.cpuDirtyReceived);
        out.put("frame_accounting.cpu_full_invalid", frames == null ? null : frames.cpuFullInvalid);
        out.put("frame_accounting.cpu_dirty_invalid", frames == null ? null : frames.cpuDirtyInvalid);
        out.metric("frame_accounting.cpu_full_conversion_us",
                frames == null ? null : frames.cpuFullConversionUs, "android_snapshot_unavailable", false);
        out.metric("frame_accounting.cpu_dirty_conversion_us",
                frames == null ? null : frames.cpuDirtyConversionUs, "android_snapshot_unavailable", false);
        long[] gpu = frames == null ? null : frames.gpuDisplay;
        String[] gpuStages = {"received", "eligible", "skipped", "invalid", "no_layer", "submitted"};
        for (int i = 0; i < gpuStages.length; i++)
            out.put("frame_accounting.gpu_display_" + gpuStages[i], gpu == null ? null : gpu[i]);
        boolean commitObservable = gpu != null && gpu[7] != 0;
        out.put("frame_accounting.gpu_display_committed", commitObservable ? gpu[6] : null);
        out.put("frame_accounting.gpu_display_commit_state",
                gpu == null ? "unavailable" : commitObservable ? "measured" : "unavailable");
        out.put("frame_accounting.gpu_display_commit_reason",
                gpu == null ? "display_link_unavailable"
                        : commitObservable ? "surface_transaction_commit_callback"
                        : "commit_callback_unavailable");
        // A commit is never physical presentation; that stage stays unavailable
        // until SurfaceFlinger evidence is correlated externally (present.py).
        out.state("frame_accounting.surface_presented.", UNAVAILABLE, "physical_display_unobservable");
        out.put("frame_rates.guest_hz", frames == null || frames.guestHz == 0 ? null : frames.guestHz);
        out.put("frame_rates.requested_display_hz",
                frames == null || frames.requestedDisplayHz == 0 ? null : frames.requestedDisplayHz);
        out.put("frame_rates.actual_display_millihz",
                frames == null || frames.actualDisplayMillihz == 0 ? null : frames.actualDisplayMillihz);
        out.section = Section.INPUT;
        for (B1Stats.InputUnavailable id : B1Stats.InputUnavailable.values()) out.state(label(id) + '.', id.state(), id.reason());
        B1Input.Response response = selected == null ? null : selected.inputResponse;
        out.metric("input_to_next_observed_frame_us", response == null ? null : response.inputToNextObservedFrameUs,
                "android_snapshot_unavailable", false);
        out.put("input_clock_invalid", java == null || java.metric(INPUT_EVENT_TO_ANDROID_US).state() == UNAVAILABLE
                ? null : java.inputClockInvalid());
        boolean proxyObserved = response != null && response.inputToNextObservedFrameUs.eligible() > 0;
        out.put("causal_unmatched", proxyObserved ? response.unmatched : null);
        out.put("proxy_expired", proxyObserved ? response.expired : null);
        out.put("proxy_full_frames_received", response == null ? null : response.fullFramesReceived);
        out.put("proxy_dirty_frames_received", response == null ? null : response.dirtyFramesReceived);
        out.section = Section.MEMORY;
        out.memory(selected);
        out.section = Section.TARGETS;
        out.targets(selected);
        out.section = Section.INTEGRITY;
        out.put("probe_session_join", out.probeJoin);
        out.put("native_identity_validation", nativeResult.stats != null ? "session_and_schema_matched" : nativeResult.reason);
        out.put("native_snapshot_quality", nativeResult.state);
        out.put("source_failures", out.sourceFailures);
        out.put("snapshot_scope", "stable_per_metric_no_common_native_android_cut");
        return out.finish();
    }

    private B1NativeMetrics.Result readNative(B1Session.Timeline session, NativeReader reader) {
        if (session == null) return new B1NativeMetrics.Result(null, UNAVAILABLE, "session_unavailable");
        try {
            B1NativeMetrics.Result result = reader.read(session);
            if (result.stats != null && (session.sessionId == null || !result.stats.belongsTo(session.sessionId)))
                return new B1NativeMetrics.Result(null, UNAVAILABLE, "stale_native_session_rejected");
            if (result.stats != null && result.stats.snapshotState() != MEASURED)
                return new B1NativeMetrics.Result(null, UNAVAILABLE, "native_snapshot_state_invalid");
            if ("metrics_snapshot_failed".equals(result.reason)) sourceFailures++;
            return result;
        } catch (RuntimeException | LinkageError ignored) {
            sourceFailures++;
            return new B1NativeMetrics.Result(null, UNAVAILABLE, "metrics_snapshot_failed");
        }
    }

    private void coverage(B1Session.Timeline session, B1NativeMetrics.Result nativeResult) {
        section = Section.COVERAGE;
        state("native.", nativeResult.state, nativeResult.reason);
        state("android.", session == null ? UNAVAILABLE : MEASURED,
                session == null ? "session_unavailable" : "copied_session_counters");
        put("clock_domain", "monotonic_us");
        state("clock.", session == null ? UNAVAILABLE : session.clockState,
                session == null ? "session_unavailable" : session.clockReason);
        B1Session.ClockCalibration clock = session == null ? null : session.clock;
        put("clock.java_before_ns", clock == null ? null : clock.javaBeforeNs);
        put("clock.native_monotonic_ns", clock == null ? null : clock.nativeMonotonicNs);
        put("clock.java_after_ns", clock == null ? null : clock.javaAfterNs);
        put("clock.min_offset_ns", clock == null ? null : clock.minOffsetNs());
        put("clock.max_offset_ns", clock == null ? null : clock.maxOffsetNs());
        put("clock.zero_offset_in_bracket", clock == null ? null : clock.minOffsetNs() <= 0 && clock.maxOffsetNs() >= 0);
        state("clock.cross_process.", UNAVAILABLE, "cross_process_device_verification_pending");
        put("frame_timing_stride", B1Stats.FRAME_SAMPLE_STRIDE);
        put("input_move_timing_stride", B1Stats.INPUT_MOVE_SAMPLE_STRIDE);
        put("correlation_capacity_per_class", B1Stats.CORRELATION_CAPACITY);
        put("metric_coverage_columns", "eligible,observed,dropped,saturated");
        put("metric_distribution_columns", "count,total_us,min_us,max_us,p50_lower_us,p50_upper_us,p95_lower_us,p95_upper_us,over_16700,over_50000,overflow");
        put("metric_count_scope", "cumulative_since_selected_launch");
        put("duration_coverage_note", "eligible_is_producer_defined_and_can_include_unsampled_or_in_flight_events");
        B1Phases.Snapshot p = session == null ? null : session.phases;
        put("foreground_us", p == null ? null : p.foregroundUs);
        put("background_us", p == null ? null : p.backgroundUs);
        put("foreground_source", p == null ? null : p.foregroundSource);
        put("sustained_active_us", p == null ? null : p.sustainedActiveUs);
        put("sustained_background_us", p == null ? null : p.sustainedBackgroundUs);
        put("sustained_target_us", B1Phases.SUSTAINED_US);
        put("native_counter_cut_reason", p == null ? "session_unavailable" : p.nativeCounterCutReason);
        window("startup.", p == null ? null : p.startup);
        window("interaction.", p == null ? null : p.interaction);
        window("sustained.", p == null ? null : p.sustained);
        window("export.", p == null ? null : p.export);
    }

    private void window(String key, B1Phases.Window w) {
        put(key + "state", w == null ? UNAVAILABLE : w.state);
        if (w == null || w.start == null) {
            put(key + "reason", w == null ? "phase_snapshot_unavailable" : "phase_start_unobserved");
            return;
        }
        put(key + "start_us", w.start.atUs);
        put(key + "start_source", w.startSource);
        put(key + "end_us", w.end == null ? null : w.end.atUs);
        put(key + "end_source", w.endSource);
        put(key + "observed_through_us", w.observedThrough.atUs);
        put(key + "observed_wall_span_us", Math.max(0, w.observedThrough.atUs - w.start.atUs));
        put(key + "start_counter_cut_us", w.start.counters.atUs);
        put(key + "through_counter_cut_us", w.observedThrough.counters.atUs);
        for (B1Stats.Id id : B1Phases.Counters.ids()) {
            String counter = key + label(id) + '.';
            put(counter + "delta", w.intervalCount(id));
            optional(counter + "start", w.start.counters.cumulative(id));
            optional(counter + "through", w.observedThrough.counters.cumulative(id));
        }
    }

    private void probe(Identity identity, B1Probe.Snapshot probe, B1Session.Timeline session) {
        if (probe == null || probe.text == null) {
            state("", UNAVAILABLE, probe == null ? "parent_snapshot_unavailable" : probe.reason);
            if (probe != null && "parent_record_read_failed".equals(probe.reason)) sourceFailures++;
            return;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (String line : probe.lines()) {
            int eq = line.indexOf('=');
            if (eq > 0) fields.putIfAbsent(line.substring(0, eq), line.substring(eq + 1));
        }
        String attempt = fields.get("attempt_id");
        String name = fields.get("build_version_name");
        String code = fields.get("build_version_code");
        if (!"1".equals(fields.get("b1p_version")) || !validAttempt(attempt)
                || !probe.text.startsWith("gpu-probe: attempt id=" + attempt + " source=fresh ")) {
            state("", UNAVAILABLE, "parent_record_invalid");
            return;
        }
        String recordedOutcome = fields.get("outcome");
        String outcome = recordedOutcome == null ? "" : recordedOutcome.toLowerCase(Locale.ROOT);
        if (!("pending".equals(outcome) || "yes".equals(outcome) || "apps".equals(outcome)
                || "services".equals(outcome) || "experimental".equals(outcome)
                || "no_host".equals(outcome) || "refused".equals(outcome) || "unavailable".equals(outcome))) {
            state("", UNAVAILABLE, "parent_record_invalid");
            return;
        }
        if (identity.code < 0 || identity.name == null) probeJoin = "installed_build_unavailable";
        else if (!Long.toString(identity.code).equals(code) || !identity.name.equals(name)) probeJoin = "stale_probe_build_rejected";
        else if (session == null || session.probeAttemptId == null) probeJoin = "no_matching_setup_handoff";
        else if (!session.probeAttemptId.equals(attempt)) probeJoin = "stale_probe_attempt_rejected";
        else probeJoin = "setup_preflight_handoff";
        state("", "pending".equals(outcome) || "unavailable".equals(outcome) ? INCOMPLETE : MEASURED,
                "independent_parent_attempt");
        put("session_join", probeJoin);
        put("outcome", outcome);
        for (String key : new String[]{"attempt_id", "build_version_code", "build_version_name", "build_revision",
                "child_started", "outcome_reason", "elapsed_us", "cached_lookup_count", "cached_lookup_utc_ms",
                "detail_source", "detail_read", "detail_reason", "detail_coverage", "detail_truncated",
                "detail_raw_fallback", "detail_parent_fallback"}) put(key, fields.get(key));
        String cached = fields.get("cached_lookup_count");
        put("cache_status", cached == null ? null : "0".equals(cached) ? "fresh_only" : "cached_lookup_observed");
        boolean[][] childSeen = new boolean[2][B1Probe.MAX_CHILDREN];
        int detail = 0;
        for (String line : probe.lines()) {
            if (line.startsWith("detail_line=")) {
                if (++detail <= 8) optional("detail_line." + detail, line.substring("detail_line=".length()));
            } else if (line.startsWith("gpu-probe: outcome id=" + attempt + " ")
                    || line.startsWith("gpu-probe: launch id=" + attempt + " ")) {
                probeChild(line, childSeen);
            }
        }
        // Distinct represented children (launch or outcome), plus explicit omission accounting:
        // parent-record omissions were never written as lines; report omissions were over the cap.
        java.util.Set<Integer> represented = new java.util.HashSet<>();
        for (int i = 0; i < B1Probe.MAX_CHILDREN; i++)
            if (childSeen[0][i] || childSeen[1][i]) represented.add(i + 1);
        put("child_attempted_count", fields.get("child_attempted_count"));
        put("child_recorded_count", represented.size());
        int parentOmitted = parseCount(fields.get("child_omitted_count"));
        put("child_omitted_count", parentOmitted + probeChildOmitted);
    }

    private int probeChildOmitted;

    private static int parseCount(String value) {
        try { return value == null ? 0 : Math.max(0, Integer.parseInt(value)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private void probeChild(String line, boolean[][] seen) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String word : line.split(" ")) {
            int eq = word.indexOf('=');
            if (eq > 0) fields.put(word.substring(0, eq), word.substring(eq + 1));
        }
        String child = fields.get("child");
        if (child == null || !child.matches("[1-9][0-9]*")) { probeChildOmitted++; return; }
        int number;
        try { number = Integer.parseInt(child); }
        catch (NumberFormatException ignored) { probeChildOmitted++; return; }
        if (number > B1Probe.MAX_CHILDREN) { probeChildOmitted++; return; }
        boolean outcome = line.startsWith("gpu-probe: outcome ");
        int index = number - 1;
        if (seen[outcome ? 1 : 0][index]) return;
        seen[outcome ? 1 : 0][index] = true;
        String[] keys = outcome
                ? new String[]{"state", "readiness", "elapsed_us", "exit", "ended", "stuck", "process_state"}
                : new String[]{"driver", "mode", "floor", "adapt", "shim_requested", "child_started"};
        for (String key : keys) {
            String value = fields.get(key);
            put("child." + child + '.' + key, "na".equals(value) || value == null || value.length() > 32 ? null : value);
        }
    }

    private static boolean validAttempt(String attempt) {
        if (attempt == null || attempt.length() != 36) return false;
        try { return UUID.fromString(attempt).toString().equals(attempt); }
        catch (IllegalArgumentException ignored) { return false; }
    }

    private void startup(B1Session.Timeline session) {
        for (B1Session.Marker marker : B1Session.Marker.values()) {
            String key = marker.field + '.';
            state(key, session == null ? UNAVAILABLE : session.state(marker),
                    session == null ? "session_unavailable" : session.reason(marker));
            put(key + "at_us", session == null ? null : session.timestampUs(marker));
        }
        state("gpu_ingress.", UNAVAILABLE, session == null ? "session_unavailable" : session.gpuIngressReason);
        state("os_process_start.", UNAVAILABLE, session == null ? "session_unavailable" : session.osProcessStartReason);
        B1Phases.Snapshot p = session == null ? null : session.phases;
        put("guest_launch_classification", p == null ? null : p.guestLaunchClassification);
        put("warm_attachment_classification", p == null ? null : p.warmAttachmentClassification);
        put("warm_launch_comparison_available", p == null ? null : p.warmLaunchComparisonAvailable);
        put("warm_launch_comparison_reason", p == null ? "session_unavailable" : p.warmLaunchComparisonReason);
        put("cache_launch_classification", p == null ? null : p.cacheLaunchClassification);
        put("cache_launch_reason", p == null ? "session_unavailable" : p.cacheLaunchReason);
        state("home_population.", UNAVAILABLE, p == null ? "session_unavailable" : p.populationReason);
    }

    private static Section family(B1Stats.Id id) {
        int slot = id.slot;
        if (slot < 16 || id == GUEST_UI_READY || id == SHARED_ARENA_INIT) return Section.STARTUP;
        if (slot < 32) return Section.ICONS;
        if (slot >= 48 && slot < 60) return Section.ANIMATION;
        if (slot >= 64 && slot < 68 || slot >= 115 && slot < 120) return Section.INPUT;
        if (slot < 75 || slot >= 128) return Section.FRAMES;
        if (slot >= 77 && slot < 96) return Section.GUEST;
        if (slot < 112) return Section.GPU_RUNTIME;
        if (slot < 115) return Section.MEMORY;
        return Section.INTEGRITY;
    }

    private static boolean androidMetric(B1Stats.Id id) {
        return id.slot < 5 || family(id) == Section.ANIMATION || id == GUEST_UI_READY
                || id == GPU_RUNTIME_REQUESTED || id == GPU_RUNTIME_FALLBACK_EVENTS
                || id == INPUT_EVENTS_ELIGIBLE || id == INPUT_EVENT_TO_ANDROID_US
                || id.slot >= 115 && id.slot < 120;
    }

    private static boolean isTimestamp(B1Stats.Id id) {
        return (id.slot >= 7 && id.slot <= 15) || id == GUEST_UI_READY;
    }

    private void metric(String key, B1Stats.Metric metric, String missingReason, boolean timestamp) {
        key += '.';
        B1Stats.State state;
        Object reason;
        try {
            state = metric == null ? UNAVAILABLE : metric.state();
            reason = metric == null ? missingReason : metric.reason();
        } catch (RuntimeException ignored) {
            sourceFailures++;
            state(key, UNAVAILABLE, "metric_snapshot_invalid");
            return;
        }
        state(key, state, reason);
        if (metric == null || state == UNAVAILABLE) return;
        metricLine(key + "coverage", metric.eligible() + "," + metric.observed() + "," + metric.dropped() + "," + metric.saturated());
        boolean absent = state == NOT_EXERCISED || state == INCOMPLETE && metric.observed() == 0 && metric.counter() == 0;
        if (timestamp || metric.count() == 0 || metric.counter() != 0)
            metricLine(key + (timestamp ? "at_us" : "counter"), absent ? null : metric.counter());
        if (metric.count() > 0) {
            B1Stats.Interval p50 = metric.percentile(50), p95 = metric.percentile(95);
            metricLine(key + "durations", metric.count() + "," + metric.totalUs() + "," + metric.minUs() + ","
                    + metric.maxUs() + "," + interval(p50) + "," + interval(p95) + "," + metric.over16700()
                    + "," + metric.over50000() + "," + metric.overflow());
        }
    }

    private static String interval(B1Stats.Interval i) {
        return i == null ? "unavailable,unavailable" : i.lowerUs + "," + i.upperUs;
    }

    private void memory(B1Session.Timeline session) {
        B1Memory.Snapshot m = session == null ? null : session.memory;
        put("period_us", B1Memory.PERIOD_US);
        put("inventory_source", B1Memory.INVENTORY_SOURCE);
        put("pss_source", B1Memory.PSS_SOURCE);
        put("rss_source", B1Memory.RSS_SOURCE);
        put("pss_accounting", "sum_of_process_proportional_set_sizes_kib");
        put("rss_accounting", "sum_of_process_rss_shared_pages_may_be_counted_multiple_times");
        put("source_flags", "1=smaps_rollup,2=android_debug_self_pss,4=proc_status_vmrss");
        if (m == null) {
            if (session != null && "memory_snapshot_failed".equals(session.memoryFailure)) sourceFailures++;
            state("", UNAVAILABLE, session == null ? "session_unavailable"
                    : session.memoryFailure == null ? "memory_snapshot_unavailable" : session.memoryFailure);
            return;
        }
        state("", m.totals.samples > 0 ? SAMPLED : m.failedCollections > 0 ? UNAVAILABLE
                        : session.sessionId == null ? NOT_EXERCISED : INCOMPLETE,
                m.totals.samples > 0 ? "per_sample_process_coverage" : m.failedCollections > 0
                        ? "memory_collection_failed" : "no_completed_memory_collection");
        state("coverage.", m.coverageState(), m.coverageReason());
        put("coverage.expected_process_reads", m.totals.expectedReads);
        put("coverage.pss_process_reads", m.totals.pssReads);
        put("coverage.unreadable_process_reads", m.totals.unreadableReads);
        put("unavailable_reason", m.totals.samples > 0 ? null : m.coverageReason());
        put("overwritten_samples", m.overwritten);
        put("failed_collections", m.failedCollections);
        put("last_collection_failure", session.memoryFailure);
        put("interrupted_collections", m.interruptedCollections);
        totals("observed.", m.totals);
        totals("startup.", m.startup);
        totals("sustained.", m.sustained);
        distribution("sustained_observed_pss.", m.sustainedPss);
        distribution("sustained_observed_rss.", m.sustainedRss);
        distribution("sustained_full_pss.", m.sustainedFullPss);
        state("steady_full_pss.", m.steadyState, m.steadyReason);
        put("steady_full_pss.expected_samples", m.steadyExpectedSamples);
        put("steady_full_pss.covered_periods", m.steadyCoveredPeriods);
        distribution("steady_full_pss.", m.steadyFullPss);
        put("sample_columns", "at_us,collection_us,sustained_active_us,startup,sustained,expected,guest,gpu,observed,pss_observed,rss_observed,unreadable,pss_kib,rss_kib,pss_sources,rss_sources,changed,inventory_complete,inventory_reason,guest_inventory_drops,pss_state");
        for (int i = m.samples.length - 1; i >= 0; i--) {
            B1Memory.Sample s = m.samples[i];
            optional("sample." + i, s.atUs + "," + s.collectionUs + ',' + s.sustainedActiveUs
                    + ',' + s.startup + ',' + s.sustained + ',' + s.expected + ',' + s.guestProcesses + ','
                    + s.gpuProcesses + ',' + s.observed + ',' + s.pssObserved + ',' + s.rssObserved + ','
                    + s.unreadable + ',' + shown(value(s.pssKiB)) + ',' + shown(value(s.rssKiB)) + ','
                    + s.pssSources + ',' + s.rssSources + ',' + s.changed + ',' + s.inventoryComplete + ','
                    + safeText(s.inventoryReason, 768).replace(',', ' ') + ',' + shown(value(s.guestInventoryDrops))
                    + ',' + label(s.pssState()));
        }
    }

    private void totals(String key, B1Memory.Totals t) {
        put(key + "samples", t.samples);
        put(key + "pss_samples", t.pssSamples);
        put(key + "full_pss_samples", t.fullPssSamples);
        put(key + "rss_samples", t.rssSamples);
        put(key + "changed_samples", t.changedSamples);
        put(key + "expected_process_reads", t.expectedReads);
        put(key + "pss_process_reads", t.pssReads);
        put(key + "rss_process_reads", t.rssReads);
        put(key + "unreadable_process_reads", t.unreadableReads);
        put(key + "pss_source_flags", t.pssSources);
        put(key + "rss_source_flags", t.rssSources);
        put(key + "observed_peak_pss_kib", value(t.peakPssKiB));
        put(key + "observed_peak_rss_kib", value(t.peakRssKiB));
        put(key + "full_peak_pss_kib", value(t.peakFullPssKiB));
    }

    private void distribution(String key, B1Memory.Distribution d) {
        put(key + "samples", d.count);
        put(key + "median_kib", d.medianKiB);
        put(key + "p95_kib", d.p95KiB);
    }

    private void targets(B1Session.Timeline session) {
        boolean noLaunch = session != null && session.sessionId == null && session.endReason != null;
        target("cold_icon_population", 10_000_000, "us", false, null, null, false,
                "cold_cache_state_and_authoritative_completion_unavailable");
        target("warm_icon_population", 3_000_000, "us", false, null, null, false,
                "qualifying_warm_launch_and_authoritative_completion_unavailable");
        target("gpu_frame_p50", 16_700, "us", false, null, null, false,
                "hardware_execution_not_joined_to_frame_boundary");
        target("animation_rate", 59, "fps", true, null, null, false,
                "distinct_physical_animation_frames_unavailable");
        target("input_to_present_p50", 50_000, "us", false, null, null, false,
                "causal_response_and_physical_presentation_unavailable");
        B1Memory.Snapshot m = session == null ? null : session.memory;
        Long median = m == null ? null : m.steadyFullPss.medianKiB;
        boolean covered = m != null && median != null && m.sustainedCompleted && m.steadyExpectedSamples > 0
                && m.steadyCoveredPeriods == m.steadyExpectedSamples;
        target("steady_memory", 1792L * 1024, "kib", false, median, median, covered,
                covered ? "final_120_active_seconds_full_group_pss_in_every_sampling_period"
                        : noLaunch ? "guest_launch_failed" : "final_120_active_seconds_full_group_pss_coverage_insufficient");
    }

    private void target(String key, long target, String unit, boolean minimum, Long lower, Long upper,
                        boolean eligible, String reason) {
        key += '.';
        put(key + "target", target);
        put(key + "unit", unit);
        put(key + "operator", minimum ? ">=" : "<=");
        put(key + "observed_lower", lower);
        put(key + "observed_upper", upper);
        put(key + "eligible", eligible);
        put(key + "result", "guest_launch_failed".equals(reason) ? "not_exercised"
                : compare(target, minimum, lower, upper, eligible));
        put(key + "reason", reason);
    }

    static String compare(long target, boolean minimum, Long lower, Long upper, boolean eligible) {
        if (!eligible || lower == null || upper == null || lower > upper) return "inconclusive";
        if (minimum ? lower >= target : upper <= target) return "met";
        if (minimum ? upper < target : lower > target) return "missed";
        return "inconclusive";
    }

    private static Long value(long n) { return n < 0 ? null : n; }
    private static String label(Enum<?> n) { return n.name().toLowerCase(Locale.ROOT); }
    private static String shown(Object n) { return n == null ? "unavailable" : n instanceof Enum<?> ? label((Enum<?>) n) : n.toString(); }
    private void state(String key, B1Stats.State state, Object reason) {
        put(key + "state", state);
        put(key + "reason", reason);
    }

    private void put(String key, Object value) { line(required, key, value, MAX_SUMMARY_VALUE_BYTES); }
    private void metricLine(String key, Object value) { line(metrics, key, value, MAX_SUMMARY_VALUE_BYTES); }
    private void optional(String key, Object value) { line(optional, key, value, 1024); }

    private void line(Map<Section, StringBuilder> output, String key, Object value, int maxBytes) {
        String row = key + '=' + safeText(shown(value), maxBytes) + '\n';
        int length = row.getBytes(StandardCharsets.UTF_8).length;
        if (output == optional && optionalBytes + length > MAX_BYTES) { optionalOmitted++; return; }
        output.computeIfAbsent(section, unused -> new StringBuilder()).append(row);
        if (output == optional) optionalBytes += length;
        else if (output == metrics) metricBytes += length;
        else bytes += length;
    }

    private String safeText(String text, int maxBytes) {
        // Preserve whole code points and keep untrusted line separators out of the key/value structure.
        int end = 0;
        for (int remaining = maxBytes; end < text.length();) {
            int cp = text.codePointAt(end);
            remaining -= cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (remaining < 0) break;
            end += Character.charCount(cp);
        }
        if (end < text.length()) valueClips++;
        return CONTROL.matcher(text.substring(0, end)).replaceAll(" ");
    }

    private String finish() {
        StringBuilder text = new StringBuilder();
        int headers = 0;
        for (Section s : Section.values()) headers += label(s).length() + 3;
        int remaining = MAX_BYTES - bytes - headers - INTEGRITY_TRAILER_BYTES;
        if (remaining < 0) throw new IllegalStateException("Required B1-P fields exceed the summary budget");
        int measurements = Math.min(remaining, metricBytes);
        int details = remaining - measurements;
        for (Section s : Section.values()) {
            text.append('[').append(label(s)).append("]\n");
            StringBuilder rows = required.get(s);
            if (rows != null) text.append(rows);
            measurements = appendRows(text, metrics.get(s), measurements, false);
            details = appendRows(text, optional.get(s), details, true);
        }
        text.append("summary_truncated=").append(optionalOmitted != 0 || metricRowsOmitted != 0 || valueClips != 0).append('\n');
        text.append("optional_rows_omitted=").append(optionalOmitted).append('\n');
        text.append("metric_rows_omitted=").append(metricRowsOmitted).append('\n');
        text.append("values_clipped=").append(valueClips).append('\n');
        return text.toString();
    }

    private int appendRows(StringBuilder text, StringBuilder rows, int remaining, boolean detail) {
        if (rows == null) return remaining;
        for (String row : rows.toString().split("\n")) {
            int size = row.getBytes(StandardCharsets.UTF_8).length + 1;
            if (size > remaining) {
                if (detail) optionalOmitted++;
                else metricRowsOmitted++;
                continue;
            }
            text.append(row).append('\n');
            remaining -= size;
        }
        return remaining;
    }
}
