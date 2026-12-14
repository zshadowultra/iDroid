// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

/** Fixed B1-P v1 snapshot layout. Keep in sync with kernel/diagnostics/b1p_metrics.h. */
final class B1Stats {
    static final int MAGIC = 0x4d503142, VERSION = 2, CLOCK_MONOTONIC_US = 1;
    static final int HEADER_BYTES = 40, METRIC_BYTES = 2264, METRIC_SLOTS = 144;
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
        UNSUPPORTED_CLASSIFICATION, HOME_READY_MARKER_PROXY, GUEST_ICON_PIPELINE_UNOBSERVABLE,
        ICONS_CACHE_FILE_ONLY, ICONS_CACHE_METADATA_ONLY, ICON_EXPECTED_COUNT_UNAVAILABLE,
        SWAP_BOUNDARY_ONLY, GPU_DISPLAY_RPC_ONLY, CONTROL_RING_POST_ONLY, SOURCE_COPY_ACK_ONLY,
        PHYSICAL_DISPLAY_UNOBSERVABLE, IMAGE_READER_ONLY, RELAY_SOCKET_ONLY,
        ANDROID_BOOT_ANIMATION_ONLY, CANVAS_POST_ONLY, GUEST_ANIMATION_UNOBSERVABLE,
        ANIMATION_CORRELATION_UNAVAILABLE, VULKAN_SUBMISSION_UNOBSERVABLE,
        COMMAND_COMPLETION_RING_ONLY, GPU_TIMESTAMP_SUBSET, RUNTIME_HOST_INITIALIZATION,
        RENDERER_SELECTION_ONLY, PROBE_REFUSED, RUNTIME_INITIALIZATION_FAILED,
        CANVAS_POST_FAILED, SEPARATE_FRAME_IDENTITIES, GUEST_RENDER_UNOBSERVABLE, BRIDGE_SEND_ONLY,
        GPU_DISPLAY_ROUTE_FALLBACK, ANDROID_TOUCH_DISPATCH_ONLY, ANDROID_UPTIME_EVENT_CLOCK,
        PANEL_WRITER_QUEUE_ONLY, PANEL_DIGITIZER_QUEUE_ONLY, INPUT_BRIDGE_IDENTITY_UNAVAILABLE,
        HISTORICAL_TOUCH_SAMPLES_FORWARDED, INPUT_FRAME_CAUSAL_IDENTITY_UNAVAILABLE,
        GUEST_INPUT_PROCESSING_UNOBSERVABLE, NEXT_CPU_PANEL_FRAME_RECEIPT_ONLY
    }

    enum Id {
        LAUNCH_PREPARE(0), GUEST_FILES_PREPARE(1), GPU_START(2), GUEST_PREP_JOIN(3),
        GUEST_PROCESS_START(4), NATIVE_RUNTIME_INIT(5), GUEST_BOOTSTRAP(6),
        NATIVE_LAUNCHER_ENTER(7), NATIVE_RUNTIME_INIT_BEGIN(8), NATIVE_RUNTIME_INIT_END(9),
        SHARED_ARENA_INIT_BEGIN(10), SHARED_ARENA_INIT_END(11), GUEST_INITIAL_PROCESS_BEGIN(12),
        GUEST_INITIAL_PROCESS_STARTED(13), GUEST_BOOTSTRAP_BEGIN(14), GUEST_BOOTSTRAP_END(15),
        ICON_REQUESTS(16), ICON_COMPLETIONS(17), ICON_DECODE(18), ICON_CACHE_HITS(19),
            ICONS_CACHE_FILE_OPEN_US(20), ICONS_CACHE_FILE_OPEN_OK(21), ICONS_CACHE_FILE_OPEN_FAILED(22),
        ICONS_CACHE_METADATA_LOOKUP_US(23), ICONS_CACHE_METADATA_POSITIVE_HIT(24),
        ICONS_CACHE_METADATA_NEGATIVE_HIT(25), ICONS_CACHE_METADATA_MISS(26),
        ICONS_CACHE_METADATA_BYPASS(27), ICONS_CACHE_FADVISE_US(28), ICONS_CACHE_FADVISE_FAILED(29),
        ICONS_CACHE_MADVISE_US(30), ICONS_CACHE_MADVISE_FAILED(31),
        FRAME_SWAP_BEGINS(32), FRAME_GPU_PRESENT_RPC_US(33), FRAME_GPU_CONTROL_POST_CPU_US(34),
        FRAME_GPU_COPY_ACK_WAIT_US(35), FRAME_PRESENTED(36),
        FRAME_SOFTWARE_SWAP_BEGIN_TO_END_US(37), FRAME_HARDWARE_SWAP_BEGIN_TO_END_US(38),
        FRAME_SOFTWARE_SWAP_END_TO_PUBLISH_US(39), FRAME_HARDWARE_SWAP_END_TO_PUBLISH_US(40),
        FRAME_SOFTWARE_CPU_COMPOSITION_US(41), FRAME_HARDWARE_CPU_COMPOSITION_US(42),
        FRAME_GPU_IMAGE_ACQUIRE_US(43), FRAME_GPU_RELAY_SEND_US(44),
        FRAME_UNMATCHED(45), FRAME_CORRELATION_OVERFLOW(46), FRAME_SWAP_ENDS(47),
        ANIMATION_TICKS(48), ANIMATION_ACTIVE(49), ANIMATION_FRAMES_DISPLAYED(50),
        ANIMATION_WINDOWS(51), ANIMATION_FRAMES_PRODUCED(52), ANIMATION_FRAMES_SUBMITTED(53),
        ANIMATION_FRAMES_COMPLETED(54), ANIMATION_FRAMES_REPLACED(55),
        ANIMATION_FRAMES_DROPPED_EXPLICIT(56), ANIMATION_UNMATCHED(57),
        ANIMATION_REFRESH_MILLIHZ(58), GUEST_ANIMATION(59),
        FRAME_GUEST_REQUEST(60), FRAME_GUEST_SCENE_UPDATE(61), FRAME_GUEST_RENDER(62),
        FRAME_REQUEST_TO_PRESENT(63),
        INPUT_EVENTS_ELIGIBLE(64), INPUT_SOCKET_TO_GUEST_QUEUE_US(65), INPUT_EVENTS_DELIVERED(66),
        INPUT_EVENT_TO_ANDROID_US(67),
        HOSTLINK_ASYNC_COMPLETION(77), PANEL_INGRESS_SERVICE(78), PANEL_EGRESS_SERVICE(79),
        GUEST_BIRTH_SUCCESS(80), GUEST_EXITS_OBSERVED(81), TRAP_DISPATCH(82), TRAP_DURATION(83), HOSTLINK_REQUESTS(84),
        GUEST_BIRTH_ATTEMPTS(85), GUEST_BIRTH_FAILURES(86), GUEST_LIVE_OBSERVED(87),
        GUEST_LIVE_PEAK(88), GUEST_PROCESS_SLOTS_DROPPED(89), TRAP_DISPATCH_ERRORS(90),
        TRAP_UNKNOWN_TOTAL(91), HOSTLINK_COMPLETIONS(92), HOSTLINK_ERRORS(93),
        HOSTLINK_BYTES_IN(94), HOSTLINK_BYTES_OUT(95),
        GPU_BRIDGE_REQUESTS(96), GPU_COMMAND_DURATION(97), GPU_COMPLETION_DELIVERY(98),
        GPU_RUNTIME_REQUESTED(99), GPU_RUNTIME_INITIALIZED(100), GPU_HARDWARE_SUBMIT_ATTEMPTS(101),
        GPU_HARDWARE_SUBMIT_SUCCESS(102), GPU_HARDWARE_SUBMIT_FAILURES(103), GPU_HARDWARE_COMPLETIONS(104),
        GPU_COMPLETION_ERRORS(105), GPU_RUNTIME_FALLBACK_EVENTS(106), GPU_SOFTWARE_FRAMES(107),
        GPU_HARDWARE_FRAMES(108), GPU_QUEUE_PUBLICATIONS(109), GPU_COMPLETION_RECORDS(110),
        GPU_COMPLETION_RECORDS_LOST(111), GPU_HARDWARE_SUBMIT_CPU_US(75), GPU_HARDWARE_SUBMIT_TO_COMPLETION_US(76),
        FRAME_SAMPLED_BEGINS(68), FRAME_OUTSTANDING(69), FRAME_PRESENT_INTERVAL(70), FRAME_BUFFER_WAIT(71),
        GPU_DISPLAY_FALLBACKS(72), FRAME_PANEL_SCAN_US(73), FRAME_PANEL_SEND_US(74),
        MEMORY_SAMPLES(112), MEMORY_RSS(113), MEMORY_PSS(114),
        INPUT_BRIDGE_QUEUE_US(115), INPUT_EVENTS_SAMPLED(116), INPUT_EVENTS_COALESCED_OBSERVED(117),
        INPUT_EVENTS_CANCELLED(118), INPUT_CORRELATION_DROPPED(119),
        ATTACH_FAILURES(120), SNAPSHOT_FAILURES(121), SLOT_EXHAUSTED(122), RECORDS_DROPPED(123),
        GUEST_RUNTIME_ATTACHED(124), GPU_HOST_ATTACHMENTS(125), SHARED_ARENA_INIT(126), GUEST_UI_READY(127),
        FRAME_PANEL_SEND_DIRTY_US(128), FRAME_CPU_FULL_SENT(129), FRAME_CPU_DIRTY_SENT(130),
        FRAME_CPU_FULL_SEND_FAILED(131), FRAME_CPU_DIRTY_SEND_FAILED(132);

        final int slot;

        Id(int slot) { this.slot = slot; }
    }

    enum InputUnavailable {
        INPUT_ANDROID_TO_GUEST_US(Reason.INPUT_BRIDGE_IDENTITY_UNAVAILABLE),
        INPUT_GUEST_PROCESSED(Reason.GUEST_INPUT_PROCESSING_UNOBSERVABLE),
        INPUT_RESPONSE_FRAME_IDENTIFIED, INPUT_RESPONSE_RENDER_STARTED, INPUT_RESPONSE_SUBMITTED,
        INPUT_RESPONSE_COMPLETED, INPUT_RESPONSE_PRESENTED(Reason.PHYSICAL_DISPLAY_UNOBSERVABLE),
        INPUT_GUEST_TO_RESPONSE_US, INPUT_RESPONSE_RENDER_US, INPUT_RESPONSE_TO_SUBMIT_US,
        INPUT_SUBMIT_TO_PRESENT_US(Reason.PHYSICAL_DISPLAY_UNOBSERVABLE),
        INPUT_EVENT_TO_PRESENT_US(Reason.PHYSICAL_DISPLAY_UNOBSERVABLE), CAUSAL_MATCHES, AMBIGUOUS;

        private final Reason reason;

        InputUnavailable() { this(Reason.INPUT_FRAME_CAUSAL_IDENTITY_UNAVAILABLE); }
        InputUnavailable(Reason reason) { this.reason = reason; }

        State state() { return State.UNAVAILABLE; }
        Reason reason() { return reason; }
    }

    long inputClockInvalid() { return metric(Id.INPUT_EVENT_TO_ANDROID_US).dropped(); }

    // Guest firmware owns these boundaries. Report the fields even when the native source is absent.
    enum IconUnavailable {
        ICON_POPULATION_BEGIN, ICON_EXPECTED, ICON_REQUESTED, ICON_STARTED, ICON_COMPLETED,
        ICON_FAILED, ICON_CANCELLED, ICON_BOUND, ICON_VISIBLE, ICON_FIRST_COMPLETED_US,
        ICON_FIRST_VISIBLE_US, ICON_POPULATION_COMPLETE_US, ICON_INFLIGHT_PEAK,
        ICON_POPULATION_25_US, ICON_POPULATION_50_US, ICON_POPULATION_75_US,
        ICON_POPULATION_90_US, ICON_POPULATION_100_US,
        ICON_QUEUE_US, ICON_LOOKUP_US, ICON_READ_US, ICON_DECODE_US, ICON_TRANSFER_US, ICON_BIND_US,
        ICON_REQUEST_TO_COMPLETE_US, ICON_COMPLETE_TO_VISIBLE_US,
        ICON_CACHE_LOOKUP, ICON_CACHE_HIT, ICON_CACHE_MISS, ICON_CACHE_ERROR, ICON_CACHE_BYPASS,
        ICON_CACHE_CLASSIFIED_HIT_RATE;

        State state() { return State.UNAVAILABLE; }

        Reason reason() {
            switch (this) {
                case ICON_EXPECTED:
                case ICON_POPULATION_25_US:
                case ICON_POPULATION_50_US:
                case ICON_POPULATION_75_US:
                case ICON_POPULATION_90_US:
                case ICON_POPULATION_100_US:
                    return Reason.ICON_EXPECTED_COUNT_UNAVAILABLE;
                default:
                    return Reason.GUEST_ICON_PIPELINE_UNOBSERVABLE;
            }
        }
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

    boolean belongsTo(UUID sessionId) {
        return bytes.getLong(16) == sessionId.getMostSignificantBits()
                && bytes.getLong(24) == sessionId.getLeastSignificantBits();
    }

    State snapshotState() { return STATES[bytes.getInt(32)]; }
    void snapshotState(State state) { bytes.putInt(32, state.ordinal()); }
    ByteBuffer view() { return bytes.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN); }

    B1Stats readOnlyView() { return new B1Stats(view()); }

    void recordGpuRuntimeSelection(boolean requested, boolean hostReady, boolean attempted, boolean refused) {
        metric(Id.GPU_RUNTIME_REQUESTED).setGauge(requested || attempted ? 1 : 0, Reason.RENDERER_SELECTION_ONLY);
        Reason fallback = Reason.RENDERER_SELECTION_ONLY;
        if (!requested && !hostReady) {
            if (attempted) fallback = Reason.RUNTIME_INITIALIZATION_FAILED;
            else if (refused) fallback = Reason.PROBE_REFUSED;
        }
        metric(Id.GPU_RUNTIME_FALLBACK_EVENTS).setGauge(fallback == Reason.RENDERER_SELECTION_ONLY ? 0 : 1, fallback);
    }

    B1Stats mutableCopy() {
        ByteBuffer copy = ByteBuffer.allocate(SNAPSHOT_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        copy.put(view()).flip();
        return new B1Stats(copy);
    }

    static Metric standaloneMetric() {
        return new Metric(ByteBuffer.allocate(METRIC_BYTES).order(ByteOrder.LITTLE_ENDIAN), 0);
    }

    // Obtain a view during setup and keep it at the call site. Updates are single-writer.
    Metric metric(Id id) { return new Metric(bytes, HEADER_BYTES + id.slot * METRIC_BYTES); }

    /** Proportion of classified file metadata lookups. Null when absent or saturated. */
    Double iconsCacheMetadataHitRate() {
        Metric positive = metric(Id.ICONS_CACHE_METADATA_POSITIVE_HIT);
        Metric negative = metric(Id.ICONS_CACHE_METADATA_NEGATIVE_HIT);
        Metric miss = metric(Id.ICONS_CACHE_METADATA_MISS);
        if (positive.state() != State.MEASURED || negative.state() != State.MEASURED
                || miss.state() != State.MEASURED || positive.saturated() != 0
                || negative.saturated() != 0 || miss.saturated() != 0) return null;
        double hits = (double) positive.counter() + negative.counter();
        double classified = hits + miss.counter();
        return classified == 0 ? null : hits / classified;
    }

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

        Metric snapshot() {
            ByteBuffer source = bytes.duplicate();
            source.position(base).limit(base + METRIC_BYTES);
            ByteBuffer copy = ByteBuffer.allocate(METRIC_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            copy.put(source);
            return new Metric(copy.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN), 0);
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
        void setGauge(long value, Reason reason) {
            put(COUNTER, value);
            recordEligible();
            recordObserved();
            coverage(State.MEASURED, reason);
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
