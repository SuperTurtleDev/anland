#!/usr/bin/env bash
# Fedora private prefix; keeps system Hyprland/Mesa/SDK untouched.
set -uo pipefail
base=${HYPRLAND_ANLAND_PREFIX:-/usr/lib64/hyprland-anland}
export HYPRLAND_ANLAND_BINARY=${HYPRLAND_ANLAND_BINARY:-$base/bin/Hyprland}
export HYPRLAND_ANLAND_LIBDIR=${HYPRLAND_ANLAND_LIBDIR:-$base/lib}
export LD_LIBRARY_PATH="$HYPRLAND_ANLAND_LIBDIR${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
export PATH="$base/bin:$PATH"
export ANLAND=1 ANLAND_SOCKET=${ANLAND_SOCKET:-/run/display.sock}
# GPU stack: Adreno (kgsl) or Mali (kbase/panthor), detected at runtime.
_gpu_lib=
for _cand in "${ANLAND_GPU_LIB:-}" \
    "$(dirname -- "$0")/gpu-profile.sh" \
    "$(dirname -- "$0")/../common/startup/gpu-profile.sh" \
    "$(dirname -- "$0")/../../common/startup/gpu-profile.sh" \
    "$(dirname -- "$0")/../../../common/startup/gpu-profile.sh" \
    /usr/lib/anland/gpu-profile.sh; do
    if [[ -n $_cand && -r $_cand ]]; then _gpu_lib=$_cand; break; fi
done
if [[ -n $_gpu_lib ]]; then
    . "$_gpu_lib"
    anland_gpu_apply >/dev/null
else
    echo 'anland-gpu: gpu-profile.sh not found; assuming Adreno/kgsl' >&2
    export MESA_LOADER_DRIVER_OVERRIDE=kgsl GALLIUM_DRIVER=freedreno FD_FORCE_KGSL=1
fi
export XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=Hyprland
export XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}
die() { printf 'hyprland-anland: %s\n' "$*" >&2; exit 1; }
case ${1:-} in
    --help) printf '%s\n' 'hyprland-anland [--check|--version|--diagnose] [Hyprland options]'; exit 0 ;;
    --version) exec "$HYPRLAND_ANLAND_BINARY" --version ;;
    --diagnose) export HYPRLAND_ANLAND_DIAGNOSTICS=1; shift ;;
esac
[[ -x $HYPRLAND_ANLAND_BINARY ]] || die 'missing Fedora runtime'
[[ -d $XDG_RUNTIME_DIR && ! -L $XDG_RUNTIME_DIR && -O $XDG_RUNTIME_DIR && $(stat -c %a "$XDG_RUNTIME_DIR") == 700 ]] || die 'runtime directory must be owned, mode 0700'
if [[ ${ANLAND_GPU_PROFILE:-} == mali-kbase ]]; then
    die 'Hyprland (aquamarine) needs a DRM render node; use KWin 6.8+, niri or denial on Mali'
fi
if [[ ${ANLAND_GPU_HAS_DRM_NODE:-0} == 1 ]]; then
    [[ -c $ANLAND_DRM_DEVICE && -r $ANLAND_DRM_DEVICE && -w $ANLAND_DRM_DEVICE ]] || die 'render device unavailable'
fi
if [[ ${1:-} == --check ]]; then
    linkage=$(ldd "$HYPRLAND_ANLAND_BINARY") || die 'ldd failed'
    printf '%s\n' "$linkage"
    [[ $linkage != *'not found'* ]] || die 'runtime library missing'
    printf 'HYPRLAND_ANLAND_PREFLIGHT_OK (no consumer handshake or graphical test)\n'; exit 0
fi
exec 9>"$XDG_RUNTIME_DIR/anland-producer-session.lock" || die 'cannot open session lock'
flock -n 9 || die 'another producer owns the session'
for name in Hyprland mango kwin_wayland gnome-shell niri niri-anland deniald gamescope weston; do
    if pgrep -u "$(id -u)" -x "$name" >/dev/null; then die "existing $name session; refusing takeover"; fi
done
unset WAYLAND_DISPLAY DISPLAY
exec "$HYPRLAND_ANLAND_BINARY" "$@"