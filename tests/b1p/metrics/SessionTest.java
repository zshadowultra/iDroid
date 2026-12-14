// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.UUID;

public final class SessionTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static ByteBuffer row(ByteBuffer inventory, int pid, int guest, long bornUs) {
        return inventory.putLong(pid).putLong(guest).putLong(bornUs);
    }

    private static void inventory() {
        ByteBuffer bytes = ByteBuffer.allocate(72).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        row(row(row(bytes, 7, 1, 110_000), 7, 1, 110_000), 8, 2, 120_000);
        bytes.position(0);
        Map<Integer, B1Memory.Guest> guests = B1Memory.guests(bytes);
        check(guests.size() == 2 && bytes.position() == 0, "duplicate process counted once without consuming source");
        bytes.putLong(32, 3).position(0);
        check(B1Memory.guests(bytes) == null, "different generations on same PID are ambiguous");
        B1Memory memory = new B1Memory("", 100, 40_000);
        check(memory.bornBy(new B1Memory.ProcId(1, 14, false), guests.get(7)), "compatible start ticks");
        check(!memory.bornBy(new B1Memory.ProcId(1, 16, false), guests.get(7)), "reused PID rejected");
        check(!memory.bornBy(null, guests.get(7)), "exited PID rejected");
        check(B1Memory.parseStat("7 (test) with parens) Z 1") == null, "zombie excluded");
        String live = "7 (test) with parens) S 1" + String.join("", java.util.Collections.nCopies(17, " 0")) + " 15";
        check(B1Memory.parseStat(live).startTicks == 15, "field 22 read after comm");
    }

    private static B1Memory.Sample sample(long active, boolean startup, boolean full, boolean changed, long pss) {
        return new B1Memory.Sample(active, 0, active, startup, !startup, 3, 2, 0,
                full ? 3 : 2, full ? 3 : 2, 0, changed, full, "fixture", 0, pss, -1, B1Memory.ROLLUP, 0);
    }

    private static void memory() {
        B1Memory memory = new B1Memory("", 100, 0);
        memory.record(sample(0, true, true, false, 999));
        for (int i = 1; i <= 120; i++) {
            memory.record(sample(i * B1Memory.PERIOD_US, false, true, false, i));
        }
        memory.record(sample(599_000_000, false, false, false, 1250));
        memory.record(sample(599_500_000, false, true, true, 1300));
        check(memory.snapshot(0).steadyFullPss.medianKiB == null, "partial sustained window");
        B1Memory.Snapshot snapshot = memory.snapshot(B1Phases.SUSTAINED_US);
        check(snapshot.startup.peakPssKiB == 999, "startup observed peak");
        check(snapshot.totals.peakPssKiB == 1300 && snapshot.totals.peakFullPssKiB == 999, "partial vs full peaks");
        check(snapshot.sustainedFullPss.medianKiB == 60 && snapshot.sustainedFullPss.p95KiB == 114, "sustained distribution");
        check(snapshot.steadyFullPss.count == 24 && snapshot.steadyFullPss.medianKiB == 108
                && snapshot.steadyFullPss.p95KiB == 119, "final 120 active seconds, full samples only");
        for (int i = 0; i < 200; i++) memory.record(sample(i, true, false, false, 2));
        snapshot = memory.snapshot(0);
        check(snapshot.samples.length == 180 && snapshot.overwritten == 143, "bounded ring");
        check(snapshot.totals.peakPssKiB == 1300, "cumulative peak survives ring wrap");
    }

    private static void phases() {
        long s = 1_000_000;
        B1Stats stats = B1Stats.create(new UUID(1, 2));
        B1Stats.Metric eligible = stats.metric(B1Stats.Id.INPUT_EVENTS_ELIGIBLE);
        eligible.coverage(B1Stats.State.NOT_EXERCISED, B1Stats.Reason.ANDROID_TOUCH_DISPATCH_ONLY);
        B1Phases phases = new B1Phases();
        phases.foreground(true, s, new B1Phases.Counters(s, stats));
        phases.launch(s, new B1Phases.Counters(s, stats));
        B1Phases.Snapshot partial = phases.snapshot(2 * s, new B1Phases.Counters(2 * s, stats), null, false);
        check(partial.startup.state == B1Stats.State.INCOMPLETE && partial.startup.end == null, "startup is partial");
        check(partial.populationState == B1Stats.State.UNAVAILABLE, "population unavailable");
        phases.readiness(3 * s, "springboard_finishedstartup_marker_proxy", new B1Phases.Counters(3 * s, stats));
        Object link = new Object();
        phases.gesture(link, 0, true, false, 4 * s, new B1Phases.Counters(4 * s, stats));
        stats.metric(B1Stats.Id.INPUT_EVENTS_ELIGIBLE).addCounter(2);
        phases.gesture(link, 0, false, false, 5 * s, new B1Phases.Counters(5 * s, stats));
        phases.foreground(false, 304 * s, new B1Phases.Counters(304 * s, stats));
        phases.foreground(true, 424 * s, new B1Phases.Counters(424 * s, stats));
        partial = phases.snapshot(604 * s, new B1Phases.Counters(604 * s, stats), null, true);
        check(partial.sustainedActiveUs == 480 * s && partial.sustained.end == null, "background excluded");
        check(partial.backgroundUs == 120 * s && partial.foregroundUs == 483 * s, "foreground split");
        B1Phases.Interval export = new B1Phases.Interval();
        export.start(722 * s, new B1Phases.Counters(722 * s, stats), "share_logs_requested");
        export.end(723 * s, new B1Phases.Counters(723 * s, stats), "bounded_benchmark_snapshot_copied", true);
        B1Phases.Snapshot done = phases.snapshot(724 * s, new B1Phases.Counters(724 * s, stats), export, true);
        check(done.sustainedActiveUs == B1Phases.SUSTAINED_US && done.sustained.end.atUs == 724 * s, "ten active minutes");
        check(done.startup.state == B1Stats.State.ESTIMATED, "readiness proxy labeled");
        check(done.sustainedBackgroundUs == 120 * s, "background time inside sustained phase");
        check(done.startup.intervalCount(B1Stats.Id.ANIMATION_TICKS) == null, "missing counter is not a measured zero");
        check(done.export.state == B1Stats.State.MEASURED, "export window captured");
        check(done.interaction.intervalCount(B1Stats.Id.INPUT_EVENTS_ELIGIBLE) == 2, "cumulative gesture delta");
        check(done.cacheLaunchClassification.equals("unknown") && !done.warmLaunchComparisonAvailable,
                "guest lifecycle cannot classify caches");
        check(done.warmAttachmentClassification.equals("confirmed_warm_guest_reattachment"), "live reattachment evidence");
    }

    private static void memoryCoverage() {
        B1Memory empty = new B1Memory("", 100, 0);
        check(empty.snapshot(0).coverageState() == B1Stats.State.INCOMPLETE
                && empty.snapshot(0).coverageReason().equals("no_completed_memory_collection"),
                "no samples is incomplete, not zero");
        empty.collectionFailed();
        check(empty.snapshot(0).coverageState() == B1Stats.State.UNAVAILABLE
                && empty.snapshot(0).coverageReason().equals("memory_collection_failed"),
                "failed collection is unavailable with reason");
        B1Memory partial = new B1Memory("", 100, 0);
        partial.record(sample(0, true, false, false, 10));
        check(partial.snapshot(0).coverageState() == B1Stats.State.INCOMPLETE
                && partial.snapshot(0).coverageReason().equals("some_expected_processes_unreadable"),
                "partial coverage named");
        B1Memory full = new B1Memory("", 100, 0);
        full.record(sample(0, true, true, false, 10));
        check(full.snapshot(0).coverageState() == B1Stats.State.SAMPLED
                && full.snapshot(0).coverageReason().equals("every_sample_covered_every_expected_process"),
                "full coverage sampled");
    }

    private static void emptyExport() {
        String report = B1Report.format(new B1Session.Timeline[4]);
        check(report.contains("active.state=unavailable\n") && report.contains("previous.state=unavailable\n"),
                "unobserved sessions remain explicit on export");
    }

    public static void main(String[] args) {
        inventory();
        memory();
        phases();
        memoryCoverage();
        emptyExport();
        System.out.println("B1-P memory and phase fixtures passed");
    }
}
