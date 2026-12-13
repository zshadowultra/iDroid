// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Window;
import android.view.WindowManager;

/**
 * Pure-Android Liquid Glass surface renderer.
 *
 * Draws Apple-inspired translucent depth cards, specular top-rim catchlights, luminous active
 * pills, and floating refractive orbs with zero third-party dependencies. Uses AGSL
 * {@link RuntimeShader} refractive specular highlights on Android 13+ (API 33+) and window
 * backdrop blur on Android 12+ (API 31+), falling back cleanly to multi-layer vector glass on
 * older Android releases or GPUs that decline custom shaders.
 */
final class LiquidGlass {
    private LiquidGlass() { }

    static float dp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    /** Translucent dark glass card for Settings and Profiles sections. */
    static Drawable card(Context c, float radiusDp) {
        return new GlassDrawable(
                dp(c, radiusDp),
                c.getColor(R.color.liquid_card_top),
                c.getColor(R.color.liquid_card_bottom),
                c.getColor(R.color.liquid_rim_top),
                c.getColor(R.color.liquid_rim_bottom),
                0x1EFFFFFF,
                dp(c, 1.0f),
                false,
                true);
    }

    /** Elevated hero glass card with subtle emerald specular sheen (Refresh Rate / Hardware). */
    static Drawable heroCard(Context c, float radiusDp) {
        return new GlassDrawable(
                dp(c, radiusDp),
                c.getColor(R.color.liquid_hero_top),
                c.getColor(R.color.liquid_hero_bottom),
                c.getColor(R.color.liquid_hero_rim_top),
                c.getColor(R.color.liquid_rim_bottom),
                0x263DDC84,
                dp(c, 1.15f),
                false,
                true);
    }

    /** Segmented glass pill with crisp ripple feedback (emerald glass when active). */
    static Drawable pill(Context c, boolean active) {
        float r = dp(c, 22f);
        GlassDrawable base = active
                ? new GlassDrawable(r, 0xFF4BE892, 0xFF28B968, 0xCCFFFFFF, 0x5528B968,
                        0x44FFFFFF, dp(c, 1.1f), false, true)
                : new GlassDrawable(r, c.getColor(R.color.liquid_pill_top),
                        c.getColor(R.color.liquid_pill_bottom),
                        c.getColor(R.color.liquid_rim_top),
                        c.getColor(R.color.liquid_rim_bottom),
                        0x18FFFFFF, dp(c, 1.0f), false, true);
        return new RippleDrawable(ColorStateList.valueOf(active ? 0x44000000 : 0x33FFFFFF), base, null);
    }

    /** Circular Liquid Glass orb for floating Settings & QuickButton controls. */
    static Drawable orb(Context c, boolean accentRim) {
        return new GlassDrawable(
                dp(c, 24f),
                0xD6323A46,
                0xE413171E,
                accentRim ? 0xB83DDC84 : 0xAAFFFFFF,
                accentRim ? 0x383DDC84 : 0x26FFFFFF,
                0x36FFFFFF,
                dp(c, 1.25f),
                true,
                true);
    }

    /** Deep frosted Liquid Glass sheet for dialogs (GuestQuickActions, InstallHistory). */
    static Drawable sheet(Context c, float radiusDp) {
        return new GlassDrawable(
                dp(c, radiusDp),
                c.getColor(R.color.glass_top),
                c.getColor(R.color.glass_bottom),
                c.getColor(R.color.glass_line),
                0x24FFFFFF,
                0x26FFFFFF,
                dp(c, 1.15f),
                false,
                true);
    }

    /** Interactive Liquid Glass action tile inside floating quick-action sheets. */
    static Drawable tile(Context c, float radiusDp, boolean destructive) {
        float r = dp(c, radiusDp);
        GlassDrawable base = destructive
                ? new GlassDrawable(r, 0x7A7F444C, 0x70391D24, 0x77FF9D96, 0x26FF5E57,
                        0x26FF8A80, dp(c, 1.0f), false, true)
                : new GlassDrawable(r, 0x66929EAE, 0x5C25303F, 0x78FFFFFF, 0x22FFFFFF,
                        0x28FFFFFF, dp(c, 1.0f), false, true);
        return new RippleDrawable(ColorStateList.valueOf(0x48FFFFFF), base, null);
    }

    /** Enables real Android 12+ backdrop blur behind a translucent dialog window when supported. */
    static void applyWindowBlur(Window w, Context c, int radiusDp) {
        if (w == null || Build.VERSION.SDK_INT < 31) return;
        try {
            WindowManager wm = c != null ? c.getSystemService(WindowManager.class) : null;
            if (wm != null && !wm.isCrossWindowBlurEnabled()) return;
            w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            w.setBackgroundBlurRadius(Math.round(dp(c, radiusDp)));
        } catch (Throwable ignored) {
        }
    }

