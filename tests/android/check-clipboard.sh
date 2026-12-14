#!/usr/bin/env bash
# Exercise ClipInput on an already running disposable emulator.
set -euo pipefail
cd "$(dirname "$0")/../.."
api=${1:?expected emulator API 33 or 35}
[[ "$api" == 33 || "$api" == 35 ]]
sdk=${ANDROID_HOME:?set ANDROID_HOME}
serial=${ANDROID_SERIAL:?select a running emulator with ANDROID_SERIAL}
[[ "$serial" == emulator-* ]]
adb=("$sdk/platform-tools/adb" -s "$serial")
[[ "$("${adb[@]}" shell getprop ro.build.version.sdk | tr -d '\r')" == "$api" ]]
platform="$sdk/platforms/android-36/android.jar"
src=app/libawl/src/main/java/com/anlandnext/awl
work=$(mktemp -d)
remote=/data/local/tmp/awl-clipboard-${work##*/}
cleanup() {
    timeout 10 "${adb[@]}" shell "rm -rf '$remote'" || true
    rm -rf "$work"
}
trap cleanup EXIT
mkdir "$work/classes"
javac --release 8 -cp "$platform" -d "$work/classes" \
    "$src/ClipFiles.java" "$src/ClipInput.java" tests/android/ClipboardProbe.java
"$sdk/build-tools/${BT_VERSION:-36.0.0}/d8" --min-api 33 --lib "$platform" --output "$work/probe.jar" \
    "$work/classes/com/anlandnext/awl/"*.class
"${adb[@]}" shell "mkdir '$remote'"
"${adb[@]}" push "$work/probe.jar" "$remote/"
"${adb[@]}" shell "chmod 444 '$remote/probe.jar'"
timeout 30 "${adb[@]}" shell -T "CLASSPATH='$remote/probe.jar' /system/bin/app_process64 /system/bin com.anlandnext.awl.ClipboardProbe '$remote' '$api'" \
    2>&1 | tr -d '\r' | tee "$work/result"
grep -Fxq "PASS ClipboardProbe API $api" "$work/result"
