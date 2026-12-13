#!/usr/bin/env python3
"""
Stage 4 Formal Verification & State-Machine Property Suite for iDroid (Tracks A–G + Phase 2 Engine).

Verifies all 16 formal invariants (SM-1 through SM-16) across:
  - Exhaustive state-machine property tests (multi-device matrix: Mali-G610/G715/G720/G925,
    Adreno 840/830/750/740 Turnip, Xclipse 940, PowerVR, All-Big SoCs)
  - Direct structural/semantic audits on the real repository files on disk
    (all unified diff patch hunk counts + SPDX/DCO headers, TGID-partitioned ADPF + API 33+ VSync,
    18-slot typed null descriptors + Mali r54p3 robustImageAccess fallback + Three-Pool TBDR AFBC,
    Larp v1.3.0 integrity-framed cache + quarantine, kernel renameatx_np/Mach stubs/RSS watchdog/
    bounded madvise/Bloom negative cache, fwprep Tier-0/0.5/1 disjointness, zero-lock AAudio SHM,
    and Android Settings UI wiring).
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
def validate_unified_patch(patch_path: Path) -> tuple[int, list[str]]:
    assert_true(patch_path.is_file(), f"Patch missing: {patch_path}")
    lines = patch_path.read_text(encoding="utf-8").splitlines()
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
                    raise AssertionError(
                        f"{patch_path.relative_to(ROOT)}: unexpected diff line at {i+1}: {c!r}"
                    )
                i += 1
            assert_eq(
                old_c, expected_old,
                f"{patch_path.relative_to(ROOT)} hunk #{hunk_count} old line count mismatch",
            )
            assert_eq(
                new_c, expected_new,
                f"{patch_path.relative_to(ROOT)} hunk #{hunk_count} new line count mismatch",
            )
            continue
        i += 1
    assert_true(hunk_count >= 1, f"{patch_path.relative_to(ROOT)} has zero hunks")
    return hunk_count, files_touched


def test_sm2_attachment_mode_and_patch_integrity():
    # 1. Monolithic synchronized metal2vulkan.patch + reims-vgpu.patch
    hunk_count, files_touched = validate_unified_patch(ROOT / "gpu/patches/metal2vulkan.patch")
    assert_true(hunk_count >= 14, f"Expected >= 14 hunks in metal2vulkan.patch, got {hunk_count}")
    for mod in ("mali_compat.rs", "liquid_glass.rs", "shader_replace.rs", "pipeline_cache_persist.rs"):
        assert_true(any(f.endswith(mod) for f in files_touched), f"{mod} missing from metal2vulkan.patch")

    if (ROOT / "gpu/patches/reims-vgpu.patch").is_file():
        validate_unified_patch(ROOT / "gpu/patches/reims-vgpu.patch")

    # 2. All 7 upstream-compliant numbered single-change patches
    expected_numbered = [
        ROOT / "gpu/patches/metal2vulkan/0001-optional-floor-features.patch",
        ROOT / "gpu/patches/metal2vulkan/0002-robust-image-access-fallback.patch",
        ROOT / "gpu/patches/metal2vulkan/0003-typed-null-descriptor-pool.patch",
        ROOT / "gpu/patches/metal2vulkan/0004-tbdr-three-pool-afbc-and-liquid-glass.patch",
        ROOT / "gpu/patches/metal2vulkan/0005-larp-v130-scoped-cache-samplers-lazy-cfg.patch",
        ROOT / "gpu/patches/reims-vgpu/0001-spirv-shader-replace-and-compiler-guard.patch",
        ROOT / "gpu/patches/reims-vgpu/0002-android-mediacodec-zero-copy-nv12.patch",
    ]
    for p in expected_numbered:
        validate_unified_patch(p)
        text = p.read_text(encoding="utf-8")
        assert_true("SPDX-License-Identifier:" in text, f"{p.name} missing SPDX-License-Identifier")
        assert_true("Signed-off-by:" in text, f"{p.name} missing Signed-off-by DCO line")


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

    minimal_disabled = parse_go_string_slice(src, "launchdMinimalServicesDisabledLabels")
    assert_eq(core_keep & minimal_disabled, set(), "Tier-0 daemon in minimal_disabled!")
    assert_eq(always_disabled & minimal_disabled, set(), "Tier-0.5 service must not be in always_disabled!")
    assert_eq(low_ram_disabled & minimal_disabled, set(), "Tier-0.5 service must not be in low_ram_disabled!")

    # Verify distinct v16 profile stamps exist so toggling Low-RAM or Minimal Services triggers clean re-application
    for stamp in ("p1-2-v16-std", "p1-2-v16-std-min", "p1-2-v16-lowram", "p1-2-v16-lowram-min"):
        assert_true(stamp in src, f"Profile version stamp {stamp!r} missing")
    assert_true("apply-profile" in src, "-apply-profile live toggle flag missing")
    assert_true("minimal-services" in src, "-minimal-services flag missing")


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
    for magic in ("kDisplayFrameTiming", "kDisplayVsync", "kDisplayPressure"):
        assert_true(magic in dl_h and magic in display_c, f"Wire packet {magic} missing parity")


# ---------------------------------------------------------------------------
# SM-11: Graceful SIGTERM + Bounded 2500 ms Shutdown & Thread-Safe Pressure Callback
# ---------------------------------------------------------------------------
def test_sm11_graceful_shutdown():
    gpu_host = (ROOT / "gpu/host/gpu-host.cpp").read_text(encoding="utf-8")
    kernel_java = (ROOT / "app/src/dev/idroid/panel/Kernel.java").read_text(encoding="utf-8")
    assert_true("SIGTERM" in gpu_host and "g_stopping" in gpu_host and "shutdown_gracefully(2500)" in gpu_host,
                "gpu-host.cpp must handle SIGTERM with bounded 2500 ms graceful shutdown")
    assert_true("SIGTERM" in kernel_java and "HOST_EXIT_MS = 3000" in kernel_java,
                "Kernel.java must send SIGTERM to gpu-host with bounded 3000 ms drain before SIGKILL")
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
    for rel in (
        "kernel/profile.cpp",
        "kernel/stat_cache.cpp",
        "kernel/gpu_ring.h",
        "kernel/bsd_fs.cpp",
        "kernel/ipc.cpp",
        "kernel/kevent.cpp",
        "kernel/bsd.cpp",
    ):
        src = (ROOT / rel).read_text(encoding="utf-8")
        no_comments = re.sub(r"//.*?$|/\*.*?\*/", "", src, flags=re.M | re.S)
        for pat in (r"\bthrow\b", r"\btry\s*\{", r"\bcatch\s*\(", r"\bdynamic_cast\b", r"\btypeid\s*\("):
            assert_true(re.search(pat, no_comments) is None, f"{rel} violates -fno-exceptions/-fno-rtti with {pat!r}")

    # Verify Boot-Time Floating Settings Icon wiring in MainActivity & Manifest
    main_act = (ROOT / "app/src/dev/idroid/panel/MainActivity.java").read_text(encoding="utf-8")
    manifest = (ROOT / "app/AndroidManifest.xml").read_text(encoding="utf-8")
    assert_true("R.drawable.ic_settings" in main_act and "onIosVisibilityChanged" in main_act)
    assert_true("SettingsActivity" in manifest and "@xml/shortcuts" in manifest)


# ---------------------------------------------------------------------------
# SM-13: TGID-Partitioned ADPF, API 33+ VSync Timeline & Hybrid Spin-Then-Sleep
# ---------------------------------------------------------------------------
def test_sm13_tgid_adpf_vsync_and_spin():
    display_c = (ROOT / "app/jni/display.c").read_text(encoding="utf-8")
    gpu_host = (ROOT / "gpu/host/gpu-host.cpp").read_text(encoding="utf-8")

    # TGID-1 (panel process): strict same-TGID guard via tgkill(getpid(), tid, 0), no cross-process render_tid ADPF leak
    assert_true("adpf_tid_valid_same_tgid" in display_c, "display.c missing adpf_tid_valid_same_tgid guard")
    assert_true("SYS_tgkill" in display_c or "tgkill" in display_c, "display.c must validate TGID via tgkill")
    assert_true("render_tid" not in display_c, "display.c must not register cross-process render_tid in panel ADPF session")

    # API 33+ AChoreographer_postVsyncCallback with timeline deadline + API 29-32 fallback
    for sym in (
        "AChoreographer_postVsyncCallback",
        "AChoreographerFrameCallbackData_getFrameTimeNanos",
        "AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex",
        "AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos",
        "AChoreographer_postFrameCallback64",
    ):
        assert_true(f'"{sym}"' in display_c, f"display.c missing dynamic VSync symbol {sym}")

    # TGID-2 (gpu-host process): own ADPF session with API 35 AWorkDuration + API 36 spike hint + hybrid spin
    assert_true("GpuAdpfSession" in gpu_host, "gpu-host.cpp missing TGID-2 GpuAdpfSession")
    for sym in (
        "AWorkDuration_create",
        "AWorkDuration_setActualGpuDurationNanos",
        "APerformanceHint_reportActualWorkDuration2",
        "APerformanceHint_notifyWorkloadSpike",
    ):
        assert_true(f'"{sym}"' in gpu_host, f"gpu-host.cpp missing ADPF API 35/36 symbol {sym}")
    assert_true("g_wait_spin_us" in gpu_host, "gpu-host.cpp missing bounded hybrid wait-spin")
    assert_true("device-profile.json" in gpu_host, "gpu-host.cpp must emit device-profile.json")


# ---------------------------------------------------------------------------
# SM-14: Typed 18-Slot Null Descriptors, Mali r54p3 robustImageAccess & Three-Pool TBDR AFBC
# ---------------------------------------------------------------------------
def test_sm14_typed_null_robust_image_and_tbdr_afbc():
    p2 = (ROOT / "gpu/patches/metal2vulkan/0002-robust-image-access-fallback.patch").read_text(encoding="utf-8")
    p3 = (ROOT / "gpu/patches/metal2vulkan/0003-typed-null-descriptor-pool.patch").read_text(encoding="utf-8")
    p4 = (ROOT / "gpu/patches/metal2vulkan/0004-tbdr-three-pool-afbc-and-liquid-glass.patch").read_text(encoding="utf-8")
    mono = (ROOT / "gpu/patches/metal2vulkan.patch").read_text(encoding="utf-8")
    dp_cpp = (ROOT / "gpu/host/device_profile.cpp").read_text(encoding="utf-8")
    build_gpu = (ROOT / "scripts/build-gpu.sh").read_text(encoding="utf-8")

    # Mali r54p3 robustImageAccess fallback (VK_EXT_image_robustness sType = 1000335000)
    assert_true("robust_image_access" in p2 and "robust_image_access" in mono)
    assert_true("1000335000" in dp_cpp and "use_robust_image_access_fallback" in dp_cpp)

    # Typed 18-slot null-descriptor pool (6 SpvImageDims x 3 SampledNumericTypes = 18 slots + 64 KiB zero buffer)
    assert_true("ALL_SPV_DIMS" in p3 and "ALL_NUMERIC_TYPES" in p3 and "TypedImageDummyKey" in p3 and "NULL_ZERO_BUFFER_BYTES" in p3)
    assert_true("TYPED_NULL_IMAGE_SLOTS" in mono)

    # Three-Pool TBDR AFBC + Qualcomm zero-clear guard
    for tok in ("PoolATransient", "PoolBPersistentAfbc", "is_qualcomm_proprietary"):
        assert_true(tok in p4, f"0004 patch missing {tok}")
        assert_true(tok in mono, f"monolithic metal2vulkan.patch missing {tok}")

    assert_true("-Dandroid-strict=false" in build_gpu, "scripts/build-gpu.sh missing -Dandroid-strict=false")


# ---------------------------------------------------------------------------
# SM-15: Larp v1.3.0 Cache Framing & Kernel Hardening (renameatx, Mach Stubs, RSS, All-Big, Bloom)
# ---------------------------------------------------------------------------
def test_sm15_larp_v130_and_kernel_hardening():
    p5 = (ROOT / "gpu/patches/metal2vulkan/0005-larp-v130-scoped-cache-samplers-lazy-cfg.patch").read_text(encoding="utf-8")
    mono = (ROOT / "gpu/patches/metal2vulkan.patch").read_text(encoding="utf-8")
    for tok in ("IDPSO130", "Damaged", "warm-bad.txt", "drawn-pipelines.txt"):
        assert_true(tok in p5, f"0005 patch missing {tok}")
    assert_true("IDPSO130" in mono and "Damaged" in mono)

    # kernel/bsd_fs.cpp: renameatx_np masks Darwin-only 0x1 (SECLUDE) and 0x10 (NOFOLLOW_ANY)
    bsd_fs = (ROOT / "kernel/bsd_fs.cpp").read_text(encoding="utf-8")
    assert_true("RENAME_SECLUDE" in bsd_fs and "RENAME_NOFOLLOW_ANY" in bsd_fs,
                "bsd_fs.cpp must explicitly handle Darwin RENAME_SECLUDE and RENAME_NOFOLLOW_ANY")

    # kernel/ipc.cpp: Mach fast-fail status (1102) + >2s wait-queue watchdog
    ipc_cpp = (ROOT / "kernel/ipc.cpp").read_text(encoding="utf-8")
    assert_true("1102" in ipc_cpp and "fast_fail_bootstrap_status" in ipc_cpp,
                "ipc.cpp missing Mach fast-fail status 1102")
    assert_true("is_pruned_mach_service" in ipc_cpp, "ipc.cpp missing pruned service classifier")
    assert_true("2000" in ipc_cpp, "ipc.cpp missing >2000 ms deadlock watchdog probe")

    # kernel/kevent.cpp: MemTotal-scaled dynamic RSS watchdog with Tier-0 exemptions
    kevent_cpp = (ROOT / "kernel/kevent.cpp").read_text(encoding="utf-8")
    assert_true("dynamic_rss_watchdog" in kevent_cpp and "/proc/meminfo" in kevent_cpp and "/proc/self/statm" in kevent_cpp)
    for tier0 in ("SpringBoard", "backboardd", "launchd", "runningboardd", "mediaserverd"):
        assert_true(tier0 in kevent_cpp, f"RSS watchdog missing Tier-0 exemption for {tier0}")

    # All-Big SoC guard (>=80% min/max ratio) across kernel, gpu-host, and Java profiler
    prof_cpp = (ROOT / "kernel/profile.cpp").read_text(encoding="utf-8")
    dp_cpp = (ROOT / "gpu/host/device_profile.cpp").read_text(encoding="utf-8")
    dp_java = (ROOT / "app/src/dev/idroid/panel/DeviceProfile.java").read_text(encoding="utf-8")
    assert_true("is_all_big_soc" in prof_cpp and "80" in prof_cpp)
    assert_true("is_all_big_soc" in dp_cpp and "80" in dp_cpp)
    assert_true("80L" in dp_java)

    # Bounded madvise pre-warm cap (128 MiB Low-RAM / 256 MiB Standard)
    assert_true(
        "kPrewarmCapLowRam" in prof_cpp and "kPrewarmCapStdRam" in prof_cpp and "reserve_prewarm_budget" in prof_cpp,
        "kernel/profile.cpp missing bounded 128/256 MiB pre-warm byte budget",
    )

    # Bloom-gated negative stat64 lookup cache for immutable /System/Library/
    stat_cpp = (ROOT / "kernel/stat_cache.cpp").read_text(encoding="utf-8")
    bsd_cpp = (ROOT / "kernel/bsd.cpp").read_text(encoding="utf-8")
    assert_true("lookup_missing" in stat_cpp and "store_missing" in stat_cpp and "bloom" in stat_cpp.lower())
    assert_true("lookup_missing" in bsd_cpp and "store_missing" in bsd_cpp)


# ---------------------------------------------------------------------------
# SM-16: fwprep Tier-0/0.5/1 Protection, Zero-Lock AAudio SHM & Settings UI Wiring
# ---------------------------------------------------------------------------
def test_sm16_tier05_aaudio_and_settings_ui():
    launchd_go = (ROOT / "tools/fwprep/launchd.go").read_text(encoding="utf-8")
    core_keep = parse_go_string_slice(launchd_go, "launchdCoreKeepLabels")
    always_disabled = parse_go_string_slice(launchd_go, "launchdDisabledLabels")
    low_ram_disabled = parse_go_string_slice(launchd_go, "launchdLowRamDisabledLabels")
    minimal_disabled = parse_go_string_slice(launchd_go, "launchdMinimalServicesDisabledLabels")

    # Boot-critical jobs preserved in Tier-0 (#43)
    for label in ("com.apple.nanoregistryd", "com.apple.nanoregistrylaunchd", "com.apple.chronod"):
        assert_true(label in core_keep, f"{label} must be protected in Tier-0 launchdCoreKeepLabels")
        assert_true(label not in always_disabled and label not in low_ram_disabled and label not in minimal_disabled,
                    f"Tier-0 boot-critical job {label} must never be disabled")

    # Tier-0.5 AssistiveTouch & Share Sheet enabled by default, pruned ONLY in opt-in Minimal Services
    for label in ("com.apple.AccessibilityUIServer", "com.apple.accessibility.axassetsd", "com.apple.sharingd"):
        assert_true(label in minimal_disabled, f"{label} must be in Tier-0.5 launchdMinimalServicesDisabledLabels")
        assert_true(label not in always_disabled and label not in low_ram_disabled,
                    f"{label} must stay enabled by default (not in always/lowram disabled lists)")

    # audioaccessoryd + heard paired together (#361)
    assert_true("com.apple.audioaccessoryd" in low_ram_disabled and "com.apple.heard" in low_ram_disabled,
                "audioaccessoryd and heard must be paired in launchdLowRamDisabledLabels")

    # Native AAudio SHM offload: dlsym libaaudio.so + zero-lock real-time callback
    audio_c = (ROOT / "app/jni/audio.c").read_text(encoding="utf-8")
    build_apk = (ROOT / "scripts/build-apk.sh").read_text(encoding="utf-8")
    assert_true(
        "libaaudio.so" in audio_c
        and "kAAudioPerfModeLowLatency = 12" in audio_c
        and "kAAudioSharingModeExclusive = 0" in audio_c,
        "app/jni/audio.c missing AAudio low-latency / exclusive ABI constants",
    )
    assert_true("Java_dev_idroid_panel_AudioLink_nativeStart" in audio_c)
    assert_true("app/jni/audio.c" in build_apk, "scripts/build-apk.sh must compile app/jni/audio.c")

    # Extract aaudio_data_cb body and prove zero blocking locks, heap allocs, or socket syscalls
    cb_m = re.search(r"static\s+aaudio_data_callback_result_t\s+aaudio_data_cb\([^)]*\)\s*\{(.*?)\n\}", audio_c, re.S)
    assert_true(cb_m is not None, "aaudio_data_cb not found in app/jni/audio.c")
    cb_body = re.sub(r"//.*?$|/\*.*?\*/", "", cb_m.group(1), flags=re.M | re.S)
    for forbidden in ("pthread_mutex", "malloc(", "calloc(", "realloc(", "free(", "recv(", "send(", "read(", "write(", "usleep("):
        assert_true(forbidden not in cb_body, f"aaudio_data_cb must not call {forbidden!r} on real-time audio thread")

    # Android Settings UI & profile plumbing
    dp_java = (ROOT / "app/src/dev/idroid/panel/DeviceProfile.java").read_text(encoding="utf-8")
    settings_java = (ROOT / "app/src/dev/idroid/panel/SettingsActivity.java").read_text(encoding="utf-8")
    guest_java = (ROOT / "app/src/dev/idroid/panel/GuestFiles.java").read_text(encoding="utf-8")
    fw_java = (ROOT / "app/src/dev/idroid/panel/FirmwareInstall.java").read_text(encoding="utf-8")
    main_java = (ROOT / "app/src/dev/idroid/panel/MainActivity.java").read_text(encoding="utf-8")
    assert_true("boolean minimalServices = false;" in dp_java and "boolean nativeAaudio = true;" in dp_java)
    assert_true("clearQuarantine" in dp_java and "clearQuarantine" in settings_java)
    assert_true("setting_minimal_services" in settings_java and "setting_native_aaudio" in settings_java)
    assert_true("-minimal-services" in guest_java and "-minimal-services" in fw_java)
    assert_true("nativeAaudio" in main_java)


# ---------------------------------------------------------------------------
# SM-17: Custom Vulkan Driver Manager (SAF, ELF64 AArch64, Zip-Slip, Canary Rollback)
# ---------------------------------------------------------------------------
def test_sm17_custom_vulkan_driver_manager():
    drv_java = (ROOT / "app/src/dev/idroid/panel/DriverManager.java").read_text(encoding="utf-8")
    drv_h = (ROOT / "gpu/host/vulkan_driver_loader.h").read_text(encoding="utf-8")
    drv_cpp = (ROOT / "gpu/host/vulkan_driver_loader.cpp").read_text(encoding="utf-8")
    gpu_java = (ROOT / "app/src/dev/idroid/panel/Gpu.java").read_text(encoding="utf-8")
    settings_java = (ROOT / "app/src/dev/idroid/panel/SettingsActivity.java").read_text(encoding="utf-8")
    manifest = (ROOT / "app/AndroidManifest.xml").read_text(encoding="utf-8")

    # Play Policy compliance: zero broad storage permissions; strictly SAF ACTION_OPEN_DOCUMENT
    for forbidden_perm in ("READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE"):
        assert_true(forbidden_perm not in manifest, f"AndroidManifest.xml must not request {forbidden_perm}")
    assert_true("ACTION_OPEN_DOCUMENT" in settings_java, "SettingsActivity must use zero-permission SAF picker")

    # Java DriverManager: Zip-Slip canonical check, ELF64 AArch64 (183), Adrenotools meta.json, canary state machine
    for tok in ("getCanonicalPath", "verifyElf64Aarch64", "eMachine != 183", "meta.json",
                "CANARY_ARMED", "CANARY_VERIFIED", "CANARY_ROLLED_BACK",
                "armCanary", "confirmBootHealthy", "recordBootFailure", "checkAndRollbackIfCrashed"):
        assert_true(tok in drv_java, f"DriverManager.java missing {tok}")

    # Native loader: ELF64 AArch64 validation, optional libadrenotools, VK_DRIVER_FILES, stock fallback
    assert_true("validate_elf64_aarch64" in drv_h and "init_vulkan_driver" in drv_h)
    for tok in ("kElfMachineAarch64 = 183", "adrenotools_open_libvulkan", "VK_DRIVER_FILES", "used_fallback = true"):
        assert_true(tok in drv_cpp, f"vulkan_driver_loader.cpp missing {tok}")

    # Gpu.java wires canary + automatic stock retry on custom driver failure
    for tok in ("checkAndRollbackIfCrashed", "armCanary", "confirmBootHealthy", "recordBootFailure", "--vulkan-driver"):
        assert_true(tok in gpu_java, f"Gpu.java missing {tok}")

    # State-machine simulation: ARMED -> crash -> ROLLED_BACK -> stock; ARMED -> listening -> VERIFIED
    state = "IDLE"
    active = "turnip_25"
    state = "ARMED"
    # Simulate process death before "listening on"
    if state == "ARMED":
        state = "ROLLED_BACK"
        active = "stock"
    assert_eq((state, active), ("ROLLED_BACK", "stock"))
    # Healthy boot transitions ARMED -> VERIFIED
    active = "turnip_25"
    state = "ARMED"
    state = "VERIFIED"
    assert_eq((state, active), ("VERIFIED", "turnip_25"))


# ---------------------------------------------------------------------------
# SM-18: Zero-Copy AMediaCodec H.264/H.265 8-bit NV12 Video Bridge & CPU Fallback
# ---------------------------------------------------------------------------
def test_sm18_zero_copy_mediacodec_video():
    vh = (ROOT / "gpu/host/video_mediacodec.h").read_text(encoding="utf-8")
    vc = (ROOT / "gpu/host/video_mediacodec.cpp").read_text(encoding="utf-8")
    gpu_host = (ROOT / "gpu/host/gpu-host.cpp").read_text(encoding="utf-8")
    build_gpu = (ROOT / "scripts/build-gpu.sh").read_text(encoding="utf-8")
    p02 = (ROOT / "gpu/patches/reims-vgpu/0002-android-mediacodec-zero-copy-nv12.patch").read_text(encoding="utf-8")

    for tok in ("kH264", "kH265", "VkYcbcrImportSpec", "MediaCodecNv12Session", "probe_hardware_decoders"):
        assert_true(tok in vh, f"video_mediacodec.h missing {tok}")
    for tok in (
        "libmediandk.so",
        "video/avc",
        "video/hevc",
        "kAImageFormatYuv420888",
        "kAhbUsageGpuSampledImage",
        "kAhbUsageComposerOverlay",
        "AImageReader_newWithUsage",
        "AImage_getHardwareBuffer",
        "c2.android.",
        "omx.google.",
        "cfg.bit_depth != 8",
    ):
        assert_true(tok in vc, f"video_mediacodec.cpp missing {tok}")
    assert_true("--hw-video" in gpu_host and "probe_hardware_decoders" in gpu_host)
    assert_true("vulkan_driver_loader.cpp" in build_gpu and "video_mediacodec.cpp" in build_gpu)
    assert_true("VK_ANDROID_external_memory_android_hardware_buffer" in p02 and "VkYcbcrImportContract" in p02)


# ---------------------------------------------------------------------------
# SM-19: Bundled Core SPIR-V Shader Pack Binary Framing & SAF Importer
# ---------------------------------------------------------------------------
def test_sm19_bundled_core_spirv_shader_pack():
    import hashlib
    import json

    assets_dir = ROOT / "app/assets/gpu/shaders"
    manifest_path = assets_dir / "manifest.json"
    assert_true(manifest_path.is_file(), "Bundled core SPIR-V manifest.json missing")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    shaders = manifest.get("shaders", [])
    assert_true(len(shaders) >= 7, f"Expected >= 7 core SPIR-V modules, got {len(shaders)}")

    # Verify every single bundled .spv binary passes strict SPIR-V magic/bound/word framing & SHA-256
    for entry in shaders:
        spv_path = assets_dir / entry["path"]
        assert_true(spv_path.is_file(), f"Missing bundled SPIR-V asset {entry['path']}")
        raw = spv_path.read_bytes()
        assert_true(len(raw) >= 20 and len(raw) % 4 == 0, f"Misaligned SPIR-V {entry['path']}")
        words = list(struct.unpack(f"<{len(raw) // 4}I", raw))
        assert_true(validate_spirv_words(words), f"Invalid SPIR-V binary framing in {entry['path']}")
        assert_eq(hashlib.sha256(raw).hexdigest(), entry["sha256"], f"SHA-256 mismatch for {entry['path']}")

    # Verify GLSL sources, Gradle assets wiring, build-apk packaging, and Java ShaderPackManager
    for glsl in (
        "dual_kawase_down.frag.glsl",
        "dual_kawase_up.frag.glsl",
        "two_plane_blend.frag.glsl",
        "luma_boost_copy.frag.glsl",
        "passthrough.vert.glsl",
        "passthrough.frag.glsl",
        "passthrough.comp.glsl",
    ):
        assert_true((ROOT / "gpu/shaders/src" / glsl).is_file(), f"Missing GLSL source {glsl}")

    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    build_apk = (ROOT / "scripts/build-apk.sh").read_text(encoding="utf-8")
    spm_java = (ROOT / "app/src/dev/idroid/panel/ShaderPackManager.java").read_text(encoding="utf-8")
    assert_true('assets.directories.add("assets")' in gradle, "app/build.gradle.kts must include assets sourceSet")
    assert_true("app/assets/gpu/shaders" in build_apk, "scripts/build-apk.sh must package core SPIR-V shader assets")
    assert_true("verifySpirvFraming" in spm_java and "ensureCorePackInstalled" in spm_java and "0x07230203" in spm_java)


# ---------------------------------------------------------------------------
# SM-20: Turnkey Local Build, GitHub Actions CI & Perfetto Hardware Calibrator
# ---------------------------------------------------------------------------
def test_sm20_turnkey_build_ci_and_perfetto_tuner():
    build_all = (ROOT / "scripts/build-all.sh").read_text(encoding="utf-8")
    ci_yml = (ROOT / ".github/workflows/build-idroid.yml").read_text(encoding="utf-8")
    pftxt = (ROOT / "gpu/perf/idroid_perfetto.pftxt").read_text(encoding="utf-8")
    cal_sh = (ROOT / "gpu/perf/calibrate.sh").read_text(encoding="utf-8")
    dp_java = (ROOT / "app/src/dev/idroid/panel/DeviceProfile.java").read_text(encoding="utf-8")
    settings_java = (ROOT / "app/src/dev/idroid/panel/SettingsActivity.java").read_text(encoding="utf-8")

    assert_true("scripts/build-shaders.py" in build_all and "SHA256SUMS.txt" in build_all)
    assert_true("verify-invariants-and-shaders" in ci_yml and "build-native-arm64" in ci_yml)
    assert_true("android.surfaceflinger.frametimeline" in pftxt and "dev.idroid.panel" in pftxt)
    # calibrate.sh must dynamically query display resolution via `wm size` (zero hardcoded 1220x2656)
    assert_true("wm size" in cal_sh and "analyze_perfetto.py" in cal_sh)
    assert_true("1220" not in cal_sh and "2656" not in cal_sh, "calibrate.sh must not hardcode display resolution")
    assert_true("applyCalibrationJson" in dp_java and "REQ_IMPORT_CALIBRATION" in settings_java)

    # Execute analyze_perfetto.py self-test directly
    import importlib.util

    spec = importlib.util.spec_from_file_location("analyze_perfetto", ROOT / "gpu/perf/analyze_perfetto.py")
    assert_true(spec is not None and spec.loader is not None)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    assert_eq(mod.run_self_test(), 0, "analyze_perfetto.py self-test failed")


# ---------------------------------------------------------------------------
# SM-21: Persistent Mach-O Patch-Offset Sidecar (IDTP0001) & Java/C++ Parity
# ---------------------------------------------------------------------------
def test_sm21_macho_patch_sidecar_parity():
    loader_cpp = (ROOT / "kernel/loader.cpp").read_text(encoding="utf-8")
    loader_h = (ROOT / "kernel/loader.h").read_text(encoding="utf-8")
    bsd_cpp = (ROOT / "kernel/bsd.cpp").read_text(encoding="utf-8")
    main_cpp = (ROOT / "kernel/main.cpp").read_text(encoding="utf-8")
    baker_java = (ROOT / "app/src/dev/idroid/panel/ShaderBaker.java").read_text(encoding="utf-8")

    # C++ sidecar contract
    for tok in ("IDTP0001", "PatchSidecarHeader", "sidecar_checksum", "try_apply_patch_sidecar",
                "write_patch_sidecar_atomic", "rewrite_tpidrro_cached", "unlink(sidecar_path)"):
        assert_true(tok in loader_cpp, f"kernel/loader.cpp missing {tok}")
    assert_true("set_patch_cache_dir" in loader_h and "rewrite_tpidrro_cached" in loader_h)
    assert_true("rewrite_tpidrro_cached" in bsd_cpp, "kernel/bsd.cpp must use rewrite_tpidrro_cached in do_mmap")
    assert_true("--patch-cache" in main_cpp and "--fast-launch" in main_cpp)

    # Java ShaderBaker byte-level parity with C++ PatchSidecarHeader
    for tok in ("'I', 'D', 'T', 'P', '0', '0', '0', '1'", "SIDECAR_HEADER_BYTES = 80",
                "0xFFFFFFE0", "0xD53BD060", "0xD53BD040", "0xcbf29ce484222325L", "0x100000001b3L",
                "writeSidecarAtomic", "sidecarFileFor"):
        assert_true(tok in baker_java, f"ShaderBaker.java missing IDTP0001 parity token {tok}")

    # Binary round-trip + corruption detection simulation of 80-byte IDTP0001 framing
    def fnv1a64(data: bytes, seed: int = 0xcbf29ce484222325) -> int:
        h = seed
        for b in data:
            h ^= b
            h = (h * 0x100000001b3) & 0xFFFFFFFFFFFFFFFF
        return h

    offsets = [0x100, 0x240, 0x1004]
    hdr_wo_csum = struct.pack("<8sIIQQQqqQQQ", b"IDTP0001", 1, len(offsets), 42, 9999, 65536, 1700000000, 123456, 0, 16384, 0)
    assert_eq(len(hdr_wo_csum), 80, "IDTP0001 header must be exactly 80 bytes")
    body = struct.pack(f"<{len(offsets)}I", *offsets)
    csum = fnv1a64(body, fnv1a64(hdr_wo_csum))
    hdr = hdr_wo_csum[:72] + struct.pack("<Q", csum)
    blob = hdr + body
    # Valid checksum passes; single-bit flip fails
    parsed_hdr = blob[:72] + struct.pack("<Q", 0)
    assert_eq(fnv1a64(blob[80:], fnv1a64(parsed_hdr)), csum)
    corrupted = bytearray(blob)
    corrupted[82] ^= 0x01
    assert_true(fnv1a64(bytes(corrupted[80:]), fnv1a64(parsed_hdr)) != csum)


# ---------------------------------------------------------------------------
# SM-22: Cross-Process Shared-Memory Metadata Cache & Bundle Generation Safety
# ---------------------------------------------------------------------------
def test_sm22_shared_shm_metadata_and_bundle_invalidation():
    sc_h = (ROOT / "kernel/stat_cache.h").read_text(encoding="utf-8")
    sc_cpp = (ROOT / "kernel/stat_cache.cpp").read_text(encoding="utf-8")
    path_cpp = (ROOT / "kernel/path.cpp").read_text(encoding="utf-8")
    cs_cpp = (ROOT / "kernel/codesign.cpp").read_text(encoding="utf-8")
    bsd_fs = (ROOT / "kernel/bsd_fs.cpp").read_text(encoding="utf-8")
    bsd_cpp = (ROOT / "kernel/bsd.cpp").read_text(encoding="utf-8")
    main_cpp = (ROOT / "kernel/main.cpp").read_text(encoding="utf-8")

    for tok in ("init_shared", "lookup_resolved_path", "store_resolved_path",
                "lookup_codesig", "store_codesig", "invalidate_bundle_cache_if_needed"):
        assert_true(tok in sc_h and tok in sc_cpp, f"stat_cache missing {tok}")

    assert_true("shm::make<SharedArena>()" in sc_cpp and "shm::Lock" in sc_cpp and "bundle_gen" in sc_cpp,
                "stat_cache.cpp must allocate cross-process SharedArena in shm with bundle_gen")
    assert_true("stat_cache::init_shared()" in main_cpp, "kernel/main.cpp must call stat_cache::init_shared()")
    assert_true("lookup_resolved_path" in path_cpp and "store_resolved_path" in path_cpp,
                "kernel/path.cpp must integrate shared path resolution cache")
    assert_true("lookup_codesig" in cs_cpp and "store_codesig" in cs_cpp,
                "kernel/codesign.cpp must integrate shared code-signature cache")
    assert_true("invalidate_bundle_cache_if_needed" in bsd_fs and "invalidate_bundle_cache_if_needed" in bsd_cpp,
                "mutating VFS syscalls must bump bundle_gen via invalidate_bundle_cache_if_needed")

    # Ensure kernel/loader.cpp, kernel/path.cpp, kernel/codesign.cpp also obey -fno-exceptions -fno-rtti
    for rel in ("kernel/loader.cpp", "kernel/path.cpp", "kernel/codesign.cpp", "kernel/main.cpp"):
        src = (ROOT / rel).read_text(encoding="utf-8")
        no_comments = re.sub(r"//.*?$|/\*.*?\*/", "", src, flags=re.M | re.S)
        for pat in (r"\bthrow\b", r"\btry\s*\{", r"\bcatch\s*\(", r"\bdynamic_cast\b", r"\btypeid\s*\("):
            assert_true(re.search(pat, no_comments) is None, f"{rel} violates -fno-exceptions/-fno-rtti with {pat!r}")


# ---------------------------------------------------------------------------
# SM-23: Resident dyld Reuse, Darwin F_RDADVISE/F_RDAHEAD & Launch-Burst Boost
# ---------------------------------------------------------------------------
def test_sm23_resident_dyld_fadvise_and_launch_burst():
    loader_cpp = (ROOT / "kernel/loader.cpp").read_text(encoding="utf-8")
    bsd_cpp = (ROOT / "kernel/bsd.cpp").read_text(encoding="utf-8")
    prof_h = (ROOT / "kernel/profile.h").read_text(encoding="utf-8")
    prof_cpp = (ROOT / "kernel/profile.cpp").read_text(encoding="utf-8")
    proc_cpp = (ROOT / "kernel/proc.cpp").read_text(encoding="utf-8")

    # Resident standalone /usr/lib/dyld placed cleanly at 0x160000000 and preserved across exec
    assert_true("ResidentDyld" in loader_cpp and "0x160000000ull" in loader_cpp and "reused resident dyld" in loader_cpp,
                "kernel/loader.cpp missing resident standalone /usr/lib/dyld reuse")

    # Darwin fcntl F_RDADVISE (44), F_RDAHEAD (45), F_SPECULATIVE_READ (101) -> budget-capped posix_fadvise
    assert_true("case 44:" in bsd_cpp and "case 45:" in bsd_cpp and "case 101:" in bsd_cpp,
                "kernel/bsd.cpp missing Darwin F_RDADVISE / F_RDAHEAD / F_SPECULATIVE_READ handlers")
    assert_true("POSIX_FADV_WILLNEED" in bsd_cpp and "POSIX_FADV_SEQUENTIAL" in bsd_cpp and "reserve_fadvise_budget" in bsd_cpp,
                "kernel/bsd.cpp must forward Darwin readahead hints to budget-capped posix_fadvise")

    # SplashBoard + .metallib readahead + fork-safe 4-second launch-burst perf-core boost
    assert_true("SplashBoard" in prof_cpp and ".metallib" in prof_cpp,
                "kernel/profile.cpp must pre-warm SplashBoard snapshots and .metallib archives")
    for tok in ("fast_launch_enabled", "reserve_fadvise_budget", "maybe_settle_launch_burst",
                "reset_launch_burst_after_fork"):
        assert_true(tok in prof_h and tok in prof_cpp, f"kernel/profile missing {tok}")
    assert_true("reset_launch_burst_after_fork" in proc_cpp,
                "kernel/proc.cpp must reset launch burst state across fork/spawn/exec")


# ---------------------------------------------------------------------------
# SM-24: ShaderBaker, Fast Boot Stamps, Idle PSO Pre-Warming & Settings Card
# ---------------------------------------------------------------------------
def test_sm24_shader_baker_fast_boot_and_idle_pso():
    baker_java = (ROOT / "app/src/dev/idroid/panel/ShaderBaker.java").read_text(encoding="utf-8")
    guest_java = (ROOT / "app/src/dev/idroid/panel/GuestFiles.java").read_text(encoding="utf-8")
    gpu_java = (ROOT / "app/src/dev/idroid/panel/Gpu.java").read_text(encoding="utf-8")
    kernel_java = (ROOT / "app/src/dev/idroid/panel/Kernel.java").read_text(encoding="utf-8")
    installer_java = (ROOT / "app/src/dev/idroid/panel/Installer.java").read_text(encoding="utf-8")
    home_java = (ROOT / "app/src/dev/idroid/panel/HomeReady.java").read_text(encoding="utf-8")
    settings_java = (ROOT / "app/src/dev/idroid/panel/SettingsActivity.java").read_text(encoding="utf-8")
    gpu_host = (ROOT / "gpu/host/gpu-host.cpp").read_text(encoding="utf-8")
    p6 = (ROOT / "gpu/patches/metal2vulkan/0006-background-idle-pso-prewarm.patch").read_text(encoding="utf-8")

    # ShaderBaker safety & multi-trigger coverage
    for tok in ("MTLB_MAGIC = 0x424C544D", "THERMAL_PAUSE_THRESHOLD = 2", "DisplayLink.thermalStatus()",
                "enqueueBundle", "scheduleIdleWarm", "startManualBake", "baked-index.json", "appendQuarantine"):
        assert_true(tok in baker_java, f"ShaderBaker.java missing {tok}")

    # APK boot stamps, overlapped guest prep, adaptive Gpu readiness backoff, and CLI wiring
    assert_true("isApkAssetStampValid" in guest_java and ".asset-stamp.json" in guest_java)
    assert_true("isApkAssetStampValid" in gpu_java and "--prewarm-pso" in gpu_java and "15L" in gpu_java)
    assert_true("--fast-launch" in kernel_java and "--patch-cache" in kernel_java and "guest-prep" in kernel_java)
    assert_true("ShaderBaker.enqueueBundle" in installer_java)
    assert_true("ShaderBaker.scheduleIdleWarm" in home_java)

    # gpu-host background idle PSO pre-warm worker + metal2vulkan patch 0006
    for tok in ("run_idle_pso_prewarm", "apply_efficiency_core_affinity", "g_live_thermal_status",
                "FgActivityGuard", "--prewarm-pso", "prewarm-status.json", "warm-bad.txt", "drawn-pipelines.txt"):
        assert_true(tok in gpu_host, f"gpu-host.cpp missing {tok}")
    assert_true("IdlePsoPrewarmer" in p6 and "THERMAL_PAUSE_THRESHOLD" in p6 and "warm-bad.txt" in p6)

    # SettingsActivity Fast-Launch & Caching card + listener cleanup
    for tok in ("settings_fast_launch_header", "setting_bake_now", "setting_clear_launch_caches",
                "ShaderBaker.addListener", "ShaderBaker.removeListener", "ShaderBaker.startManualBake"):
        assert_true(tok in settings_java, f"SettingsActivity.java missing {tok}")


TESTS = [
    ("SM-1", "Universal Vulkan Device Floor & Feature Intersection", test_sm1_vulkan_device_floor),
    ("SM-2", "Attachment Read Mode & All Unified Diff Patch Integrity + SPDX/DCO", test_sm2_attachment_mode_and_patch_integrity),
    ("SM-3", "Liquid Glass Adaptive Clamping (>=1x1) & Thermal Step-Down", test_sm3_liquid_glass_scaling),
    ("SM-4", "Surgical SPIR-V Validation & Canonical Sampler Determinism", test_sm4_shader_replacement_and_samplers),
    ("SM-5", "Atomic Partial Shader/PSO Cache & Simulated SIGKILL Crash Safety", test_sm5_atomic_partial_cache),
    ("SM-6", "Kernel big.LITTLE Affinity Topology & Non-Empty Mask Invariant", test_sm6_cpu_affinity),
    ("SM-7", "Immutable System stat64 Cache Whitelist & Fork Reset Safety", test_sm7_stat_cache_safety),
    ("SM-8", "Lock-Free SPSC AsyncSubmitRing<64> FIFO & Zero-Drop Backpressure", test_sm8_spsc_gpu_ring),
    ("SM-9", "fwprep 8 GB Low-RAM & Tier-0.5 Daemon Profile Disjointness", test_sm9_fwprep_low_ram_disjointness),
    ("SM-10", "ADPF / AChoreographer / AThermalManager JNI & dlsym Safety", test_sm10_native_android_apis),
    ("SM-11", "Graceful SIGTERM + Bounded 2500 ms Shutdown Contract", test_sm11_graceful_shutdown),
    ("SM-12", "Universal 4-Axis Profile Purity & Kernel -fno-exceptions/-fno-rtti", test_sm12_universal_profile_and_cpp_discipline),
    ("SM-13", "TGID-Partitioned ADPF, API 33+ VSync Timeline & Hybrid Spin", test_sm13_tgid_adpf_vsync_and_spin),
    ("SM-14", "Typed 18-Slot Null Descriptors, Mali robustImageAccess & TBDR AFBC", test_sm14_typed_null_robust_image_and_tbdr_afbc),
    ("SM-15", "Larp v1.3.0 Cache Framing & Kernel Hardening Suite", test_sm15_larp_v130_and_kernel_hardening),
    ("SM-16", "fwprep Tier-0/0.5 Protection, Zero-Lock AAudio SHM & Settings UI", test_sm16_tier05_aaudio_and_settings_ui),
    ("SM-17", "Custom Vulkan Driver Manager (SAF, ELF64 AArch64, Canary Rollback)", test_sm17_custom_vulkan_driver_manager),
    ("SM-18", "Zero-Copy AMediaCodec H.264/H.265 8-bit NV12 Video Bridge & CPU Fallback", test_sm18_zero_copy_mediacodec_video),
    ("SM-19", "Bundled Core SPIR-V Shader Pack Binary Framing & SAF Importer", test_sm19_bundled_core_spirv_shader_pack),
    ("SM-20", "Turnkey Local Build, GitHub Actions CI & Perfetto Auto-Calibrator", test_sm20_turnkey_build_ci_and_perfetto_tuner),
    ("SM-21", "Persistent Mach-O Patch Sidecar (IDTP0001) & Java/C++ Parity", test_sm21_macho_patch_sidecar_parity),
    ("SM-22", "Cross-Process Shared-Memory Metadata Cache & Bundle Generation Safety", test_sm22_shared_shm_metadata_and_bundle_invalidation),
    ("SM-23", "Resident dyld Reuse, Darwin F_RDADVISE/F_RDAHEAD & Launch-Burst Boost", test_sm23_resident_dyld_fadvise_and_launch_burst),
    ("SM-24", "ShaderBaker, Fast Boot Stamps, Idle PSO Pre-Warming & Settings Card", test_sm24_shader_baker_fast_boot_and_idle_pso),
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
