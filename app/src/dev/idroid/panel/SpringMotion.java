// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.animation.ValueAnimator;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

import java.util.WeakHashMap;

/**
 * Zero-dependency, Choreographer-locked damped harmonic spring solver tuned for 60–120 Hz
 * displays. Sub-steps integration at <= 4 ms so spring trajectories stay smooth and
 * unconditionally stable across refresh-rate switches (60 / 90 / 120 Hz) and frame drops.
 *
 * Respects Android's reduced-motion setting ({@link ValueAnimator#areAnimatorsEnabled()}):
 * when animators are disabled, springs settle immediately to their target values.
 */
final class SpringMotion {
    static final float TACTILE_STIFFNESS = 680f;
    static final float TACTILE_DAMPING = 0.78f;

    static final float SHEET_STIFFNESS = 420f;
    static final float SHEET_DAMPING = 0.84f;

    static final float DOCK_STIFFNESS = 460f;
    static final float DOCK_DAMPING = 0.76f;

    static final float PAGE_STIFFNESS = 500f;
    static final float PAGE_DAMPING = 0.90f;

    private static final float MAX_STEP_SEC = 0.004f;
    private static final float MAX_FRAME_SEC = 0.050f;
    private static final float EPS_POS = 0.0015f;
    private static final float EPS_VEL = 0.015f;

    enum Prop {
        SCALE,
        ALPHA,
        TX,
        TY
    }

    private static final WeakHashMap<View, ActiveSprings> ACTIVE = new WeakHashMap<>();

    private SpringMotion() { }

    private static final class ActiveSprings {
        final SpringRunner[] byProp = new SpringRunner[Prop.values().length];
    }

    private static ActiveSprings holder(View v) {
        ActiveSprings h = ACTIVE.get(v);
        if (h == null) {
            h = new ActiveSprings();
            ACTIVE.put(v, h);
        }
        return h;
    }

