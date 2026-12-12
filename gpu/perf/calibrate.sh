#!/bin/bash
# Resolution-independent ADB hardware calibration runner for iDroid.
#
# Works on non-root Android 12+ devices (via `adb shell` + `run-as dev.idroid.panel`)
# and rooted devices alike. Dynamically queries `wm size` instead of hardcoding any
# phone resolution, captures a Perfetto trace + SurfaceFlinger frame latency dump +
# thermal/device-profile telemetry, and runs gpu/perf/analyze_perfetto.py to produce
# calibration-override.json ready for Settings -> Import Perfetto Calibration (.json).
#
# Usage:
#   gpu/perf/calibrate.sh [--out DIR] [--push] [--skip-perfetto] [--duration SEC]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PKG="dev.idroid.panel"
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/out/$(date +%Y%m%d-%H%M%S)}"
PUSH_OVERRIDE=0
SKIP_PERFETTO=0
DURATION_SEC=18

while [ $# -gt 0 ]; do
  case "$1" in
    --out) OUT_DIR="$2"; shift 2 ;;
    --push) PUSH_OVERRIDE=1; shift ;;
    --skip-perfetto) SKIP_PERFETTO=1; shift ;;
    --duration) DURATION_SEC="$2"; shift 2 ;;
    -h|--help)
      echo "usage: gpu/perf/calibrate.sh [--out DIR] [--push] [--skip-perfetto] [--duration SEC]"
      exit 0
      ;;
    *)
      echo "calibrate.sh: unknown option '$1'" >&2
      exit 2
      ;;
  esac
done

command -v adb >/dev/null 2>&1 || { echo "calibrate.sh: adb not found in PATH" >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "calibrate.sh: python3 not found in PATH" >&2; exit 1; }

adb get-state >/dev/null 2>&1 || { echo "calibrate.sh: no Android device connected via adb" >&2; exit 1; }
mkdir -p "$OUT_DIR"

# Dynamic screen geometry (zero hardcoded resolutions)
WM_RAW="$(adb shell wm size | tr -d '\r' | tail -n 1)"
SCREEN_W="$(echo "$WM_RAW" | sed -n 's/.*: \([0-9]*\)x\([0-9]*\).*/\1/p')"
SCREEN_H="$(echo "$WM_RAW" | sed -n 's/.*: \([0-9]*\)x\([0-9]*\).*/\2/p')"
SCREEN_W="${SCREEN_W:-1080}"
SCREEN_H="${SCREEN_H:-2400}"

X_LEFT=$(( SCREEN_W * 18 / 100 ))
X_RIGHT=$(( SCREEN_W * 82 / 100 ))
Y_MID=$(( SCREEN_H * 50 / 100 ))
Y_TOP=$(( SCREEN_H * 15 / 100 ))
Y_BOT=$(( SCREEN_H * 82 / 100 ))

echo "==> Device display: ${SCREEN_W}x${SCREEN_H} -> output: $OUT_DIR"

# Start Perfetto in background if supported
PERFETTO_PID=""
REMOTE_TRACE="/data/misc/perfetto-traces/idroid_cal.perfetto-trace"
if [ "$SKIP_PERFETTO" -eq 0 ]; then
  echo "==> Starting Perfetto capture (${DURATION_SEC}s)"
  adb shell perfetto --txt -c - -o "$REMOTE_TRACE" < "$SCRIPT_DIR/idroid_perfetto.pftxt" \
    > "$OUT_DIR/perfetto-cli.log" 2>&1 &
  PERFETTO_PID=$!
  sleep 1
fi

# Reset SurfaceFlinger latency ring before driving scripted gestures
SF_LAYER="$(adb shell dumpsys SurfaceFlinger --list | tr -d '\r' | grep -m1 "$PKG" || true)"
if [ -n "$SF_LAYER" ]; then
  adb shell dumpsys SurfaceFlinger --latency-clear "$SF_LAYER" >/dev/null 2>&1 || true
fi

echo "==> Running resolution-independent Home Screen & Control Center drag benchmark"
for i in 1 2 3 4; do
  adb shell input swipe "$X_RIGHT" "$Y_MID" "$X_LEFT" "$Y_MID" 240
  sleep 0.5
  adb shell input swipe "$X_LEFT" "$Y_MID" "$X_RIGHT" "$Y_MID" 240
  sleep 0.5
done
# Control Center Liquid Glass stress pull-down & dismiss
adb shell input swipe "$X_RIGHT" "$Y_TOP" "$X_RIGHT" "$Y_BOT" 280
sleep 1.2
adb shell input swipe "$X_RIGHT" "$Y_BOT" "$X_RIGHT" "$Y_TOP" 260
sleep 1.0

echo "==> Collecting SurfaceFlinger latency, thermal state, and iDroid device-profile.json"
if [ -n "$SF_LAYER" ]; then
  adb shell dumpsys SurfaceFlinger --latency "$SF_LAYER" > "$OUT_DIR/sf_latency.txt" 2>/dev/null || true
else
  adb shell dumpsys SurfaceFlinger --latency > "$OUT_DIR/sf_latency.txt" 2>/dev/null || true
fi
adb shell dumpsys thermalservice > "$OUT_DIR/thermal.txt" 2>/dev/null || true
adb shell run-as "$PKG" cat files/gpu/cache/device-profile.json > "$OUT_DIR/device-profile.json" 2>/dev/null || true
adb shell run-as "$PKG" tail -n 200 files/gpu-host.log > "$OUT_DIR/gpu-host.log" 2>/dev/null || true
adb shell run-as "$PKG" tail -n 200 files/ikernel.log > "$OUT_DIR/ikernel.log" 2>/dev/null || true

if [ -n "$PERFETTO_PID" ]; then
  echo "==> Waiting for Perfetto trace completion..."
  wait "$PERFETTO_PID" || true
  adb pull "$REMOTE_TRACE" "$OUT_DIR/idroid.perfetto-trace" >/dev/null 2>&1 || true
fi

echo "==> Analyzing telemetry and emitting calibration-override.json"
python3 "$SCRIPT_DIR/analyze_perfetto.py" \
  --sf-latency "$OUT_DIR/sf_latency.txt" \
  --thermal "$OUT_DIR/thermal.txt" \
  --profile "$OUT_DIR/device-profile.json" \
  --gpu-log "$OUT_DIR/gpu-host.log" \
  --out "$OUT_DIR/calibration-override.json"

if [ "$PUSH_OVERRIDE" -eq 1 ]; then
  echo "==> Pushing calibration-override.json to $PKG app storage"
  adb shell run-as "$PKG" sh -c 'mkdir -p files/gpu/cache && cat > files/gpu/cache/calibration-override.json' \
    < "$OUT_DIR/calibration-override.json" || echo "    (Push via run-as skipped; import $OUT_DIR/calibration-override.json in Settings)"
fi

echo "==> Calibration complete: $OUT_DIR/calibration-override.json"
