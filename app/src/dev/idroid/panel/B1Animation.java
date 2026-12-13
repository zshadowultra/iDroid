// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import static dev.idroid.panel.B1Stats.Id.*;
import static dev.idroid.panel.B1Stats.Reason.*;
import static dev.idroid.panel.B1Stats.State.*;

/** Counts Android boot animation events in the same clock domain as its uptime state. */
final class B1Animation {
    private B1Animation() {}

    static void initialize(B1Stats stats) {
        for (B1Stats.Id id : new B1Stats.Id[] { ANIMATION_WINDOWS, ANIMATION_ACTIVE,
                ANIMATION_TICKS, ANIMATION_FRAMES_PRODUCED, ANIMATION_REFRESH_MILLIHZ }) {
            stats.metric(id).coverage(INCOMPLETE, ANDROID_BOOT_ANIMATION_ONLY);
        }
        stats.metric(ANIMATION_FRAMES_SUBMITTED).coverage(INCOMPLETE, CANVAS_POST_ONLY);
        stats.metric(ANIMATION_FRAMES_DISPLAYED).coverage(UNAVAILABLE, PHYSICAL_DISPLAY_UNOBSERVABLE);
        for (B1Stats.Id id : new B1Stats.Id[] { ANIMATION_FRAMES_COMPLETED, ANIMATION_FRAMES_REPLACED,
                ANIMATION_UNMATCHED }) {
            stats.metric(id).coverage(UNAVAILABLE, ANIMATION_CORRELATION_UNAVAILABLE);
        }
        stats.metric(ANIMATION_FRAMES_DROPPED_EXPLICIT).coverage(INCOMPLETE, CANVAS_POST_FAILED);
        stats.metric(GUEST_ANIMATION).coverage(UNAVAILABLE, GUEST_ANIMATION_UNOBSERVABLE);
    }

    static void observeWindow(B1Stats stats) {
        stats.metric(ANIMATION_TICKS).coverage(MEASURED, ANDROID_BOOT_ANIMATION_ONLY);
        stats.metric(ANIMATION_FRAMES_PRODUCED).coverage(MEASURED, ANDROID_BOOT_ANIMATION_ONLY);
        stats.metric(ANIMATION_FRAMES_SUBMITTED).coverage(MEASURED, CANVAS_POST_ONLY);
        stats.metric(ANIMATION_FRAMES_DROPPED_EXPLICIT).coverage(MEASURED, CANVAS_POST_FAILED);
    }

    static void record(B1Stats stats, B1Stats.Id id, long increment, B1Stats.Reason reason) {
        B1Stats.Metric metric = stats.metric(id);
        metric.addCounter(increment);
        metric.recordEligible();
        metric.recordObserved();
        metric.coverage(MEASURED, reason);
    }

    static Double rate(B1Stats stats, B1Stats.Id id) {
        B1Stats.Metric active = stats.metric(ANIMATION_ACTIVE);
        B1Stats.Metric count = stats.metric(id);
        if (active.state() != MEASURED || active.counter() == 0 || active.saturated() != 0
                || count.state() != MEASURED || count.saturated() != 0) return null;
        return count.counter() * 1_000_000.0 / active.counter();
    }

    // A difference is meaningful only within a population with verified cross-stage coverage.
    static Long difference(B1Stats stats, B1Stats.Id upstream, B1Stats.Id downstream, boolean correlated) {
        B1Stats.Metric from = stats.metric(upstream);
        B1Stats.Metric to = stats.metric(downstream);
        if (!correlated || from.state() != MEASURED || to.state() != MEASURED
                || from.saturated() != 0 || to.saturated() != 0 || to.counter() > from.counter()) return null;
        return from.counter() - to.counter();
    }
}
