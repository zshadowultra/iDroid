package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * This project's own files for iOS's side that the package carries as assets and puts into
 * the root at every boot, so that they are always of the package's build: the speaker's
 * driver (guest/audio, scripts/build-audio.sh), which scripts/install-audio.sh puts there
 * from a computer, and the app installer's daemon (guest/installer, scripts/build-installer.sh;
 * scripts/install-installer.sh), with its launchd job.
 */
final class GuestFiles {
    private static final String TAG = "iDroid";

    private GuestFiles() { }

    static void install(Context c, File root) {
        File audioDst = new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver");
        File installerDst = new File(root, "usr/libexec/idroid-installd");
        if (isApkAssetStampValid(c, "guest_files", audioDst, installerDst)) {
            return;
        }
        copy(c, "assets/audio/iDroidAudio.driver/", audioDst);
        if (copy(c, "assets/installer/", new File(root, "usr/libexec")) > 0) installerJob(c, root);
        writeApkAssetStamp(c, "guest_files");
    }

    private static File assetStampFile(Context c) {
        return new File(Kernel.home(c), "gpu/.asset-stamp.json");
    }

    private static String currentApkSignature(Context c) {
        try {
            String src = c.getApplicationInfo().sourceDir;
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            long ver = android.os.Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return src + "|" + pi.lastUpdateTime + "|" + ver;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Returns true when the APK signature matches the stored stamp and all required extracted targets exist. */
    static boolean isApkAssetStampValid(Context c, String key, File... requiredOutputs) {
        String sig = currentApkSignature(c);
        if (sig.isEmpty()) return false;
        for (File f : requiredOutputs) {
            if (f == null || !f.exists()) return false;
        }
        File stamp = assetStampFile(c);
        if (!stamp.isFile() || stamp.length() == 0 || stamp.length() > 16384) return false;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(
                    new String(readAll(stamp), java.nio.charset.StandardCharsets.UTF_8));
            return sig.equals(obj.optString(key, ""));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Atomically records the current APK signature under `key` in gpu/.asset-stamp.json. */
    static synchronized void writeApkAssetStamp(Context c, String key) {
        String sig = currentApkSignature(c);
        if (sig.isEmpty()) return;
        File stamp = assetStampFile(c);
        File parent = stamp.getParentFile();
        if (parent != null) parent.mkdirs();
        org.json.JSONObject obj = new org.json.JSONObject();
        if (stamp.isFile() && stamp.length() > 0 && stamp.length() <= 16384) {
            try {
                obj = new org.json.JSONObject(new String(readAll(stamp), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }
        try {
            obj.put(key, sig);
            File tmp = new File(stamp.getPath() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(obj.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmp.renameTo(stamp)) tmp.delete();
        } catch (Throwable ignored) {
        }
    }

    static long clearBootStamps(Context c) {
        File stamp = assetStampFile(c);
        long freed = stamp.isFile() ? stamp.length() : 0L;
        if (stamp.exists()) stamp.delete();
        return freed;
    }

    /**
     * The installer daemon's job in launchd's job cache, where it is not (`fwprep job`, the
     * one place that writes the cache: a firmware install makes it again from the firmware's).
     */
    private static void installerJob(Context c, File root) {
        File cache = new File(root, "System/Library/xpc/launchd.plist");
        try {
            // A binary plist keeps its strings as they are: the label is in it once the job is.
            byte[] all = readAll(cache);
            if (new String(all, java.nio.charset.StandardCharsets.ISO_8859_1).contains("dev.idroid.installd")) return;
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            if (!fwprep.exists()) {
                Log.w(TAG, "no fwprep in this build: no app installer");
                return;
            }
            Process p = new ProcessBuilder(fwprep.getPath(), "job", "-root", root.getPath())
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-job.log"))
                    .start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep job failed (files/fwprep-job.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot add the installer's job", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Keeps launchd.plist synchronized with the user's 8 GB Low-RAM and Tier-0.5 Minimal
     * Services toggles by checking `.launchd.pruned` and invoking
     * `fwprep job -apply-profile [-low-ram] [-minimal-services]`.
     */
    static void syncLaunchdProfile(Context c, File root, boolean lowRam, boolean minimalServices) {
        File stamp = new File(root, "System/Library/xpc/.launchd.pruned");
        final String want;
        if (lowRam && minimalServices) want = "p1-2-v6-lowram-min\n";
        else if (lowRam) want = "p1-2-v6-lowram\n";
        else if (minimalServices) want = "p1-2-v6-std-min\n";
        else want = "p1-2-v6-std\n";
        try {
            if (stamp.exists()) {
                String have = new String(readAll(stamp), java.nio.charset.StandardCharsets.UTF_8);
                if (want.equals(have)) return;
            }
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            if (!fwprep.exists()) return;
            java.util.List<String> cmd = new java.util.ArrayList<>();
            cmd.add(fwprep.getPath());
            cmd.add("job");
            cmd.add("-root");
            cmd.add(root.getPath());
            cmd.add("-apply-profile");
            if (lowRam) cmd.add("-low-ram");
            if (minimalServices) cmd.add("-minimal-services");
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-job.log"))
                    .start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep profile sync failed (files/fwprep-job.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot sync launchd profile", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The package's files under `prefix` into `to`, where they differ; none: nothing.
     * Returns how many files the package has there (0 also when it cannot be read).
     */
    private static int copy(Context c, String prefix, File to) {
        int files = 0;
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(prefix)) continue;
                files++;
                File f = new File(to, e.getName().substring(prefix.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                byte[] bytes;
                try (InputStream in = apk.getInputStream(e)) {
                    bytes = readAll(in);
                }
                if (f.exists() && f.length() == bytes.length && Arrays.equals(bytes, readAll(f))) continue;
                // A new file, not the old one written over: a process that has it mapped keeps its own.
                File fresh = new File(f.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(fresh)) {
                    out.write(bytes);
                }
                if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                f.setExecutable(true, false);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot install " + prefix, e);
            return 0;
        }
        return files;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }
}
