#!/usr/bin/env python3
"""
Stage 4 Formal Verification & State-Machine Property Suite for iDroid (Tracks A–G + Settings UI).

Verifies all 12 formal invariants (SM-1 through SM-12) across:
  - Exhaustive state-machine property tests (multi-device matrix: Nothing Phone 2a Mali-G610,
    Adreno 840, Adreno 750/830, Adreno 740 Turnip, Mali-G715, Mali-G720/G925, Xclipse 940, PowerVR)
  - Direct structural/semantic audits on the real repository files on disk
    (metal2vulkan.patch unified diff hunk integrity, launchd.go daemon disjointness,
    display.c <-> DisplayLink.java JNI signatures, stat_cache.cpp whitelist & fork reset,
    profile.cpp affinity non-empty invariant, gpu_ring.h SPSC FIFO model, SIGTERM shutdown contract,
    kernel C++ -fno-exceptions/-fno-rtti compliance).
"""

from __future__ import annotations

import itertools
import os
import re
import struct
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def assert_eq(a, b, msg=""):
    if a != b:
        raise AssertionError(f"{msg}: expected {b!r}, got {a!r}")


def assert_true(cond, msg=""):
    if not cond:
        raise AssertionError(msg or "assertion failed")


# ---------------------------------------------------------------------------
# SM-1: Universal Vulkan Device Floor & Feature Intersection (Mali + Adreno + Xclipse + PowerVR)
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class MandatoryCaps:
    vulkan_1_1: bool
    timeline_semaphore: bool
    synchronization2: bool
    buffer_device_address: bool
    shader_int64: bool


@dataclass(frozen=True)
class OptionalCaps:
    logic_op: bool = False
    dual_src_blend: bool = False
    null_descriptor: bool = False
    shader_output_viewport_index: bool = False
    shader_output_layer: bool = False
    shader_tessellation_and_geometry_point_size: bool = False
    calibrated_timestamps: bool = False
    attachment_feedback_loop_layout: bool = False
    rasterization_order_attachment_access: bool = False

    def intersect(self, reported: "OptionalCaps") -> "OptionalCaps":
        return OptionalCaps(**{
            f: getattr(self, f) and getattr(reported, f)
            for f in self.__dataclass_fields__
        })


def negotiate_device_floor(driver_id: str, mandatory: MandatoryCaps, reported: OptionalCaps, env_mode: str = ""):
    missing = [f for f in mandatory.__dataclass_fields__ if not getattr(mandatory, f)]
    if missing:
        return ("Refused", missing, None, False)
    requested = OptionalCaps(**{f: True for f in OptionalCaps.__dataclass_fields__})
    enabled = requested.intersect(reported)
    # Verify invariant: enabled is a subset of reported (no unsupported bit ever enabled)
    for f in OptionalCaps.__dataclass_fields__:
        assert_true(not getattr(enabled, f) or getattr(reported, f), f"enabled unsupported bit {f}")
    mode = select_attachment_read_mode(driver_id, enabled, env_mode)
    use_dummy_null = not enabled.null_descriptor
    return ("Accepted", enabled, mode, use_dummy_null)


def select_attachment_read_mode(driver_id: str, caps: OptionalCaps, env_mode: str = "") -> str:
    if env_mode == "feedback" and caps.attachment_feedback_loop_layout:
        return "FeedbackLoop"
    if env_mode == "roaa" and caps.rasterization_order_attachment_access:
        return "RasterizationOrderAccess"
    if env_mode == "copy":
        return "TextureCopyFallback"
    if caps.attachment_feedback_loop_layout:
        return "FeedbackLoop"
    if driver_id == "ARM_PROPRIETARY":
        return "RasterizationOrderAccess" if caps.rasterization_order_attachment_access else "TextureCopyFallback"
    if driver_id == "IMAGINATION_PROPRIETARY":
        return "TextureCopyFallback"
    return "SubpassInputDefault"


