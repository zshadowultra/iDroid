// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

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

    public static void main(String[] args) throws Exception {
        B1Stats stats = B1Stats.create(ID);
        B1Stats.Metric metric = stats.metric(B1Stats.Id.FRAME_BRIDGE);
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
        interval(nativeStats.metric(B1Stats.Id.FRAME_BRIDGE), 95, B1Stats.OVERFLOW_START_US, Long.MAX_VALUE);
        try {
            B1Stats.read(nativeBytes, new UUID(0, 0));
            throw new AssertionError("stale session accepted");
        } catch (IllegalArgumentException expected) { }
    }
}
