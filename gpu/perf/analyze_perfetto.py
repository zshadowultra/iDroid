#!/usr/bin/env python3
"""Deterministic frame-pacing & thermal telemetry analyzer for iDroid hardware calibration.

Consumes SurfaceFlinger `--latency` dumps, `dumpsys thermalservice`, `device-profile.json`,
and `gpu-host.log` produced by `gpu/perf/calibrate.sh` (alongside the Perfetto trace) and
computes P50 / P95 / P99 / 1%-low / 0.1%-low frame times, missed-VSync ratio, and thermal
pressure to emit a calibrated `calibration-override.json` importable in SettingsActivity.

Usage:
    python3 gpu/perf/analyze_perfetto.py --sf-latency sf.txt --thermal thermal.txt --out calibration-override.json
    python3 gpu/perf/analyze_perfetto.py --self-test
"""

from __future__ import annotations

import argparse
import json
import math
import pathlib
import re
import sys
import tempfile


def percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    rank = (pct / 100.0) * (len(sorted_vals) - 1)
    lo = int(math.floor(rank))
    hi = int(math.ceil(rank))
    if lo == hi:
        return sorted_vals[lo]
    frac = rank - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def parse_surfaceflinger_latency(text: str) -> tuple[float, list[float]]:
    """Parses `dumpsys SurfaceFlinger --latency` -> (refresh_period_ms, frame_deltas_ms)."""
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    if not lines:
        return 16.667, []
    try:
        refresh_ns = int(lines[0])
        refresh_ms = max(4.0, min(50.0, refresh_ns / 1_000_000.0))
    except ValueError:
        refresh_ms = 16.667

    # Overlapping --latency windows repeat buffers: keep the first presentation
    # of each ready buffer so incoming/repeated rows cannot inflate the
    # presented-frame count (same rule as present.py).
    first_present_by_ready: dict[int, int] = {}
    for ln in lines[1:]:
        parts = ln.split()
        if len(parts) < 3:
            continue
        try:
            t_app, t_present, t_ready = int(parts[0]), int(parts[1]), int(parts[2])
        except ValueError:
            continue
        # Filter invalid / sentinel 0 or INT64_MAX timestamps
        if t_present <= 0 or t_present >= (1 << 62) or t_ready <= 0 or t_ready >= (1 << 62):
            continue
        _ = t_app
        if t_ready not in first_present_by_ready or t_present < first_present_by_ready[t_ready]:
            first_present_by_ready[t_ready] = t_present

    present_ns = sorted(set(first_present_by_ready.values()))
    deltas_ms: list[float] = []
    for i in range(1, len(present_ns)):
        dt_ms = (present_ns[i] - present_ns[i - 1]) / 1_000_000.0
        # Ignore idle pauses (> 250ms) between gesture runs
        if 1.0 <= dt_ms <= 250.0:
            deltas_ms.append(dt_ms)
    return refresh_ms, deltas_ms


def parse_thermal_status(text: str) -> int:
    """Extracts highest Android thermal status (0=NONE..4=CRITICAL) from dumpsys thermalservice."""
    if not text:
        return 0
    m = re.search(r"Current\s+Status\s*:\s*(\d+)", text, re.IGNORECASE)
    if m:
        return max(0, min(6, int(m.group(1))))
    low = text.lower()
    if "critical" in low or "emergency" in low:
        return 4
    if "severe" in low:
        return 3
    if "moderate" in low:
        return 2
    if "light" in low:
        return 1
    return 0


