#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu
cd "$(dirname "$0")/../../.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
: "${sdk:?Set ANDROID_HOME or ANDROID_SDK_ROOT to the Android SDK}"
jar=$sdk/platforms/android-36/android.jar
aapt2=$(find "$sdk/build-tools" -name aapt2 -type f | sort | tail -1)
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/gen"
"$aapt2" compile --dir app/res -o "$out/res.zip"
"$aapt2" link -o "$out/resources.apk" -I "$jar" --manifest app/AndroidManifest.xml --java "$out/gen" "$out/res.zip"
mkdir -p "$out/hidden-classes"
javac --release 8 -Xlint:-options -cp "$jar" -d "$out/hidden-classes" $(find app/hidden-api -name '*.java')
find app/src "$out/gen" -name '*.java' > "$out/sources"
javac --release 8 -encoding UTF-8 -Xlint:-options -cp "$jar:$out/hidden-classes:$(ls app/libs/runtime/*.jar | tr "\n" ":")" -d "$out/classes" @"$out/sources" \
    tests/b1p/integration/ReportTest.java tests/b1p/metrics/SessionTest.java tests/b1p/probe/ProbeTest.java \
    tests/b1p/probe/RendererTest.java
classpath=$out/classes:$jar
java -cp "$classpath" dev.idroid.panel.SessionTest
java -cp "$classpath" dev.idroid.panel.ProbeTest
java -cp "$classpath" dev.idroid.panel.RendererTest "$out"
java -cp "$classpath" dev.idroid.panel.ReportTest "$out"
