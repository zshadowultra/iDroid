// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** One launch's phase boundaries and Android-side cumulative counter cuts. Serialized by B1Session. */
final class B1Phases {
    static final long SUSTAINED_US = 600_000_000;
    private static final long MISSING = -1;
    final Interval startup = new Interval(), interaction = new Interval(), sustained = new Interval();
    private long launchUs = MISSING, lastUs, foregroundUs, backgroundUs, sustainedUs;
    private boolean foreground, ended;
    private Object gestureOwner;
    private int interactionFinger;

    void launch(long atUs, Counters counters) {
        launchUs = lastUs = atUs;
        startup.start(atUs, counters, "guest_child_started");
    }

    void readiness(long atUs, String source, Counters counters) {
        if (launchUs != MISSING && !ended && startup.end == null) startup.end(atUs, counters, source, true);
    }

    void foreground(boolean visible, long atUs, Counters counters) {
        advance(atUs, counters);
        if (foreground && !visible) interruptGesture(atUs, counters, "foreground_lost");
        foreground = visible;
    }

    void gesture(Object owner, int finger, boolean down, boolean cancelled, long atUs, Counters counters) {
        advance(atUs, counters);
        if (ended || !foreground || startup.end == null || !startup.complete) return;
        if (down && interaction.start == null) {
            interaction.start(atUs, counters, "connected_panel_primary_touch_down");
            sustained.start(atUs, counters, "connected_panel_primary_touch_down");
            gestureOwner = owner;
            interactionFinger = finger;
        } else if (!down && gestureOwner == owner && interactionFinger == finger) {
            interaction.end(atUs, counters, cancelled ? "panel_touch_cancelled" : "panel_touch_up", !cancelled);
            gestureOwner = null;
        }
    }

    void disconnected(Object owner, long atUs, Counters counters) {
        if (gestureOwner == owner) interruptGesture(atUs, counters, "panel_link_disconnected");
    }

    private void interruptGesture(long atUs, Counters counters, String reason) {
        if (gestureOwner == null) return;
        interaction.end(atUs, counters, reason, false);
        gestureOwner = null;
    }

    void advance(long atUs, Counters counters) {
        if (launchUs == MISSING || ended || atUs <= lastUs) return;
        long elapsed = atUs - lastUs;
        if (foreground) {
            foregroundUs += elapsed;
            if (sustained.start != null && sustained.end == null) {
                long remaining = SUSTAINED_US - sustainedUs;
                sustainedUs += Math.min(remaining, elapsed);
                if (elapsed >= remaining) sustained.end(lastUs + remaining, counters, "foreground_budget_reached", true);
            }
        } else {
            backgroundUs += elapsed;
        }
        lastUs = atUs;
    }

    void finish(long atUs, Counters counters, String reason) {
        advance(atUs, counters);
        ended = true;
        if (startup.start != null && startup.end == null) startup.end(atUs, counters, reason, false);
        if (sustained.start != null && sustained.end == null) sustained.end(atUs, counters, reason, false);
        interruptGesture(atUs, counters, reason);
    }

    boolean collecting() { return launchUs != MISSING && !ended && foreground && sustained.end == null; }
    long startupEndUs() { return startup.end == null ? Long.MAX_VALUE : startup.end.atUs; }
    long sustainedEndUs() { return sustained.end == null ? Long.MAX_VALUE : sustained.end.atUs; }
    long remainingUs() {
        return sustained.start == null || !collecting() ? Long.MAX_VALUE : SUSTAINED_US - sustainedUs;
    }
    long foregroundUs() { return foregroundUs; }
    long activeUs() { return sustainedUs; }
    long completedUs() { return sustained.complete ? sustainedUs : 0; }

    Snapshot snapshot(long atUs, Counters counters, Interval export, boolean warmObserved) {
        advance(atUs, counters);
        Cut now = new Cut(atUs, counters);
        return new Snapshot(startup.snapshot(now), interaction.snapshot(now), sustained.snapshot(now),
                export == null ? null : export.snapshot(now), foregroundUs, backgroundUs, sustainedUs,
                launchUs != MISSING, warmObserved);
    }

