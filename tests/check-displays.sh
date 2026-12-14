#!/usr/bin/env bash
# Real Wayland connection, pinned server plus the same registry patch as CMake.
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
wl=third_party/wayland
bridge=services/waylandbridge
mkdir -p "$work/android" "$work/config"
cp third_party/awl_config.h "$work/config.h"
cp third_party/wayland-version.h "$work/"
cat > "$work/android/log.h" <<'HEADER'
#define ANDROID_LOG_ERROR 6
#define ANDROID_LOG_INFO 4
#define __android_log_print(level,tag,...) fprintf(stderr,__VA_ARGS__)
HEADER
patch --batch --fuzz=0 -o "$work/wayland-server.c" "$wl/src/wayland-server.c" patches/wayland-registry-lock.patch
wayland-scanner server-header -c "$wl/protocol/wayland.xml" "$work/wayland-server-protocol-core.h"
wayland-scanner server-header "$wl/protocol/wayland.xml" "$work/wayland-server-protocol.h"
wayland-scanner client-header "$wl/protocol/wayland.xml" "$work/wayland-client-protocol.h"
wayland-scanner private-code -c "$wl/protocol/wayland.xml" "$work/core.c"
for proto in xdg-shell linux-dmabuf-unstable-v1 awl-screen-protocol-v1; do
    wayland-scanner server-header "$bridge/protocols/$proto.xml" "$work/$proto-server-protocol.h"
    wayland-scanner client-header "$bridge/protocols/$proto.xml" "$work/$proto-client-protocol.h"
done
wayland-scanner private-code "$bridge/protocols/awl-screen-protocol-v1.xml" "$work/screens.c"
flags=(-std=gnu11 -pthread -I"$work" -I"$work/config" -I"$wl/src" -Iinclude -I"$bridge" -DHAVE_MEMFD_CREATE=1 -DHAVE_ACCEPT4=1)
cc "${flags[@]}" -fsyntax-only "$bridge/awl_screen_test.c" "$bridge/awl_server.c" "$bridge/awl_surface.c"
cc "${flags[@]}" -g -fsanitize="${AWL_SANITIZERS:-undefined}" -fno-sanitize-recover=all -fno-omit-frame-pointer \
    "$work/wayland-server.c" "$work/core.c" "$work/screens.c" \
    "$wl/src/"{wayland-shm,connection,event-loop,wayland-os,wayland-util,wayland-client}.c \
    "$bridge/awl_output.c" "$bridge/awl_screen.c" tests/output_test.c -lffi -o "$work/test"
"$work/test"

wayland-scanner private-code "$bridge/protocols/xdg-shell.xml" "$work/xdg.c"
cc "${flags[@]}" -g -fsanitize="${AWL_SANITIZERS:-undefined}" -fno-sanitize-recover=all -fno-omit-frame-pointer \
    "$work/wayland-server.c" "$work/core.c" "$work/xdg.c" \
    "$wl/src/"{wayland-shm,connection,event-loop,wayland-os,wayland-util}.c \
    tests/xdg_test.c -lffi -lm -o "$work/xdg-test"
"$work/xdg-test"
