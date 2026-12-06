#!/bin/bash
# Start KDE Plasma as a nested Wayland client of the anland-next daemon.
#
# The container must have the daemon runtime bind-mounted at /run/anland
# (droidspaces: -B /data/local/tmp/awl:/run/anland) and daemon auto_attach=1.
# KWin is the single nested compositor: it creates one root toplevel and
# presents the desktop through awl-anw. Do not run anlandx's Xwayland/mini-wm
# session alongside KWin; KWin manages its own Xwayland.
set -e

RT="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
ANLAND_RT="${ANLAND_RUNTIME_DIR:-/run/anland}"
SOCK="$ANLAND_RT/wayland-0"

[ -S "$SOCK" ] || { echo "anland: no Wayland socket at $SOCK" >&2; exit 1; }
mkdir -p "$RT"

# Apps (and KWin's nested Wayland connection) reach the daemon through this
# stable name in the writable user runtime dir.
ln -sfn "$SOCK" "$RT/wayland-anland"

export WAYLAND_DISPLAY=wayland-anland
export XDG_SESSION_TYPE=wayland
export XDG_CURRENT_DESKTOP=KDE
export XDG_SESSION_DESKTOP=KDE
export QT_QPA_PLATFORM=wayland
export MESA_LOADER_DRIVER_OVERRIDE=kgsl
export GALLIUM_DRIVER=kgsl
export FD_FORCE_KGSL=1
export ANLAND_DRM_DEVICE=/dev/dri/renderD128
# KWin's main_wayland.cpp selects the anland output backend when this is set.
# The backend itself connects with WAYLAND_DISPLAY above; this value is only
# the backend-selection marker.
export ANLAND_SOCKET="$SOCK"

exec dbus-run-session startplasma-wayland
