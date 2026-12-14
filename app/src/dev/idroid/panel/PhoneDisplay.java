// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** The phone's logical size and the pixels drawn per point, fixed for one boot. */
final class PhoneDisplay {
    static final String PREFS = "phone-display", WIDTH = "points", SCALE = "scale";
    static final int AUTO = -1;
    static final int[] WIDTHS = {320, 346, 390, 460, 520};
    final int points, quality, scale, width, height;
    /** Whether quality came from a stored user choice rather than the device default. */
    final boolean storedQuality;

    PhoneDisplay(int requested, int quality) {
        this(requested, quality, false);
    }

    PhoneDisplay(int requested, int quality, boolean saving) {
        this(requested, quality, saving, true);
    }

    private PhoneDisplay(int requested, int quality, boolean saving, boolean storedQuality) {
        int valid = 390;
        for (int w : WIDTHS) if (w == requested) valid = w;
        points = valid;
        this.quality = quality == AUTO || quality == 2 ? quality : 3;
        scale = this.quality == AUTO ? (saving ? 2 : 3) : this.quality;
        width = points * scale;
        // Round in points first so both backing scales have the same layout and even pixels.
        height = 2 * Math.round(points * 422f / 390f) * scale;
        this.storedQuality = storedQuality;
    }

    /** The quality a fresh install boots with on this hardware class. */
    static int defaultQuality(boolean prefer2x) {
        return prefer2x ? 2 : 3;
    }

    /**
     * The one resolution selection Settings and Kernel share: a stored quality
     * always wins (no forced migration), otherwise the hardware default applies.
     * AUTO resolves against Battery Saver at boot. The result exposes the
     * effective points, scale and guest pixel dimensions either way.
     */
    static PhoneDisplay resolve(int points, Integer storedQuality, boolean prefer2x, boolean saving) {
        if (storedQuality != null) return new PhoneDisplay(points, storedQuality, saving, true);
        return new PhoneDisplay(points, defaultQuality(prefer2x), saving, false);
    }

    String spec() { return mode() + "@" + scale; }

    PhoneDisplay effective(java.util.List<String> args) {
        int i = args.lastIndexOf("--phone-display");
        if (i < 0 && quality == AUTO && args.contains("--panel")) return null;
        if (i < 0) return standard() ? null : this;
        if (i + 1 < args.size()) {
            for (int w : WIDTHS) for (int s = 2; s <= 3; s++) {
                PhoneDisplay candidate = new PhoneDisplay(w, s);
                if (candidate.spec().equals(args.get(i + 1))) return candidate;
            }
        }
        throw new IllegalArgumentException("Invalid --phone-display");
    }

    // MobileGestalt saves the scale from /chosen across boots, even when the panel
    // has changed. Drop just its generated cache before launchd starts any clients.
    static boolean refreshScale(java.io.File root, int previous, int scale) {
        if (previous == scale) return true;
        java.io.File cache = new java.io.File(root, "private/var/containers/Shared/SystemGroup/"
                + "systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist");
        return cache.delete() || !cache.exists();
    }

    boolean standard() { return points == 390 && scale == 3; }
    String mode() { return width + "x" + height; }
}
