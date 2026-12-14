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
                + "gpu-host: admission shader_replace_requested=0 shader_dir_enabled=0 "
                + "shader_resolver_state=not_wired shader_resolver_calls=0 shader_replace_hits=0\n"
                + "vulkan_adapt: admission raw_api=1.2.0 effective_api=1.3.0 adapter_active=1\n"
                + "libidroid_vulkan: admission loader_source=system adapter_requested=1\n"
                + "reims-vgpu: probe[device] name=runtime_device\nreims-vgpu: probe[accept] roaa=true\n"
                + "reims-vgpu: glass-diag candidate=1 eligible=0 scaled=0\n"
                + "gpu-host: listening on socket\nVK_ERROR_incomplete";
        Files.write(log.toPath(), (first + second).getBytes(StandardCharsets.UTF_8));
        String ready = B1Renderer.evidence(log, from, "A.2");
        check(ready.contains("stage=listening first_error=unobserved") && !ready.contains("lacks")
                && ready.contains("runtime_device") && ready.contains("roaa=true")
                && ready.contains("shader_dir_enabled=0") && ready.contains("raw_api=1.2.0")
                && ready.contains("loader_source=system") && ready.contains("glass-diag candidate=1"), ready);
        check(B1Renderer.evidence(log, 0, "A.2").contains("attempt_mismatch"), "stale log");
        check(B1Renderer.evidence(log, log.length(), "A.3").contains("unknown"), "blank output");
        // Mode, not the small floor alone, decides the classification.
        check("gpu_full_requested".equals(B1Renderer.resolvedFor(Gpu.Probe.YES)), "full");
        check("gpu_apps_cpu_compositor".equals(B1Renderer.resolvedFor(Gpu.Probe.APPS)), "apps");
        check("gpu_services_only".equals(B1Renderer.resolvedFor(Gpu.Probe.SERVICES)), "services");
        check("gpu_experimental".equals(B1Renderer.resolvedFor(Gpu.Probe.EXPERIMENTAL)), "experimental");
        B1Renderer old = new B1Renderer(home, B1Renderer.RUNTIME, "A", "1");
        B1Renderer current = new B1Renderer(home, B1Renderer.RUNTIME, "B", "2");
        old.note("stale exit");
        HashMap<String, String> env = new HashMap<>();
        current.begin(env, new Gpu.Attempt(Gpu.Driver.SYSTEM, false, false, Gpu.Probe.APPS), true);
        current.begin(env, new Gpu.Attempt(Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS), false);
        current.begin(env, new Gpu.Attempt(Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL), false);
        check("B.3".equals(env.get("IDROID_B1P_ATTEMPT")), "retry identity");
        // A later chosen attempt stays visible with its own driver identity.
        current.resolved(new Gpu.Attempt(Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL));
        current.cpu("host_not_ready");
        current.note(new String(new char[32768]));
        byte[] bytes = Files.readAllBytes(new File(home, B1Renderer.RUNTIME).toPath());
        String record = new String(bytes, StandardCharsets.UTF_8);
        check(bytes.length <= 32768 && !record.contains("stale") && record.contains("stage=runtime")
                && record.contains("B.1 mode=APPS driver=system small=false adapt=false shim_requested=false")
                && record.contains("B.2 mode=APPS driver=system small=true adapt=true shim_requested=true")
                && record.contains("B.3 mode=EXPERIMENTAL driver=panvk")
                && record.contains("attempt=B.3 resolved=gpu_experimental")
                && record.contains("resolved=cpu") && record.contains("evidence_omitted=at_least_1"),
                "run identity or bound: " + record);
        // Setup evidence is a separate record from the runtime one.
        B1Renderer setup = new B1Renderer(home, B1Renderer.PROBE, "C", "3");
        setup.begin(env, new Gpu.Attempt(Gpu.Driver.SYSTEM, true, false, Gpu.Probe.SERVICES), false);
        setup.resolved(new Gpu.Attempt(Gpu.Driver.SYSTEM, true, false, Gpu.Probe.SERVICES));
        String probe = new String(Files.readAllBytes(new File(home, B1Renderer.PROBE).toPath()),
                StandardCharsets.UTF_8);
        check(probe.contains("stage=setup_probe") && probe.contains("resolved=gpu_services_only"), probe);
        check(new String(Files.readAllBytes(new File(home, B1Renderer.RUNTIME).toPath()),
                StandardCharsets.UTF_8).contains("attempt=B.3"), "setup overwrote runtime");
        System.out.println("Renderer attempt and evidence fixtures passed");
    }
}
