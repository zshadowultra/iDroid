// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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
    private static final String SOCKET = "@dev.adroid.gpu";
    /** The Metal bundle: the phone's, the watch's, and macOS's (Contents/MacOS layout). */
    private static final String BUNDLE = "assets/gpu/reims-graphics.bundle/";
    private static final String WATCH_BUNDLE = "assets/gpu-watch/reims-graphics.bundle/";
    private static final String MAC_BUNDLE = "assets/gpu-mac/reims-graphics.bundle/";
    /** The GPU's host, as the package carries it. */
    static final String HOST = "libgpuhost.so";
    static final String[] PROGRAMS = {HOST, "libreims_vgpu_compile.so", "libidroidrelay.so"};

    private Gpu() { }

    // The host and its Vulkan library need pthread_cond_clockwait and memfd_create.
    static boolean supportsHost() {
        return Build.VERSION.SDK_INT >= 30;
    }

    /**
     * Mesa's Turnip (Adreno) and PanVK (ARM Mali Bifrost/Valhall over mali_kbase) and what loads
     * them (libidroid_vulkan.so + libadrenotools via gpu-host --driver), where the device's own
     * driver is below metal2vulkan's floor.
     */
    static final String TURNIP = "libvulkan_freedreno.so";
    static final String PANVK = "libvulkan_panfrost.so";
    private static final String SHIM = "libidroid_vulkan.so";
    /** Beside the root: the driver the last host that took a device had ("system", "turnip", "panvk"). */
    static final String DRIVER = "gpu-driver";

    enum Driver {
        SYSTEM("system", "the device's driver"),
        TURNIP("turnip", "Turnip"),
        PANVK("panvk", "PanVK");
        final String id, label;
        Driver(String id, String label) { this.id = id; this.label = label; }
    }

    enum DriverMode {
        AUTO(R.string.settings_gpu_driver_auto),
        TURNIP(R.string.settings_gpu_driver_turnip),
        SYSTEM(R.string.settings_gpu_driver_system);

        private static final String PREF = "gpu_driver_mode";
        final int label;

        DriverMode(int label) {
            this.label = label;
        }

        static DriverMode current(Context c) {
            String saved = c.getSharedPreferences("panel", Context.MODE_PRIVATE).getString(PREF, AUTO.name());
            try { return valueOf(saved); }
            catch (IllegalArgumentException e) { return AUTO; }
        }

        void save(Context c) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name()).apply();
        }
    }

    private static boolean prefersTurnipSoc() {
        if (android.os.Build.VERSION.SDK_INT < 31) return false;
        String soc = android.os.Build.SOC_MODEL;
        return "SM6475".equalsIgnoreCase(soc);
    }

    enum TurnipMode {
        SAFE(R.string.settings_turnip_safe, "TU_DEBUG=noubwc"),
        UBWC_HINT(R.string.settings_turnip_ubwc_hint, "TU_DEBUG=", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1"),
        UBWC(R.string.settings_turnip_ubwc, "TU_DEBUG="),
        SYSMEM(R.string.settings_turnip_sysmem, "TU_DEBUG=sysmem,noubwc");

        private static final String PREF = "turnip_mode";
        final int label;
        private final String[] env;

        TurnipMode(int label, String... env) {
            this.label = label;
            this.env = env;
        }

        static TurnipMode current(Context c) {
            String saved = c.getSharedPreferences("panel", Context.MODE_PRIVATE).getString(PREF, SAFE.name());
            try { return valueOf(saved); }
            catch (IllegalArgumentException e) { return SAFE; }
        }

        void save(Context c) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name()).apply();
        }
    }

    /** The user's choice to have iOS drawn on the CPU where the GPU cannot draw for it. */
    private static final String CPU_PREF = "cpu_rendering";

    static boolean cpuChosen(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(CPU_PREF, false);
    }

    static void chooseCpu(Context c, boolean on) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(CPU_PREF, on).apply();
    }

    /**
     * Drawn on the CPU iOS is slow, and where that was what a device got without asking, it
     * read as a bug of iDroid's. So a device whose GPU cannot draw for iOS is not supported:
     * the guide stops at its GPU step and a boot does not start (Kernel.boot), unless the
     * user chose CPU rendering there, told what to expect (SetupActivity.chooseCpu; Settings
     * turns it off again). For development an empty file no-gpu beside the root leaves the
     * GPU out on purpose.
     */
    static boolean cpuAllowed(Context c, File home) {
        return cpuChosen(c) || new File(home, "no-gpu").exists();
    }

    /**
     * Starts the host and returns ikernel's options for a boot that draws with it; none
     * where there is no host to start. See attempts() for driver and compositor selection.
     */
    static List<String> start(Context c, File home, PhoneDisplay display, B1Session session, boolean enableCamera) {
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        B1Renderer record = new B1Renderer(home, B1Renderer.RUNTIME, session.launchId.toString(),
                session.buildVersionCode + "/" + session.buildVersionName + " revision=" + session.buildRevision);
        record.settings(cfg, display);
        if (DeviceProfile.GPU_CPU.equals(cfg.gpuMode)) {
            Log.i(TAG, "GPU disabled by profile (CPU Safe Mode)");
            return record.cpu("configured_cpu");
        }
        if (!supportsHost()) return record.cpu("unsupported_sdk");
        String libs = c.getApplicationInfo().nativeLibraryDir;
        File host = new File(libs, HOST);
        if (!host.exists()) return record.cpu("host_missing");
        if (new File(home, "no-gpu").exists()) return record.cpu("no_gpu_file");
        File dir = new File(home, "gpu"), log = new File(home, "gpu-host.log");
        File cacheDir = DeviceProfile.gpuCacheDir(c);
        File shadersDir = DeviceProfile.shadersOverrideDir(c);
        new File(dir, "tmp").mkdirs();
        cacheDir.mkdirs();
        shadersDir.mkdirs();
        int shaderPackInstalled = ShaderPackManager.ensureCorePackInstalled(c);
        record.note("shader_pack_available=" + (shaderPackInstalled > 0)
                + " shader_pack_installed=" + ShaderPackManager.installedCount(c)
                + " shader_replace_requested=" + cfg.shaderReplace);
        DriverManager.RollbackEvent priorRollback = DriverManager.checkAndRollbackIfCrashed(c);
        if (priorRollback.rolledBack) {
            Log.w(TAG, "Recovered from crashed custom driver " + priorRollback.driverName + "; using Stock Vulkan");
            cfg = DeviceProfile.load(c);
        }
        DriverManager.DriverRecord activeDriver = DriverManager.findDriver(c, cfg.activeDriverId);
        try {
            Device device = Device.current(c);
            File bundleDst = new File(home, "root/System/Library/Extensions/reims-graphics.bundle");
            String bundleAsset = device == Device.WATCH ? WATCH_BUNDLE : device == Device.MAC ? MAC_BUNDLE : BUNDLE;
            if (!installBundle(c, bundleAsset, bundleDst)) {
                boolean hasMacBundle = device == Device.MAC
                        && new File(bundleDst, "Contents/MacOS/reims-graphics").exists();
                if (!hasMacBundle) return record.cpu("bundle_unavailable");
            }
            if (priorRollback.rolledBack) {
                record.note("driver_rollback=prior_crash");
                record.settings(cfg, display);
            }
            invalidateStaleCache(c, dir, host, bundleDst);
            // Inspect the previous boot's log before clearing it (preferTurnip).
            List<Attempt> order = attempts(c, home, device);
            log.delete();
            boolean timedOut = false;
            if (activeDriver != null) DriverManager.armCanary(c, activeDriver);
            // A custom Vulkan driver gets one retry on System Stock if it never brings
            // the host up (the Neon lane's rollback); the stock round uses no custom driver.
            boolean hostStuck = false;
            for (int round = 0; round < (activeDriver != null ? 2 : 1) && !hostStuck; round++) {
                DriverManager.DriverRecord roundDriver = round == 0 ? activeDriver : null;
                if (round == 1) {
                    DriverManager.recordBootFailure(c, "gpu-host did not reach listening state with custom Vulkan driver");
                    Log.w(TAG, "Retrying gpu-host once with System Stock Vulkan after custom driver failure");
                    cfg = DeviceProfile.load(c);
                    record.note("driver_rollback=custom_not_ready");
                    record.settings(cfg, display);
                }
                java.util.Map<String, String> gpuEnv = new java.util.HashMap<>();
                gpuEnv.put("IDROID_NATIVE_LIB_DIR", libs);
                applyGpuEnv(gpuEnv, cfg, cacheDir, shadersDir, roundDriver);
                for (Attempt a : order) {
                    boolean small = a.small;
                    // The frames go to this app's window through the relay the package carries for a
                    // host of another user (the development boot's): for this one it only connects.
                    // For debugging, a file gpu-host.args beside the root, one argument a line: the
                    // host's options (-v, --trace: a line for each command buffer), after
                    // the driver's, so that they can change them. Production boots omit -v.
                    List<String> cmd = a.command(c, host);
                    cmd.addAll(hostFlags(home));
                    // The pictures are the guest's panel (--mode): the app lays the panel out by
                    // them, and the identity says what the guest was told to draw. A watch's stay the
                    // iPhone's, as its case is sized from the watch's own (PanelView, WatchCase).
                    if (device == Device.MAC) {
                        int[] geom = Device.macPanelGeometry(c);
                        Collections.addAll(cmd, "--mode", geom[0] + "x" + geom[1]);
                    } else if (display != null) {
                        Collections.addAll(cmd, "--mode", display.mode());
                    } else if (device != Device.WATCH) {
                        int[] panel = panel(home);
                        if (panel != null)
                            Collections.addAll(cmd, "--mode", panel[0] + "x" + panel[1]);
                    }
                    boolean restricted = a.probe == Probe.SERVICES;
                    if (!restricted) Collections.addAll(cmd, "--display", libs + "/libidroidrelay.so");
                    Collections.addAll(cmd,
                            "--profile", cfg.preset == DeviceProfile.Preset.AUTO ? "auto" : "off",
                            "--surface-ram", String.valueOf(cfg.surfaceRamMib),
                            "--afbc", cfg.afbcEnabled ? "1" : "0",
                            "--affinity", cfg.affinityAuto ? "auto" : "off",
                            "--hw-video", cfg.hwVideoDecode ? "1" : "0",
                            "--cache-dir", cacheDir.getPath(),
                            "--prewarm-pso", (cfg.fastLaunchEnabled && cfg.idlePsoPrewarm) ? "1" : "0");
                    if (cfg.shaderReplace) Collections.addAll(cmd, "--shaders-dir", shadersDir.getPath());
                    if (roundDriver != null) {
                        Collections.addAll(cmd, "--vulkan-driver", roundDriver.soPath);
                    }
                    // Positional SOCKET must be placed after all options.
                    cmd.add(SOCKET);
                    long from = log.length();
                    session.gpuRuntimeAttempt();
                    session.nativeMetrics.exportEnvironment(gpuEnv);
                    record.begin(gpuEnv, a, roundDriver != null);
                    Process p = launch(cmd, dir, log, small, gpuEnv);
                    session.gpuChildStarted(p);
                    // It listens once it has its device: a moment where there is one.
                    B1Probe.State state = awaitReadiness(p, log, from, SOCKET);
                    if (state == B1Probe.State.READY) {
                        record.outcome(log, from, p, state);
                        record.ready(p, a);
                        if (roundDriver != null) DriverManager.confirmBootHealthy(c);
                        Log.i(TAG, "the GPU's host is up (" + a.name() + ", " + a.probe + ")");
                        remember(c, home, a, !timedOut);
                        if (device == Device.PHONE || device == Device.PAD) {
                            try {
                                File root = new File(home, "root");
                                if (device == Device.PHONE && (restricted || a.probe == Probe.APPS))
                                    PosterCache.refresh(root);
                                else PosterCache.refreshEmpty(root);
                            } catch (IOException e) {
                                Log.w(TAG, "cannot refresh wallpaper thumbnails", e);
                            }
                        }
                        if (restricted)
                            return serviceOptions(home, true, device == Device.PHONE && enableCamera);
                        List<String> o = options(c, home, cfg, small, enableCamera);
                        if (a.probe == Probe.APPS) Collections.addAll(o, "--gpu-not", "backboardd");
                        return o;
                    }
                    if (p.isAlive()) timedOut = true;
                    boolean ended = end(p);
                    record.outcome(log, from, p, state);
                    Log.w(TAG, "the GPU's host did not start with " + a.name());
                    // One that has not ended may still hold the socket: no other is tried.
                    if (!ended) { hostStuck = true; break; }
                }
            }
            Log.w(TAG, "no GPU's host (files/gpu-host.log): drawing on the CPU");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "no GPU's host: drawing on the CPU", e);
            record.note("launch=" + (e instanceof IOException ? "failed" : "interrupted")
                    + " error=" + e.getClass().getSimpleName());
            return record.cpu(e instanceof IOException ? "launch_failed" : "interrupted");
        }
        return record.cpu("host_not_ready");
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
        env.put("M2V_TIERED_FLOOR", "1");
        env.put("IDROID_ASYNC_PRESENT", "1");
        env.put("IDROID_ASYNC_RENDER_PSO", "1");
        env.put("IDROID_ALLOW_NON_COHERENT_IMPORT", "1");
    }

    private static boolean hasCameraProvider(File home) {
        return new File(home, "root/System/Library/MediaCapture/ISP.mediacapture").isFile();
    }

    static List<String> serviceOptions(File home, boolean restricted, boolean enableCamera) {
        List<String> options = new ArrayList<>();
        Collections.addAll(options, "--gpu", SOCKET);
        // An earlier boot may have installed the ISP. Leave its files intact.
        // IOKit omits the camera if cameracaptured cannot use the GPU.
        boolean capture = enableCamera && hasCameraProvider(home);
        if (restricted) {
            Collections.addAll(options, "--gpu-only", "MercuryPosterExtension", "--gpu-only", "CollectionsPoster");
            if (capture) Collections.addAll(options, "--gpu-only", "cameracaptured");
        } else if (!capture) {
            Collections.addAll(options, "--gpu-not", "cameracaptured");
        }
        return options;
    }

    /**
     * EXPERIMENTAL: works through an experimental driver (e.g. PanVK on Mali).
     * APPS: for the apps alone, the window server compositing on the CPU.
     * SERVICES: built-in wallpapers (and camera on iPhone) use the GPU, the rest draws on the CPU.
     */
    enum Probe {
        YES, EXPERIMENTAL, APPS, SERVICES, NO_HOST, REFUSED;

        // Accelerating these services does not change scrolling or app rendering.
        boolean cpuRendering() {
            return this == SERVICES || this == NO_HOST || this == REFUSED;
        }
    }

    /** Result and evidence share the same lifetime in Setup's process-local cache. */
    static final class ProbeResult {
        final Probe outcome;
        final B1Probe evidence;

        ProbeResult(Probe outcome, B1Probe evidence) {
            this.outcome = outcome;
            this.evidence = evidence;
        }
    }

    private static B1Probe probeEvidence(Context c) {
        long utcMs = System.currentTimeMillis(), monoNs = System.nanoTime();
        String code = "unavailable", name = null;
        try {
            android.content.pm.PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            code = Long.toString(Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode);
            name = info.versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w(TAG, "gpu-probe: build identity unavailable (" + e.getClass().getSimpleName() + ")");
        }
        return new B1Probe(new File(Kernel.home(c), B1Probe.PARENT_ENTRY), code, name, utcMs, monoNs,
                e -> Log.w(TAG, "gpu-probe: cannot persist parent evidence (" + e.getClass().getSimpleName() + ")"));
    }

    /**
     * Can this device's GPU draw for iOS? The host is started as a boot starts it (without
     * the display, on a socket of its own) and asked nothing: it listens once the library
     * has taken the device. With the device's driver, then bundled Mesa drivers where the
     * package carries them. A few seconds; not on the main thread.
     */
    static ProbeResult probe(Context c) {
        B1Probe evidence = probeEvidence(c);
        B1Renderer record = new B1Renderer(Kernel.home(c), B1Renderer.PROBE, evidence.attemptId(), "see_probe_parent");
        B1Probe.Child child = null;
        Process p = null;
        B1Probe.State readiness = null;
        try {
            if (!supportsHost()) { record.cpu("unsupported_sdk"); return finishProbe(evidence, Probe.NO_HOST, "unsupported_sdk"); }
            File host = new File(c.getApplicationInfo().nativeLibraryDir, HOST);
            if (!host.exists()) { record.cpu("host_missing"); return finishProbe(evidence, Probe.NO_HOST, "host_missing"); }
            File home = Kernel.home(c);
            File cacheDir = DeviceProfile.gpuCacheDir(c);
            File shadersDir = DeviceProfile.shadersOverrideDir(c);
            DeviceProfile.Config cfg = DeviceProfile.load(c);
            record.settings(cfg, null);
            record.note("shader_pack_installed=" + ShaderPackManager.installedCount(c)
                    + " shader_replace_requested=" + cfg.shaderReplace
                    + " shader_dir_argument=absent_in_probe");
            File dir = new File(home, "gpu"), log = new File(home, "gpu-probe.log");
            new File(dir, "tmp").mkdirs();
            cacheDir.mkdirs();
            // Setup serializes fresh probes. A prior child can still hold the unlinked inode.
            boolean cleanOutput = log.delete() || !log.exists();
            if (!cleanOutput) evidence.outputResetFailed();
            String libs = c.getApplicationInfo().nativeLibraryDir;
            java.util.Map<String, String> probeEnv = new java.util.HashMap<>();
            probeEnv.put("IDROID_NATIVE_LIB_DIR", libs);
            applyGpuEnv(probeEnv, cfg, cacheDir, shadersDir);
            boolean timedOut = false;
            for (Attempt a : attempts(c, home, Device.current(c))) {
                List<String> cmd = a.command(c, host);
                Collections.addAll(cmd,
                        "-v",
                        "--profile", cfg.preset == DeviceProfile.Preset.AUTO ? "auto" : "off",
                        "--probe-bench",
                        "--cache-dir", cacheDir.getPath(),
                        SOCKET + "-probe");
                p = null;
                readiness = null;
                child = evidence.beforeLaunch(a, System.nanoTime());
                long from = log.length();
                record.begin(probeEnv, a, false);
                p = launch(cmd, dir, log, a.small, probeEnv);
                if (cleanOutput) bindProbeOutput(evidence, log);
                evidence.started(child);
                readiness = awaitReadiness(p, log, from, SOCKET + "-probe");
                int exitCode = !p.isAlive() ? p.exitValue() : -1;
                if (readiness != B1Probe.State.READY && p.isAlive()) timedOut = true;
                boolean ended = end(p);
                recordChild(evidence, child, p, readiness, readiness, ended, null);
                record.outcome(log, from, p, readiness);
                child = null;
                if (readiness == B1Probe.State.READY) {
                    record.resolved(a);
                    remember(c, home, a, !timedOut);
                    return finishProbe(evidence, a.probe, "host_ready");
                }
                appendProbeStatus(log, a, exitCode, ended);
                if (!ended) break;
            }
            Log.w(TAG, "the GPU's host did not start (files/gpu-probe.log)");
        } catch (IOException | InterruptedException e) {
            String reason = recordProbeFailure(evidence, child, p, readiness, e);
            Log.w(TAG, "the GPU's host did not start", e);
            record.cpu(reason);
            return finishProbe(evidence, Probe.REFUSED, reason);
        } catch (RuntimeException e) {
            String reason = recordProbeFailure(evidence, child, p, readiness, e);
            evidence.finish("unavailable", reason, System.nanoTime());
            throw e;
        }
        record.cpu("host_not_ready");
        return finishProbe(evidence, Probe.REFUSED, "host_not_ready");
    }

    private static String recordProbeFailure(B1Probe evidence, B1Probe.Child child, Process p,
                                             B1Probe.State readiness, Exception e) {
        if (child == null) return B1Probe.State.UNKNOWN.label;
        B1Probe.State state;
        if (p == null) state = B1Probe.State.LAUNCH_FAILED;
        else if (e instanceof InterruptedException) state = B1Probe.State.INTERRUPTED;
        else state = B1Probe.State.WAIT_FAILED;
        Boolean ended = null;
        if (p != null) ended = !p.isAlive();
        recordChild(evidence, child, p, state, readiness, ended, e);
        return state.label;
    }

    private static void recordChild(B1Probe evidence, B1Probe.Child child, Process p, B1Probe.State state,
                                    B1Probe.State readiness, Boolean ended, Exception failure) {
        long nowNs = System.nanoTime();
        Integer exit = null;
        if (Boolean.TRUE.equals(ended)) exit = p.exitValue();
        evidence.observe(child, state, readiness, nowNs, ended, exit, failure);
    }

    private static void bindProbeOutput(B1Probe evidence, File log) {
        evidence.bindOutput(log, fd -> {
            try {
                android.system.StructStat stat = android.system.Os.fstat(fd);
                return stat.st_dev + ":" + stat.st_ino;
            } catch (android.system.ErrnoException e) {
                throw new IOException(e);
            }
        });
    }

    private static ProbeResult finishProbe(B1Probe evidence, Probe result, String reason) {
        evidence.finish(result.name(), reason, System.nanoTime());
        return new ProbeResult(result, evidence);
    }

    private static void appendProbeStatus(File log, Attempt a, int exitCode, boolean ended) {
        String msg = "gpu-host: probe attempt failed (driver=" + a.driver.id
                + ", mode=" + a.probe + ", adapt=" + a.adapt
                + (a.small ? ", small-floor" : "")
                + (exitCode >= 0 ? ", exit=" + exitCode : (ended ? ", timeout" : ", hung"))
                + ")\n";
        try (OutputStream out = new FileOutputStream(log, true)) {
            out.write(msg.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    /** The setup probe and the actual boot must agree about which processes can use Metal. */
    static final class Attempt {
        final Driver driver;
        final boolean small, adapt;
        final Probe probe;

        Attempt(Driver driver, boolean small, boolean adapt, Probe probe) {
            this.driver = driver;
            this.small = small;
            this.adapt = adapt;
            this.probe = probe;
        }

        List<String> command(Context c, File host) {
            List<String> cmd = new ArrayList<>();
            cmd.add(host.getPath());
            cmd.addAll(driver(c, driver));
            if (adapt) cmd.add("--adapt");
            return cmd;
        }

        String name() {
            return driver.label + (adapt ? " through the 1.3 adapter" : "");
        }

        /** The host loads libidroid_vulkan.so for a bundled driver, the adapter, or both. */
        boolean shimRequested() {
            return driver != Driver.SYSTEM || adapt;
        }

        String mode() {
            return adapt ? "adapt" : small ? "small" : "";
        }
    }

    private static List<Attempt> attempts(Context c, File home, Device device) {
        boolean shim = new File(c.getApplicationInfo().nativeLibraryDir, SHIM).isFile();
        boolean appsOnly = device != Device.MAC && new File(home, "gpu-apps-only").exists();
        List<Attempt> order = attempts(device, drivers(c, home), shim, appsOnly, cpuAllowed(c, home));
        if (home != null)
            promoteRemembered(order, Kernel.lines(new File(home, DRIVER)), stamp(c));
        return order;
    }

    /** Without the attempts that leave iOS drawn on the CPU (a host for the wallpapers alone), unless allowed. */
    static List<Attempt> attempts(Device device, List<Driver> drivers, boolean shim, boolean appsOnly, boolean cpu) {
        List<Attempt> order = attempts(device, drivers, shim, appsOnly);
        if (!cpu) order.removeIf(a -> a.probe.cpuRendering());
        return order;
    }

    static void promoteRemembered(List<Attempt> order, List<String> record, String currentStamp) {
        if (order.isEmpty() || record.size() < 3 || !currentStamp.equals(record.get(1))) return;
        String savedDriver = record.get(0), savedMode = record.get(2);
        if (savedMode.isEmpty() || !order.get(0).driver.id.equals(savedDriver)) return;
        for (int i = 1; i < order.size(); i++) {
            Attempt a = order.get(i);
            if (a.driver.id.equals(savedDriver) && a.mode().equals(savedMode)) {
                order.remove(i);
                order.add(0, a);
                return;
            }
        }
    }

    static List<Attempt> attempts(Device device, List<Driver> drivers, boolean shim, boolean appsOnly) {
        List<Attempt> order = new ArrayList<>();
        for (Driver driver : drivers) {
            Probe mode = driver == Driver.PANVK ? Probe.EXPERIMENTAL : Probe.YES;
            order.add(new Attempt(driver, false, false, appsOnly ? Probe.APPS : mode));
        }
        // Try the system driver with the adapter before settling for a services-only
        // phone boot. The small floor cannot promise the iOS compositor's blends.
        if (shim && device == Device.PHONE)
            order.add(new Attempt(Driver.SYSTEM, true, true, Probe.APPS));
        for (Driver driver : drivers) {
            if (device == Device.WATCH)
                order.add(new Attempt(driver, true, false, Probe.APPS));
            else if (driver == Driver.PANVK)
                order.add(new Attempt(driver, true, false, appsOnly ? Probe.APPS : Probe.EXPERIMENTAL));
            else if (device == Device.PHONE)
                order.add(new Attempt(driver, true, false, Probe.SERVICES));
        }
        if (shim && device != Device.PHONE)
            order.add(new Attempt(Driver.SYSTEM, true, true, device == Device.MAC ? Probe.YES : Probe.APPS));
        // Keep the iPad's app-capable attempts first. Without Metal the default
        // Mercury wallpaper stays black even when the CPU draws the Home Screen.
        if (device == Device.PAD)
            order.add(new Attempt(Driver.SYSTEM, true, false, Probe.SERVICES));
        return order;
    }

    private static boolean hasDriver(Context c, Driver drv) {
        if (drv == Driver.SYSTEM) return true;
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        if (!new File(libs, SHIM).exists()) return false;
        String lib = drv == Driver.PANVK ? PANVK : TURNIP;
        return new File(libs, lib).exists();
    }

    /**
     * The drivers to try, in order: the device's own first, then bundled Mesa drivers
     * (Turnip, PanVK); whichever last succeeded with this package and system (or Turnip
     * when macOS lost the system GPU early) goes first.
     */
    private static List<Driver> drivers(Context c, File home) {
        List<Driver> available = new ArrayList<>();
        available.add(Driver.SYSTEM);
        if (hasDriver(c, Driver.TURNIP)) available.add(Driver.TURNIP);
        if (hasDriver(c, Driver.PANVK)) available.add(Driver.PANVK);
        DriverMode pref = DriverMode.current(c);
        if (pref == DriverMode.TURNIP && available.contains(Driver.TURNIP)) {
            available.remove(Driver.TURNIP);
            available.add(0, Driver.TURNIP);
            return available;
        }
        if (pref == DriverMode.SYSTEM) {
            return available;
        }
        String currentStamp = stamp(c);
        if (available.contains(Driver.TURNIP) && preferTurnip(home, currentStamp, Device.current(c))) {
            available.remove(Driver.TURNIP);
            available.add(0, Driver.TURNIP);
        } else if (home != null) {
            List<String> saved = Kernel.lines(new File(home, DRIVER));
            if (saved.size() >= 2 && currentStamp.equals(saved.get(1))) {
                for (Driver d : available) {
                    if (d.id.equals(saved.get(0))) {
                        available.remove(d);
                        available.add(0, d);
                        break;
                    }
                }
            }
        }
        return available;
    }

    static List<String> hostFlags(File home) {
        return Kernel.lines(new File(home, "gpu-host.args"));
    }

    static boolean preferTurnip(File home, String stamp, Device device) {
        return preferTurnip(home, stamp, device, prefersTurnipSoc());
    }

    static boolean preferTurnip(File home, String stamp, Device device, boolean preferSoc) {
        List<String> record = home != null ? Kernel.lines(new File(home, DRIVER))
                : java.util.Collections.emptyList();
        boolean stamped = record.size() >= 2 && stamp.equals(record.get(1));
        if (preferSoc && !stamped) return true;
        if (stamped && "turnip".equals(record.get(0))) return true;
        // The probe only creates a device. It can still be lost drawing the first
        // login frame. Check the previous boot's first 64 KiB before clearing it.
        return home != null && device == Device.MAC
                && stamped && "system".equals(record.get(0))
                && says(new File(home, "gpu-host.log"), 0, "(rt-device-lost)");
    }

    static boolean carriesTurnip(Context c) {
        return hasDriver(c, Driver.TURNIP);
    }

    private static List<String> driver(Context c, Driver drv) {
        List<String> o = new ArrayList<>();
        if (drv == Driver.SYSTEM) return o;
        String libs = c.getApplicationInfo().nativeLibraryDir;
        if (drv == Driver.PANVK) {
            Collections.addAll(o,
                    "--env", "IDROID_VULKAN_DRIVER_NAME=" + PANVK,
                    "--env", "PAN_I_WANT_A_BROKEN_VULKAN_DRIVER=1",
                    "--env", "MESA_VK_ENABLE_SUBMIT_THREAD=1",
                    "--driver", libs);
        } else {
            Collections.addAll(o, "--env", "IDROID_VULKAN_DRIVER_NAME=" + TURNIP);
            for (String env : TurnipMode.current(c).env) Collections.addAll(o, "--env", env);
            Collections.addAll(o, "--driver", libs);
        }
        return o;
    }

    static String formatRecord(Attempt a, String stamp, boolean persistMode) {
        String mode = persistMode ? a.mode() : "";
        return a.driver.id + "\n" + stamp + "\n" + (mode.isEmpty() ? "" : mode + "\n");
    }

    /** Records the attempt that took the device, with this package's and this system's stamp. */
    private static void remember(Context c, File home, Attempt a, boolean persistMode) {
        if (home == null) return;
        String record = formatRecord(a, stamp(c), persistMode);
        try (OutputStream out = new FileOutputStream(new File(home, DRIVER))) {
            out.write(record.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot record the GPU's driver", e);
        }
    }

    /** This package's install (its last update) and this system's build, the drivers' both. */
    private static String stamp(Context c) {
        long installed = 0;
        try {
            installed = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            Log.w(TAG, "no package info", e);
        }
        return installed + " " + android.os.Build.FINGERPRINT;
    }

    /**
     * Ends a host that did not take the device, and waits for it, so that its socket is free for
     * the next: SIGTERM first, which ends a host that has not started at once (gpu-host.cpp,
     * exit_on_sigterm), then SIGKILL after 3 s, waited for 3 s more. False where it has not ended
     * then (inside a call to the GPU's driver, which a SIGKILL waits for): its socket may still be
     * taken, and the caller tries no other host, so that iOS boots on the CPU without waiting.
     */
    private static boolean end(Process p) throws InterruptedException {
        p.destroy();
        if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) return true;
        p.destroyForcibly();
        return p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** The host started in `dir`, its output added to `log`, its caches (compiled pipelines) under HOME. */
    private static Process launch(List<String> cmd, File dir, File log, boolean small) throws IOException {
        return launch(cmd, dir, log, small, null);
    }

    private static Process launch(List<String> cmd, File dir, File log, boolean small,
                                  java.util.Map<String, String> extraEnv) throws IOException {
        File mesaCache = new File(dir, ".cache/mesa");
        mesaCache.mkdirs();
        ProcessBuilder b = new ProcessBuilder(cmd)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        b.environment().put("HOME", dir.getPath());
        b.environment().put("XDG_CACHE_HOME", new File(dir, ".cache").getPath());
        b.environment().put("MESA_SHADER_CACHE_DIR", mesaCache.getPath());
        b.environment().put("MESA_SHADER_CACHE_MAX_SIZE", "512M");
        if (small) b.environment().put("M2V_SMALL_FLOOR", "1");
        b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
        if (extraEnv != null) b.environment().putAll(extraEnv);
        return b.start();
    }

    /**
     * Whether the host listens on `socket` within 15 s, once it has its device, and is still
     * running then. A host that ends, even after saying it listens, or a driver the library
     * refuses (which it says, and then ends), is no. `from`: the log's length before the host
     * started, so that only its own output counts, however fast it comes.
     */
    private static B1Probe.State awaitReadiness(Process p, File log, long from, String socket)
            throws InterruptedException {
        String ready = "gpu-host: listening on " + socket + "\n";
        // BootWait checks the line before aliveness, as before: a host that ends
        // after saying it listens is EXITED, not READY.
        if (BootWait.await(p, 15, () -> says(log, from, ready))) return B1Probe.State.READY;
        return p.isAlive() ? B1Probe.State.TIMED_OUT : B1Probe.State.EXITED;
    }

    /**
     * The panel the guest draws, from the identity the firmware's preparation wrote
     * (kernel/identity.cpp), or null where there is none or it is the default's.
     */
    private static int[] panel(File home) {
        int w = 0, h = 0;
        for (String line : Kernel.lines(new File(home, "root/System/Library/Caches/idroid/identity"))) {
            try {
                if (line.startsWith("panel_width=")) w = Integer.parseInt(line.substring(12).trim());
                else if (line.startsWith("panel_height=")) h = Integer.parseInt(line.substring(13).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return w > 0 && h > 0 ? new int[]{w, h} : null;
    }

    /** The selected probe's bounded evidence, kept short enough to read and paste. */
    static String probeDetail(Context c, ProbeResult result) {
        String detail = result.evidence.detail();
        return result.outcome.name() + (detail.isEmpty()
                ? "\n" + c.getString(R.string.gpu_detail_missing) : detail);
    }

    /** Full step-by-step gpu-probe.log (up to 32 KiB) for Setup diagnostics & clipboard copy without ADB. */
    static String probeFullLog(Context c, Probe outcome) {
        StringBuilder out = new StringBuilder();
        out.append("Outcome: ").append(outcome.name()).append('\n');
        out.append("Device: ").append(android.os.Build.MANUFACTURER).append(' ')
                .append(android.os.Build.MODEL).append(" (API ")
                .append(android.os.Build.VERSION.SDK_INT).append(")\n");
        File log = new File(Kernel.home(c), "gpu-probe.log");
        if (log.isFile() && log.length() > 0) {
            try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
                long len = r.length();
                long start = Math.max(0, len - 32768);
                r.seek(start);
                byte[] b = new byte[(int) (len - start)];
                r.readFully(b);
                if (start > 0) out.append("... (truncated to last 32 KiB) ...\n");
                out.append(new String(b, java.nio.charset.StandardCharsets.UTF_8));
            } catch (IOException e) {
                out.append("Failed to read gpu-probe.log: ").append(e.getMessage()).append('\n');
            }
        } else {
            out.append(c.getString(R.string.gpu_detail_missing)).append('\n');
        }
        return out.toString();
    }

    private static void appendDetailLine(StringBuilder detail, String line) {
        int limit = Math.min(1024, 4096 - detail.length() - (detail.length() > 0 ? 1 : 0));
        if (limit < 2) return;
        if (detail.length() > 0) detail.append('\n');
        detail.append(line.length() > limit ? line.substring(0, limit - 1) + "…" : line);
    }

    /** What scripts/boot-gpu.sh gives ikernel, and why, is said there. */
    private static List<String> options(Context c, File home, DeviceProfile.Config cfg, boolean small, boolean enableCamera) {
        List<String> o = serviceOptions(home, false, enableCamera);
        if (Device.current(c) != Device.MAC) {
            Collections.addAll(o, "--system-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                    "--system-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1");
        }
        // Our framebuffer presents a single Metal surface. Keep video in that
        // surface instead of detaching it to a separate hardware overlay.
        if (Device.current(c).ios()) Collections.addAll(o, "--guest-env", "CA_DISABLE_DETACHED=1");
        // Enable real iOS 27 Liquid Glass GPU compute & RenderBox whenever Vulkan is active;
        // resolution is dynamically scaled by IDROID_LIQUID_GLASS_SCALE + TBDR transient pools
        // (0.5x Kawase on Tier 1 Mali-G610, up to 1.0x on Tier 3 flagships).
        if (DeviceProfile.GPU_CPU.equals(cfg.gpuMode)) {
            Collections.addAll(o, "--guest-env", "RB_DISABLE_GPU=1",
                    "--guest-env", "CA_DISABLE_COMPUTE_BLUR=1",
                    "--guest-env", "CA_DISABLE_BACKDROP_COMPUTE=1");
        }
        // Upstream (variable blurs drawn with render passes): the compute copy/downsample
        // sub-paths stay off even when Liquid Glass compute above is enabled.
        Collections.addAll(o, "--system-env", "CA_DISABLE_COMPUTE_COPY_BASE_MIP=1",
                "--system-env", "CA_DISABLE_COMPUTE_DOWNSAMPLE_BLUR=1");
        // iOS draws as often as this screen refreshes, up to the rate the system allows.
        // The fastest advertised mode can be above that (a 165 Hz mode on a panel capped
        // at 120 Hz): asking for it makes SurfaceFlinger repeat and drop frames unevenly.
        // Sampled at boot, this fixes the guest's beat for the session: kernel/main.cpp
        // takes it from --refresh into the guest's environment once, and nothing can
        // change it short of a reboot. The boot rate ignores battery saver: capping it
        // at 60 Hz under saver would latch the guest there for the whole session.
        // PanelView caps only its own window and layer requests at 60 Hz while saver
        // is on, and lets them back to the guest's rate when saver goes off. While
        // saver is on the guest may pace above the 60 Hz panel until saver turns off.
        // Settings' refresh rate lowers that rate, for this boot, the same way: the guest then
        // paces its frames at the limit and PanelView asks the panel for its reported rate.
        // Keep 60 Hz on small-floor GPUs (e.g. 2-core Mali-G57) so high-refresh panels do not saturate them.
        int effective = effectiveRefreshHz(allowedRate(c, small), cfg.refreshCapHz,
                RefreshMode.current(c).hz);
        if (effective > 0) Collections.addAll(o, "--refresh", String.valueOf(effective));
        return o;
    }

    /**
     * Requested-versus-effective guest refresh: the display's allowed rate,
     * lowered by the Settings cap and the refresh-mode limit. 0 where no rate
     * is worth passing. Pure, so Settings and boot agree on the same number.
     */
    static int effectiveRefreshHz(float allowed, int refreshCapHz, int refreshModeLimitHz) {
        if (refreshCapHz > 0) allowed = Math.min(allowed, refreshCapHz);
        if (refreshModeLimitHz > 0 && allowed > refreshModeLimitHz) allowed = refreshModeLimitHz;
        return allowed >= 10 ? Math.round(allowed) : 0;
    }

    /** The guest refresh the next boot will request, for Settings/diagnostics. */
    static int effectiveGuestHz(Context c, DeviceProfile.Config cfg) {
        return effectiveRefreshHz(allowedRate(c, false), cfg.refreshCapHz, RefreshMode.current(c).hz);
    }

    /**
     * The refresh rate Settings gives iOS from the next boot: as fast as the screen allows, or
     * lowered to 60 or 30 Hz (steadier motion and less battery; the least work for a slow
     * processor). The one source of the guest's --refresh, with allowedRate.
     */
    enum RefreshMode {
        AUTO(R.string.settings_refresh_auto, R.string.settings_refresh_auto_detail, 0),
        HZ60(R.string.settings_refresh_60, R.string.settings_refresh_60_detail, 60),
        HZ30(R.string.settings_refresh_30, R.string.settings_refresh_30_detail, 30);

        private static final String PREF = "refresh_mode";
        /** The earlier "Limit to 60 Hz" switch: still read, so that a person who set it keeps it. */
        private static final String LEGACY_CAP_60 = "cap-60hz";
        final int label;
        final int detail;
        /** The limit in Hz; 0 for none. */
        final int hz;

        RefreshMode(int label, int detail, int hz) {
            this.label = label;
            this.detail = detail;
            this.hz = hz;
        }

        static RefreshMode current(Context c) {
            android.content.SharedPreferences prefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
            String saved = prefs.getString(PREF, null);
            if (saved == null) return prefs.getBoolean(LEGACY_CAP_60, false) ? HZ60 : AUTO;
            try { return valueOf(saved); }
            catch (IllegalArgumentException e) { return AUTO; }
        }

        void save(Context c) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name()).apply();
        }
    }

    /**
     * ikernel's --refresh for a boot that draws on the CPU, where options() is not used: the
     * limit where it is under what the screen allows, otherwise 0, nothing to pass.
     */
    static int limitedRate(Context c) {
        int limit = RefreshMode.current(c).hz;
        return limit > 0 && allowedRate(c, false) > limit ? limit : 0;
    }

    /**
     * The rate the active macOS or default display may refresh at: for macOS with a
     * connected presentation display, uses that external display's active mode rate
     * (capped at 60 Hz under battery saver); otherwise uses DEFAULT_DISPLAY's highest
     * mode at its current resolution at or under the peak the system allows (`saver`:
     * capped at 60 Hz). 0 with no display.
     */
    static float allowedRate(Context c, boolean saver) {
        Display d = Device.current(c) == Device.MAC ? MacExternalDisplay.pickDisplay(c) : null;
        boolean external = d != null;
        if (d == null) {
            DisplayManager dm = c.getSystemService(DisplayManager.class);
            d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        }
        if (d == null) return 0;
        Display.Mode now = d.getMode();
        if (now == null) return 0;
        float active = now.getRefreshRate();
        if (external) return saver ? Math.min(active, 60f) : active;
        float peak = Settings.System.getFloat(c.getContentResolver(), "peak_refresh_rate", 0);
        if (saver) peak = Math.min(peak == 0 ? 60 : peak, 60);
        float allowed = 0;
        // No known cap (no setting): keep the fastest mode at this resolution, as
        // before. With a cap but no mode fitting under it, clamp to the cap.
        for (Display.Mode m : d.getSupportedModes())
            if (m.getPhysicalWidth() == now.getPhysicalWidth()
                    && m.getPhysicalHeight() == now.getPhysicalHeight()
                    && (peak == 0 || m.getRefreshRate() <= peak + 1))
                allowed = Math.max(allowed, m.getRefreshRate());
        if (allowed == 0) allowed = peak == 0 ? active : Math.min(active, peak);
        return allowed;
    }

    /** An APK reinstall can change all the timestamps without changing any GPU code. */
    private static void invalidateStaleCache(Context c, File dir, File host, File bundleDst) {
        File bundleBin = new File(bundleDst, "reims-graphics");
        if (!bundleBin.exists()) bundleBin = new File(bundleDst, "Contents/MacOS/reims-graphics");
        File apk = new File(c.getApplicationInfo().sourceDir);
        String fp = "v2|" + apk.getPath() + "|" + apk.length() + ":" + apk.lastModified()
                + "|" + host.length() + ":" + host.lastModified()
                + "|" + bundleBin.length() + ":" + bundleBin.lastModified()
                + "|" + Build.FINGERPRINT;
        File marker = new File(dir, ".cache-version");
        List<String> prev = Kernel.lines(marker);
        if (prev.size() == 2 && fp.equals(prev.get(0))) return;
        String key = null;
        try {
            key = GpuCacheKey.content(host, bundleBin, Build.FINGERPRINT);
        } catch (IOException e) {
            Log.w(TAG, "cannot verify GPU cache compatibility", e);
        }
        if (key == null || prev.size() != 2 || !key.equals(prev.get(1))) {
            marker.delete();
            File cacheDir = new File(dir, ".cache");
            File rt = new File(cacheDir, "reims-vgpu-rt"), mesa = new File(cacheDir, "mesa");
            deleteTree(rt);
            deleteTree(mesa);
            if (key == null || rt.exists() || mesa.exists()) return;
        }
        try (FileOutputStream out = new FileOutputStream(marker)) {
            out.write((fp + "\n" + key + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write gpu cache version marker", e);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (!Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        f.delete();
    }

    /** The bundle's files (those under `from` in the package) into `to`, where they differ; false where the package has none. */
    private static boolean installBundle(Context c, String from, File to) throws IOException {
        File stamp = BundleAssets.stampFile(new File(c.getFilesDir(), "bundle-stamps"), from, to);
        return BundleAssets.install(
                new File(c.getApplicationInfo().sourceDir), from, to, false, GuestFiles::chmod, stamp) > 0;
    }

    /** Bytes re-read before the last offset, so a marker split across two reads is still seen. */
    private static final int LOST_DEVICE_OVERLAP = 128;

    /**
     * Whether this boot's GPU's host log says the device was lost (MainActivity.watchBoot): the
     * guest keeps running on a lost device with its screen frozen. `offset` holds the byte up to
     * which the log has been checked (its element 0 updated); the file is re-read from a small
     * overlap before it, or from 0 if the log shrank (truncated or replaced). When it has not
     * grown, nothing is read or allocated. `null` checks the whole log.
     */
    static boolean lostDevice(File home, long[] offset) {
        File log = new File(home, "gpu-host.log");
        long len = log.length();
        long from = offset != null && offset.length > 0 ? offset[0] : 0;
        if (len < from) from = 0;  // truncated or rotated
        if (len == from) {
            if (offset != null && offset.length > 0) offset[0] = from;
            return false;
        }
        boolean lost = saysRange(log, Math.max(0, from - LOST_DEVICE_OVERLAP), len, "(rt-device-lost)");
        if (offset != null && offset.length > 0) offset[0] = len;
        return lost;
    }

    /**
     * Whether `log`, from byte `from` to byte `to`, says `what`; reads it in 64 KiB chunks with
     * an overlap of `what`'s length less one, so a marker straddling a chunk is still found.
     */
    private static boolean saysRange(File log, long from, long to, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            long end = Math.min(to, r.length());
            long pos = Math.max(0, from);
            int overlap = Math.max(0, what.length() - 1);
            while (pos < end) {
                r.seek(pos);
                byte[] b = new byte[(int) Math.min(65536, end - pos)];
                r.readFully(b);
                if (new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what))
                    return true;
                if (pos + b.length >= end) break;
                pos += b.length - overlap;
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /** Whether `log`, from byte `from` on (its first 64 KiB of that), says `what`. */
    private static boolean says(File log, long from, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            r.seek(Math.min(from, r.length()));
            byte[] b = new byte[(int) Math.min(r.length() - r.getFilePointer(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;
        }
    }
}
