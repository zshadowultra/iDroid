// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.UUID;

/** One app-private backing file per launch. Only a separated copy reaches the report reader. */
final class B1NativeMetrics {
    private static final String PREFIX = "session-";
    private static boolean swept;
    private final File file;
    private final UUID session;
    private final String unavailable;

    private B1NativeMetrics(File file, UUID session, String unavailable) {
        this.file = file;
        this.session = session;
        this.unavailable = unavailable;
    }

    static synchronized B1NativeMetrics open(Context context, UUID session) {
        if (!DisplayLink.LOADED) return new B1NativeMetrics(null, session, "native_bridge_unavailable");
        try {
            File dir = new File(context.getFilesDir(), "b1p-metrics");
            if (!dir.isDirectory() && !dir.mkdir())
                return new B1NativeMetrics(null, session, "metrics_directory_unavailable");
            if (!swept) {
                File[] old = dir.listFiles((parent, name) -> name.startsWith(PREFIX));
                if (old != null) for (File entry : old) entry.delete();
                swept = true;
            }
            File file = new File(dir, PREFIX + session);
            if (create(file.getPath(), session.getMostSignificantBits(), session.getLeastSignificantBits()))
                return new B1NativeMetrics(file, session, null);
            return new B1NativeMetrics(null, session, "metrics_creation_failed");
        } catch (RuntimeException | UnsatisfiedLinkError ignored) {
            return new B1NativeMetrics(null, session, "metrics_initialization_failed");
        }
    }

    void exportEnvironment(Map<String, String> env) {
        if (file == null) return;
        env.put("IDROID_B1P_PATH", file.getPath());
        env.put("IDROID_B1P_SESSION", session.toString().replace("-", ""));
    }

    void discard() {
        if (file == null) return;
        try { file.delete(); } catch (RuntimeException ignored) { }
    }

    static final class Result {
        final B1Stats stats;
        final B1Stats.State state;
        final String reason;

        Result(B1Stats stats, B1Stats.State state, String reason) {
            this.stats = stats;
            this.state = state;
            this.reason = reason;
        }
    }

    Result snapshot() {
        if (file == null) return new Result(null, B1Stats.State.UNAVAILABLE, unavailable);
        byte[] bytes = new byte[B1Stats.SNAPSHOT_BYTES];
        try {
            int result = copy(bytes, false);
            if (result > 0) {
                B1Stats stats = B1Stats.read(ByteBuffer.wrap(bytes), session);
                if (stats.snapshotState() == B1Stats.State.MEASURED)
                    return new Result(stats, B1Stats.State.MEASURED, "stable_per_metric");
            }
            if (result == -2) return new Result(null, B1Stats.State.INCOMPLETE, "guest_runtime_attach_unobserved");
            if (result == -1) return new Result(null, B1Stats.State.INCOMPLETE, "concurrent_or_interrupted_publication");
            return new Result(null, B1Stats.State.UNAVAILABLE, "invalid_or_missing_metrics_mapping");
        } catch (RuntimeException | UnsatisfiedLinkError ignored) {
            return new Result(null, B1Stats.State.UNAVAILABLE, "metrics_snapshot_failed");
        }
    }

    ByteBuffer inventory() {
        if (file == null) return null;
        byte[] bytes = new byte[512 * 24];
        try {
            return copy(bytes, true) > 0
                    ? ByteBuffer.wrap(bytes).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN) : null;
        } catch (RuntimeException | UnsatisfiedLinkError ignored) {
            return null;
        }
    }

    // Serialize the native copy buffers. JNI does not hold a Java lock in any producer.
    private int copy(byte[] bytes, boolean inventory) {
        synchronized (B1NativeMetrics.class) {
            return read(file.getPath(), session.getMostSignificantBits(), session.getLeastSignificantBits(), bytes, inventory);
        }
    }

    private static native boolean create(String path, long msb, long lsb);
    private static native int read(String path, long msb, long lsb, byte[] bytes, boolean inventory);
}