    /**
     * Multi-layer vector + optional AGSL specular Liquid Glass drawable.
     * Shaders are cached by quantized integer bounds so 120 Hz animations allocate zero shaders.
     */
    private static final class GlassDrawable extends Drawable {
        // AGSL shader: Fresnel refractive edge catchlight + top-left caustic lens + subtle frost grain.
        private static final String SPECULAR_AGSL =
                "uniform float2 uSize;\n"
                + "half4 main(float2 fragCoord) {\n"
                + "  float2 uv = fragCoord / max(uSize, float2(1.0));\n"
                + "  float topRim = smoothstep(0.38, 0.0, uv.y);\n"
                + "  float edgeDist = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));\n"
                + "  float fresnel = smoothstep(0.18, 0.0, edgeDist) * (0.45 + 0.55 * (1.0 - uv.y));\n"
                + "  float lens = smoothstep(0.85, 0.0, length((uv - float2(0.28, 0.06)) * float2(1.15, 2.2)));\n"
                + "  float grain = (fract(sin(dot(floor(fragCoord), float2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.012;\n"
                + "  float glint = clamp(topRim * 0.065 + fresnel * 0.085 + lens * 0.10 + grain, 0.0, 0.22);\n"
                + "  return half4(1.0, 1.0, 1.0, glint);\n"
                + "}\n";

        private final float cornerRadius;
        private final int topColor;
        private final int bottomColor;
        private final int rimTopColor;
        private final int rimBottomColor;
        private final int sheenColor;
        private final float strokeWidth;
        private final boolean oval;
        private final boolean useAgsl;

        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boundsF = new RectF();
        private final RectF rimF = new RectF();
        private int lastLeft = Integer.MIN_VALUE;
        private int lastTop = Integer.MIN_VALUE;
        private int lastW = -1;
        private int lastH = -1;
        private Object agslShader;  // RuntimeShader on API 33+, kept as Object for API 26 compatibility
        private boolean agslFailed;

        GlassDrawable(float cornerRadius, int topColor, int bottomColor,
                      int rimTopColor, int rimBottomColor, int sheenColor,
                      float strokeWidth, boolean oval, boolean useAgsl) {
            this.cornerRadius = cornerRadius;
            this.topColor = topColor;
            this.bottomColor = bottomColor;
            this.rimTopColor = rimTopColor;
            this.rimBottomColor = rimBottomColor;
            this.sheenColor = sheenColor;
            this.strokeWidth = strokeWidth;
            this.oval = oval;
            this.useAgsl = useAgsl;
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(strokeWidth);
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            boundsF.set(bounds);
            float half = strokeWidth * 0.5f;
            rimF.set(boundsF.left + half, boundsF.top + half, boundsF.right - half, boundsF.bottom - half);
            int bw = Math.max(1, bounds.width());
            int bh = Math.max(1, bounds.height());
            if (bounds.left == lastLeft && bounds.top == lastTop && bw == lastW && bh == lastH) {
                return;
            }
            lastLeft = bounds.left;
            lastTop = bounds.top;
            lastW = bw;
            lastH = bh;
            float w = (float) bw;
            float h = (float) bh;

            fillPaint.setShader(new LinearGradient(
                    boundsF.left, boundsF.top, boundsF.left, boundsF.bottom,
                    topColor, bottomColor, Shader.TileMode.CLAMP));
            rimPaint.setShader(new LinearGradient(
                    boundsF.left, boundsF.top, boundsF.left, boundsF.bottom,
                    rimTopColor, rimBottomColor, Shader.TileMode.CLAMP));

            boolean appliedAgsl = false;
            if (useAgsl && !agslFailed && Build.VERSION.SDK_INT >= 33) {
                appliedAgsl = updateAgslShader(w, h);
            }
            if (!appliedAgsl) {
                sheenPaint.setShader(new LinearGradient(
                        boundsF.left, boundsF.top, boundsF.left, boundsF.top + h * 0.45f,
                        sheenColor, 0x00FFFFFF, Shader.TileMode.CLAMP));
            }
        }

        @android.annotation.TargetApi(33)
        private boolean updateAgslShader(float w, float h) {
            try {
                RuntimeShader shader = (RuntimeShader) agslShader;
                if (shader == null) {
                    shader = new RuntimeShader(SPECULAR_AGSL);
                    agslShader = shader;
                }
                shader.setFloatUniform("uSize", w, h);
                sheenPaint.setShader(shader);
                return true;
            } catch (Throwable t) {
                agslFailed = true;
                agslShader = null;
                return false;
            }
        }

        @Override
        public void draw(Canvas canvas) {
            if (boundsF.isEmpty()) return;
            if (oval) {
                float cx = boundsF.centerX();
                float cy = boundsF.centerY();
                float r = Math.min(boundsF.width(), boundsF.height()) * 0.5f;
                canvas.drawCircle(cx, cy, r, fillPaint);
                canvas.drawCircle(cx, cy, r, sheenPaint);
                canvas.drawCircle(cx, cy, Math.max(0f, r - strokeWidth * 0.5f), rimPaint);
            } else {
                float r = Math.min(cornerRadius, Math.min(boundsF.width(), boundsF.height()) * 0.5f);
                canvas.drawRoundRect(boundsF, r, r, fillPaint);
                canvas.drawRoundRect(boundsF, r, r, sheenPaint);
                canvas.drawRoundRect(rimF, Math.max(0f, r - strokeWidth * 0.5f),
                        Math.max(0f, r - strokeWidth * 0.5f), rimPaint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            sheenPaint.setAlpha(alpha);
            rimPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            fillPaint.setColorFilter(colorFilter);
            sheenPaint.setColorFilter(colorFilter);
            rimPaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @SuppressWarnings("deprecation")
        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
