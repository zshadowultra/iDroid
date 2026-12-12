package dev.idroid.panel;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first. Its
 * processes are children of the app's process and share its identity and sandbox. So is
 * the GPU's host (Gpu), started before them where the device has a GPU for it.
 */
final class Kernel {
    private static final String TAG = "iDroid";
    private static Process process;  // the first ikernel process (launchd), if this app process started it

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    static File home(Context c) {
        return c.getFilesDir();
    }

    /** Is the firmware's root file system in place (scripts/demo.sh puts it there)? */
    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    /** Boots iOS unless it is running already (from this or an earlier app process). */
    static synchronized State boot(Context c) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        if (process != null && process.isAlive()) return State.RUNNING;
        if (panelAnswers()) return State.RUNNING;
        killAll();  // what is left of a boot that no longer serves the panel
        File home = home(c);
        HomeReady.forget(c);  // the new system says again when its Home Screen is up
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        File rootDir = new File(home, "root");
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(rootDir.getPath());
        cmd.add("--affinity");
        cmd.add(cfg.affinityAuto ? "auto" : "off");
        if (cfg.lowRamMode) cmd.add("--low-ram");
        cmd.add("--stat-cache");
        cmd.add(cfg.statCacheEnabled ? "1" : "0");
        cmd.add("--fast-launch");
        cmd.add(cfg.fastLaunchEnabled ? "1" : "0");
        if (cfg.fastLaunchEnabled && cfg.patchOffsetCache) {
            File patchDir = DeviceProfile.patchCacheDir(c);
            patchDir.mkdirs();
            cmd.add("--patch-cache");
            cmd.add(patchDir.getPath());
        }
        // Overlap guest asset/profile sync with GPU host Vulkan initialization before spawning launchd.
        Thread guestPrep = new Thread(() -> {
            GuestFiles.install(c, rootDir);  // the speaker's driver, the app installer
            GuestFiles.syncLaunchdProfile(c, rootDir, cfg.lowRamMode, cfg.minimalServices);
        }, "guest-prep");
        guestPrep.start();
        java.util.List<String> gpuOpts = Gpu.start(c, home);  // hardware rendering, where the GPU's host starts
        try {
            guestPrep.join();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        cmd.addAll(gpuOpts);
        cmd.addAll(lines(new File(home, "ikernel.args")));
        java.util.List<String> program = lines(new File(home, "ikernel.run"));
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        try {
            process = new ProcessBuilder(cmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "ikernel.log"))
                    .start();
            Log.i(TAG, "booted: " + ikernel);
            return State.RUNNING;
        } catch (IOException e) {
            Log.e(TAG, "cannot start ikernel", e);
            return State.FAILED;
        }
    }

    /**
     * For debugging, two files beside the root, absent normally, one argument per line:
     * ikernel.args, options for ikernel (tracing and the like), and ikernel.run, a guest
     * program and its arguments to run instead of launchd (a test, in the app's sandbox).
     * (A third, gpu-host.args, is the GPU's host's: Gpu.)
     */
    static java.util.List<String> lines(File f) {
        java.util.List<String> args = new java.util.ArrayList<>();
        if (!f.exists()) return args;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    /** Powers the phone off: ends every guest process. */
    static synchronized void shutdown() {
        killAll();
        process = null;
    }

    private static boolean panelAnswers() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PanelLink.PORT), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Every guest process is an ikernel process of this app (others are not visible in
     * /proc); the GPU's host and its helpers go with them.
     */
    private static void killAll() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        java.util.List<Integer> gpuHostPids = new java.util.ArrayList<>();
        java.util.List<Integer> otherPids = new java.util.ArrayList<>();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe.endsWith("/libgpuhost.so")) {
                    gpuHostPids.add(pid);
                } else {
                    boolean ours = exe.endsWith("/libikernel.so");
                    for (String program : Gpu.PROGRAMS) ours |= exe.endsWith("/" + program);
                    if (ours) otherPids.add(pid);
                }
            } catch (ErrnoException x) {
                // not ours, or gone
            }
        }
        // Gracefully SIGTERM libgpuhost.so first so it flushes compiled PSO blobs atomically (<= 1500 ms).
        for (int pid : gpuHostPids) {
            try {
                Os.kill(pid, OsConstants.SIGTERM);
            } catch (ErrnoException ignored) {
            }
        }
        for (int pid : otherPids) {
            android.os.Process.killProcess(pid);
        }
        if (!gpuHostPids.isEmpty()) {
            long deadline = android.os.SystemClock.uptimeMillis() + 1500L;
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                boolean anyAlive = false;
                for (int pid : gpuHostPids) {
                    if (new File("/proc/" + pid).exists()) {
                        anyAlive = true;
                        break;
                    }
                }
                if (!anyAlive) break;
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            for (int pid : gpuHostPids) {
                if (new File("/proc/" + pid).exists()) {
                    android.os.Process.killProcess(pid);
                }
            }
        }
    }
}