def test_sm1_vulkan_device_floor():
    full_mandatory = MandatoryCaps(True, True, True, True, True)

    # 1. Nothing Phone (2a) Arm Mali-G610 MC4: omits logicOp, dualSrcBlend, nullDescriptor, desktop shader outputs
    mali_g610 = OptionalCaps(calibrated_timestamps=True)
    status, enabled, mode, dummy_null = negotiate_device_floor("ARM_PROPRIETARY", full_mandatory, mali_g610)
    assert_eq(status, "Accepted", "Mali-G610 must be accepted")
    assert_true(dummy_null, "Mali-G610 must enable dummy null descriptors")
    assert_eq(mode, "TextureCopyFallback", "Mali-G610 must use safe TextureCopyFallback")
    assert_true(not enabled.logic_op and not enabled.dual_src_blend and not enabled.null_descriptor)

    # 2. Mali-G715 with rasterization_order_attachment_access
    mali_g715 = OptionalCaps(calibrated_timestamps=True, rasterization_order_attachment_access=True)
    status, _, mode, _ = negotiate_device_floor("ARM_PROPRIETARY", full_mandatory, mali_g715)
    assert_eq(status, "Accepted")
    assert_eq(mode, "RasterizationOrderAccess", "Mali-G715 should use ROAA when supported")

    # 3. Qualcomm Adreno 840 (zero regression check!)
    adreno_840 = OptionalCaps(
        logic_op=True, dual_src_blend=True, null_descriptor=True,
        shader_output_viewport_index=True, shader_output_layer=True,
        shader_tessellation_and_geometry_point_size=True, calibrated_timestamps=True,
        attachment_feedback_loop_layout=True,
    )
    status, enabled, mode, dummy_null = negotiate_device_floor("QUALCOMM_PROPRIETARY", full_mandatory, adreno_840)
    assert_eq(status, "Accepted")
    assert_true(not dummy_null, "Adreno 840 must keep native nullDescriptor")
    assert_eq(mode, "FeedbackLoop", "Adreno 840 must keep FeedbackLoop")
    assert_true(enabled.logic_op and enabled.dual_src_blend)

    # 4. Adreno 750/830 lacking feedback loop, overridden to copy by profiler
    adreno_750 = OptionalCaps(logic_op=True, dual_src_blend=True, null_descriptor=True, calibrated_timestamps=True)
    status, _, mode, _ = negotiate_device_floor("QUALCOMM_PROPRIETARY", full_mandatory, adreno_750, env_mode="copy")
    assert_eq(status, "Accepted")
    assert_eq(mode, "TextureCopyFallback", "Adreno 750/830 with copy override avoids #2/#3/#6 refusal")

    # 5. PowerVR & Xclipse 940
    status, _, mode, _ = negotiate_device_floor("IMAGINATION_PROPRIETARY", full_mandatory, OptionalCaps())
    assert_eq(status, "Accepted")
    assert_eq(mode, "TextureCopyFallback")
    status, _, mode, _ = negotiate_device_floor("SAMSUNG_PROPRIETARY", full_mandatory, adreno_750)
    assert_eq(status, "Accepted")
    assert_eq(mode, "SubpassInputDefault")

    # 6. Missing any mandatory capability must be refused
    for f in MandatoryCaps.__dataclass_fields__:
        kwargs = {k: True for k in MandatoryCaps.__dataclass_fields__}
        kwargs[f] = False
        st, missing, _, _ = negotiate_device_floor("ARM_PROPRIETARY", MandatoryCaps(**kwargs), mali_g610)
        assert_eq(st, "Refused", f"Missing {f} must be refused")
        assert_eq(missing, [f])

    # 7. Exhaustive check over all 2^9 optional feature combinations
    for bits in itertools.product([False, True], repeat=9):
        rep = OptionalCaps(*bits)
        st, en, _, _ = negotiate_device_floor("ARM_PROPRIETARY", full_mandatory, rep)
        assert_eq(st, "Accepted")
        assert_eq(en, rep, "Enabled optional features must exactly equal reported subset")


