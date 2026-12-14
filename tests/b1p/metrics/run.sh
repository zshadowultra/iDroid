#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu
cd "$(dirname "$0")/../../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
"${CXX:-c++}" -std=c++20 -Wall -Wextra -Werror -I kernel \
  tests/b1p/metrics/metrics_test.cpp -o "$out/metrics-test"
"$out/metrics-test" > "$out/native.bin"
"${CXX:-c++}" -std=c++20 -Wall -Wextra -Werror -I kernel \
  tests/b1p/metrics/shared_test.cpp kernel/diagnostics/b1p_shared.cpp -o "$out/shared-test"
"$out/shared-test"
javac --release 8 -Xlint:-options -d "$out" \
  app/src/dev/idroid/panel/B1Stats.java app/src/dev/idroid/panel/B1Animation.java \
  app/src/dev/idroid/panel/B1Input.java tests/b1p/metrics/MetricsTest.java tests/b1p/metrics/InputTest.java
java -cp "$out" dev.idroid.panel.MetricsTest "$out/native.bin"
java -cp "$out" dev.idroid.panel.InputTest
