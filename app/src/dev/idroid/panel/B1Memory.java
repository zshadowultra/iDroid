// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Bounded observations of app/runtime process memory in KiB. */
final class B1Memory {
    static final long PERIOD_US = 5_000_000;
    static final long STEADY_US = 120_000_000;
    private static final int CAPACITY = 180;
    private static final int PROC_LIMIT = 8192;
    private static final int RUNTIME_LIMIT = 64;
    static final String INVENTORY_SOURCE = "session_guest_table_and_uid_exe_parent_proc_checks";
    static final String PSS_SOURCE = "proc_smaps_rollup_pss_or_self_debug_total_pss";
    static final String RSS_SOURCE = "proc_smaps_rollup_rss_or_proc_status_vmrss_sum_shared_pages_repeated";
    static final int ROLLUP = 1, SELF_DEBUG = 2, STATUS = 4;

    private final Sample[] ring = new Sample[CAPACITY];
    private int next, size;
    private long failedCollections, interruptedCollections;
    private final Totals totals = new Totals(), startup = new Totals(), sustained = new Totals();
    private final File procDir = new File("/proc");
    private final String libDir;
    private final long ticksPerSec, bootOffsetLowerUs;

    B1Memory(String libDir) {
        this(libDir, clockTicks(), SystemClock.elapsedRealtimeNanos() / 1000 - B1Session.nowUs());
    }

    B1Memory(String libDir, long ticksPerSec, long bootOffsetLowerUs) {
        this.libDir = libDir;
        this.ticksPerSec = ticksPerSec;
        this.bootOffsetLowerUs = bootOffsetLowerUs;
    }

    private static long clockTicks() {
        try { return Os.sysconf(OsConstants._SC_CLK_TCK); }
        catch (RuntimeException ignored) { return -1; }
    }

    // observedStartUs is CLOCK_MONOTONIC, while proc stat start ticks include suspend.
    // The lower offset taken before guest launch may reject a real process after suspend.
    boolean bornBy(ProcId process, Guest guest) {
        if (process == null || ticksPerSec <= 0 || guest.observedStartUs <= 0) return false;
        long upperTicks = (guest.observedStartUs + bootOffsetLowerUs) * ticksPerSec / 1_000_000;
        return process.startTicks <= upperTicks;
    }

