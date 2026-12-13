// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import static dev.idroid.panel.B1Stats.Id.*;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.UUID;

public final class MetricsTest {
    private static final UUID ID = new UUID(0x0102030405060708L, 0x1112131415161718L);

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void interval(B1Stats.Metric metric, int percentile, long lower, long upper) {
        B1Stats.Interval interval = metric.percentile(percentile);
        check(interval != null && interval.lowerUs == lower && interval.upperUs == upper, "percentile " + percentile);
    }

    private static void icons() {
        for (B1Stats.IconUnavailable field : B1Stats.IconUnavailable.values())
            check(field.state() == B1Stats.State.UNAVAILABLE, field.name());
        for (B1Stats.IconUnavailable field : new B1Stats.IconUnavailable[]{
                B1Stats.IconUnavailable.ICON_EXPECTED, B1Stats.IconUnavailable.ICON_POPULATION_25_US,
                B1Stats.IconUnavailable.ICON_POPULATION_50_US, B1Stats.IconUnavailable.ICON_POPULATION_75_US,
                B1Stats.IconUnavailable.ICON_POPULATION_90_US, B1Stats.IconUnavailable.ICON_POPULATION_100_US}) {
            check(field.reason() == B1Stats.Reason.ICON_EXPECTED_COUNT_UNAVAILABLE, field.name());
        }
        B1Stats stats = B1Stats.create(ID);
        for (B1Stats.Id id : new B1Stats.Id[]{B1Stats.Id.ICONS_CACHE_METADATA_POSITIVE_HIT,
                B1Stats.Id.ICONS_CACHE_METADATA_NEGATIVE_HIT, B1Stats.Id.ICONS_CACHE_METADATA_MISS,
                B1Stats.Id.ICONS_CACHE_METADATA_BYPASS}) {
            stats.metric(id).coverage(B1Stats.State.MEASURED, B1Stats.Reason.ICONS_CACHE_METADATA_ONLY);
        }
        stats.metric(B1Stats.Id.ICONS_CACHE_METADATA_BYPASS).addCounter(4);
        check(stats.iconsCacheMetadataHitRate() == null, "bypass-only has no classified hit rate");
        stats.metric(B1Stats.Id.ICONS_CACHE_METADATA_POSITIVE_HIT).addCounter(5);
        stats.metric(B1Stats.Id.ICONS_CACHE_METADATA_NEGATIVE_HIT).addCounter(2);
        stats.metric(B1Stats.Id.ICONS_CACHE_METADATA_MISS).addCounter(3);
        check(stats.iconsCacheMetadataHitRate() == 0.7, "seven hits, three misses, four bypasses");
        check(stats.metric(B1Stats.Id.ICON_DECODE).count() == 0
                && stats.metric(B1Stats.Id.ICON_DECODE).percentile(50) == null, "no absent decode duration");
    }

    private static void animation() {
        B1Stats stats = B1Stats.create(ID);
        B1Animation.initialize(stats);
        check(B1Animation.rate(stats, ANIMATION_TICKS) == null, "no active window");
        B1Animation.observeWindow(stats);
        B1Stats.Reason reason = B1Stats.Reason.ANDROID_BOOT_ANIMATION_ONLY;
        B1Animation.record(stats, ANIMATION_ACTIVE, 500_000, reason);
        B1Animation.record(stats, ANIMATION_ACTIVE, 500_000, reason);
        B1Animation.record(stats, ANIMATION_TICKS, 60, reason);
        B1Animation.record(stats, ANIMATION_FRAMES_PRODUCED, 40, reason);
        check(B1Animation.rate(stats, ANIMATION_TICKS) == 60, "tick rate");
        check(B1Animation.rate(stats, ANIMATION_FRAMES_PRODUCED) == 40, "produced rate");
        check(B1Animation.rate(stats, ANIMATION_FRAMES_DROPPED_EXPLICIT) == 0, "observed zero explicit drops");
        check(B1Animation.rate(stats, ANIMATION_FRAMES_DISPLAYED) == null, "unconfirmed display rate");
        B1Animation.record(stats, ANIMATION_FRAMES_COMPLETED, 30, B1Stats.Reason.NONE);
        B1Animation.record(stats, ANIMATION_FRAMES_DISPLAYED, 20, B1Stats.Reason.NONE);
        check(B1Animation.rate(stats, ANIMATION_FRAMES_COMPLETED) == 30, "completed rate");
        check(B1Animation.rate(stats, ANIMATION_FRAMES_DISPLAYED) == 20, "verified displayed rate");
        check(B1Animation.difference(stats, ANIMATION_FRAMES_COMPLETED, ANIMATION_FRAMES_DISPLAYED, true) == 10,
                "verified frame difference");
        check(B1Animation.difference(stats, ANIMATION_FRAMES_COMPLETED, ANIMATION_FRAMES_DISPLAYED, false) == null,
                "missing frame correlation");
    }