def synthesize_calibration(
    refresh_ms: float,
    deltas_ms: list[float],
    thermal_status: int,
    device_profile: dict | None = None,
) -> dict:
    """Maps measured frame pacing + thermal telemetry to bounded iDroid tuning overrides."""
    profile = device_profile or {}
    gpu_tier = int(profile.get("gpu_tier", 1))
    hw_video_ready = bool(profile.get("hw_video_h264", True) or profile.get("hw_video_hevc", False))

    sorted_dt = sorted(deltas_ms)
    if sorted_dt:
        p50 = percentile(sorted_dt, 50.0)
        p95 = percentile(sorted_dt, 95.0)
        p99 = percentile(sorted_dt, 99.0)
        # 1%-low FPS corresponds to P99 frame time; 0.1%-low to P99.9 frame time
        p999 = percentile(sorted_dt, 99.9)
        fps_1pct_low = 1000.0 / max(1.0, p99)
        fps_01pct_low = 1000.0 / max(1.0, p999)
        jank_threshold = refresh_ms * 1.35
        missed_vsync_ratio = sum(1 for d in sorted_dt if d > jank_threshold) / len(sorted_dt)
    else:
        p50 = refresh_ms
        p95 = refresh_ms
        p99 = refresh_ms
        fps_1pct_low = 1000.0 / max(1.0, refresh_ms)
        fps_01pct_low = fps_1pct_low
        missed_vsync_ratio = 0.0

    # Derive calibrated Liquid Glass blur scale, refresh cap, thermal policy, and spin-wait
    if thermal_status >= 3 or missed_vsync_ratio >= 0.25 or p99 >= 33.0:
        glass_scale = 0.25
        refresh_cap_hz = 60
        thermal_policy = "aggressive"
        wait_spin_us = 0
        verdict = "heavy_jank_or_thermal_throttle"
    elif thermal_status == 2 or missed_vsync_ratio >= 0.12 or p95 >= 20.5:
        glass_scale = 0.375 if gpu_tier <= 1 else 0.50
        refresh_cap_hz = 60
        thermal_policy = "balanced"
        wait_spin_us = 0 if gpu_tier <= 1 else 15
        verdict = "moderate_load_tuned_60hz"
    elif gpu_tier >= 3 and refresh_ms <= 9.5 and p99 <= 12.5 and thermal_status <= 1:
        glass_scale = 1.0
        refresh_cap_hz = 120
        thermal_policy = "balanced"
        wait_spin_us = 50
        verdict = "flagship_120hz_headroom"
    elif gpu_tier >= 2 and refresh_ms <= 12.0 and p99 <= 15.0 and thermal_status <= 1:
        glass_scale = 0.75
        refresh_cap_hz = 90
        thermal_policy = "balanced"
        wait_spin_us = 25
        verdict = "mid_high_90hz_headroom"
    else:
        glass_scale = 0.50
        refresh_cap_hz = 60
        thermal_policy = "balanced"
        wait_spin_us = 0 if gpu_tier <= 1 else 25
        verdict = "balanced_60hz_smooth"

    return {
        "schema": 1,
        "glass_scale": glass_scale,
        "refresh_cap_hz": refresh_cap_hz,
        "thermal_policy": thermal_policy,
        "wait_spin_us": wait_spin_us,
        "hw_video_decode": hw_video_ready,
        "verdict": verdict,
        "metrics": {
            "sample_count": len(sorted_dt),
            "display_refresh_ms": round(refresh_ms, 3),
            "p50_ms": round(p50, 3),
            "p95_ms": round(p95, 3),
            "p99_ms": round(p99, 3),
            "fps_1pct_low": round(fps_1pct_low, 2),
            "fps_01pct_low": round(fps_01pct_low, 2),
            "missed_vsync_ratio": round(missed_vsync_ratio, 4),
            "thermal_status": thermal_status,
            "gpu_tier": gpu_tier,
        },
    }


