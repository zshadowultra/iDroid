// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.UUID;

final class InputTest {
    public static void main(String[] args) {
        B1Stats stats = B1Stats.create(new UUID(1, 2));
        B1Input input = new B1Input(stats);
        Object link = new Object(), unrelated = new Object();
        long down = input.enqueue(link, true, false, false, false, 10_200_000, 12, 12_500);
        input.dequeue(down, 12_800);
        input.frameReceived(unrelated, 13_000);
        input.frameReceived(link, 12_400);
        check(input.snapshotResponse().inputToNextObservedFrameUs.count() == 0);
        input.frameReceived(link, 13_300);
        B1Input.Response response = input.snapshotResponse();
        check(response.unmatched == 1 && response.inputToNextObservedFrameUs.totalUs() == 800);
        check(response.inputToNextObservedFrameUs.state() == B1Stats.State.ESTIMATED);
        check(response.inputToNextObservedFrameUs.percentile(50).lowerUs == 750);
        check(response.inputToNextObservedFrameUs.percentile(95).upperUs == 999);
        check(stats.metric(B1Stats.Id.INPUT_BRIDGE_QUEUE_US).totalUs() == 300);
        check(stats.metric(B1Stats.Id.INPUT_EVENT_TO_ANDROID_US).totalUs() == 2000);

        for (int i = 0; i <= 16; i++) {
            long token = input.enqueue(link, true, true, false, i < 16, 15_000_000, 14, 14_500);
            check((token != 0) == (i == 0 || i == 16));
            if (token != 0) input.dequeue(token, 14_400);
        }
        long cancel = input.enqueue(link, true, false, true, false, 14_000_000, 14, 14_500);
        check(cancel != 0);
        input.dequeue(cancel, 14_900);
        check(stats.inputClockInvalid() == 2);
        check(stats.metric(B1Stats.Id.INPUT_EVENTS_CANCELLED).counter() == 1);
        check(stats.metric(B1Stats.Id.INPUT_EVENTS_SAMPLED).counter() == 4);
        input.frameReceived(link, 5_014_500);
        response = input.snapshotResponse();
        check(response.expired == 3 && response.coalesced == 16 && response.unmatched == 4);
        check(response.inputToNextObservedFrameUs.count() == 1);
        check(response.fullFramesReceived == 4 && response.dirtyFramesReceived == 0);

        // A dirty-strip receipt is equivalent next-frame evidence, counted apart.
        B1Stats dirtyStats = B1Stats.create(new UUID(3, 4));
        B1Input dirtyInput = new B1Input(dirtyStats);
        check(dirtyInput.enqueue(link, true, false, false, false, 0, -1, 1_000) != 0);
        dirtyInput.frameReceived(link, 1_400, true);
        B1Input.Response dirtyResponse = dirtyInput.snapshotResponse();
        check(dirtyResponse.inputToNextObservedFrameUs.count() == 1
                && dirtyResponse.inputToNextObservedFrameUs.totalUs() == 400);
        check(dirtyResponse.fullFramesReceived == 0 && dirtyResponse.dirtyFramesReceived == 1);

        for (int i = 0; i < B1Stats.CORRELATION_CAPACITY; i++)
            check(input.enqueue(link, true, false, false, false, 0, -1, 5_015_000) != 0);
        check(input.enqueue(link, true, false, false, false, 0, -1, 5_015_000) == 0);
        input.disconnect(link, 5_015_100);
        input.discard(link);
        check(input.enqueue(link, true, false, false, false, 0, -1, 5_015_200) != 0);
        input.close(5_015_300);
        check(input.enqueue(link, true, false, false, false, 0, -1, 5_015_400) == 0);
        check(stats.metric(B1Stats.Id.INPUT_BRIDGE_QUEUE_US).dropped() == 260);
        for (B1Stats.InputUnavailable field : B1Stats.InputUnavailable.values())
            check(field.state() == B1Stats.State.UNAVAILABLE);
        check(B1Stats.InputUnavailable.INPUT_EVENT_TO_PRESENT_US.reason()
                == B1Stats.Reason.PHYSICAL_DISPLAY_UNOBSERVABLE);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }
}
