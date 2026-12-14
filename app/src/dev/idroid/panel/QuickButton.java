// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageButton;

/** Only the button takes touches. The rest of this layer lets them reach the panel. */
final class QuickButton extends FrameLayout {
    static final String ENABLED = "quick-actions-button";
    private static final String RIGHT = "quick-actions-right", HEIGHT = "quick-actions-height";
    private final SharedPreferences prefs;
    private final ImageButton button;
    private final int margin, slop;
    private boolean right, tracking, dragging;
    private float height, downX, downY;
    private int startX, startY, x, y;
    private VelocityTracker velocityTracker;

    QuickButton(Context context, SharedPreferences prefs, Drawable background, Runnable show, Runnable home) {
        super(context);
        this.prefs = prefs;
        right = prefs.getBoolean(RIGHT, true);
        height = prefs.getFloat(HEIGHT, .55f);
        float density = getResources().getDisplayMetrics().density;
        margin = Math.round(12 * density);
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        button = new ImageButton(context);
        button.setBackground(background);
        button.setElevation(Math.round(8 * density));
        button.setImageResource(R.drawable.nav_assist);
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setContentDescription(context.getString(R.string.nav_title));
        button.setOnClickListener(v -> show.run());
        button.setOnLongClickListener(v -> { home.run(); return true; });
        button.setOnTouchListener(this::touch);
        int size = Math.round(48 * density);
        addView(button, size, size);
    }

    void attach(ViewGroup parent) {
        // 和 iPad 缩放按钮一样，第一指所在的视图接收整组手势，防止第二指抢走触摸。
        parent.setMotionEventSplittingEnabled(false);
        setMotionEventSplittingEnabled(false);
        int fill = ViewGroup.LayoutParams.MATCH_PARENT;
        parent.addView(this, fill, fill);
    }

