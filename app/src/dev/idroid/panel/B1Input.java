// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** One guest launch's Android touch observations. Only sequence tokens and clocks are retained. */
final class B1Input {
    private static final long FRAME_EXPIRY_US = 5_000_000;
    private static final B1Stats.Reason FRAME_PROXY = B1Stats.Reason.NEXT_CPU_PANEL_FRAME_RECEIPT_ONLY;
    private final B1Stats.Metric eligible, sampled, cancelled, historical, ingress, queue, dropped;
    private final B1Stats.Metric nextFrame = B1Stats.standaloneMetric();
    private final FrameCandidate[] candidates = new FrameCandidate[B1Stats.CORRELATION_CAPACITY];
    private long expired;
    private long fullFramesReceived, dirtyFramesReceived;
    private int framesPending;
    private final Pending[] pending = new Pending[B1Stats.CORRELATION_CAPACITY];
    private long moveOrdinal, nextToken;
    private boolean closed;

    B1Input(B1Stats stats) {
        eligible = stats.metric(B1Stats.Id.INPUT_EVENTS_ELIGIBLE);
        sampled = stats.metric(B1Stats.Id.INPUT_EVENTS_SAMPLED);
        cancelled = stats.metric(B1Stats.Id.INPUT_EVENTS_CANCELLED);
        historical = stats.metric(B1Stats.Id.INPUT_EVENTS_COALESCED_OBSERVED);
        ingress = stats.metric(B1Stats.Id.INPUT_EVENT_TO_ANDROID_US);
        queue = stats.metric(B1Stats.Id.INPUT_BRIDGE_QUEUE_US);
        dropped = stats.metric(B1Stats.Id.INPUT_CORRELATION_DROPPED);
        for (int i = 0; i < pending.length; i++) pending[i] = new Pending();
        for (B1Stats.Metric metric : new B1Stats.Metric[] {eligible, sampled, cancelled, dropped})
            metric.coverage(B1Stats.State.NOT_EXERCISED, B1Stats.Reason.ANDROID_TOUCH_DISPATCH_ONLY);
        historical.coverage(B1Stats.State.NOT_EXERCISED, B1Stats.Reason.HISTORICAL_TOUCH_SAMPLES_FORWARDED);
        ingress.coverage(B1Stats.State.NOT_EXERCISED, B1Stats.Reason.ANDROID_UPTIME_EVENT_CLOCK);
        queue.coverage(B1Stats.State.NOT_EXERCISED, B1Stats.Reason.PANEL_WRITER_QUEUE_ONLY);
        nextFrame.coverage(B1Stats.State.NOT_EXERCISED, FRAME_PROXY);
        for (int i = 0; i < candidates.length; i++) candidates[i] = new FrameCandidate();
    }

    // Called under the panel link's producer lock, immediately before the existing queue offer.
    // MotionEvent uses uptime since boot excluding suspend. Compare with uptimeMillis directly.
    // The existing wire timestamp is ns on API 34+ and converted from ms on older versions.
    synchronized long enqueue(Object owner, boolean connected, boolean move, boolean cancel,
                              boolean history, long eventNs, long receivedUptimeMs, long enqueuedUs) {
        if (closed) return 0;
        increment(eligible, B1Stats.Reason.ANDROID_TOUCH_DISPATCH_ONLY);
        if (cancel) increment(cancelled, B1Stats.Reason.ANDROID_TOUCH_DISPATCH_ONLY);
        if (history) increment(historical, B1Stats.Reason.HISTORICAL_TOUCH_SAMPLES_FORWARDED);
        queue.recordEligible();
        boolean eventStamped = receivedUptimeMs >= 0;
        if (eventStamped) ingress.recordEligible();
        if (move && !B1Stats.sampled(moveOrdinal++, B1Stats.INPUT_MOVE_SAMPLE_STRIDE)) return 0;
        expireFrames(enqueuedUs);
        increment(sampled, B1Stats.Reason.ANDROID_TOUCH_DISPATCH_ONLY);
        if (eventStamped) {
            if (eventNs <= 0 || eventNs / 1_000_000 > receivedUptimeMs) {
                ingress.recordDrop();  // input_clock_invalid
                if (ingress.count() == 0)
                    ingress.coverage(B1Stats.State.INCOMPLETE, B1Stats.Reason.ANDROID_UPTIME_EVENT_CLOCK);
            } else {
                // Both sides are floored to milliseconds because receipt is only exposed at that precision.
                duration(ingress, (receivedUptimeMs - eventNs / 1_000_000) * 1000,
                        B1Stats.Reason.ANDROID_UPTIME_EVENT_CLOCK);
            }
        }
        nextFrame.recordEligible();
        if (connected) trackFrame(owner, enqueuedUs);
        else dropFrame();
        if (connected) {
            for (Pending record : pending) {
                if (record.owner != null) continue;
                record.owner = owner;
                record.token = ++nextToken;
                record.enqueuedUs = enqueuedUs;
                return record.token;
            }
        }
        dropQueueRecord();
        return 0;
    }