    static final class Counters {
        private static final B1Stats.Id[] IDS = {
                B1Stats.Id.ANIMATION_TICKS, B1Stats.Id.ANIMATION_WINDOWS,
                B1Stats.Id.ANIMATION_FRAMES_PRODUCED, B1Stats.Id.ANIMATION_FRAMES_SUBMITTED,
                B1Stats.Id.INPUT_EVENTS_ELIGIBLE, B1Stats.Id.INPUT_EVENTS_SAMPLED,
                B1Stats.Id.INPUT_EVENTS_COALESCED_OBSERVED, B1Stats.Id.INPUT_EVENTS_CANCELLED,
                B1Stats.Id.INPUT_CORRELATION_DROPPED,
        };
        static B1Stats.Id[] ids() { return IDS.clone(); }

        final long atUs;
        private final long[] totals = new long[IDS.length];
        private final B1Stats.State[] states = new B1Stats.State[IDS.length];
        Counters(long atUs, B1Stats stats) {
            this.atUs = atUs;
            for (int i = 0; i < IDS.length; i++) {
                B1Stats.Metric metric = stats.metric(IDS[i]);
                totals[i] = metric.counter();
                states[i] = metric.state();
            }
        }
        Long cumulative(B1Stats.Id id) {
            for (int i = 0; i < IDS.length; i++) {
                if (IDS[i] == id && states[i] != B1Stats.State.UNAVAILABLE) return totals[i];
            }
            return null;
        }
        Long deltaFrom(Counters start, B1Stats.Id id) {
            Long from = start.cumulative(id), to = cumulative(id);
            return from != null && to != null && from <= to && to < Long.MAX_VALUE ? to - from : null;
        }
    }

    static final class Cut {
        final long atUs;
        final Counters counters;
        Cut(long atUs, Counters counters) { this.atUs = atUs; this.counters = counters; }
    }

    static final class Interval {
        Cut start, end;
        String startSource, endSource;
        boolean complete;
        void start(long atUs, Counters counters, String source) {
            start = new Cut(atUs, counters);
            startSource = source;
        }
        void end(long atUs, Counters counters, String source, boolean completed) {
            end = new Cut(atUs, counters);
            endSource = source;
            complete = completed;
        }
        Window snapshot(Cut now) { return new Window(start, end, now, startSource, endSource, complete); }
    }

    static final class Window {
        final Cut start, end, observedThrough;
        final String startSource, endSource;
        final B1Stats.State state;
        Window(Cut start, Cut end, Cut now, String startSource, String endSource, boolean complete) {
            this.start = start;
            this.end = end;
            observedThrough = end == null ? now : end;
            this.startSource = startSource;
            this.endSource = endSource;
            state = start == null ? B1Stats.State.NOT_EXERCISED : !complete ? B1Stats.State.INCOMPLETE
                    : endSource.endsWith("_proxy") ? B1Stats.State.ESTIMATED : B1Stats.State.MEASURED;
        }
        Long intervalCount(B1Stats.Id id) {
            return start == null ? null : observedThrough.counters.deltaFrom(start.counters, id);
        }
    }

    static final class Snapshot {
        final Window startup, interaction, sustained, export;
        final long foregroundUs, backgroundUs, sustainedActiveUs;
        final Long sustainedBackgroundUs;
        final String warmAttachmentClassification;
        final String guestLaunchClassification;
        final String cacheLaunchClassification = "unknown";
        final String cacheLaunchReason = "guest_icon_cache_state_unobservable";
        final boolean warmLaunchComparisonAvailable = false;
        final String warmLaunchComparisonReason = "no_verified_warm_icon_population_window";
        final B1Stats.State populationState = B1Stats.State.UNAVAILABLE;
        final String populationReason = "guest_icon_population_start_and_completion_unobservable";
        final String nativeCounterCutReason = "no_native_counter_cut_at_android_phase_boundary";
        final String foregroundSource = "resumed_main_activity_excluding_picture_in_picture";
        Snapshot(Window startup, Window interaction, Window sustained, Window export,
                 long foregroundUs, long backgroundUs, long sustainedUs, boolean launched, boolean warmObserved) {
            this.startup = startup;
            this.interaction = interaction;
            this.sustained = sustained;
            this.export = export;
            this.foregroundUs = foregroundUs;
            this.backgroundUs = backgroundUs;
            sustainedActiveUs = sustainedUs;
            sustainedBackgroundUs = sustained.start == null ? null
                    : Math.max(0, sustained.observedThrough.atUs - sustained.start.atUs - sustainedUs);
            guestLaunchClassification = launched ? "confirmed_cold_guest_process" : "unknown";
            warmAttachmentClassification = warmObserved ? "confirmed_warm_guest_reattachment" : "unknown";
        }
    }
}