    private static boolean animatorsEnabled() {
        try {
            return ValueAnimator.areAnimatorsEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static float readProp(View v, Prop p) {
        switch (p) {
            case SCALE: return v.getScaleX();
            case ALPHA: return v.getAlpha();
            case TX: return v.getTranslationX();
            case TY: return v.getTranslationY();
            default: return 0f;
        }
    }

    private static void writeProp(View v, Prop p, float value) {
        switch (p) {
            case SCALE:
                v.setScaleX(value);
                v.setScaleY(value);
                break;
            case ALPHA:
                v.setAlpha(Math.max(0f, Math.min(1f, value)));
                break;
            case TX:
                v.setTranslationX(value);
                break;
            case TY:
                v.setTranslationY(value);
                break;
        }
    }

    static void cancel(View v, Prop prop) {
        if (v == null || Looper.myLooper() != Looper.getMainLooper()) return;
        ActiveSprings h = ACTIVE.get(v);
        if (h == null) return;
        SpringRunner r = h.byProp[prop.ordinal()];
        if (r != null) {
            r.stop();
            h.byProp[prop.ordinal()] = null;
        }
    }

    static void springTo(View v, Prop prop, float target, float initialVelocity,
                         float stiffness, float dampingRatio, Runnable onEnd) {
        if (v == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            v.post(() -> springTo(v, prop, target, initialVelocity, stiffness, dampingRatio, onEnd));
            return;
        }
        ActiveSprings h = holder(v);
        SpringRunner prev = h.byProp[prop.ordinal()];
        float carryVel = initialVelocity;
        if (prev != null) {
            if (initialVelocity == 0f) carryVel = prev.velocity;
            prev.stop();
            h.byProp[prop.ordinal()] = null;
        }
        if (!animatorsEnabled()) {
            writeProp(v, prop, target);
            if (onEnd != null) onEnd.run();
            return;
        }
        float start = readProp(v, prop);
        float tolPos = (prop == Prop.TX || prop == Prop.TY) ? 0.35f : EPS_POS;
        float tolVel = (prop == Prop.TX || prop == Prop.TY) ? 2.5f : EPS_VEL;
        if (Math.abs(target - start) <= tolPos && Math.abs(carryVel) <= tolVel) {
            writeProp(v, prop, target);
            if (onEnd != null) onEnd.run();
            return;
        }
        SpringRunner runner = new SpringRunner(v, prop, start, target, carryVel,
                stiffness, dampingRatio, tolPos, tolVel, onEnd);
        h.byProp[prop.ordinal()] = runner;
        runner.start();
    }

    /**
     * Attaches an Apple-like tactile press scale spring ({@code 0.972f} on press,
     * springing back to {@code 1.0f} on release) without consuming touch events.
     */
    static void attachPressScale(View v) {
        if (v == null) return;
        v.setOnTouchListener((view, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                springTo(view, Prop.SCALE, 0.972f, 0f, TACTILE_STIFFNESS, TACTILE_DAMPING, null);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                springTo(view, Prop.SCALE, 1.0f, 0f, TACTILE_STIFFNESS, TACTILE_DAMPING, null);
            }
            return false;
        });
    }

    /** Subtle scale + opacity spring reveal for floating Liquid Glass sheets and dialogs. */
    static void springPopIn(View v) {
        if (v == null) return;
        if (!animatorsEnabled()) {
            v.setAlpha(1f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            return;
        }
        v.setAlpha(0f);
        v.setScaleX(0.92f);
        v.setScaleY(0.92f);
        springTo(v, Prop.ALPHA, 1f, 0f, SHEET_STIFFNESS, 0.95f, null);
        springTo(v, Prop.SCALE, 1f, 0f, SHEET_STIFFNESS, SHEET_DAMPING, null);
    }

    /** Horizontal spring glide + fade for Settings sub-page transitions. */
    static void animatePageTransition(View container, boolean forward) {
        if (container == null) return;
        if (!animatorsEnabled()) {
            container.setTranslationX(0f);
            container.setAlpha(1f);
            return;
        }
        float offsetPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 22f,
                container.getResources().getDisplayMetrics());
        container.setTranslationX(forward ? offsetPx : -offsetPx);
        container.setAlpha(0.15f);
        springTo(container, Prop.TX, 0f, 0f, PAGE_STIFFNESS, PAGE_DAMPING, null);
        springTo(container, Prop.ALPHA, 1f, 0f, PAGE_STIFFNESS, 0.96f, null);
    }

    /** Spring show/hide transition for floating glass pills/buttons. */
    static void springOverlayVisibility(View v, boolean show, float shownAlpha, boolean animate) {
        if (v == null) return;
        if (show) {
            v.setVisibility(View.VISIBLE);
            if (animate && animatorsEnabled()) {
                springTo(v, Prop.ALPHA, shownAlpha, 0f, SHEET_STIFFNESS, 0.95f, null);
                springTo(v, Prop.SCALE, 1f, 0f, SHEET_STIFFNESS, TACTILE_DAMPING, null);
            } else {
                cancel(v, Prop.ALPHA);
                cancel(v, Prop.SCALE);
                v.setAlpha(shownAlpha);
                v.setScaleX(1f);
                v.setScaleY(1f);
            }
        } else {
            if (animate && animatorsEnabled() && v.getVisibility() == View.VISIBLE) {
                springTo(v, Prop.SCALE, 0.84f, 0f, TACTILE_STIFFNESS, 0.92f, null);
                springTo(v, Prop.ALPHA, 0f, 0f, TACTILE_STIFFNESS, 0.96f,
                        () -> v.setVisibility(View.GONE));
            } else {
                cancel(v, Prop.ALPHA);
                cancel(v, Prop.SCALE);
                v.setAlpha(0f);
                v.setScaleX(0.84f);
                v.setScaleY(0.84f);
                v.setVisibility(View.GONE);
            }
        }
    }

    private static final class SpringRunner implements Choreographer.FrameCallback {
        private final View view;
        private final Prop prop;
        private final float target;
        private final float stiffness;
        private final float damping;
        private final float tolPos;
        private final float tolVel;
        private final Runnable onEnd;
        private float value;
        private float velocity;
        private long lastFrameNs;
        private boolean running;

        SpringRunner(View view, Prop prop, float start, float target, float initialVelocity,
                     float stiffness, float dampingRatio, float tolPos, float tolVel, Runnable onEnd) {
            this.view = view;
            this.prop = prop;
            this.value = start;
            this.target = target;
            this.velocity = initialVelocity;
            this.stiffness = Math.max(20f, stiffness);
            this.damping = 2f * Math.max(0.2f, dampingRatio) * (float) Math.sqrt(this.stiffness);
            this.tolPos = tolPos;
            this.tolVel = tolVel;
            this.onEnd = onEnd;
        }

        void start() {
            running = true;
            lastFrameNs = 0L;
            Choreographer.getInstance().postFrameCallback(this);
        }

        void stop() {
            if (!running) return;
            running = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) return;
            if (!view.isAttachedToWindow()) {
                finish(false);
                return;
            }
            float dt = lastFrameNs == 0L ? (1f / 120f) : (frameTimeNanos - lastFrameNs) * 1e-9f;
            lastFrameNs = frameTimeNanos;
            if (dt < 0.0005f) dt = 1f / 120f;
            if (dt > MAX_FRAME_SEC) dt = MAX_FRAME_SEC;

            // Sub-step semi-implicit Euler so 60 Hz, 90 Hz, and 120 Hz follow identical trajectories.
            float remaining = dt;
            while (remaining > 0f) {
                float step = Math.min(remaining, MAX_STEP_SEC);
                float disp = value - target;
                float accel = -stiffness * disp - damping * velocity;
                velocity += accel * step;
                value += velocity * step;
                remaining -= step;
            }

            if (Math.abs(value - target) <= tolPos && Math.abs(velocity) <= tolVel) {
                value = target;
                velocity = 0f;
                writeProp(view, prop, value);
                finish(true);
                return;
            }

            writeProp(view, prop, value);
            Choreographer.getInstance().postFrameCallback(this);
        }

        private void finish(boolean fireCallback) {
            running = false;
            ActiveSprings h = ACTIVE.get(view);
            if (h != null && h.byProp[prop.ordinal()] == this) {
                h.byProp[prop.ordinal()] = null;
            }
            if (fireCallback && onEnd != null) {
                onEnd.run();
            }
        }
    }
}
