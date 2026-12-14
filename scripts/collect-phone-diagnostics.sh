#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Collect A droid's diagnostic evidence from a phone without the share sheet (plan 4.7).
# Package-aware: this fork is dev.adroid, not upstream's dev.idroid.panel. Reads only, via
# authorized ADB debugging (run-as); it never requires root and never writes to the phone.
# When run-as is unavailable (non-debuggable build), use the in-app routes instead:
# Settings -> Copy performance summary / Save diagnostic report / Save logs ZIP.
#
# Usage: scripts/collect-phone-diagnostics.sh [--package PKG] [--serial SERIAL] [--out DIR]
set -eu

PKG=dev.adroid
OUT=""
ADB=(adb)
while [ $# -gt 0 ]; do
  case "$1" in
    --package) PKG=$2; shift 2 ;;
    --serial) ADB=(adb -s "$2"); shift 2 ;;
    --out) OUT=$2; shift 2 ;;
    -h|--help) sed -n '3,12p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 64 ;;
  esac
done
case "$PKG" in
  *[!A-Za-z0-9._]*|'') echo "invalid package name: $PKG" >&2; exit 64 ;;
esac
[ -n "$OUT" ] || OUT="adroid-diagnostics-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

echo "package: $PKG"
"${ADB[@]}" shell pm path "$PKG" | tr -d '\r' || true
if ! "${ADB[@]}" shell run-as "$PKG" id >/dev/null 2>&1; then
  echo "run-as $PKG is not available (non-debuggable build or no authorized device)." >&2
  echo "Use the in-app routes: Settings -> Copy performance summary," >&2
  echo "Save diagnostic report, or Save logs ZIP. Nothing was collected." >&2
  exit 2
fi

# rel-path under files/ (or cache/) -> output name; missing files are reported, not fatal.
collect() {
  rel=$1 name=$2
  if "${ADB[@]}" shell run-as "$PKG" test -f "$rel" 2>/dev/null; then
    "${ADB[@]}" exec-out run-as "$PKG" cat "$rel" > "$OUT/$name"
    echo "collected $rel ($(wc -c < "$OUT/$name" | tr -d ' ') bytes)"
  else
    echo "absent    $rel"
  fi
}

for name in renderer-runtime.log renderer-probe.log gpu-probe-parent.log \
            gpu-host.log gpu-probe.log ikernel.log; do
  collect "files/$name" "$name"
done
for name in latest-summary.txt previous-summary.txt last-collection-error.txt; do
  collect "files/diagnostics/$name" "$name"
done
for name in device-profile.json calibration-override.json; do
  collect "files/gpu/cache/$name" "$name"
done

# A ZIP already generated in cache (e.g. the share chooser was cancelled): take the newest.
zip=$("${ADB[@]}" shell run-as "$PKG" ls -t cache/logs 2>/dev/null | tr -d '\r' \
      | grep -E '^idroid-logs-[0-9-]+\.zip$' | head -1 || true)
if [ -n "$zip" ]; then
  collect "cache/logs/$zip" "$zip"
else
  echo "absent    cache/logs/idroid-logs-*.zip"
fi

echo "done: $OUT"
