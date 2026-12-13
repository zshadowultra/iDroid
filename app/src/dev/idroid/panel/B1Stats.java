// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

/** Fixed B1-P v1 snapshot layout. Keep in sync with kernel/diagnostics/b1p_metrics.h. */
final class B1Stats {
    static final int MAGIC = 0x4d503142, VERSION = 1, CLOCK_MONOTONIC_US = 1;
    static final int HEADER_BYTES = 40, METRIC_BYTES = 2264, METRIC_SLOTS = 128;
    static final int SNAPSHOT_BYTES = HEADER_BYTES + METRIC_BYTES * METRIC_SLOTS;
    static final int FRAME_SAMPLE_STRIDE = 16, INPUT_MOVE_SAMPLE_STRIDE = 16;
    static final int CORRELATION_CAPACITY = 256;
    static final int LINEAR_BUCKETS = 256, LOG_BUCKETS = 14, BUCKET_COUNT = LINEAR_BUCKETS + LOG_BUCKETS;
    static final long LINEAR_WIDTH_US = 250, LOG_START_US = LINEAR_BUCKETS * LINEAR_WIDTH_US;
    static final long OVERFLOW_START_US = LOG_START_US << LOG_BUCKETS;

    enum State {
        UNAVAILABLE, MEASURED, SAMPLED, ESTIMATED, NOT_EXERCISED, INCOMPLETE
    }

    enum Reason {
        UNINSTRUMENTED, NONE, BOUNDARY_UNOBSERVABLE, NO_OBSERVATIONS, PARTIAL_SNAPSHOT,
        PROCESS_TABLE_EXIT_OBSERVATIONS, PANEL_TRANSPORT_ONLY, DISPATCHER_RETURN_ONLY,
        UNSUPPORTED_CLASSIFICATION, HOME_READY_MARKER_PROXY
    }

    enum Id {
        LAUNCH_PREPARE(0), GUEST_FILES_PREPARE(1), GPU_START(2), GUEST_PREP_JOIN(3),
        GUEST_PROCESS_START(4), NATIVE_RUNTIME_INIT(5), GUEST_BOOTSTRAP(6),
        NATIVE_LAUNCHER_ENTER(7), NATIVE_RUNTIME_INIT_BEGIN(8), NATIVE_RUNTIME_INIT_END(9),
        SHARED_ARENA_INIT_BEGIN(10), SHARED_ARENA_INIT_END(11), GUEST_INITIAL_PROCESS_BEGIN(12),
        GUEST_INITIAL_PROCESS_STARTED(13), GUEST_BOOTSTRAP_BEGIN(14), GUEST_BOOTSTRAP_END(15),
        ICON_REQUESTS(16), ICON_COMPLETIONS(17), ICON_DECODE(18), ICON_CACHE_HITS(19),
        FRAME_RECEIVED(32), FRAME_BRIDGE(33), FRAME_SUBMISSION(34), FRAME_COMPLETION(35), FRAME_PRESENTED(36),
        ANIMATION_TICKS(48), ANIMATION_ACTIVE(49), ANIMATION_FRAMES_DISPLAYED(50),
        INPUT_EVENTS(64), INPUT_TO_GUEST_QUEUE(65), INPUT_TO_RESPONSE(66),
        HOSTLINK_ASYNC_COMPLETION(77), PANEL_INGRESS_SERVICE(78), PANEL_EGRESS_SERVICE(79),
        GUEST_BIRTH_SUCCESS(80), GUEST_EXITS_OBSERVED(81), TRAP_DISPATCH(82), TRAP_DURATION(83), HOSTLINK_REQUESTS(84),
        GUEST_BIRTH_ATTEMPTS(85), GUEST_BIRTH_FAILURES(86), GUEST_LIVE_OBSERVED(87),
        GUEST_LIVE_PEAK(88), GUEST_PROCESS_SLOTS_DROPPED(89), TRAP_DISPATCH_ERRORS(90),
        TRAP_UNKNOWN_TOTAL(91), HOSTLINK_COMPLETIONS(92), HOSTLINK_ERRORS(93),
        HOSTLINK_BYTES_IN(94), HOSTLINK_BYTES_OUT(95),
        GPU_REQUESTS(96), GPU_COMMAND_DURATION(97), GPU_COMPLETION_DELIVERY(98),
        MEMORY_SAMPLES(112), MEMORY_RSS(113), MEMORY_PSS(114),
        ATTACH_FAILURES(120), SNAPSHOT_FAILURES(121), SLOT_EXHAUSTED(122), RECORDS_DROPPED(123),
        GUEST_RUNTIME_ATTACHED(124), GPU_HOST_ATTACHMENTS(125), SHARED_ARENA_INIT(126), GUEST_UI_READY(127);

        final int slot;

        Id(int slot) { this.slot = slot; }
    }

    private final ByteBuffer bytes;

    private B1Stats(ByteBuffer bytes) { this.bytes = bytes; }

    static B1Stats create(UUID sessionId) {
        ByteBuffer bytes = ByteBuffer.allocate(SNAPSHOT_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        bytes.putInt(0, MAGIC).putInt(4, VERSION).putInt(8, SNAPSHOT_BYTES).putInt(12, CLOCK_MONOTONIC_US);
        bytes.putLong(16, sessionId.getMostSignificantBits()).putLong(24, sessionId.getLeastSignificantBits());
        bytes.putInt(32, State.INCOMPLETE.ordinal());
        return new B1Stats(bytes);
    }

    /** Open a stable, already separated snapshot. Live shared memory requires a publication protocol. */
    static B1Stats read(ByteBuffer source, UUID expectedSession) {
        ByteBuffer bytes = source.slice().asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.remaining() != SNAPSHOT_BYTES || bytes.getInt(0) != MAGIC || bytes.getInt(4) != VERSION
                || bytes.getInt(8) != SNAPSHOT_BYTES || bytes.getInt(12) != CLOCK_MONOTONIC_US
                || bytes.getLong(16) != expectedSession.getMostSignificantBits()
                || bytes.getLong(24) != expectedSession.getLeastSignificantBits() || bytes.getInt(36) != 0
                || bytes.getInt(32) < 0 || bytes.getInt(32) >= STATES.length)
            throw new IllegalArgumentException("Invalid B1-P snapshot identity or layout");
        return new B1Stats(bytes);
    }

