// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;

public class RendererTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        File home = Files.createTempDirectory(new File(args[0]).toPath(), "renderer").toFile();
        File log = new File(home, "child");
        String first = "gpu-host: attempt=A.1\ngpu-host: admission source=profile shaderInt64=0\n"
                + "gpu-host: stage name=device_create phase=begin\n"
                + "the device is below the runtime's floor: it lacks VkPhysicalDeviceFeatures.shaderInt64\n"
                + "gpu-host: no graphics device (status 1)\n";
        Files.write(log.toPath(), first.getBytes(StandardCharsets.UTF_8));
        String failed = B1Renderer.evidence(log, 0, "A.1");
        check(failed.contains("shaderInt64=0") && failed.contains("lacks VkPhysicalDeviceFeatures.shaderInt64"), failed);
        long from = log.length();
        String second = "gpu-host: attempt=A.2\ngpu-host: admission source=profile shaderInt64=0\n"
                + "reims-vgpu: probe[device] name=runtime_device\nreims-vgpu: probe[accept] roaa=true\n"
                + "gpu-host: listening on socket\nVK_ERROR_incomplete";
        Files.write(log.toPath(), (first + second).getBytes(StandardCharsets.UTF_8));
        String ready = B1Renderer.evidence(log, from, "A.2");
        check(ready.contains("stage=listening first_error=unobserved") && !ready.contains("lacks")
                && ready.contains("runtime_device") && ready.contains("roaa=true"), ready);
        check(B1Renderer.evidence(log, 0, "A.2").contains("attempt_mismatch"), "stale log");
        check(B1Renderer.evidence(log, log.length(), "A.3").contains("unknown"), "blank output");
        B1Renderer old = new B1Renderer(home, B1Renderer.RUNTIME, "A", "1");
        B1Renderer current = new B1Renderer(home, B1Renderer.RUNTIME, "B", "2");
        old.note("stale exit");
        HashMap<String, String> env = new HashMap<>();
        current.begin(env, false, false, true);
        current.begin(env, true, false, false);
        check("B.2".equals(env.get("IDROID_B1P_ATTEMPT")), "retry identity");
        current.cpu("host_not_ready");
        current.note(new String(new char[32768]));
        byte[] bytes = Files.readAllBytes(new File(home, B1Renderer.RUNTIME).toPath());
        String record = new String(bytes, StandardCharsets.UTF_8);
        check(bytes.length <= 32768 && !record.contains("stale") && record.contains("B.1 pass=1_full")
                && record.contains("B.2 pass=2_apps") && record.contains("resolved=cpu"), "run identity or bound");
        System.out.println("Renderer attempt and evidence fixtures passed");
    }
}
