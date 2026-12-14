// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * App-private, bounded persistence for the latest and previous diagnostic summaries, so the
 * evidence survives a cancelled share sheet, a failed ZIP, and the next boot (plan 4.7).
 * Nothing here touches public storage: a summary leaves the app only through an explicit
 * copy, save-document, or share action in SettingsActivity.
 *
 * Layout under the guest home (files/):
 *   diagnostics/latest-summary.txt     the most recent completed summary
 *   diagnostics/previous-summary.txt   the summary it replaced
 *   diagnostics/last-collection-error.txt  stage + message of the last failed collection
 *
 * Writes are atomic: content goes to a sibling temp file, is fsynced, then renamed over the
 * target, so a crash mid-write leaves the old summary readable instead of a torn one.
 */
final class DiagnosticsStore {
    static final String DIR = "diagnostics";
    static final String LATEST = "latest-summary.txt";
    static final String PREVIOUS = "previous-summary.txt";
    static final String LAST_ERROR = "last-collection-error.txt";
    /** B1Report caps its summary at 64 KiB; allow headroom for a header, never unbounded. */
    static final int MAX_SUMMARY_BYTES = 256 << 10;
    static final int MAX_ERROR_BYTES = 4 << 10;

    private static final Object LOCK = new Object();

    private DiagnosticsStore() {}

    static File dir(File home) { return new File(home, DIR); }
    static File latestFile(File home) { return new File(dir(home), LATEST); }
    static File previousFile(File home) { return new File(dir(home), PREVIOUS); }
    static File errorFile(File home) { return new File(dir(home), LAST_ERROR); }

    /**
     * Rotates the current latest summary into previous, then atomically installs the new one.
     * The old latest stays in place until the new content is fully written and fsynced.
     */
    static void persistSummary(File home, String summary) throws IOException {
        if (home == null || summary == null) throw new IOException("no summary to persist");
        synchronized (LOCK) {
            File dir = dir(home);
            ensureDir(dir);
            File latest = latestFile(home);
            if (latest.isFile()) {
                String old = readBounded(latest, MAX_SUMMARY_BYTES);
                if (old != null && !old.isEmpty()) writeAtomic(previousFile(home), bounded(old, MAX_SUMMARY_BYTES));
            }
            writeAtomic(latest, bounded(summary, MAX_SUMMARY_BYTES));
        }
    }

    /** Latest summary, falling back to previous if a crash landed between rotation steps. */
    static String readLatest(File home) {
        if (home == null) return null;
        synchronized (LOCK) {
            String latest = readBounded(latestFile(home), MAX_SUMMARY_BYTES);
            if (latest != null && !latest.isEmpty()) return latest;
            String previous = readBounded(previousFile(home), MAX_SUMMARY_BYTES);
            return previous == null || previous.isEmpty() ? null : previous;
        }
    }

    static String readPrevious(File home) {
        if (home == null) return null;
        synchronized (LOCK) {
            String previous = readBounded(previousFile(home), MAX_SUMMARY_BYTES);
            return previous == null || previous.isEmpty() ? null : previous;
        }
    }

    /** Records which collection stage failed; shown in Settings until a collection succeeds. */
    static void recordError(File home, String stage, String message) {
        if (home == null) return;
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
        String text = "stage=" + clean(stage) + "\nat=" + stamp + "\nerror=" + clean(message) + "\n";
        synchronized (LOCK) {
            try {
                ensureDir(dir(home));
                writeAtomic(errorFile(home), bounded(text, MAX_ERROR_BYTES));
            } catch (IOException ignored) {
                // The error record is best-effort; the original failure is already reported.
            }
        }
    }

    static String readError(File home) {
        if (home == null) return null;
        synchronized (LOCK) {
            String error = readBounded(errorFile(home), MAX_ERROR_BYTES);
            return error == null || error.trim().isEmpty() ? null : error.trim();
        }
    }

    static void clearError(File home) {
        if (home == null) return;
        synchronized (LOCK) {
            File f = errorFile(home);
            if (f.isFile()) f.delete();
        }
    }

    private static String clean(String value) {
        if (value == null) return "unknown";
        String oneLine = value.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.isEmpty() ? "unknown" : oneLine;
    }

    /** Truncates on a UTF-8 boundary with an explicit marker instead of silently clipping. */
    static String bounded(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return text;
        String marker = "\n[truncated: " + bytes.length + " bytes exceeded " + maxBytes + "]\n";
        int keep = Math.max(0, maxBytes - marker.getBytes(StandardCharsets.UTF_8).length);
        while (keep > 0 && (bytes[keep] & 0xC0) == 0x80) keep--;  // not mid-code-point
        return new String(bytes, 0, keep, StandardCharsets.UTF_8) + marker;
    }

    private static void ensureDir(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IOException("cannot create " + dir);
    }

    private static void writeAtomic(File target, String text) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IOException("cannot replace " + target.getName());
        }
    }

    /** Whole file when it fits, otherwise its head; null when absent or unreadable. */
    private static String readBounded(File f, int maxBytes) {
        if (!f.isFile()) return null;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            int len = (int) Math.min(r.length(), maxBytes);
            byte[] buf = new byte[len];
            r.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