    Sample collect(B1NativeMetrics nativeMetrics, boolean gpuAttempted, boolean gpuAlive,
                   long atUs, long activeUs, boolean startupPhase, boolean sustainedPhase) {
        Map<Integer, Guest> before = guests(nativeMetrics.inventory());
        Map<Integer, ProcId> gpuBefore = gpuAttempted ? gpuProcesses() : new HashMap<>();
        int self = Process.myPid();
        Map<Integer, Reading> readings = new HashMap<>();
        readings.put(self, readMemory(self, stat(self)));
        if (before != null) for (Map.Entry<Integer, Guest> entry : before.entrySet()) {
            int pid = entry.getKey();
            if (readings.containsKey(pid)) continue;
            ProcId identity = stat(pid);
            if (bornBy(identity, entry.getValue()) && ownedProgram(pid, "libikernel.so"))
                readings.put(pid, readMemory(pid, identity));
        }
        if (gpuBefore != null) for (Map.Entry<Integer, ProcId> entry : gpuBefore.entrySet()) {
            if (!readings.containsKey(entry.getKey()) && (before == null || !before.containsKey(entry.getKey())))
                readings.put(entry.getKey(), readMemory(entry.getKey(), entry.getValue()));
        }
        Map<Integer, Guest> after = guests(nativeMetrics.inventory());
        B1NativeMetrics.Result metrics = after == null ? null : nativeMetrics.snapshot();
        B1Stats.Metric drops = metrics == null || metrics.stats == null ? null
                : metrics.stats.metric(B1Stats.Id.GUEST_PROCESS_SLOTS_DROPPED);
        boolean knownDrops = drops != null && drops.state() == B1Stats.State.MEASURED;
        long guestDrops = knownDrops ? drops.counter() : -1;
        Map<Integer, ProcId> gpuAfter = gpuAttempted ? gpuProcesses() : new HashMap<>();
        boolean changed = !java.util.Objects.equals(before, after) || !java.util.Objects.equals(gpuBefore, gpuAfter);
        if (after != null && before != null) for (Map.Entry<Integer, Guest> entry : before.entrySet()) {
            if (entry.getKey() != self && !entry.getValue().equals(after.get(entry.getKey()))) readings.remove(entry.getKey());
        }
        if (gpuAfter != null && gpuBefore != null) for (Map.Entry<Integer, ProcId> entry : gpuBefore.entrySet()) {
            if (entry.getKey() != self && !entry.getValue().equals(gpuAfter.get(entry.getKey()))) readings.remove(entry.getKey());
        }
        int guestCount = before == null ? 0 : before.size() - (before.containsKey(self) ? 1 : 0);
        int gpuCount = gpuBefore == null ? 0 : gpuBefore.size();
        boolean hostFound = gpuBefore != null && gpuBefore.values().stream().anyMatch(id -> id.host);
        boolean inventoryComplete = before != null && !before.isEmpty() && after != null && guestDrops == 0
                && !gpuAttempted && !before.containsKey(self);
        String inventoryReason = before == null || after == null ? "guest_inventory_unavailable"
                : before.isEmpty() ? "guest_inventory_empty"
                : guestDrops != 0 ? (knownDrops ? "guest_inventory_drops" : "guest_inventory_drop_count_unavailable")
                : before.containsKey(self) ? "guest_inventory_conflicts_with_app_pid"
                : gpuBefore == null || gpuAfter == null ? "gpu_proc_inventory_unavailable"
                : gpuAlive && !hostFound ? "gpu_host_expected_but_unobserved"
                : gpuAttempted ? "gpu_helper_enumeration_unverified" : "guest_table_and_app_process";
        int overlap = 0;
        if (before != null && gpuBefore != null) {
            for (int pid : gpuBefore.keySet()) if (before.containsKey(pid)) overlap++;
        }
        changed |= overlap > 0;
        int expected = 1 + Math.max(1, guestCount) + gpuCount - overlap + (gpuAlive && !hostFound ? 1 : 0);
        long pss = 0, rss = 0;
        int pssCount = 0, rssCount = 0, observed = 0, pssSources = 0, rssSources = 0;
        for (Reading reading : readings.values()) {
            changed |= reading.identityChanged;
            if (reading.pss < 0 && reading.rss < 0) continue;
            observed++;
            if (reading.pss >= 0) { pss += reading.pss; pssCount++; pssSources |= reading.pssSource; }
            if (reading.rss >= 0) { rss += reading.rss; rssCount++; rssSources |= reading.rssSource; }
        }
        return new Sample(atUs, B1Session.nowUs() - atUs, activeUs, startupPhase, sustainedPhase,
                expected, guestCount, gpuCount, observed, pssCount, rssCount, changed, inventoryComplete,
                inventoryReason, guestDrops, pssCount == 0 ? -1 : pss, rssCount == 0 ? -1 : rss,
                pssSources, rssSources);
    }

    /** GPU ownership starts with an app child running the exact packaged host; helpers need ancestry. */
    private Map<Integer, ProcId> gpuProcesses() {
        String[] names = procDir.list();
        if (names == null || names.length > PROC_LIMIT) return null;
        Map<Integer, ProcId> hosts = new HashMap<>(), helpers = new HashMap<>();
        for (String name : names) {
            int pid;
            try { pid = Integer.parseInt(name); }
            catch (NumberFormatException ignored) { continue; }
            String path = "/proc/" + pid;
            try {
                if (Os.stat(path).st_uid != Process.myUid()) continue;
                String exe = Os.readlink(path + "/exe");
                for (String program : Gpu.PROGRAMS) {
                    if (!exe.equals(libDir + "/" + program)) continue;
                    ProcId id = stat(pid);
                    if (id == null) break;
                    if (program.equals(Gpu.HOST)) {
                        if (id.parent == Process.myPid()) hosts.put(pid, new ProcId(id.parent, id.startTicks, true));
                    } else {
                        helpers.put(pid, id);
                    }
                    break;
                }
            } catch (ErrnoException ignored) { /* Visibility is explicitly partial on the GPU path. */ }
            if (hosts.size() + helpers.size() > RUNTIME_LIMIT) return null;
        }
        for (Map.Entry<Integer, ProcId> entry : helpers.entrySet()) {
            ProcId id = entry.getValue();
            ProcId parent = hosts.get(id.parent);
            if (parent == null) {
                // The display relay can be started through a shell owned by the host.
                ProcId intermediate = stat(id.parent);
                if (intermediate != null && intermediate.startTicks <= id.startTicks)
                    parent = hosts.get(intermediate.parent);
            }
            if (parent != null && parent.host && parent.startTicks <= id.startTicks) hosts.put(entry.getKey(), id);
        }
        return hosts;
    }

    private boolean ownedProgram(int pid, String program) {
        try {
            String path = "/proc/" + pid;
            return Os.stat(path).st_uid == Process.myUid() && Os.readlink(path + "/exe").equals(libDir + "/" + program);
        } catch (ErrnoException ignored) { return false; }
    }

