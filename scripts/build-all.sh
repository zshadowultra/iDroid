#!/bin/bash
# Turnkey local cross-build orchestrator for iDroid (Linux & macOS hosts).
#
# Verifies required toolchains, rebuilds the bundled Core SPIR-V Shader Pack,
# fetches/patches GPU sources, compiles ikernel + reims-vgpu + gpu-host +
# fwprep, packages build/apk/idroid.apk, and emits SHA256SUMS.txt.
#
# Usage:
#   scripts/build-all.sh [--skip-gpu] [--skip-sources] [--gradle-only]
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO"

SKIP_GPU=0
SKIP_SOURCES=0
GRADLE_ONLY=0
for arg in "$@"; do
  case "$arg" in
    --skip-gpu) SKIP_GPU=1 ;;
    --skip-sources) SKIP_SOURCES=1 ;;
    --gradle-only) GRADLE_ONLY=1 ;;
    -h|--help)
      echo "usage: scripts/build-all.sh [--skip-gpu] [--skip-sources] [--gradle-only]"
      exit 0
      ;;
    *)
      echo "build-all.sh: unknown option '$arg'" >&2
      exit 2
      ;;
  esac
done

require_cmd() {
  if ! command -v "$1" >/dev/null 2>&1; then
    echo "build-all.sh: missing required tool '$1'" >&2
    exit 1
  fi
}

echo "==> [1/6] Checking host prerequisites"
require_cmd python3
python3 scripts/build-shaders.py
python3 scripts/build-shaders.py --check
python3 tests/host/verify_invariants.py

if [ "$GRADLE_ONLY" -eq 1 ]; then
  echo "==> Building Android panel APK via Gradle"
  ./gradlew :app:assembleDebug
  mkdir -p build/apk
  cp app/build/outputs/apk/debug/app-debug.apk build/apk/idroid-gradle-debug.apk
  # The Gradle panel APK carries no native GPU components; its name says so.
  echo "build-all.sh: gradle panel APK is a reduced build (no GPU components)"
  (cd build/apk && sha256sum idroid-gradle-debug.apk > SHA256SUMS.txt)
  cat build/apk/SHA256SUMS.txt
  exit 0
fi

SDK="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
if [ ! -d "$SDK" ]; then
  echo "build-all.sh: ANDROID_HOME not found ($SDK)" >&2
  exit 1
fi
if [ ! -d "$NDK" ]; then
  echo "build-all.sh: Android NDK 29 not found ($NDK)" >&2
  exit 1
fi
require_cmd javac
require_cmd zip

echo "==> [2/6] Building Android ikernel (arm64)"
scripts/build.sh

if [ "$SKIP_GPU" -eq 0 ]; then
  require_cmd cargo
  require_cmd rustup
  if [ "$SKIP_SOURCES" -eq 0 ]; then
    echo "==> [3/6] Fetching & patching metal2vulkan + reims-vgpu sources"
    scripts/gpu-sources.sh
  fi
  echo "==> [4/6] Building reims-vgpu (Android arm64) and gpu-host"
  if [ "$(uname -s)" = "Darwin" ] && command -v xcrun >/dev/null 2>&1; then
    scripts/build-gpu.sh lib bundle host
  else
    echo "    (Non-macOS host detected: building Android lib + gpu-host; Metal guest bundle requires macOS Xcode iOS SDK)"
    scripts/build-gpu.sh lib host
  fi
else
  echo "==> [3-4/6] Skipping GPU native build (--skip-gpu)"
fi

echo "==> [5/6] Packaging APK (full-gpu, or reduced where GPU components are absent)"
scripts/build-apk.sh
APK_VARIANT=$(cat build/apk/variant.txt)
APK_FILE=idroid.apk
[ "$APK_VARIANT" = reduced ] && APK_FILE=idroid-reduced.apk
scripts/verify-apk-components.sh --"$APK_VARIANT" "build/apk/$APK_FILE"

echo "==> [6/6] Computing SHA-256 checksums"
(
  cd build/apk
  sha256sum "$APK_FILE" > SHA256SUMS.txt
  if [ -f ../gpu/host/bin/gpu-host ]; then
    sha256sum ../gpu/host/bin/gpu-host ../gpu/host/lib/libreims_vgpu.so >> SHA256SUMS.txt
  fi
)
cat build/apk/SHA256SUMS.txt
echo "build-all.sh: complete -> build/apk/$APK_FILE ($APK_VARIANT)"