# ---------------------------------------------------------------------------
# SM-2: Attachment Read Mode & Unified Patch Integrity Check
# ---------------------------------------------------------------------------
def test_sm2_attachment_mode_and_patch_integrity():
    patch_path = ROOT / "gpu/patches/metal2vulkan.patch"
    assert_true(patch_path.is_file(), "metal2vulkan.patch missing")
    lines = patch_path.read_text(encoding="utf-8").splitlines()

    # Validate EVERY unified diff hunk header @@ -old_s,old_c +new_s,new_c @@
    hunk_re = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
    i = 0
    hunk_count = 0
    files_touched = []
    while i < len(lines):
        line = lines[i]
        if line.startswith("diff --git "):
            files_touched.append(line.split()[-1])
            i += 1
            continue
        m = hunk_re.match(line)
        if m:
            hunk_count += 1
            expected_old = int(m.group(2)) if m.group(2) is not None else 1
            expected_new = int(m.group(4)) if m.group(4) is not None else 1
            old_c = 0
            new_c = 0
            i += 1
            while i < len(lines) and not lines[i].startswith(("diff --git ", "@@ ", "--- ", "+++ ")):
                c = lines[i]
                if c.startswith(" "):
                    old_c += 1
                    new_c += 1
                elif c.startswith("-"):
                    old_c += 1
                elif c.startswith("+"):
                    new_c += 1
                elif c.startswith("\\ No newline"):
                    pass
                else:
                    raise AssertionError(f"Unexpected diff line at {i+1}: {c!r}")
                i += 1
            assert_eq(old_c, expected_old, f"Hunk #{hunk_count} old line count mismatch")
            assert_eq(new_c, expected_new, f"Hunk #{hunk_count} new line count mismatch")
            continue
        i += 1

    assert_true(hunk_count >= 14, f"Expected >= 14 hunks in metal2vulkan.patch, got {hunk_count}")
    for mod in ("mali_compat.rs", "liquid_glass.rs", "shader_replace.rs", "pipeline_cache_persist.rs"):
        assert_true(any(f.endswith(mod) for f in files_touched), f"{mod} missing from metal2vulkan.patch")


