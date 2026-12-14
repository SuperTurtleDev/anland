#!/usr/bin/env bash
# Run after make. Fail before uploading if a required component is missing.
set -euo pipefail
bt="$ANDROID_HOME/build-tools/${BT_VERSION:-36.0.0}"
cd build
mkdir -p dist
cp anland-wayland.apk anland-awllib.aar module/anland-awl.zip anlandx.tar.gz dist/
cd dist
for archive in *.zip *.aar *.apk; do unzip -tq "$archive"; done
"$bt/apksigner" verify --verbose --print-certs anland-wayland.apk
prop=$(unzip -p anland-awl.zip module.prop)
version=$(sed -n 's/^version=//p' <<<"$prop")
code=$(sed -n 's/^versionCode=//p' <<<"$prop")
[[ -n "$version" && $code =~ ^[1-9][0-9]*$ ]]
badging=$("$bt/aapt2" dump badging anland-wayland.apk)
grep -F "package: name='com.anlandnext' versionCode='$code' versionName='$version'" <<<"$badging"
grep -Fx 'id=anland-awl' <<<"$prop"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
unzip -q anland-awl.zip -d "$work"
for f in waylandbridge service.sh customize.sh mount-contexts.sh; do test -x "$work/$f"; done
for f in libawlbridge.so awl-compat.jar sepolicy.rule plat_service_contexts.anland LICENSE; do test -s "$work/$f"; done
unzip -Z1 "$work/awl-compat.jar" | grep -Fx classes.dex
for elf in waylandbridge libawlbridge.so; do
    readelf -h "$work/$elf" | grep -E 'Machine:.*AArch64'
    readelf -dW "$work/$elf" > "$work/deps"
    readelf --dyn-syms -W "$work/$elf" > "$work/symbols"
    if grep -E 'UND .*ANativeWindow_readFromParcel' "$work/symbols" || grep -F 'libc++_shared.so' "$work/deps"; then
        echo "Unexpected runtime dependency in $elf" >&2
        exit 1
    fi
done
grep -F Java_com_anlandnext_bridge_Bridge_run "$work/symbols"
tar -tzf anlandx.tar.gz > "$work/contents"
grep -Fx anlandx/setupanlandx.sh "$work/contents"
sha256sum anland-wayland.apk anland-awl.zip anland-awllib.aar anlandx.tar.gz > SHA256SUMS
sha256sum -c SHA256SUMS
