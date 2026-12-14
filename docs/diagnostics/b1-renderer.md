# Brief 1 renderer admission

Base `a4a8504f`. The B1-P source map describes the earlier baseline. This supplement covers the fork.

## Reading a Share logs archive

Match renderer-probe.log to the parent probe UUID and renderer-runtime.log to the B1-P launch UUID. Check the installed build and timestamps first. Setup can predate an upgrade or boot. Each launch uses a numbered attempt. The renderer records are capped at 32 KiB each and inspect the first 64 KiB of each child's output. Missing, mismatched or incomplete output is inconclusive. Consult the raw host logs for longer messages. The exit code after a ready setup probe can reflect intentional shutdown.

1. Gpu.java:97–150 handles CPU configuration, missing prerequisites, crash rollback and driver selection. Gpu.java:155–230 starts the display host. Setup at Gpu.java:309–360 uses a separate socket and no display or custom driver. Compare the loader, fallback, profile and runtime device lines for each attempt. A profile samples the first enumerated device before the optional shim. The translator reports its own device, acceptance and refusal through patch 0056 at lines 283, 326 and 409. The actual create call is gpu/host/gpu-host.cpp:848. A generic create error cannot identify a missing feature.
2. At bde0c02, Gpu.java:116 and 186 retry only WATCH. The fork also retries PHONE. Gpu.java:267 sets M2V_TIERED_FLOOR on both passes. Line 523 adds M2V_SMALL_FLOOR on pass two. Patch 0056:325 calls decide_under(device, small() || tiered()). Thus the pass label 1_full denotes the requested first pass. The floor decision already sees true under normal tiered settings. A successful retry adds --gpu-not backboardd at Gpu.java:212. App GPU and CPU composition can coexist.
3. Compare the requested settings with gpu-host.cpp:4251–4257 and 4330–4338, the actual mapped surface size before device creation and subsequent pressure-update lines. Environment values describe inputs. Effective shader use and visible glass need device evidence. Kernel.java:177–205 appends overrides. kernel/main.cpp:301–303 records host connection and guest refresh after parsing.
4. gpu-host.cpp:2713, 3639 and 3654 separately mark the first timed successful guest command, display post and copy acknowledgement. Timestamps can be unavailable. There is no per-command join to scanout. kernel/iokit.cpp:3256 counts swap routes and line 1317 counts host display fallbacks. Check the B1-P counters even if a long boot has rotated the raw log tail. A listening host alone proves neither guest GPU work nor a visible frame.

## Vulkan audit

Android NDK r29 arm64 showed 820 bytes in the original properties declaration versus 824 in the SDK. The opaque limits area now starts at 296 (gpu/host/device_profile.cpp:70). Compile tests/b1p/probe/profile_abi.cpp with the NDK arm64 C++ compiler and -std=c++17 -I. -fsyntax-only. The core shaderInt64 offset matched before and after. Both feature query paths read it directly at lines 418 and 441. Lines 578–604 classify the profile. Extension-derived profile estimates are distinct from enabled runtime features.

In the inspected metal2vulkan checkout ea94597, paths relative to crates/ show the following uses.

- metal2vulkan-runtime/src/floor.rs:612 and 1648–1649 require the feature and report a refusal. Repository patches 0049 and 0056 preserve it.
- metal2vulkan/src/device/derive.rs:95,142 requires buffer device addresses and ShaderInt64 for identity domains. lower/access/psb.rs:57,97,136,197 constructs and uses 64-bit integer types for address and range arithmetic. spirv/requirements/mod.rs:487 and registry_generated.rs:496 connect SPIR-V Int64 to the Vulkan feature. This is a real shader dependency. No floor or shader change was made.

## Verification boundary

Java integration and ZIP fixtures, native and JVM metrics fixtures, GPU host source-order checks, arm64 ABI compile, Android kernel build, Android host-test compilation and JNI link passed. GPU host linked against the available prebuilt reims library using a temporary header updated with repository patch 0015. This does not verify a full dependency rebuild. No connected Android device was available. Compare fresh Setup and boot archives on the same Nothing Phone 2a with matching settings and workloads before attributing the regression, measuring overhead, or claiming a performance or glass improvement.

## Files in this change

	iDroid worktree
    .github/workflows/apk.yml
    CMakeLists.txt
    app/jni/b1p_metrics.c
    app/jni/display.c
    app/src/dev/idroid/panel/B1Animation.java
    app/src/dev/idroid/panel/B1Input.java
    app/src/dev/idroid/panel/B1Memory.java
    app/src/dev/idroid/panel/B1NativeMetrics.java
    app/src/dev/idroid/panel/B1Phases.java
    app/src/dev/idroid/panel/B1Probe.java
    app/src/dev/idroid/panel/B1Renderer.java
    app/src/dev/idroid/panel/B1Report.java
    app/src/dev/idroid/panel/B1Session.java
    app/src/dev/idroid/panel/B1Stats.java
    app/src/dev/idroid/panel/Gpu.java
    app/src/dev/idroid/panel/HomeReady.java
    app/src/dev/idroid/panel/IdroidApp.java
    app/src/dev/idroid/panel/Kernel.java
    app/src/dev/idroid/panel/LogShare.java
    app/src/dev/idroid/panel/MainActivity.java
    app/src/dev/idroid/panel/PanelLink.java
    app/src/dev/idroid/panel/PanelView.java
    app/src/dev/idroid/panel/SettingsActivity.java
    app/src/dev/idroid/panel/SetupActivity.java
    docs/diagnostics/b1-p-map.md
    docs/diagnostics/b1-p-verification.md
    docs/diagnostics/b1-renderer.md
    gpu/host/device_profile.cpp
    gpu/host/device_profile.h
    gpu/host/display_out.hpp
    gpu/host/gpu-host.cpp
    kernel/bsd.cpp
    kernel/diagnostics/b1p_frame.h
    kernel/diagnostics/b1p_icons.h
    kernel/diagnostics/b1p_metrics.h
    kernel/diagnostics/b1p_shared.cpp
    kernel/diagnostics/b1p_shared.h
    kernel/gpu.cpp
    kernel/gpu.h
    kernel/gpu_link.h
    kernel/hostlink.cpp
    kernel/hostlink.h
    kernel/iokit.cpp
    kernel/mach.cpp
    kernel/main.cpp
    kernel/proc.cpp
    kernel/proc.h
    kernel/profile.cpp
    kernel/stat_cache.cpp
    kernel/stat_cache.h
    kernel/trap.cpp
    kernel/trap.h
    scripts/build-apk.sh
    scripts/build-gpu.sh
    scripts/test-host.sh
    tests/b1p/integration/ReportTest.java
    tests/b1p/integration/run.sh
    tests/b1p/metrics/InputTest.java
    tests/b1p/metrics/MetricsTest.java
    tests/b1p/metrics/SessionTest.java
    tests/b1p/metrics/metrics_test.cpp
    tests/b1p/metrics/run.sh
    tests/b1p/metrics/shared_test.cpp
    tests/b1p/probe/ProbeTest.java
    tests/b1p/probe/RendererTest.java
    tests/b1p/probe/host_stage_test.py
    tests/b1p/probe/profile_abi.cpp
    tests/host/iokittest.cpp