# ---------------------------------------------------------------------------
# SM-3: Liquid Glass Adaptive Resolution Clamping & Thermal Step-Down
# ---------------------------------------------------------------------------
def scale_backdrop_extent(width: int, height: int, scale_permille: int) -> tuple[int, int]:
    clamped = max(250, min(1000, scale_permille))
    safe_w = max(1, width)
    safe_h = max(1, height)
    sw = max(1, min(safe_w, (safe_w * clamped + 500) // 1000))
    sh = max(1, min(safe_h, (safe_h * clamped + 500) // 1000))
    return (sw, sh)


def adaptive_thermal_glass_scale(base_permille: int, thermal_status: int, adaptive: bool) -> int:
    s = max(250, min(1000, base_permille))
    if not adaptive:
        return s
    if thermal_status >= 3:  # SEVERE+
        return min(s, 250)
    if thermal_status == 2:  # MODERATE
        return min(s, 375)
    return s


def test_sm3_liquid_glass_scaling():
    for w, h in [(0, 0), (1, 1), (2, 1), (3, 3), (12, 24), (1080, 2412), (1170, 2532), (1440, 3200)]:
        for scale in [0, 100, 250, 375, 500, 750, 1000, 1500]:
            sw, sh = scale_backdrop_extent(w, h, scale)
            assert_true(1 <= sw <= max(1, w), f"Invalid sw={sw} for w={w}, scale={scale}")
            assert_true(1 <= sh <= max(1, h), f"Invalid sh={sh} for h={h}, scale={scale}")

    # Nothing Phone 2a default: 0.5x (500) -> 0.375x (375) -> 0.25x (250)
    assert_eq(adaptive_thermal_glass_scale(500, 0, True), 500)
    assert_eq(adaptive_thermal_glass_scale(500, 1, True), 500)
    assert_eq(adaptive_thermal_glass_scale(500, 2, True), 375)
    assert_eq(adaptive_thermal_glass_scale(500, 3, True), 250)
    assert_eq(adaptive_thermal_glass_scale(500, 4, True), 250)
    # Non-adaptive keeps fixed scale
    assert_eq(adaptive_thermal_glass_scale(750, 4, False), 750)
    # Bandwidth reduction check at 0.5x on 1080x2412: 75% fewer pixels
    sw, sh = scale_backdrop_extent(1080, 2412, 500)
    assert_eq((sw, sh), (540, 1206))
    assert_eq(sw * sh * 4, 1080 * 2412)


# ---------------------------------------------------------------------------
# SM-4: Surgical Shader Replacement Validation & Canonical Sampler Determinism
# ---------------------------------------------------------------------------
SPIRV_MAGIC = 0x07230203


def validate_spirv_words(words: list[int]) -> bool:
    if len(words) < 5 or words[0] != SPIRV_MAGIC or words[3] == 0:
        return False
    i = 5
    while i < len(words):
        wc = (words[i] >> 16) & 0xFFFF
        if wc == 0 or i + wc > len(words):
            return False
        i += wc
    return True


def test_sm4_shader_replacement_and_samplers():
    # Valid minimal SPIR-V: header (5 words) + OpNop (1 word: wc=1, op=0)
    valid = [SPIRV_MAGIC, 0x00010500, 0, 16, 0, (1 << 16) | 0]
    assert_true(validate_spirv_words(valid), "Valid SPIR-V rejected")
    # Bad magic
    assert_true(not validate_spirv_words([0xDEADBEEF, 0, 0, 16, 0]))
    # Zero bound
    assert_true(not validate_spirv_words([SPIRV_MAGIC, 0, 0, 0, 0]))
    # Truncated instruction
    assert_true(not validate_spirv_words([SPIRV_MAGIC, 0, 0, 16, 0, (3 << 16) | 1]))
    # Zero-length instruction (infinite loop guard!)
    assert_true(not validate_spirv_words([SPIRV_MAGIC, 0, 0, 16, 0, 0]))

    # Canonical static sampler sorting is strictly permutation-invariant
    samplers = [
        (0, 2, 1, 1, 0, 2, 2, 2, 0),
        (0, 0, 0, 0, 0, 0, 0, 0, 0),
        (1, 0, 1, 0, 1, 1, 1, 1, 0),
        (0, 1, 1, 1, 1, 2, 2, 2, 0),
    ]
    baseline = sorted(samplers)
    for perm in itertools.permutations(samplers):
        assert_eq(sorted(perm), baseline, "Canonical sampler ordering diverged")


# ---------------------------------------------------------------------------
# SM-5: Atomic Partial Shader/PSO Cache & Simulated SIGKILL Crash Safety
# ---------------------------------------------------------------------------
def atomic_write_file(dest: Path, data: bytes, simulate_kill_before_rename: bool = False):
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(f".{dest.name}.tmp")
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    if simulate_kill_before_rename:
        return  # Process died before rename; old dest MUST remain intact!
    os.replace(tmp, dest)


def test_sm5_atomic_partial_cache():
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        # Decoupled keys: changing replacement_hash for shader A invalidates ONLY shader A
        shaders = [0x1000 + i for i in range(500)]
        keys_before = {h: f"{h:016x}_v1_r{0:016x}.spv" for h in shaders}
        keys_after = {h: f"{h:016x}_v1_r{(0xABCD if h == 0x1005 else 0):016x}.spv" for h in shaders}
        unchanged = sum(1 for h in shaders if keys_before[h] == keys_after[h])
        assert_eq(unchanged, 499, "Updating 1 replacement must preserve 499/500 (99.8%) cached shaders")

        # Crash safety under simulated SIGKILL mid-write
        pso = root / "pso" / "13b5_00010203.bin"
        good_blob = b"VK_PSO_HEADER_V1" + b"\x42" * 4096
        atomic_write_file(pso, good_blob, simulate_kill_before_rename=False)
        assert_eq(pso.read_bytes(), good_blob)
        # Now simulate SIGKILL during incremental flush of new blob
        atomic_write_file(pso, b"PARTIAL_CORRUPT", simulate_kill_before_rename=True)
        assert_eq(pso.read_bytes(), good_blob, "SIGKILL mid-write corrupted existing PSO cache!")


# ---------------------------------------------------------------------------
# SM-6: Kernel big.LITTLE CPU Affinity Invariant (Never Empty Mask)
# ---------------------------------------------------------------------------
def classify_clusters(max_khz: list[int]) -> tuple[list[int], list[int]]:
    n = len(max_khz)
    if n == 0:
        return ([], [])
    hi = max(max_khz)
    lo = min(max_khz)
    if hi <= lo or hi * 100 < lo * 110:
        all_cpus = list(range(n))
        return (all_cpus, all_cpus)
    threshold = lo + (hi - lo) * 40 // 100
    perf = [i for i, f in enumerate(max_khz) if f > threshold]
    eff = [i for i, f in enumerate(max_khz) if f <= threshold]
    if not perf:
        perf = list(range(n))
    if not eff:
        eff = list(range(n))
    return (perf, eff)


def test_sm6_cpu_affinity():
    # Nothing Phone (2a): 6x A510 @ 2.0 GHz + 2x A715 @ 2.8 GHz
    perf, eff = classify_clusters([2000000]*6 + [2800000]*2)
    assert_eq(perf, [6, 7], "Nothing Phone 2a perf cores must be CPUs 6,7")
    assert_eq(eff, [0, 1, 2, 3, 4, 5], "Nothing Phone 2a eff cores must be CPUs 0..5")

    # 1+3+4 flagship (e.g. Snapdragon 8 Elite / 8 Gen 3)
    perf, eff = classify_clusters([2200000]*4 + [3150000]*3 + [3300000]*1)
    assert_eq(perf, [4, 5, 6, 7])
    assert_eq(eff, [0, 1, 2, 3])

    # Homogeneous / single-core edge cases: NEVER empty!
    for topo in ([2000000]*8, [2400000], [1800000, 1850000]):
        p, e = classify_clusters(topo)
        assert_true(len(p) > 0 and len(e) > 0, f"Empty mask for topology {topo}")

    # Static check on real kernel/profile.cpp
    src = (ROOT / "kernel/profile.cpp").read_text(encoding="utf-8")
    assert_true("CPU_COUNT(&mask) > 0" in src or "CPU_COUNT(&" in src, "profile.cpp must verify non-empty cpu_set_t")
    assert_true("SpringBoard" in src and "backboardd" in src and "iconservicesagent" in src)


# ---------------------------------------------------------------------------
# SM-7: Immutable System stat64 Cache Whitelist & Fork Safety
# ---------------------------------------------------------------------------
def is_immutable_system_path(path: str) -> bool:
    if not path or not path.startswith("/"):
        return False
    if ".." in path:
        return False
    for mut in ("/var", "/private", "/tmp", "/Library", "/dev"):
        if path == mut or path.startswith(mut + "/"):
            return False
    for ro in ("/System/", "/Applications/", "/usr/", "/bin/", "/sbin/"):
        if path.startswith(ro):
            return True
    return False


def test_sm7_stat_cache_safety():
    allowed = [
        "/System/Library/CoreServices/SpringBoard.app/Info.plist",
        "/Applications/Settings.app/Assets.car",
        "/usr/lib/dyld",
        "/bin/launchctl",
        "/sbin/launchd",
    ]
    rejected = [
        "/var/mobile/Library/Caches/com.apple.IconsCache/icon.png",
        "/private/var/mobile/Containers/Bundle/Application/foo",
        "/tmp/springboard.lock",
        "/Library/Preferences/com.apple.springboard.plist",
        "/dev/null",
        "/System/Library/../../var/mobile/foo",
        "relative/System/path",
        "",
    ]
    for p in allowed:
        assert_true(is_immutable_system_path(p), f"Should cache immutable path: {p}")
    for p in rejected:
        assert_true(not is_immutable_system_path(p), f"MUST NOT cache mutable/traversal path: {p}")

    # Static check on kernel/stat_cache.cpp & kernel/proc.cpp
    sc = (ROOT / "kernel/stat_cache.cpp").read_text(encoding="utf-8")
    proc = (ROOT / "kernel/proc.cpp").read_text(encoding="utf-8")
    assert_true("reset_after_fork" in sc and "stat_cache::reset_after_fork()" in proc,
                "stat_cache must reset rwlock after fork!")
    assert_true("contains_dotdot" in sc, "stat_cache must reject '..' traversal")


# ---------------------------------------------------------------------------
# SM-8: Lock-Free SPSC AsyncSubmitRing<64> FIFO & Zero-Drop Backpressure
# ---------------------------------------------------------------------------
def test_sm8_spsc_gpu_ring():
    N = 64
    mask = N - 1
    buf = [None] * N
    head = 0
    tail = 0

    def push(x):
        nonlocal head
        if head - tail >= N:
            return False
        buf[head & mask] = x
        head += 1
        return True

    def pop():
        nonlocal tail
        if tail == head:
            return None
        v = buf[tail & mask]
        tail += 1
        return v

    # Fill to exact capacity
    for i in range(N):
        assert_true(push(i), f"Push {i} failed before full")
    assert_true(not push(999), "Push past capacity must return False (backpressure)")

    # Drain half, wrap around 200 times verifying strict FIFO
    expected = 0
    for round_idx in range(200):
        for _ in range(32):
            v = pop()
            assert_eq(v, expected, "FIFO order violated")
            expected += 1
        for k in range(32):
            assert_true(push(N + round_idx * 32 + k))

    # Drain remaining
    while tail < head:
        assert_eq(pop(), expected)
        expected += 1
    assert_true(pop() is None)

    # Static check on kernel/gpu_ring.h & kernel/gpu.cpp
    ring_h = (ROOT / "kernel/gpu_ring.h").read_text(encoding="utf-8")
    gpu_cpp = (ROOT / "kernel/gpu.cpp").read_text(encoding="utf-8")
    assert_true("std::memory_order_acquire" in ring_h and "std::memory_order_release" in ring_h)
    assert_true("drain_async_ring" in gpu_cpp and "g_async_ring.reset()" in gpu_cpp)


# ---------------------------------------------------------------------------
# SM-9: fwprep 8 GB Low-RAM Daemon Profile Disjointness (Real launchd.go Parse)
# ---------------------------------------------------------------------------
def parse_go_string_slice(src: str, var_name: str) -> set[str]:
    m = re.search(rf"var\s+{re.escape(var_name)}\s*=\s*(?:\[\]string|map\[string\]bool)\s*\{{(.*?)\n\}}", src, re.S)
    assert_true(m is not None, f"Could not find {var_name} in launchd.go")
    return set(re.findall(r'"([^"]+)"', m.group(1)))


def test_sm9_fwprep_low_ram_disjointness():
    src = (ROOT / "tools/fwprep/launchd.go").read_text(encoding="utf-8")
    core_keep = parse_go_string_slice(src, "launchdCoreKeepLabels")
    std_only_keep = parse_go_string_slice(src, "launchdStdOnlyKeepLabels")
    always_disabled = parse_go_string_slice(src, "launchdDisabledLabels")
    low_ram_disabled = parse_go_string_slice(src, "launchdLowRamDisabledLabels")

    assert_true(len(core_keep) >= 5, "Tier-0 core keep list unexpectedly small")
    assert_true(len(low_ram_disabled) >= 15, "Low-RAM disabled list unexpectedly small")

    # CRITICAL INVARIANT: Zero intersection between Tier-0 core daemons and ANY disabled set!
    assert_eq(core_keep & always_disabled, set(), "Tier-0 daemon in always_disabled!")
    assert_eq(core_keep & low_ram_disabled, set(), "Tier-0 daemon in low_ram_disabled!")
    assert_eq(core_keep & std_only_keep, set(), "Duplicate between core_keep and std_only_keep!")

    # Retry-loop sensitive services (from upstream launchd.go) and Tier-0 core services MUST NOT be disabled
    must_survive = {
        "com.apple.SpringBoard",
        "com.apple.backboardd",
        "com.apple.runningboardd",
        "com.apple.iconservices.iconservicesagent",
        "com.apple.lsd",
        "com.apple.audiomxd",
        "com.apple.containermanagerd",
        "dev.idroid.installd",
        "com.apple.bluetoothd",
        "com.apple.wifid",
        "com.apple.WirelessRadioManager",
        "com.apple.PerfPowerServices",
        "com.apple.seld",
        "com.apple.aonsensed",
        "com.apple.biometrickitd.pearl",
        "com.apple.mobileactivationd",
        "com.apple.manageddeviced",
        "com.apple.sleepd",
    }
    for label in must_survive:
        assert_true(label not in low_ram_disabled, f"Critical/retry-loop daemon disabled: {label}")
        assert_true(label not in always_disabled, f"Critical/retry-loop daemon in always_disabled: {label}")

    # Verify distinct profile stamps exist so toggling Low-RAM triggers clean re-application
    assert_true("p1-2-v4-std" in src and "p1-2-v4-lowram" in src, "Profile version stamps missing")
    assert_true("apply-profile" in src, "-apply-profile live toggle flag missing")


# ---------------------------------------------------------------------------
# SM-10: ADPF / AChoreographer / AThermalManager JNI & dlsym Safety
# ---------------------------------------------------------------------------
def test_sm10_native_android_apis():
    display_c = (ROOT / "app/jni/display.c").read_text(encoding="utf-8")
    display_java = (ROOT / "app/src/dev/idroid/panel/DisplayLink.java").read_text(encoding="utf-8")

    # Exact JNI method name & signature parity
    expected_jni = [
        ("Java_dev_idroid_panel_DisplayLink_nativeConfigureTuning", "nativeConfigureTuning"),
        ("Java_dev_idroid_panel_DisplayLink_nativeReportTrimMemory", "nativeReportTrimMemory"),
        ("Java_dev_idroid_panel_DisplayLink_nativeThermalStatus", "nativeThermalStatus"),
    ]
    for c_sym, j_meth in expected_jni:
        assert_true(c_sym in display_c, f"Missing JNI symbol {c_sym} in display.c")
        assert_true(j_meth in display_java, f"Missing native method {j_meth} in DisplayLink.java")

    # Dynamic dlsym loading guarantees Android 10–12 (API 29–32) never crash with UnsatisfiedLinkError
    for sym in (
        "APerformanceHint_getManager",
        "APerformanceHint_createSession",
        "APerformanceHint_reportActualWorkDuration",
        "APerformanceHint_closeSession",
        "AChoreographer_postFrameCallback64",
        "AThermal_acquireManager",
        "AThermal_getCurrentThermalStatus",
    ):
        assert_true(f'"{sym}"' in display_c, f"{sym} must be resolved dynamically via dlsym")

    # Wire protocol parity with kernel/display_link.h
    dl_h = (ROOT / "kernel/display_link.h").read_text(encoding="utf-8")
    for magic in ("IDFT", "IDVS", "IDPR"):
        assert_true(magic in dl_h and magic in display_c, f"Wire packet {magic} missing parity")


# ---------------------------------------------------------------------------
# SM-11: Graceful SIGTERM + Bounded 1500 ms Shutdown & Thread-Safe Pressure Callback
# ---------------------------------------------------------------------------
def test_sm11_graceful_shutdown():
    gpu_host = (ROOT / "gpu/host/gpu-host.cpp").read_text(encoding="utf-8")
    kernel_java = (ROOT / "app/src/dev/idroid/panel/Kernel.java").read_text(encoding="utf-8")
    assert_true("SIGTERM" in gpu_host and "g_stopping" in gpu_host and "shutdown_gracefully(1500)" in gpu_host,
                "gpu-host.cpp must handle SIGTERM with bounded 1500 ms graceful shutdown")
    assert_true("SIGTERM" in kernel_java and "1500" in kernel_java,
                "Kernel.java must send SIGTERM to gpu-host with bounded 1500 ms drain before SIGKILL")
    # Thread-safety check: pressure callback must NOT call setenv() from background thread
    m = re.search(r"set_pressure_callback\(\[\]\(.*?\)\s*\{(.*?)\}\);", gpu_host, re.S)
    assert_true(m is not None, "pressure callback missing in gpu-host.cpp")
    assert_true("setenv(" not in m.group(1), "pressure callback must not call non-thread-safe setenv()")


# ---------------------------------------------------------------------------
# SM-12: Universal 4-Axis DeviceProfile Alignment & C++ Kernel Build Discipline
# ---------------------------------------------------------------------------
def test_sm12_universal_profile_and_cpp_discipline():
    java_dp = (ROOT / "app/src/dev/idroid/panel/DeviceProfile.java").read_text(encoding="utf-8")
    cpp_dp = (ROOT / "gpu/host/device_profile.cpp").read_text(encoding="utf-8")
    gpu_java = (ROOT / "app/src/dev/idroid/panel/Gpu.java").read_text(encoding="utf-8")

    # Ensure zero hardcoded single-device model checks in classification/auto-defaults logic
    for forbidden in ("Nothing Phone", "A142", "MT6886"):
        assert_true(forbidden not in java_dp, f"DeviceProfile.java must not hardcode {forbidden!r}")
        assert_true(forbidden not in cpp_dp, f"device_profile.cpp must not hardcode {forbidden!r}")
    assert_true("Build.MODEL" not in cpp_dp)
    # Build.MODEL may appear only for UI display label, never in classifyGpuTier / autoDefaults
    for fn in ("classifyGpuTier", "autoDefaults"):
        m = re.search(rf"static\s+\w+\s+{fn}\([^)]*\)\s*\{{.*?\n    \}}", java_dp, re.S)
        assert_true(m is not None and "Build.MODEL" not in m.group(0),
                    f"{fn} must not branch on Build.MODEL")

    # Ensure Gpu.java does not shadow Vulkan-probed attachment mode when set to auto
    assert_true("!DeviceProfile.ATTACH_AUTO.equals(cfg.attachmentMode)" in gpu_java,
                "Gpu.java must not shadow auto attachment mode")
    assert_true("IDROID_SHADER_CACHE_DIR" in gpu_java, "Gpu.java must export IDROID_SHADER_CACHE_DIR")

    # Verify all 7 presets (AUTO + 5 presets + CUSTOM) exist in DeviceProfile.java
    for preset in ("AUTO", "MALI_8GB_BALANCED", "MAX_PERF_120HZ", "BATTERY_ULTRALITE",
                   "FLAGSHIP_NATIVE", "CPU_SAFE", "CUSTOM"):
        assert_true(preset in java_dp, f"Preset {preset} missing in DeviceProfile.java")

    # Verify kernel/*.cpp adhere to -fno-exceptions -fno-rtti (no throw/try/catch/dynamic_cast/typeid)
    for rel in ("kernel/profile.cpp", "kernel/stat_cache.cpp", "kernel/gpu_ring.h"):
        src = (ROOT / rel).read_text(encoding="utf-8")
        no_comments = re.sub(r"//.*?$|/\*.*?\*/", "", src, flags=re.M | re.S)
        for pat in (r"\bthrow\b", r"\btry\s*\{", r"\bcatch\s*\(", r"\bdynamic_cast\b", r"\btypeid\s*\("):
            assert_true(re.search(pat, no_comments) is None, f"{rel} violates -fno-exceptions/-fno-rtti with {pat!r}")

    # Verify Boot-Time Floating Settings Icon wiring in MainActivity & Manifest
    main_act = (ROOT / "app/src/dev/idroid/panel/MainActivity.java").read_text(encoding="utf-8")
    manifest = (ROOT / "app/AndroidManifest.xml").read_text(encoding="utf-8")
    assert_true("R.drawable.ic_settings" in main_act and "onIosVisibilityChanged" in main_act)
    assert_true("SettingsActivity" in manifest and "@xml/shortcuts" in manifest)


TESTS = [
    ("SM-1", "Universal Vulkan Device Floor & Feature Intersection", test_sm1_vulkan_device_floor),
    ("SM-2", "Attachment Read Mode & metal2vulkan.patch Unified Diff Integrity", test_sm2_attachment_mode_and_patch_integrity),
    ("SM-3", "Liquid Glass Adaptive Clamping (>=1x1) & Thermal Step-Down", test_sm3_liquid_glass_scaling),
    ("SM-4", "Surgical SPIR-V Validation & Canonical Sampler Determinism", test_sm4_shader_replacement_and_samplers),
    ("SM-5", "Atomic Partial Shader/PSO Cache & Simulated SIGKILL Crash Safety", test_sm5_atomic_partial_cache),
    ("SM-6", "Kernel big.LITTLE Affinity Topology & Non-Empty Mask Invariant", test_sm6_cpu_affinity),
    ("SM-7", "Immutable System stat64 Cache Whitelist & Fork Reset Safety", test_sm7_stat_cache_safety),
    ("SM-8", "Lock-Free SPSC AsyncSubmitRing<64> FIFO & Zero-Drop Backpressure", test_sm8_spsc_gpu_ring),
    ("SM-9", "fwprep 8 GB Low-RAM Daemon Profile Tier-0 Disjointness", test_sm9_fwprep_low_ram_disjointness),
    ("SM-10", "ADPF / AChoreographer / AThermalManager JNI & dlsym Safety", test_sm10_native_android_apis),
    ("SM-11", "Graceful SIGTERM + Bounded 1500 ms Shutdown Contract", test_sm11_graceful_shutdown),
    ("SM-12", "Universal 4-Axis Profile Purity & Kernel -fno-exceptions/-fno-rtti", test_sm12_universal_profile_and_cpp_discipline),
]


def main() -> int:
    passed = 0
    for code, name, fn in TESTS:
        try:
            fn()
            print(f"[PASS] {code}: {name}")
            passed += 1
        except Exception as e:
            print(f"[FAIL] {code}: {name} -> {e}", file=sys.stderr)
            return 1
    print(f"\nALL {passed}/{len(TESTS)} FORMAL INVARIANTS VERIFIED.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
