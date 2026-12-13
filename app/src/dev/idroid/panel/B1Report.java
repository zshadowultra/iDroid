// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Share logs serialization for the memory and phase snapshots. */
final class B1Report {
    private static final int MAX_BYTES = 65_536;
    private final StringBuilder text = new StringBuilder();

    static String format(B1Session.Timeline[] sessions) {
        B1Report report = new B1Report();
        report.put("b1p_version", 1);
        String[] slots = {"active", "previous", "pending", "failed_launch"};
        for (int i = 0; i < sessions.length; i++) {
            report.put(slots[i] + ".state", sessions[i] == null ? "unavailable" : "measured");
            if (sessions[i] != null) report.session(slots[i] + ".", sessions[i]);
            else report.put(slots[i] + ".reason", "no_matching_session_observed_in_this_app_process");
        }
        int used = report.text.toString().getBytes(StandardCharsets.UTF_8).length;
        for (int i = 0; i < sessions.length; i++) {
            if (sessions[i] == null) continue;
            B1Memory.Sample[] samples = sessions[i].memory.samples;
            String key = slots[i] + ".memory.";
            int written = 0;
            for (int j = samples.length - 1; j >= 0; j--) {
                B1Memory.Sample s = samples[j];
                String row = key + "sample=" + s.atUs + ',' + s.collectionUs + ',' + s.sustainedActiveUs
                        + ',' + s.startup + ',' + s.sustained + ',' + s.expected + ',' + s.guestProcesses
                        + ',' + s.gpuProcesses + ',' + s.observed + ',' + s.pssObserved + ',' + s.rssObserved
                        + ',' + s.unreadable + ',' + value(s.pssKiB) + ',' + value(s.rssKiB)
                        + ',' + s.pssSources + ',' + s.rssSources + ',' + s.changed + ',' + s.inventoryComplete
                        + ',' + s.inventoryReason + ',' + value(s.guestInventoryDrops)
                        + ',' + s.pssState().name().toLowerCase(Locale.ROOT) + '\n';
                // Rows contain only ASCII. Keep space for every session's omission count.
                if (used + row.length() > MAX_BYTES - 512) break;
                report.text.append(row);
                used += row.length();
                written++;
            }
            report.put(key + "sample_rows_omitted", samples.length - written);
        }
        return report.text.toString();
    }

    private void session(String key, B1Session.Timeline session) {
        B1Phases.Snapshot p = session.phases;
        B1Memory.Snapshot m = session.memory;
        put(key + "session_id", session.sessionId);
        put(key + "launch_request_id", session.launchRequestId);
        put(key + "session_end_reason", session.endReason);
        put(key + "build_version_code", session.buildVersionCode);
        put(key + "guest_launch_classification", p.guestLaunchClassification);
        put(key + "warm_attachment_classification", p.warmAttachmentClassification);
        put(key + "warm_launch_comparison_available", p.warmLaunchComparisonAvailable);
        put(key + "warm_launch_comparison_reason", p.warmLaunchComparisonReason);
        put(key + "cache_launch_classification", p.cacheLaunchClassification);
        put(key + "cache_launch_reason", p.cacheLaunchReason);
        put(key + "home_population.state", p.populationState);
        put(key + "home_population.reason", p.populationReason);
        put(key + "foreground_source", p.foregroundSource);
        put(key + "foreground_us", p.foregroundUs);
        put(key + "background_us", p.backgroundUs);
        put(key + "sustained_active_us", p.sustainedActiveUs);
        put(key + "sustained_background_us", p.sustainedBackgroundUs);
        put(key + "native_counter_cut_reason", p.nativeCounterCutReason);
        window(key + "startup.", p.startup);
        window(key + "interaction.", p.interaction);
        window(key + "sustained.", p.sustained);
        window(key + "export.", p.export);
        key += "memory.";
        put(key + "period_us", B1Memory.PERIOD_US);
        put(key + "state", m.totals.samples > 0 ? B1Stats.State.SAMPLED
                : m.failedCollections > 0 ? B1Stats.State.UNAVAILABLE
                : session.sessionId == null ? B1Stats.State.NOT_EXERCISED : B1Stats.State.INCOMPLETE);
        put(key + "reason", m.totals.samples > 0 ? "per_sample_source_and_coverage"
                : m.failedCollections > 0 ? "memory_collection_failed"
                : session.sessionId == null ? "guest_launch_unobserved" : "no_completed_memory_collection");
        put(key + "rss_accounting", "sum_of_process_rss_shared_pages_may_be_counted_multiple_times");
        put(key + "source_flags", "1=smaps_rollup,2=android_debug_self_pss,4=proc_status_vmrss");
        put(key + "sample_columns", "at_us,collection_us,sustained_active_us,startup,sustained,expected,guest,gpu,observed,pss_observed,rss_observed,unreadable,pss_kib,rss_kib,pss_source_flags,rss_source_flags,changed,inventory_complete,inventory_reason,guest_inventory_drops,pss_state");
        put(key + "overwritten_samples", m.overwritten);
        put(key + "failed_collections", m.failedCollections);
        put(key + "last_collection_failure", session.memoryFailure);
        put(key + "interrupted_collections", m.interruptedCollections);
        totals(key + "observed.", m.totals);
        totals(key + "startup.", m.startup);
        totals(key + "sustained.", m.sustained);
        distribution(key + "sustained_observed_pss.", m.sustainedPss);
        distribution(key + "sustained_observed_rss.", m.sustainedRss);
        distribution(key + "sustained_full_pss.", m.sustainedFullPss);
        put(key + "steady_full_pss.state", m.steadyState);
        put(key + "steady_full_pss.reason", m.steadyReason);
        put(key + "steady_full_pss.expected_samples", m.steadyExpectedSamples);
        distribution(key + "steady_full_pss.", m.steadyFullPss);
    }

    private void window(String key, B1Phases.Window w) {
        put(key + "state", w == null ? B1Stats.State.NOT_EXERCISED : w.state);
        if (w == null || w.start == null) return;
        put(key + "start_us", w.start.atUs);
        put(key + "start_source", w.startSource);
        put(key + "end_us", w.end == null ? null : w.end.atUs);
        put(key + "end_source", w.endSource);
        put(key + "observed_through_us", w.observedThrough.atUs);
        put(key + "start_counter_cut_us", w.start.counters.atUs);
        put(key + "through_counter_cut_us", w.observedThrough.counters.atUs);
        for (B1Stats.Id id : B1Phases.Counters.ids()) {
            String counter = key + id.name().toLowerCase(Locale.ROOT) + '.';
            put(counter + "start", w.start.counters.cumulative(id));
            put(counter + "through", w.observedThrough.counters.cumulative(id));
            put(counter + "delta", w.intervalCount(id));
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

    private static Long value(long value) { return value < 0 ? null : value; }

    private void put(String key, Object value) {
        text.append(key).append('=');
        if (value instanceof B1Stats.State) text.append(((B1Stats.State) value).name().toLowerCase(Locale.ROOT));
        else text.append(value == null ? "unavailable" : value);
        text.append('\n');
    }
}