    private static void gpuRuntimeSelection() {
        B1Stats stats = B1Stats.create(ID);
        stats.recordGpuRuntimeSelection(false, false, false, true);
        check(stats.metric(GPU_RUNTIME_REQUESTED).counter() == 0, "probe refusal precedes a runtime request");
        check(stats.metric(GPU_RUNTIME_FALLBACK_EVENTS).counter() == 1
                && stats.metric(GPU_RUNTIME_FALLBACK_EVENTS).reason() == B1Stats.Reason.PROBE_REFUSED,
                "software selected after probe refusal");
        check(stats.metric(GPU_HARDWARE_SUBMIT_SUCCESS).state() == B1Stats.State.UNAVAILABLE, "unknown submits");
        stats.recordGpuRuntimeSelection(false, false, true, false);
        check(stats.metric(GPU_RUNTIME_REQUESTED).counter() == 1
                && stats.metric(GPU_RUNTIME_FALLBACK_EVENTS).reason() == B1Stats.Reason.RUNTIME_INITIALIZATION_FAILED,
                "runtime initialization failure");
        stats.recordGpuRuntimeSelection(false, false, false, false);
        check(stats.metric(GPU_RUNTIME_FALLBACK_EVENTS).counter() == 0, "explicit software selection");
    }

    public static void main(String[] args) throws Exception {
        icons();
        animation();
        gpuRuntimeSelection();
        B1Stats stats = B1Stats.create(ID);
        B1Stats.Metric metric = stats.metric(B1Stats.Id.FRAME_GPU_PRESENT_RPC_US);
        check(metric.percentile(50) == null && metric.percentile(95) == null, "empty");
        check(metric.state() == B1Stats.State.UNAVAILABLE && metric.reason() == B1Stats.Reason.UNINSTRUMENTED,
                "default coverage");
        metric.recordDuration(0);
        interval(metric, 95, 0, 249);
        long[] samples = {249, 250, 16699, 16700, 16701, 16701, 49999, 50000, 50001, 63999,
                64000, 127999, 128000, 600000000, 1048575999, 1048576000};
        long total = 0;
        for (long us : samples) {
            metric.recordDuration(us);
            total += us;
        }
        check(metric.totalUs() == total && metric.minUs() == 0 && metric.maxUs() == samples[samples.length - 1],
                "total and extrema before saturation");
        metric.recordDuration(Long.MAX_VALUE);
        metric.recordDuration(-1);
        check(metric.count() == 18 && metric.totalUs() == Long.MAX_VALUE && metric.saturated() == 1, "sum saturation");
        check(metric.dropped() == 1 && metric.overflow() == 2 && metric.maxUs() == Long.MAX_VALUE, "overflow");
        check(metric.over16700() == 13 && metric.over50000() == 9, "strict threshold counts");
        interval(metric, 50, 50000, 50249);
        interval(metric, 95, B1Stats.OVERFLOW_START_US, Long.MAX_VALUE);
        B1Stats.Metric tail = stats.metric(B1Stats.Id.GPU_COMMAND_DURATION);
        tail.recordDuration(600000000);
        interval(tail, 50, 524288000, 1048575999);
        metric.coverage(B1Stats.State.SAMPLED, B1Stats.Reason.NONE);
        for (int i = 0; i < 256; i++) {
            metric.recordEligible();
            if (B1Stats.sampled(i, B1Stats.FRAME_SAMPLE_STRIDE)) metric.recordObserved();
        }
        check(metric.eligible() == 256 && metric.observed() == 16, "sampling");
        metric.addCounter(12);
        stats.snapshotState(B1Stats.State.MEASURED);
        ByteBuffer nativeBytes = ByteBuffer.wrap(Files.readAllBytes(Paths.get(args[0])));
        check(stats.view().equals(nativeBytes), "Java/native snapshot bytes");
        B1Stats nativeStats = B1Stats.read(nativeBytes, ID);
        check(nativeStats.snapshotState() == B1Stats.State.MEASURED, "snapshot state");
        interval(nativeStats.metric(B1Stats.Id.FRAME_GPU_PRESENT_RPC_US), 95, B1Stats.OVERFLOW_START_US, Long.MAX_VALUE);
        try {
            B1Stats.read(nativeBytes, new UUID(0, 0));
            throw new AssertionError("stale session accepted");
        } catch (IllegalArgumentException expected) { }
    }
}