    State snapshotState() { return STATES[bytes.getInt(32)]; }
    void snapshotState(State state) { bytes.putInt(32, state.ordinal()); }
    ByteBuffer view() { return bytes.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN); }

    B1Stats viewCopy() {
        ByteBuffer copy = ByteBuffer.allocate(SNAPSHOT_BYTES);
        copy.put(view()).flip();
        return new B1Stats(copy.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN));
    }

    // Obtain a view during setup and keep it at the call site. Updates are single-writer.
    Metric metric(Id id) { return new Metric(bytes, HEADER_BYTES + id.slot * METRIC_BYTES); }

    static boolean sampled(long ordinal, int powerOfTwoStride) {
        return (ordinal & (powerOfTwoStride - 1)) == 0;
    }

    private static final State[] STATES = State.values();
    private static final Reason[] REASONS = Reason.values();

    static final class Metric {
        private static final int COUNTER = 8, ELIGIBLE = 16, OBSERVED = 24, DROPPED = 32, SATURATED = 40;
        private static final int COUNT = 48, TOTAL = 56, MIN = 64, MAX = 72;
        private static final int OVER_16700 = 80, OVER_50000 = 88, OVERFLOW = 96, BUCKETS = 104;
        private final ByteBuffer bytes;
        private final int base;

        private Metric(ByteBuffer bytes, int base) {
            this.bytes = bytes;
            this.base = base;
        }

        State state() { return STATES[bytes.getInt(base)]; }
        Reason reason() { return REASONS[bytes.getInt(base + 4)]; }

        void coverage(State state, Reason reason) {
            bytes.putInt(base, state.ordinal()).putInt(base + 4, reason.ordinal());
        }

        long counter() { return get(COUNTER); }
        long eligible() { return get(ELIGIBLE); }
        long observed() { return get(OBSERVED); }
        long dropped() { return get(DROPPED); }
        long saturated() { return get(SATURATED); }
        long count() { return get(COUNT); }
        long totalUs() { return get(TOTAL); }
        long minUs() { return get(MIN); }
        long maxUs() { return get(MAX); }
        long over16700() { return get(OVER_16700); }
        long over50000() { return get(OVER_50000); }
        long overflow() { return get(OVERFLOW); }

        void addCounter(long increment) {
            if (increment < 0) recordDrop();
            else add(COUNTER, increment);
        }
        void recordEligible() { add(ELIGIBLE, 1); }
        void recordObserved() { add(OBSERVED, 1); }
        void recordDrop() { add(DROPPED, 1); }

        void recordDuration(long us) {
            if (us < 0) {
                recordDrop();
                return;
            }
            long count = count();
            if (count == Long.MAX_VALUE) {
                add(SATURATED, 1);
                recordDrop();
                return;
            }
            if (count == 0 || us < minUs()) put(MIN, us);
            if (us > maxUs()) put(MAX, us);
            put(COUNT, count + 1);
            add(TOTAL, us);
            if (us > 16700) add(OVER_16700, 1);
            if (us > 50000) add(OVER_50000, 1);
            if (us >= OVERFLOW_START_US) {
                add(OVERFLOW, 1);
            } else {
                int bucket = us < LOG_START_US ? (int) (us / LINEAR_WIDTH_US)
                        : LINEAR_BUCKETS + 63 - Long.numberOfLeadingZeros(us / LOG_START_US);
                add(BUCKETS + bucket * Long.BYTES, 1);
            }
        }

        /** Nearest rank with inclusive bounds. Null means no percentile is available. */
        Interval percentile(int percent) {
            long count = count();
            if (count == 0 || percent <= 0 || percent > 100) return null;
            long rank = count / 100 * percent + (count % 100 * percent + 99) / 100;
            for (int i = 0; i < BUCKET_COUNT; i++) {
                long n = get(BUCKETS + i * Long.BYTES);
                if (rank > n) {
                    rank -= n;
                    continue;
                }
                if (i < LINEAR_BUCKETS) {
                    long lower = i * LINEAR_WIDTH_US;
                    return new Interval(lower, lower + LINEAR_WIDTH_US - 1);
                }
                long lower = LOG_START_US << (i - LINEAR_BUCKETS);
                return new Interval(lower, (lower << 1) - 1);
            }
            return rank <= overflow() ? new Interval(OVERFLOW_START_US, maxUs()) : null;
        }

        private long get(int offset) { return bytes.getLong(base + offset); }
        private void put(int offset, long value) { bytes.putLong(base + offset, value); }

        private void add(int offset, long increment) {
            long value = get(offset);
            if (increment > Long.MAX_VALUE - value) {
                put(offset, Long.MAX_VALUE);
                if (offset != SATURATED && saturated() < Long.MAX_VALUE) put(SATURATED, saturated() + 1);
            } else {
                put(offset, value + increment);
            }
        }
    }

    static final class Interval {
        final long lowerUs, upperUs;

        Interval(long lowerUs, long upperUs) {
            this.lowerUs = lowerUs;
            this.upperUs = upperUs;
        }
    }
}
