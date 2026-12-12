package dev.idroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Hardware rendering (gpu/README.md): the GPU's host, a process of this app beside iOS's.
 * The package carries it as three native libraries, the one place an app may execute a
 * file from: libgpuhost.so (gpu-host), libreims_vgpu.so (the library it holds the device
 * of) and libreims_vgpu_compile.so (the library's shader compile helper). iOS's side, the
 * Metal bundle, is among the package's assets and goes into the root at every boot, so
 * the two ends are always of one build.
 */
final class Gpu {
    private static final String TAG = "iDroid";
    /** The host's socket, in the abstract namespace: this app's processes alone may connect. */
    private static final String SOCKET = "@dev.idroid.panel.gpu";
    private static final String BUNDLE = "assets/gpu/reims-graphics.bundle/";
    static final String[] PROGRAMS = {"libgpuhost.so", "libreims_vgpu_compile.so", "libidroidrelay.so"};

    private Gpu() { }

    /**
     * Starts the host and returns ikernel's options for a boot that draws with it; none
     * where there is no host to start (a package built without it, a file `no-gpu` beside
     * the root, a GPU the library does not take): iOS then draws on the CPU.
     */
    static List<String> start(Context c, File home) {
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        if (DeviceProfile.GPU_CPU.equals(cfg.gpuMode)) {
            Log.i(TAG, "GPU disabled by profile (CPU Safe Mode)");
            return Collections.emptyList();
        }
        String libs = c.getApplicationInfo().nativeLibraryDir;
        File host = new File(libs, "libgpuhost.so");
        if (!host.exists() || new File(home, "no-gpu").exists()) return Collections.emptyList();
        File dir = new File(home, "gpu"), log = new File(home, "gpu-host.log");
        File cacheDir = DeviceProfile.gpuCacheDir(c);
        File shadersDir = DeviceProfile.shadersOverrideDir(c);
        new File(dir, "tmp").mkdirs();
        cacheDir.mkdirs();
        shadersDir.mkdirs();
        ShaderPackManager.ensureCorePackInstalled(c);
        DriverManager.RollbackEvent priorRollback = DriverManager.checkAndRollbackIfCrashed(c);
        if (priorRollback.rolledBack) {
            Log.w(TAG, "Recovered from crashed custom driver " + priorRollback.driverName + "; using Stock Vulkan");
            cfg = DeviceProfile.load(c);
        }
        DriverManager.DriverRecord activeDriver = DriverManager.findDriver(c, cfg.activeDriverId);
        try {
            installBundle(c, new File(home, "root/System/Library/Extensions/reims-graphics.bundle"));
            if (launchHostAttempt(c, home, libs, host, dir, log, cacheDir, shadersDir, cfg, activeDriver)) {
                return options(c, cfg);
            }
            if (activeDriver != null) {
                DriverManager.recordBootFailure(c, "gpu-host did not reach listening state with custom Vulkan driver");
                Log.w(TAG, "Retrying gpu-host once with System Stock Vulkan after custom driver failure");
                cfg = DeviceProfile.load(c);
                if (launchHostAttempt(c, home, libs, host, dir, log, cacheDir, shadersDir, cfg, null)) {
                    return options(c, cfg);
                }
            }
            Log.w(TAG, "the GPU's host did not start (files/gpu-host.log): drawing on the CPU");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "no GPU's host: drawing on the CPU", e);
        }
        return Collections.emptyList();
    }

    private static boolean launchHostAttempt(Context c, File home, String libs, File host,
                                             File dir, File log, File cacheDir, File shadersDir,
                                             DeviceProfile.Config cfg,
                                             DriverManager.DriverRecord customDriver)
            throws IOException, InterruptedException {
        log.delete();
        if (customDriver != null) {
            DriverManager.armCanary(c, customDriver);
        }
        // The frames go to this app's window through the relay the package carries for a
        // host of another user (the development boot's): for this one it only connects.
        // For debugging, a file gpu-host.args beside the root, one argument a line: the
        // host's options in place of -v (--trace: a line for each command buffer).
        List<String> cmd = new ArrayList<>();
        cmd.add(host.getPath());
        List<String> flags = Kernel.lines(new File(home, "gpu-host.args"));
        if (flags.isEmpty()) cmd.add("-v"); else cmd.addAll(flags);
        Collections.addAll(cmd,
                "--profile", cfg.preset == DeviceProfile.Preset.AUTO ? "auto" : "off",
                "--surface-ram", String.valueOf(cfg.surfaceRamMib),
                "--afbc", cfg.afbcEnabled ? "1" : "0",
                "--hw-video", cfg.hwVideoDecode ? "1" : "0",
                "--affinity", cfg.affinityAuto ? "auto" : "off",
                "--cache-dir", cacheDir.getPath(),
                "--shaders-dir", shadersDir.getPath(),
                "--prewarm-pso", (cfg.fastLaunchEnabled && cfg.idlePsoPrewarm) ? "1" : "0",
                "--display", libs + "/libidroidrelay.so");
        if (customDriver != null) {
            Collections.addAll(cmd, "--vulkan-driver", customDriver.soPath);
        }
        cmd.add(SOCKET);
        ProcessBuilder b = new ProcessBuilder(cmd)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(log);
        // The library keeps its caches (compiled pipelines) under HOME and IDROID_CACHE_DIR.
        b.environment().put("HOME", dir.getPath());
        b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
        b.environment().put("IDROID_NATIVE_LIB_DIR", libs);
        applyGpuEnv(b.environment(), cfg, cacheDir, shadersDir, customDriver);
        Process p = b.start();
        // Adaptive readiness poll (15 ms -> 25 ms -> 50 ms) preserving the 15 s maximum deadline.
        long deadlineMs = android.os.SystemClock.uptimeMillis() + 15000L;
        int attempt = 0;
        while (p.isAlive() && android.os.SystemClock.uptimeMillis() < deadlineMs) {
            if (says(log, "listening on")) {
                if (customDriver != null) {
                    DriverManager.confirmBootHealthy(c);
                }
                Log.i(TAG, "the GPU's host is up");
                return true;
            }
            long sleepMs = attempt < 10 ? 15L : (attempt < 30 ? 25L : 50L);
            attempt++;
            Thread.sleep(sleepMs);
        }
        p.destroy();
        return false;
    }

    private static void applyGpuEnv(java.util.Map<String, String> env, DeviceProfile.Config cfg,
                                    File cacheDir, File shadersDir) {
        applyGpuEnv(env, cfg, cacheDir, shadersDir, null);
    }

    private static void applyGpuEnv(java.util.Map<String, String> env, DeviceProfile.Config cfg,
                                    File cacheDir, File shadersDir,
                                    DriverManager.DriverRecord customDriver) {
        env.put("IDROID_CACHE_DIR", cacheDir.getPath());
        env.put("IDROID_SHADER_CACHE_DIR", cacheDir.getPath());
        env.put("IDROID_LIQUID_GLASS_SCALE", String.format(java.util.Locale.US, "%.3f", cfg.glassScale));
        env.put("IDROID_LIQUID_GLASS_ADAPTIVE", cfg.glassAdaptive ? "1" : "0");
        if (!DeviceProfile.ATTACH_AUTO.equals(cfg.attachmentMode)) {
            env.put("IDROID_ATTACHMENT_READ_MODE", cfg.attachmentMode);
        }
        env.put("IDROID_SHADER_REPLACE", cfg.shaderReplace ? "1" : "0");
        if (cfg.shaderReplace) {
            env.put("IDROID_SHADERS_DIR", shadersDir.getPath());
        } else {
            env.put("IDROID_SHADERS_DIR", "0");
        }
        env.put("IDROID_HW_VIDEO_DECODE", cfg.hwVideoDecode ? "1" : "0");
        if (cfg.waitSpinUsOverride >= 0) {
            env.put("IDROID_WAIT_SPIN_US", String.valueOf(cfg.waitSpinUsOverride));
        }
        env.put("IDROID_USE_TURNIP", cfg.turnipLoader ? "1" : "0");
        if (customDriver != null) {
            env.put("IDROID_CUSTOM_DRIVER_DIR", customDriver.dirPath);
            env.put("IDROID_CUSTOM_DRIVER_LIB", customDriver.libraryName);
            env.put("IDROID_CUSTOM_DRIVER_NAME", customDriver.displayLabel());
        }
        env.put("IDROID_THERMAL_POLICY", cfg.thermalPolicy);
        env.put("IDROID_FAST_LAUNCH", cfg.fastLaunchEnabled ? "1" : "0");
    }

    enum Probe { YES, NO_HOST, REFUSED }

    /**
     * Can this device's GPU draw for iOS? The host is started as a boot starts it (without
     * the display, on a socket of its own) and asked nothing: it listens once the library
     * has taken the device. A few seconds; not on the main thread.
     */
    static Probe probe(Context c) {
        File host = new File(c.getApplicationInfo().nativeLibraryDir, "libgpuhost.so");
        if (!host.exists()) return Probe.NO_HOST;
        File dir = new File(Kernel.home(c), "gpu"), log = new File(Kernel.home(c), "gpu-probe.log");
        File cacheDir = DeviceProfile.gpuCacheDir(c);
        File shadersDir = DeviceProfile.shadersOverrideDir(c);
        new File(dir, "tmp").mkdirs();
        cacheDir.mkdirs();
        log.delete();
        Process p = null;
        try {
            DeviceProfile.Config cfg = DeviceProfile.load(c);
            ProcessBuilder b = new ProcessBuilder(host.getPath(), "-v", "--profile", "auto", "--probe-bench",
                    "--cache-dir", cacheDir.getPath(),
                    SOCKET + "-probe")
                    .directory(dir)
                    .redirectErrorStream(true)
                    .redirectOutput(log);
            b.environment().put("HOME", dir.getPath());
            b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
            applyGpuEnv(b.environment(), cfg, cacheDir, shadersDir);
            p = b.start();
            long deadlineMs = android.os.SystemClock.uptimeMillis() + 15000L;
            int attempt = 0;
            while (p.isAlive() && android.os.SystemClock.uptimeMillis() < deadlineMs) {
                if (says(log, "listening on")) return Probe.YES;
                long sleepMs = attempt < 10 ? 15L : (attempt < 30 ? 25L : 50L);
                attempt++;
                Thread.sleep(sleepMs);
            }
            Log.w(TAG, "the GPU's host did not start (files/gpu-probe.log)");
            return says(log, "listening on") ? Probe.YES : Probe.REFUSED;
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "the GPU's host did not start", e);
            return Probe.REFUSED;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** What scripts/boot-gpu.sh gives ikernel, and why, is said there. */
    private static List<String> options(Context c, DeviceProfile.Config cfg) {
        List<String> o = new ArrayList<>();
        Collections.addAll(o, "--gpu", SOCKET, "--gpu-not", "cameracaptured",
                "--guest-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                "--guest-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1",
                "--guest-env", "RB_DISABLE_GPU=1",
                "--guest-env", "CA_DISABLE_COMPUTE_BLUR=1");
        // Honor configured refresh cap (60/90/120 Hz), or auto-select display max capped by profile.
        float fastest = 60f;
        Display d = c.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (d != null) for (Display.Mode m : d.getSupportedModes()) fastest = Math.max(fastest, m.getRefreshRate());
        int targetHz = cfg.refreshCapHz > 0
                ? Math.min(cfg.refreshCapHz, Math.round(fastest))
                : Math.round(fastest);
        if (targetHz >= 30) Collections.addAll(o, "--refresh", String.valueOf(targetHz));
        return o;
    }

    /** The bundle's files out of the package into `to`, where they differ. */
    private static void installBundle(Context c, File to) throws IOException {
        if (GuestFiles.isApkAssetStampValid(c, "gpu_bundle", to, new File(to, "Info.plist"))) {
            return;
        }
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(BUNDLE)) continue;
                File f = new File(to, e.getName().substring(BUNDLE.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                try (InputStream in = apk.getInputStream(e)) {
                    byte[] bytes = readAll(in);
                    if (f.exists() && f.length() == bytes.length && java.util.Arrays.equals(bytes, readAll(f))) continue;
                    // A new file, not the old one written over: a process that has it mapped keeps its own.
                    File fresh = new File(f.getPath() + ".new");
                    try (OutputStream out = new FileOutputStream(fresh)) {
                        out.write(bytes);
                    }
                    if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                }
            }
        }
        if (to.exists()) {
            GuestFiles.writeApkAssetStamp(c, "gpu_bundle");
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static boolean says(File log, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            byte[] b = new byte[(int) Math.min(r.length(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;
        }
    }
}