    synchronized void dequeue(long token, long atUs) {
        if (closed) return;
        for (Pending record : pending) {
            if (record.owner == null || record.token != token) continue;
            record.clear();
            if (atUs < record.enqueuedUs) dropQueueRecord();
            else duration(queue, atUs - record.enqueuedUs, B1Stats.Reason.PANEL_WRITER_QUEUE_ONLY);
            return;
        }
    }

    synchronized void frameReceived(Object owner, long atUs) {
        frameReceived(owner, atUs, false);
    }

    // Full and dirty-strip receipts are equivalent next-frame evidence; the
    // type counts stay separate so coverage can be reported per frame type.
    synchronized void frameReceived(Object owner, long atUs, boolean dirty) {
        if (dirty) dirtyFramesReceived++; else fullFramesReceived++;
        if (closed || framesPending == 0) return;
        for (FrameCandidate candidate : candidates) {
            if (candidate.owner == null || atUs <= candidate.enqueuedUs) continue;
            if (atUs - candidate.enqueuedUs >= FRAME_EXPIRY_US) {
                expireFrame(candidate);
            } else if (candidate.owner == owner) {
                candidate.owner = null;
                framesPending--;
                nextFrame.recordDuration(atUs - candidate.enqueuedUs);
                nextFrame.recordObserved();
                nextFrame.coverage(B1Stats.State.ESTIMATED, FRAME_PROXY);
            }
        }
    }

    private void trackFrame(Object owner, long enqueuedUs) {
        for (FrameCandidate candidate : candidates) {
            if (candidate.owner != null) continue;
            candidate.owner = owner;
            candidate.enqueuedUs = enqueuedUs;
            framesPending++;
            return;
        }
        dropFrame();
        increment(dropped, B1Stats.Reason.ANDROID_TOUCH_DISPATCH_ONLY);
    }

    private void expireFrames(long nowUs) {
        if (framesPending == 0) return;
        for (FrameCandidate candidate : candidates) {
            if (candidate.owner != null && nowUs - candidate.enqueuedUs >= FRAME_EXPIRY_US) expireFrame(candidate);
        }
    }

    private void expireFrame(FrameCandidate candidate) {
        candidate.owner = null;
        framesPending--;
        if (expired < Long.MAX_VALUE) expired++;
        dropFrame();
    }

    private void dropFrame() {
        nextFrame.recordDrop();
        if (nextFrame.count() == 0) nextFrame.coverage(B1Stats.State.INCOMPLETE, FRAME_PROXY);
    }

    synchronized Response snapshotResponse() {
        return new Response(nextFrame.snapshot(), expired, historical.counter(),
                fullFramesReceived, dirtyFramesReceived);
    }

    static final class Response {
        final B1Stats.Metric inputToNextObservedFrameUs;
        final long unmatched, expired, coalesced, fullFramesReceived, dirtyFramesReceived;

        Response(B1Stats.Metric nextFrame, long expired, long coalesced,
                 long fullFramesReceived, long dirtyFramesReceived) {
            this.inputToNextObservedFrameUs = nextFrame;
            this.unmatched = nextFrame.eligible();  // No sampled input can be matched causally.
            this.expired = expired;
            this.coalesced = coalesced;
            this.fullFramesReceived = fullFramesReceived;
            this.dirtyFramesReceived = dirtyFramesReceived;
        }
    }

    synchronized void disconnect(Object owner, long atUs) {
        expireFrames(atUs);
        discardFrames(owner);
    }

    private void discardFrames(Object owner) {
        if (framesPending == 0) return;
        for (FrameCandidate candidate : candidates) {
            if (candidate.owner == null || (owner != null && candidate.owner != owner)) continue;
            candidate.owner = null;
            framesPending--;
            dropFrame();
        }
    }

    synchronized void discard(Object owner) {
        for (Pending record : pending) {
            if (record.owner != owner) continue;
            record.clear();
            dropQueueRecord();
        }
    }

    synchronized void close(long atUs) {
        closed = true;
        expireFrames(atUs);
        discardFrames(null);
        for (Pending record : pending) {
            if (record.owner == null) continue;
            record.clear();
            dropQueueRecord();
        }
    }

    private void dropQueueRecord() {
        queue.recordDrop();
        if (queue.count() == 0) queue.coverage(B1Stats.State.INCOMPLETE, B1Stats.Reason.PANEL_WRITER_QUEUE_ONLY);
        increment(dropped, B1Stats.Reason.ANDROID_TOUCH_DISPATCH_ONLY);
    }

    private static void increment(B1Stats.Metric metric, B1Stats.Reason reason) {
        metric.addCounter(1);
        metric.coverage(B1Stats.State.MEASURED, reason);
    }

    private static void duration(B1Stats.Metric metric, long us, B1Stats.Reason reason) {
        metric.recordDuration(us);
        metric.recordObserved();
        metric.coverage(B1Stats.State.SAMPLED, reason);
    }

    private static final class FrameCandidate {
        Object owner;
        long enqueuedUs;
    }

    private static final class Pending {
        Object owner;
        long token, enqueuedUs;

        void clear() { owner = null; }
    }
}
