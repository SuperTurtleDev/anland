#!/usr/bin/env bash
# Build the two production Surface readers for an already running disposable emulator.
set -euo pipefail
cd "$(dirname "$0")/../.."
api=${1:?expected emulator API 33 or 35}
[[ "$api" == 33 || "$api" == 35 ]]
sdk=${ANDROID_HOME:?set ANDROID_HOME}
serial=${ANDROID_SERIAL:?select a running x86_64 emulator with ANDROID_SERIAL}
[[ "$serial" == emulator-* ]]
adb=("$sdk/platform-tools/adb" -s "$serial")
[[ "$("${adb[@]}" shell getprop ro.build.version.sdk | tr -d '\r')" == "$api" ]]
[[ "$("${adb[@]}" shell getprop ro.product.cpu.abi | tr -d '\r')" == x86_64 ]]
ndk="$sdk/ndk/${NDK_VERSION:-29.0.14206865}/toolchains/llvm/prebuilt/linux-x86_64/bin"
platform="$sdk/platforms/android-36/android.jar"
wl=services/waylandbridge
work=$(mktemp -d)
remote=/data/local/tmp/awl-surface-${work##*/}
cleanup() {
    timeout 10 "${adb[@]}" shell "rm -rf '$remote'" || true
    rm -rf "$work"
}
trap cleanup EXIT
mkdir "$work/classes"
javac --release 8 -cp "$platform" -d "$work/classes" "$wl/compat/Bridge.java" tests/android/SurfaceProbe.java
"$sdk/build-tools/${BT_VERSION:-36.0.0}/d8" --min-api 33 --lib "$platform" --output "$work/probe.jar" \
    "$work/classes/com/anlandnext/bridge/"*.class
"$ndk/x86_64-linux-android33-clang++" -std=c++17 -shared -fPIC -static-libstdc++ -Wall -Werror \
    -Wl,--no-undefined -I"$wl" tests/android/surface_probe.cpp "$wl/awl_compat.cpp" \
    "$wl/awl_surface_reader.cpp" -lbinder_ndk -landroid -lnativewindow -llog -ldl -o "$work/libprobe.so"
"$ndk/llvm-readelf" --dyn-syms --wide "$work/libprobe.so" > "$work/symbols"
if grep -F 'ANativeWindow_readFromParcel' "$work/symbols"; then
    echo 'Unexpected direct dependency on API 34' >&2
    exit 1
fi
"${adb[@]}" shell "mkdir '$remote'"
"${adb[@]}" push "$work/probe.jar" "$work/libprobe.so" "$remote/"
"${adb[@]}" shell "chmod 444 '$remote/probe.jar' && chmod 555 '$remote/libprobe.so'"
# adb shell propagates the remote exit status. Require the full marker too, since
# some app_process startup errors otherwise exit with a misleading status of 0.
timeout 60 "${adb[@]}" shell -T "CLASSPATH='$remote/probe.jar' /system/bin/app_process64 /system/bin com.anlandnext.bridge.SurfaceProbe '$remote/libprobe.so' '$api'" \
    2>&1 | tr -d '\r' | tee "$work/result"
grep -Fxq "PASS SurfaceProbe API $api" "$work/result"
