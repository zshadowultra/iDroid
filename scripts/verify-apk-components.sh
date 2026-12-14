#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Verify an APK's component composition (plan Package 5). A full Phone GPU
# build must carry the GPU host, runtime, compile helper, guest Metal bundle
# and the Vulkan adapter/shim (independently of any bundled driver); missing
# any of them fails. A deliberately reduced build passes with --reduced and
# must say so in its packaged component manifest.
#
# Usage: scripts/verify-apk-components.sh [--full-gpu|--reduced] [--manifest FILE] APK
set -eu

variant=full-gpu
manifest=
apk=
while [ $# -gt 0 ]; do
  case "$1" in
    --full-gpu) variant=full-gpu ;;
    --reduced) variant=reduced ;;
    --manifest) shift; manifest=${1:?--manifest needs a file} ;;
    -h|--help) echo "usage: $0 [--full-gpu|--reduced] [--manifest FILE] APK"; exit 0 ;;
    -*) echo "verify-apk-components: unknown option $1" >&2; exit 2 ;;
    *) apk=$1 ;;
  esac
  shift
done
[ -n "$apk" ] && [ -f "$apk" ] || { echo "verify-apk-components: APK not found: $apk" >&2; exit 2; }

entries=$(unzip -Z1 "$apk")
has() { printf '%s\n' "$entries" | grep -qx "$1"; }
has_prefix() { printf '%s\n' "$entries" | grep -q "^$1"; }

fail=0
report() {  # name present|missing required|optional
  echo "$1=$2"
  if [ "$2" = missing ] && [ "$3" = required ]; then
    echo "verify-apk-components: required component missing: $1" >&2
    fail=1
  fi
}
check() {  # entry name required|optional
  if has "$1"; then report "$2" present "$3"; else report "$2" missing "$3"; fi
}

echo "variant=$variant"
echo "apk=$apk"
if command -v sha256sum >/dev/null; then
  echo "apk_sha256=$(sha256sum "$apk" | cut -d' ' -f1)"
fi

check AndroidManifest.xml AndroidManifest.xml required
check classes.dex classes.dex required
check lib/arm64-v8a/libikernel.so libikernel.so required
check lib/arm64-v8a/libidroidpanel.so libidroidpanel.so required
check lib/arm64-v8a/libidroidrelay.so libidroidrelay.so required

gpu_required=required
[ "$variant" = reduced ] && gpu_required=optional
check lib/arm64-v8a/libgpuhost.so libgpuhost.so "$gpu_required"
check lib/arm64-v8a/libreims_vgpu.so libreims_vgpu.so "$gpu_required"
check lib/arm64-v8a/libreims_vgpu_compile.so libreims_vgpu_compile.so "$gpu_required"
# The adapter/shim is required on its own: system-driver adaptation needs it
# even where no bundled Mesa driver is packaged.
check lib/arm64-v8a/libidroid_vulkan.so libidroid_vulkan.so "$gpu_required"
if has_prefix 'assets/gpu/reims-graphics.bundle/'; then
  report reims-graphics.bundle present "$gpu_required"
else
  report reims-graphics.bundle missing "$gpu_required"
fi
check lib/arm64-v8a/libvulkan_freedreno.so libvulkan_freedreno.so optional
check lib/arm64-v8a/libvulkan_panfrost.so libvulkan_panfrost.so optional
if has_prefix 'assets/gpu/shaders/'; then
  report gpu/shaders present optional
else
  report gpu/shaders missing optional
fi
check lib/arm64-v8a/libfwprep.so libfwprep.so optional

# A packaged manifest must agree with the archive and name the same variant,
# so a reduced build is identifiable from inside the APK as well as by name.
if has assets/component-manifest.txt; then
  packaged=$(unzip -p "$apk" assets/component-manifest.txt)
  echo "component_manifest=present"
  packaged_variant=$(printf '%s\n' "$packaged" | sed -n 's/^variant=//p' | head -1)
  echo "packaged_variant=${packaged_variant:-unknown}"
  if [ "$packaged_variant" != "$variant" ]; then
    echo "verify-apk-components: packaged variant '$packaged_variant' != requested '$variant'" >&2
    fail=1
  fi
  for name in libikernel.so libidroidpanel.so libidroidrelay.so libgpuhost.so \
      libreims_vgpu.so libreims_vgpu_compile.so libidroid_vulkan.so reims-graphics.bundle; do
    claimed=$(printf '%s\n' "$packaged" | sed -n "s/^$name=//p" | head -1)
    [ -n "$claimed" ] || continue
    case "$name" in
      reims-graphics.bundle)
        if has_prefix 'assets/gpu/reims-graphics.bundle/'; then actual=present; else actual=missing; fi ;;
      *)
        if has "lib/arm64-v8a/$name"; then actual=present; else actual=missing; fi ;;
    esac
    if [ "$claimed" != "$actual" ]; then
      echo "verify-apk-components: manifest claims $name=$claimed, archive has $actual" >&2
      fail=1
    fi
  done
else
  echo "component_manifest=missing"
  if [ "$variant" = reduced ]; then
    echo "verify-apk-components: reduced build without a component manifest is not identifiable" >&2
    fail=1
  fi
fi

if [ -n "$manifest" ]; then
  # Re-run into the manifest file (this run's report is the manifest).
  "$0" --"$variant" "$apk" > "$manifest" || true
fi

[ "$fail" -eq 0 ] || { echo "verify-apk-components: FAILED ($variant)" >&2; exit 1; }
echo "verify-apk-components: OK ($variant)"