    @SuppressWarnings("deprecation")
    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        int l = insets.getStableInsetLeft(), t = insets.getStableInsetTop();
        int r = insets.getStableInsetRight(), b = insets.getStableInsetBottom();
        DisplayCutout cut = Build.VERSION.SDK_INT >= 28 ? insets.getDisplayCutout() : null;
        if (cut != null) {
            l = Math.max(l, cut.getSafeInsetLeft());
            t = Math.max(t, cut.getSafeInsetTop());
            r = Math.max(r, cut.getSafeInsetRight());
            b = Math.max(b, cut.getSafeInsetBottom());
        }
        if (Build.VERSION.SDK_INT >= 29) {
            l = Math.max(l, insets.getSystemGestureInsets().left);
            r = Math.max(r, insets.getSystemGestureInsets().right);
        }
        setPadding(l + margin, t + margin, r + margin, b + margin);
        return insets;
    }

    private int travelX() { return Math.max(0, getWidth() - getPaddingLeft() - getPaddingRight() - button.getMeasuredWidth()); }
    private int travelY() { return Math.max(0, getHeight() - getPaddingTop() - getPaddingBottom() - button.getMeasuredHeight()); }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int left = getPaddingLeft() + (dragging ? Math.min(x, travelX()) : right ? travelX() : 0);
        int top = getPaddingTop() + (dragging ? Math.min(y, travelY()) : Math.round(height * travelY()));
        button.layout(left, top, left + button.getMeasuredWidth(), top + button.getMeasuredHeight());
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible) requestApplyInsets();
        else {
            button.removeCallbacks(hold);
            tracking = dragging = false;
            recycleVelocity();
        }
    }

    private void recycleVelocity() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    private final Runnable hold = this::holdForHome;

    private void holdForHome() {
        if (!tracking || dragging || !isShown()) return;
        tracking = false;  // consume the release, even if the finger moves after the hold
        button.performLongClick();
    }

    @Override protected void onDetachedFromWindow() {
        button.removeCallbacks(hold);
        super.onDetachedFromWindow();
    }

    private boolean touch(View v, MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            SpringMotion.cancel(v, SpringMotion.Prop.TX);
            SpringMotion.cancel(v, SpringMotion.Prop.TY);
            v.setTranslationX(0f);
            v.setTranslationY(0f);
            SpringMotion.springTo(v, SpringMotion.Prop.SCALE, 0.93f, 0f,
                    SpringMotion.TACTILE_STIFFNESS, SpringMotion.TACTILE_DAMPING, null);
            v.removeCallbacks(hold);
            v.postDelayed(hold, ViewConfiguration.getLongPressTimeout());
            tracking = true;
            dragging = false;
            downX = event.getRawX();
            downY = event.getRawY();
            startX = v.getLeft() - getPaddingLeft();
            startY = v.getTop() - getPaddingTop();
            recycleVelocity();
            velocityTracker = VelocityTracker.obtain();
            velocityTracker.addMovement(event);
            return true;
        }
        if (!tracking) return true;
        if (velocityTracker != null) velocityTracker.addMovement(event);
        if (action != MotionEvent.ACTION_MOVE) v.removeCallbacks(hold);
        if (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP) {
            // A second finger or Android cancelling the gesture restores the last dock.
            tracking = dragging = false;
            recycleVelocity();
            SpringMotion.springTo(v, SpringMotion.Prop.SCALE, 1f, 0f,
                    SpringMotion.TACTILE_STIFFNESS, SpringMotion.TACTILE_DAMPING, null);
            requestLayout();
            return true;
        }
        float dx = event.getRawX() - downX, dy = event.getRawY() - downY;
        if (!dragging && dx * dx + dy * dy > slop * slop) {
            dragging = true;
            v.removeCallbacks(hold);
        }
        if (action == MotionEvent.ACTION_UP) tracking = false;
        if (!dragging) {
            if (!tracking) {
                recycleVelocity();
                SpringMotion.springTo(v, SpringMotion.Prop.SCALE, 1f, 0f,
                        SpringMotion.TACTILE_STIFFNESS, SpringMotion.TACTILE_DAMPING, null);
                v.performClick();
            }
            return true;
        }
        int txMax = travelX();
        int tyMax = travelY();
        x = Math.max(0, Math.min(txMax, startX + Math.round(dx)));
        y = Math.max(0, Math.min(tyMax, startY + Math.round(dy)));
        if (!tracking) {
            float vx = 0f;
            float vy = 0f;
            if (velocityTracker != null) {
                velocityTracker.computeCurrentVelocity(1000);
                vx = velocityTracker.getXVelocity();
                vy = velocityTracker.getYVelocity();
                recycleVelocity();
            }
            // Velocity-projected docking side feels like iOS AssistiveTouch / PiP snapping.
            int releasedX = x;
            int releasedY = y;
            float projectedX = releasedX + vx * 0.14f;
            float projectedY = Math.max(0f, Math.min(tyMax, releasedY + vy * 0.10f));
            dragging = false;
            if (txMax > 0) right = projectedX >= txMax / 2f;
            if (tyMax > 0) height = projectedY / tyMax;
            prefs.edit().putBoolean(RIGHT, right).putFloat(HEIGHT, height).apply();
            int dockedX = right ? txMax : 0;
            int dockedY = Math.round(height * tyMax);
            // Offset from the newly laid-out dock back to release point, then spring cleanly to 0.
            v.setTranslationX(releasedX - dockedX);
            v.setTranslationY(releasedY - dockedY);
            SpringMotion.springTo(v, SpringMotion.Prop.SCALE, 1f, 0f,
                    SpringMotion.TACTILE_STIFFNESS, SpringMotion.TACTILE_DAMPING, null);
            SpringMotion.springTo(v, SpringMotion.Prop.TX, 0f, vx,
                    SpringMotion.DOCK_STIFFNESS, SpringMotion.DOCK_DAMPING, null);
            SpringMotion.springTo(v, SpringMotion.Prop.TY, 0f, vy,
                    SpringMotion.DOCK_STIFFNESS, SpringMotion.DOCK_DAMPING, null);
        }
        requestLayout();
        return true;
    }
}