    static Map<Integer, Guest> guests(ByteBuffer inventory) {
        if (inventory == null || inventory.remaining() % 24 != 0 || inventory.remaining() > 512 * 24) return null;
        ByteBuffer records = inventory.duplicate().order(inventory.order());
        Map<Integer, Guest> result = new HashMap<>();
        while (records.hasRemaining()) {
            long pid = records.getLong(), generation = records.getLong(), bornUs = records.getLong();
            if (pid == 0) continue;
            if (pid < 0 || pid > Integer.MAX_VALUE || generation <= 0) return null;
            Guest guest = new Guest(generation, bornUs);
            Guest existing = result.putIfAbsent((int) pid, guest);
            if (existing != null && !existing.equals(guest)) return null;
        }
        return result;
    }

    static final class Guest {
        final long generation, observedStartUs;
        Guest(long generation, long observedStartUs) {
            this.generation = generation;
            this.observedStartUs = observedStartUs;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Guest)) return false;
            Guest guest = (Guest) other;
            return generation == guest.generation && observedStartUs == guest.observedStartUs;
        }
        @Override public int hashCode() { return 31 * Long.hashCode(generation) + Long.hashCode(observedStartUs); }
    }

    static final class ProcId {
        final int parent;
        final long startTicks;
        final boolean host;
        ProcId(int parent, long startTicks, boolean host) {
            this.parent = parent;
            this.startTicks = startTicks;
            this.host = host;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof ProcId)) return false;
            ProcId id = (ProcId) other;
            return parent == id.parent && startTicks == id.startTicks && host == id.host;
        }
        boolean sameProcess(ProcId id) { return id != null && parent == id.parent && startTicks == id.startTicks; }
        @Override public int hashCode() { return Long.hashCode(startTicks); }
    }

    static ProcId parseStat(String line) {
        if (line == null) return null;
        int commEnd = line.lastIndexOf(')');
        if (commEnd < 0 || commEnd + 2 >= line.length()) return null;
        String[] fields = line.substring(commEnd + 2).split(" +");
        if (fields.length < 20 || fields[0].equals("Z") || fields[0].equals("X")) return null;
        try { return new ProcId(Integer.parseInt(fields[1]), Long.parseLong(fields[19]), false); }
        catch (NumberFormatException ignored) { return null; }
    }

    private static ProcId stat(int pid) {
        try (BufferedReader file = new BufferedReader(new FileReader("/proc/" + pid + "/stat"))) {
            return parseStat(file.readLine());
        } catch (IOException | SecurityException ignored) { return null; }
    }

    static final class Reading {
        long pss = -1, rss = -1;
        int pssSource, rssSource;
        boolean identityChanged;
    }

    private static Reading readMemory(int pid, ProcId before) {
        Reading value = new Reading();
        if (before == null && pid != Process.myPid()) return value;
        String path = "/proc/" + pid;
        try (BufferedReader file = new BufferedReader(new FileReader(path + "/smaps_rollup"))) {
            for (String line; (line = file.readLine()) != null;) {
                if (line.startsWith("Pss:")) value.pss = kib(line);
                if (line.startsWith("Rss:")) value.rss = kib(line);
                if (value.pss >= 0 && value.rss >= 0) break;
            }
        } catch (IOException | SecurityException ignored) { }
        if (value.pss >= 0) value.pssSource = ROLLUP;
        if (value.rss >= 0) value.rssSource = ROLLUP;
        if (value.pss < 0 && pid == Process.myPid()) {
            try {
                Debug.MemoryInfo info = new Debug.MemoryInfo();
                Debug.getMemoryInfo(info);
                int pss = info.getTotalPss();
                if (pss > 0) { value.pss = pss; value.pssSource = SELF_DEBUG; }
            } catch (RuntimeException ignored) { }
        }
        if (value.rss < 0) {
            try (BufferedReader file = new BufferedReader(new FileReader(path + "/status"))) {
                for (String line; (line = file.readLine()) != null;) {
                    if (!line.startsWith("VmRSS:")) continue;
                    value.rss = kib(line);
                    if (value.rss >= 0) value.rssSource = STATUS;
                    break;
                }
            } catch (IOException | SecurityException ignored) { }
        }
        if (pid == Process.myPid() || before.sameProcess(stat(pid))) return value;
        Reading rejected = new Reading();
        rejected.identityChanged = true;
        return rejected;
    }

    private static long kib(String line) {
        String[] fields = line.substring(line.indexOf(':') + 1).trim().split("\\s+");
        if (fields.length != 2 || !fields[1].equals("kB")) return -1;
        try { return Long.parseLong(fields[0]); }
        catch (NumberFormatException ignored) { return -1; }
    }

    static final class Sample {
        final long atUs, collectionUs, sustainedActiveUs, guestInventoryDrops, pssKiB, rssKiB;
        final int expected, guestProcesses, gpuProcesses, observed, pssObserved, rssObserved, unreadable;
        final int pssSources, rssSources;
        final boolean startup, sustained, changed, inventoryComplete;
        final String inventoryReason;

        Sample(long atUs, long collectionUs, long sustainedActiveUs, boolean startup, boolean sustained,
               int expected, int guestProcesses, int gpuProcesses, int observed, int pssObserved,
               int rssObserved, boolean changed, boolean inventoryComplete, String inventoryReason,
               long guestInventoryDrops, long pssKiB, long rssKiB, int pssSources, int rssSources) {
            this.atUs = atUs;
            this.collectionUs = collectionUs;
            this.sustainedActiveUs = sustainedActiveUs;
            this.startup = startup;
            this.sustained = sustained;
            this.expected = expected;
            this.guestProcesses = guestProcesses;
            this.gpuProcesses = gpuProcesses;
            this.observed = observed;
            this.pssObserved = pssObserved;
            this.rssObserved = rssObserved;
            this.unreadable = expected - observed;
            this.changed = changed;
            this.inventoryComplete = inventoryComplete;
            this.inventoryReason = inventoryReason;
            this.guestInventoryDrops = guestInventoryDrops;
            this.pssKiB = pssKiB;
            this.rssKiB = rssKiB;
            this.pssSources = pssSources;
            this.rssSources = rssSources;
        }

        B1Stats.State pssState() {
            if (pssObserved == 0) return B1Stats.State.UNAVAILABLE;
            return fullPss() ? B1Stats.State.SAMPLED : B1Stats.State.INCOMPLETE;
        }

        boolean fullPss() { return inventoryComplete && !changed && pssObserved == expected; }
    }

    synchronized void record(Sample sample) {
        ring[next] = sample;
        next = (next + 1) % ring.length;
        size = Math.min(size + 1, ring.length);
        totals.add(sample);
        if (sample.startup) startup.add(sample);
        if (sample.sustained) sustained.add(sample);
    }

    synchronized void collectionFailed() { failedCollections++; }
    synchronized void collectionInterrupted() { interruptedCollections++; }

    synchronized Snapshot snapshot(long completedSustainedUs) {
        Sample[] samples = new Sample[size];
        for (int i = 0; i < size; i++) samples[i] = ring[(next + ring.length - size + i) % ring.length];
        return new Snapshot(samples, new Totals(totals), new Totals(startup), new Totals(sustained),
                completedSustainedUs, failedCollections, interruptedCollections);
    }

    static final class Totals {
        long samples, pssSamples, fullPssSamples, rssSamples, changedSamples;
        long expectedReads, pssReads, rssReads, unreadableReads, pssTotalKiB, rssTotalKiB;
        long peakPssKiB = -1, peakRssKiB = -1, peakFullPssKiB = -1;
        int pssSources, rssSources;

        private Totals() { }
        private Totals(Totals from) {
            samples = from.samples;
            pssSamples = from.pssSamples;
            fullPssSamples = from.fullPssSamples;
            rssSamples = from.rssSamples;
            changedSamples = from.changedSamples;
            expectedReads = from.expectedReads;
            pssReads = from.pssReads;
            rssReads = from.rssReads;
            unreadableReads = from.unreadableReads;
            pssTotalKiB = from.pssTotalKiB;
            rssTotalKiB = from.rssTotalKiB;
            peakPssKiB = from.peakPssKiB;
            peakRssKiB = from.peakRssKiB;
            peakFullPssKiB = from.peakFullPssKiB;
            pssSources = from.pssSources;
            rssSources = from.rssSources;
        }

        private void add(Sample sample) {
            samples++;
            expectedReads += sample.expected;
            pssReads += sample.pssObserved;
            rssReads += sample.rssObserved;
            unreadableReads += sample.unreadable;
            if (sample.changed) changedSamples++;
            if (sample.pssKiB >= 0) {
                pssSamples++;
                pssTotalKiB += sample.pssKiB;
                peakPssKiB = Math.max(peakPssKiB, sample.pssKiB);
            }
            if (sample.fullPss()) {
                fullPssSamples++;
                peakFullPssKiB = Math.max(peakFullPssKiB, sample.pssKiB);
            }
            if (sample.rssKiB >= 0) {
                rssSamples++;
                rssTotalKiB += sample.rssKiB;
                peakRssKiB = Math.max(peakRssKiB, sample.rssKiB);
            }
            pssSources |= sample.pssSources;
            rssSources |= sample.rssSources;
        }
    }

    static final class Snapshot {
        final Sample[] samples;
        final Totals totals, startup, sustained;
        final Distribution sustainedPss, sustainedRss, sustainedFullPss, steadyFullPss;
        final long overwritten, failedCollections, interruptedCollections;
        final int steadyExpectedSamples, steadyCoveredPeriods;
        final B1Stats.State steadyState;
        final String steadyReason;
        final boolean sustainedCompleted;

        /** Whether the recorded samples cover every expected process, or why they do not. */
        B1Stats.State coverageState() {
            if (totals.samples == 0)
                return failedCollections > 0 ? B1Stats.State.UNAVAILABLE : B1Stats.State.INCOMPLETE;
            return totals.fullPssSamples == totals.samples && totals.unreadableReads == 0
                    ? B1Stats.State.SAMPLED : B1Stats.State.INCOMPLETE;
        }

        String coverageReason() {
            if (totals.samples == 0)
                return failedCollections > 0 ? "memory_collection_failed" : "no_completed_memory_collection";
            if (totals.unreadableReads > 0) return "some_expected_processes_unreadable";
            if (totals.fullPssSamples < totals.samples) return "partial_process_coverage";
            return "every_sample_covered_every_expected_process";
        }

        private Snapshot(Sample[] samples, Totals totals, Totals startup, Totals sustained,
                         long completedUs, long failedCollections, long interruptedCollections) {
            this.samples = samples;
            this.totals = totals;
            this.startup = startup;
            this.sustained = sustained;
            this.failedCollections = failedCollections;
            this.interruptedCollections = interruptedCollections;
            overwritten = totals.samples - samples.length;
            sustainedCompleted = completedUs >= B1Phases.SUSTAINED_US;
            sustainedPss = distribution(samples, false, false, 0, Long.MAX_VALUE);
            sustainedRss = distribution(samples, true, false, 0, Long.MAX_VALUE);
            sustainedFullPss = distribution(samples, false, true, 0, Long.MAX_VALUE);
            steadyExpectedSamples = sustainedCompleted ? (int) (STEADY_US / PERIOD_US) : 0;
            long steadyStart = completedUs - STEADY_US;
            steadyFullPss = sustainedCompleted
                    ? distribution(samples, false, true, steadyStart, completedUs)
                    : new Distribution(new long[0], 0);
            boolean[] covered = new boolean[steadyExpectedSamples];
            int periods = 0;
            if (sustainedCompleted) for (Sample sample : samples) {
                long elapsed = sample.sustainedActiveUs - steadyStart;
                if (!sample.sustained || elapsed <= 0 || elapsed > STEADY_US
                        || !sample.fullPss() || sample.pssKiB < 0) continue;
                int period = (int) ((elapsed - 1) / PERIOD_US);
                if (!covered[period]) {
                    covered[period] = true;
                    periods++;
                }
            }
            steadyCoveredPeriods = periods;
            steadyState = !sustainedCompleted ? B1Stats.State.INCOMPLETE
                    : steadyFullPss.count == 0 ? B1Stats.State.UNAVAILABLE
                    : steadyCoveredPeriods < steadyExpectedSamples ? B1Stats.State.INCOMPLETE : B1Stats.State.SAMPLED;
            steadyReason = !sustainedCompleted ? "sustained_foreground_window_incomplete"
                    : steadyFullPss.count == 0 ? "no_stable_full_group_pss_sample_in_final_window"
                    : steadyCoveredPeriods < steadyExpectedSamples ? "sampling_periods_missing_in_final_window"
                    : "stable_full_group_pss_samples_in_final_window";
        }
    }

    private static Distribution distribution(Sample[] samples, boolean rss, boolean full, long after, long through) {
        long[] values = new long[samples.length];
        int n = 0;
        for (Sample sample : samples) {
            if (!sample.sustained || sample.sustainedActiveUs <= after || sample.sustainedActiveUs > through
                    || (full && !sample.fullPss())) continue;
            long value = rss ? sample.rssKiB : sample.pssKiB;
            if (value >= 0) values[n++] = value;
        }
        return new Distribution(values, n);
    }

    static final class Distribution {
        final int count;
        final Long medianKiB, p95KiB;

        private Distribution(long[] values, int count) {
            this.count = count;
            Arrays.sort(values, 0, count);
            medianKiB = count == 0 ? null : values[(count - 1) / 2]; // nearest rank
            p95KiB = count == 0 ? null : values[(95 * count + 99) / 100 - 1];
        }
    }
}
