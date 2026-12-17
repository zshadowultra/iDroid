// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.os.Build;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceView;

/**
 * The panel's pictures with no copy (app/jni/display.c, kernel/display_link.h): the buffers the
 * GPU drew them into, set on a layer over the panel's view. Where the device or the system
 * has none of it (no library, Android before 10), nothing here does anything and the panel
 * shows the frames the panel link brings.
 */
final class DisplayLink {
    // The native display presents one panel. A previous Activity can destroy its surface
    // after the replacement has attached (for example after installing an update).
    private static volatile PanelView owner;

    /** Whether this device has it. */
    static final boolean LOADED = load();

    private static boolean load() {
        try {
            System.loadLibrary("idroidpanel");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** The surface the layer lies on, or null when there is none. */
    static synchronized void surface(PanelView view, Surface surface) {
        surface(view, view, surface);
    }

    /**
     * The surface the layer lies on, drawn by target: the panel's own view, or another
     * SurfaceView that shows the panel elsewhere (an external display). The panel view stays
     * the owner either way; the layer's parent is the target's, so it lands on that display.
     */
    static synchronized void surface(PanelView view, SurfaceView target, Surface surface) {
        if (!LOADED || (surface == null && owner != view)) return;
        owner = surface == null ? null : view;
        try {
            // The canvas buffer can still be cropped to the cover screen after unfolding.
            // Parent the GPU layer to the target view alongside the canvas, not inside that crop.
            SurfaceControl parent = null;
            if (surface != null && target != null && Build.VERSION.SDK_INT >= 34) {
                try {
                    SurfaceControl sc = target.getSurfaceControl();
                    if (sc != null && sc.isValid()) parent = sc;
                } catch (RuntimeException ignored) { }
            }
            setSurface(surface, parent);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    /** The panel's rectangle on that surface, its quarter-turn rotation from portrait, and whether it is on. */
    static synchronized void panel(PanelView view, int left, int top, int width, int height,
                                   int quarterTurns, boolean on) {
        if (view != owner) return;
        try {
            setPanel(left, top, width, height, quarterTurns, on);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    /** How much the layer shows, from 0 (hidden: what is under it shows) to 1. */
    static synchronized void alpha(PanelView view, float alpha) {
        if (view != owner) return;
        try {
            setAlpha(alpha);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    /** Buffer transactions submitted to the layer, all told; skipped frames never count. */
    /** Hardware cursor overlay pixels (RGBA8888). */
    static synchronized void cursorImage(PanelView view, int width, int height, byte[] rgba) {
        if (LOADED && view == owner) setCursorImage(width, height, rgba);
    }

    /** Hardware cursor overlay rectangle in panel pixels and whether it shows. */
    static synchronized void cursorPos(
            PanelView view, int x, int y, int w, int h, int panelW, int panelH, boolean visible) {
        if (LOADED && view == owner) setCursorPos(x, y, w, h, panelW, panelH, visible);
    }

    /**
     * Whether a system listens at the panel link's Unix socket at path (Kernel.panelAnswers),
     * found without waiting. Only where the library is loaded.
     */
    static boolean listening(String path) {
        return LOADED && listeningNative(path);
    }

    /** How many frames the layer has been given, all told (0 where there is no layer). */
    static long frames() {
        if (!LOADED) return 0;
        try {
            return frameCount();
        } catch (UnsatisfiedLinkError ignored) {
            return 0;
        }
    }

    /**
     * The size of the picture the host's frames carry, as the last one said it: width in the
     * high half of the long, height in the low, 0 where none has come. Under hardware rendering
     * no frame reaches the panel's bitmap, so this is where its layout learns the panel's shape.
     */
    static long frameSize() {
        if (!LOADED) return 0;
        try {
            return frameSizeNative();
        } catch (UnsatisfiedLinkError ignored) {
            return 0;
        }
    }

    /** Whether the layer currently has a committed frame shown on SurfaceFlinger. */
    static synchronized boolean onScreen(PanelView view) {
        if (!LOADED || view != owner) return false;
        try {
            return onScreenNative();
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    /** The physical display's live presented refresh rate (bounded by its active mode), for ADPF targets. */
    static void displayRefreshRate(int displayId, float modeHz, float liveHz, boolean capped) {
        if (LOADED && (modeHz > 0f || liveHz > 0f)) setDisplayRefreshRate(displayId, modeHz, liveHz, capped);
    }

    /**
     * Called from the link's thread when the pictures' size is new (its first, or another);
     * the panel lays out again by it. The main thread's, where there is one to post to.
     */
    private static void onFrameSize() {
        PanelView view = owner;
        if (view != null) view.post(view::layoutByFrameSize);
    }

    /** Called when the layer's first frame transaction completes on SurfaceFlinger. */
    private static void onLayerShown() {
        PanelView view = owner;
        if (view != null) view.post(view::onLayerShown);
    }

    /** How many pictures a second the layer gets at most: what it asks the screen to refresh at. */
    static synchronized void frameRate(PanelView view, float hz) {
        if (view != owner) return;
        try {
            setFrameRate(hz);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    /** Push live ADPF, hardware AChoreographer VSync, and Liquid Glass scaling config into native display bridge. */
    static void configureTuning(boolean adpf, boolean vsync, int glassPermille, boolean adaptiveGlass) {
        if (!LOADED) return;
        try {
            nativeConfigureTuning(adpf, vsync, glassPermille, adaptiveGlass);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    /** Forward Android ComponentCallbacks2.onTrimMemory() pressure level to gpu-host. */
    static void reportTrimMemory(int level) {
        if (!LOADED) return;
        try {
            nativeReportTrimMemory(level);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    /** Current Android AThermalManager status (0=NONE, 1=LIGHT, 2=MODERATE, 3=SEVERE+). */
    static int thermalStatus() {
        if (!LOADED) return 0;
        try {
            return nativeThermalStatus();
        } catch (UnsatisfiedLinkError ignored) {
            return 0;
        }
    }

    /** Renewed as the finger moves. Only wait for a commit when the two clocks match. */
    static synchronized void drag(PanelView view, int guestHz) {
        if (view != owner || Build.VERSION.SDK_INT < 31) return;
        Display d = view.getDisplay();
        float hz = d == null ? 0 : d.getRefreshRate();
        try {
            setPacing(ScrollPacing.dragWaitNanos(guestHz, hz), ScrollPacing.STOPPED_MS * 1_000_000L, true);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    /** No end-of-scroll event on the link. Cover the fast part after a flick. */
    static synchronized void fling(PanelView view, boolean start) {
        if (view != owner || Build.VERSION.SDK_INT < 31) return;
        Display d = start ? view.getDisplay() : null;
        // Use the screen's rate at lift, not the guest's (which can be higher).
        long period = d == null ? 0 : Math.round(1e9 / Math.max(60, d.getRefreshRate()));
        try {
            setPacing(period, 1_250_000_000L, false);
        } catch (UnsatisfiedLinkError ignored) { }
    }

    private static native void setPacing(long periodNanos, long durationNanos, boolean drag);

    private static native void setSurface(Surface surface, SurfaceControl parent);

    private static native void setFrameRate(float hz);

    private static native void setAlpha(float alpha);

    /**
     * Frame delivery stages, cumulative for this process: received, eligible, skipped,
     * invalid, no-layer, submitted, committed, commit-observable (1/0). Null where the
     * native library is absent. Committed is not physical presentation.
     */
    static long[] frameAccounting() {
        if (!LOADED) return null;
        try {
            return frameAccountingNative();
        } catch (UnsatisfiedLinkError ignored) {
            return null;
        }
    }

    private static native long frameCount();

    private static native long[] frameAccountingNative();

    private static native long frameSizeNative();

    private static native boolean onScreenNative();

    private static native boolean listeningNative(String path);

    private static native void setPanel(int left, int top, int width, int height, int quarterTurns, boolean on);

    private static native void nativeConfigureTuning(boolean adpf, boolean vsync, int glassPermille, boolean adaptiveGlass);

    private static native void nativeReportTrimMemory(int level);

    private static native int nativeThermalStatus();
    private static native void setCursorImage(int width, int height, byte[] rgba);

    private static native void setCursorPos(
            int x, int y, int w, int h, int panelW, int panelH, boolean visible);

    private static native void setDisplayRefreshRate(int displayId, float modeHz, float liveHz, boolean capped);

    private DisplayLink() {}
}