def run_self_test() -> int:
    # Case 1: Constrained 60Hz Mali device under moderate thermal load with jank spikes
    sf_jank = ["16666666"]
    t = 1_000_000_000
    for i in range(60):
        step = 34_000_000 if (i % 5 == 0) else 16_666_666
        t += step
        sf_jank.append(f"{t - 4_000_000}\t{t}\t{t - 1_000_000}")
    rm, dt = parse_surfaceflinger_latency("\n".join(sf_jank))
    cal_jank = synthesize_calibration(rm, dt, thermal_status=3, device_profile={"gpu_tier": 1, "hw_video_h264": True})
    assert cal_jank["glass_scale"] == 0.25, f"expected 0.25, got {cal_jank}"
    assert cal_jank["refresh_cap_hz"] == 60
    assert cal_jank["thermal_policy"] == "aggressive"
    assert cal_jank["wait_spin_us"] == 0

    # Case 2: Flagship 120Hz device with steady 8.33ms frames and cool thermal status
    sf_120 = ["8333333"]
    t = 2_000_000_000
    for _ in range(120):
        t += 8_333_333
        sf_120.append(f"{t - 2_000_000}\t{t}\t{t - 500_000}")
    rm2, dt2 = parse_surfaceflinger_latency("\n".join(sf_120))
    cal_flag = synthesize_calibration(rm2, dt2, thermal_status=0, device_profile={"gpu_tier": 3, "hw_video_hevc": True})
    assert cal_flag["glass_scale"] == 1.0, f"expected 1.0, got {cal_flag}"
    assert cal_flag["refresh_cap_hz"] == 120
    assert cal_flag["wait_spin_us"] == 50

    # Case 3: Thermal parser check + JSON round-trip write
    assert parse_thermal_status("Current Status: 2\nHAL Ready: true") == 2
    with tempfile.TemporaryDirectory() as td:
        out_path = pathlib.Path(td) / "calibration-override.json"
        out_path.write_text(json.dumps(cal_jank, indent=2), encoding="utf-8")
        reloaded = json.loads(out_path.read_text(encoding="utf-8"))
        assert reloaded["verdict"] == "heavy_jank_or_thermal_throttle"

    # Case 4: overlapping windows repeat ready buffers with later present
    # rows; only the first presentation of each buffer counts.
    overlap = ["16666666",
               "0\t1000000000\t999000000",
               "0\t1016666666\t1015000000",
               "0\t1033333332\t1031000000",
               # second window repeats the last two buffers, then adds one
               "0\t1033333332\t1015000000",
               "0\t1050000000\t1031000000",
               "0\t1049999998\t1048000000"]
    _, dt4 = parse_surfaceflinger_latency("\n".join(overlap))
    assert len(dt4) == 3 and all(abs(d - 16.667) < 0.01 for d in dt4), dt4

    print("analyze_perfetto.py --self-test: PASSED (4/4 scenarios verified)")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="Analyze iDroid SurfaceFlinger/Perfetto telemetry")
    ap.add_argument("--sf-latency", type=pathlib.Path, help="Path to dumpsys SurfaceFlinger --latency output")
    ap.add_argument("--thermal", type=pathlib.Path, help="Path to dumpsys thermalservice output")
    ap.add_argument("--profile", type=pathlib.Path, help="Path to device-profile.json")
    ap.add_argument("--gpu-log", type=pathlib.Path, help="Optional gpu-host.log path")
    ap.add_argument("--out", type=pathlib.Path, help="Output calibration-override.json path")
    ap.add_argument("--self-test", action="store_true", help="Run built-in deterministic self-test suite")
    args = ap.parse_args()

    if args.self_test:
        return run_self_test()

    sf_text = args.sf_latency.read_text(encoding="utf-8", errors="ignore") if args.sf_latency and args.sf_latency.is_file() else ""
    th_text = args.thermal.read_text(encoding="utf-8", errors="ignore") if args.thermal and args.thermal.is_file() else ""
    prof = {}
    if args.profile and args.profile.is_file():
        try:
            prof = json.loads(args.profile.read_text(encoding="utf-8", errors="ignore"))
        except Exception:
            prof = {}

    refresh_ms, deltas_ms = parse_surfaceflinger_latency(sf_text)
    thermal_status = parse_thermal_status(th_text)
    result = synthesize_calibration(refresh_ms, deltas_ms, thermal_status, prof)

    payload = json.dumps(result, indent=2) + "\n"
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(payload, encoding="utf-8")
        print(f"Wrote {args.out}: verdict={result['verdict']} glass={result['glass_scale']}x hz={result['refresh_cap_hz']} spin={result['wait_spin_us']}us")
    else:
        print(payload, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
