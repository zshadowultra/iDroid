// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** Separate Setup and boot records. Only startup and child exit touch disk. */
final class B1Renderer {
    static final String RUNTIME = "renderer-runtime.log", PROBE = "renderer-probe.log";
    private static final int LIMIT = 32768;
    private final File file;
    private final String run;
    private int attempt;
    private long started;
    private static B1Renderer runtime, probe;

    B1Renderer(File home, String name, String run, String build) {
        this.run = run;
        file = new File(home, name);
        synchronized (B1Renderer.class) {
            if (RUNTIME.equals(name)) runtime = this; else probe = this;
            write("run=" + run + " build=" + build + " utc_ms=" + System.currentTimeMillis(), false);
        }
    }

    private void write(String line, boolean append) {
        synchronized (B1Renderer.class) {
            if (this != runtime && this != probe) return; // delayed exit from an older boot
            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            try {
                if ((append ? file.length() : 0) + bytes.length > LIMIT) return;
                try (FileOutputStream out = new FileOutputStream(file, append)) { out.write(bytes); }
            } catch (IOException | SecurityException ignored) { /* never change admission */ }
        }
    }

    void note(String line) { write(line, true); }

    void settings(DeviceProfile.Config c, PhoneDisplay display) {
        note("requested=" + c.gpuMode + " preset=" + c.preset + " profile="
                + (c.preset == DeviceProfile.Preset.AUTO ? "auto" : "off")
                + " refresh_cap_hz=" + c.refreshCapHz + " quality=" + (display == null ? "unknown" : display.quality)
                + " panel=" + (display == null ? "unknown" : display.spec()) + " surface_mib=" + c.surfaceRamMib
                + " glass_scale=" + c.glassScale + " adaptive=" + c.glassAdaptive + " replace=" + c.shaderReplace
                + " attachment=" + c.attachmentMode + " auto_bake=" + c.autoBakeShaders
                + " fast_launch=" + c.fastLaunchEnabled + " driver_config="
                + (DriverManager.STOCK_ID.equals(c.activeDriverId) ? "stock" : "custom")
                + " prewarm=" + (c.fastLaunchEnabled && c.idlePsoPrewarm));
    }

    List<String> cpu(String reason) {
        note("resolved=cpu reason=" + reason);
        return java.util.Collections.emptyList();
    }

    void begin(Map<String, String> env, boolean small, boolean turnip, boolean custom) {
        started = System.nanoTime();
        String id = run + "." + ++attempt;
        env.put("IDROID_B1P_ATTEMPT", id);
        note("attempt=" + id + " pass=" + (small ? "2_apps" : "1_full")
                + " driver=" + (custom ? "custom" : "stock") + " shim_turnip=" + turnip + " launch=pending");
    }

    void ready(Process child, boolean small) {
        note("attempt=" + run + "." + attempt + " resolved=" + (small ? "gpu_apps_cpu_compositor" : "gpu") + " reason=host_listening");
        int number = attempt;
        Thread watcher = new Thread(() -> {
            try { note("attempt=" + run + "." + number + " runtime_exit=" + child.waitFor()); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }, "renderer exit");
        watcher.setDaemon(true);
        try { watcher.start(); }
        catch (SecurityException ignored) { note("exit_observer=unavailable"); }
    }

    void outcome(File log, long from, Process p, B1Probe.State state) {
        String exit = p == null || p.isAlive() ? "unknown" : Integer.toString(p.exitValue());
        note("attempt=" + run + "." + attempt + " launch=" + (p == null ? "failed" : "started")
                + " elapsed_us=" + (System.nanoTime() - started) / 1000 + " readiness=" + state.label + " exit=" + exit + " " + evidence(log, from, run + "." + attempt));
    }

    // Read only this child's startup prefix. An empty file, stale writer or a loader failure
    // before main cannot establish a capability failure. Preserve the first explicit error.
    static String evidence(File log, long from, String id) {
        String stage = "unknown", rejection = null;
        StringBuilder facts = new StringBuilder();
        try (RandomAccessFile in = new RandomAccessFile(log, "r")) {
            in.seek(from);
            byte[] bytes = new byte[(int)Math.min(65536L, Math.max(0L, in.length() - from))];
            in.readFully(bytes);
            String prefix = new String(bytes, StandardCharsets.UTF_8);
            int last = prefix.lastIndexOf('\n');
            if (last < 0) return "stage=unknown reason=no_complete_line";
            for (String line : prefix.substring(0, last).split("\n")) {
                if (line.startsWith("gpu-host: attempt=")) {
                    if (!line.equals("gpu-host: attempt=" + id)) return "stage=unknown reason=attempt_mismatch";
                    stage = "native_entry";
                }
                if (stage.equals("unknown")) continue;
                if (line.startsWith("gpu-host: stage name=") || line.startsWith("gpu-host: listening on "))
                    stage = line.startsWith("gpu-host: listening") ? "listening" : B1Probe.clean(line.substring(16));
                if (line.startsWith("reims-vgpu: probe[query] ")) stage = B1Probe.clean(line);
                if (facts.length() < 1800 && (line.startsWith("reims-vgpu: probe[device]")
                        || line.startsWith("reims-vgpu: probe[accept]") || line.startsWith("reims-vgpu: probe[refuse]")))
                    facts.append("\n  ").append(B1Probe.clean(line));
                if (line.startsWith("gpu-host: admission ") && facts.length() < 1500)
                    facts.append("\n  ").append(B1Probe.clean(line.substring(20)));
                if (line.startsWith("gpu-host: terminal ") || line.startsWith("gpu-host: device-create ")) {
                    if (facts.length() < 1800) facts.append("\n  ").append(B1Probe.clean(line.substring(10)));
                }
                if (rejection == null && line.length() < 8192 && B1Probe.failureLine(line))
                    rejection = B1Probe.clean(line);
            }
        } catch (IOException | SecurityException ignored) { return "stage=unknown reason=output_unavailable"; }
        return "stage=" + stage + " first_error=" + (rejection == null ? "unobserved" : rejection) + facts;
    }
}
