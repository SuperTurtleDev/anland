#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND_DIR="$(cd "$SCRIPT_DIR/../src/backends/anland" && pwd)"
PROTO_DIR="$BACKEND_DIR/protocols"
BUILD_DIR="${BUILD_DIR:-$(mktemp -d /tmp/anland-media-ime-test.XXXXXX)}"
trap 'rm -rf "$BUILD_DIR"' EXIT

mkdir -p "$BUILD_DIR/protos"

gen_proto() {
    local xml="$1" prefix="$2"
    wayland-scanner client-header "$xml" "$BUILD_DIR/protos/${prefix}-client-protocol.h"
    wayland-scanner server-header "$xml" "$BUILD_DIR/protos/${prefix}-server-protocol.h"
    wayland-scanner private-code  "$xml" "$BUILD_DIR/protos/${prefix}-protocol.c"
}

gen_proto "$PROTO_DIR/xdg-shell.xml" wayland-xdg-shell
for p in awl-anw-v1 awl-dmabuf-v1 awl-activity-protocol-v1 awl-feature-protocol-v1 awl-audio-v1 awl-camera-v1 text-input-unstable-v3; do
    gen_proto "$PROTO_DIR/${p}.xml" "$p"
done

CFLAGS="$(pkg-config --cflags wayland-client wayland-server libpipewire-0.3)"
LIBS="$(pkg-config --libs wayland-client wayland-server libpipewire-0.3)"

PROTO_OBJS=()
for cfile in "$BUILD_DIR"/protos/*-protocol.c; do
    obj="${cfile%.c}.o"
    gcc -O2 -Wall -c "$cfile" -I"$BUILD_DIR/protos" $CFLAGS -o "$obj"
    PROTO_OBJS+=("$obj")
done

g++ -std=c++20 -O2 -Wall -Wextra -Wno-missing-field-initializers -Werror \
    "$SCRIPT_DIR/media_ime_test.cpp" \
    "$BACKEND_DIR/wayland/anland_wayland.cpp" \
    "$BACKEND_DIR/anland_audio.cpp" \
    "$BACKEND_DIR/anland_camera.cpp" \
    "${PROTO_OBJS[@]}" \
    -I"$BACKEND_DIR" -I"$BACKEND_DIR/wayland" -I"$BUILD_DIR/protos" \
    $CFLAGS $LIBS -lpthread \
    -o "$BUILD_DIR/media_ime_test"

XDG_RUNTIME_DIR="$BUILD_DIR" "$BUILD_DIR/media_ime_test"
