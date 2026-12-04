#!/bin/bash
# Native path: kwin_wayland IS the top-level compositor, talking to the display
# daemon directly through its built-in "anland" backend (--anland). There is no
# weston layer and no nested kwin — kwin replaces both. The patched kwin_wayland
# must be installed separately after building the Fedora RPMs with build.sh.
SOCK="${1:-/run/display.sock}"

# Never tear down an existing graphical session automatically.
for process in kwin_wayland plasmashell startplasma-wayland; do
    if pgrep -u "$(id -u)" -f "(^|/)${process}([[:space:]]|$)" >/dev/null; then
        echo "An existing $process session is running; refusing to start another." >&2
        exit 1
    fi
done
[ -S "$SOCK" ] || { echo "Display socket not found: $SOCK" >&2; exit 1; }
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
mkdir -p "$XDG_RUNTIME_DIR"; chmod 0700 "$XDG_RUNTIME_DIR"
unset DISPLAY
export ANLAND_SOCKET="$SOCK"
export ANLAND=1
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
export ANLAND_SKIP_IMPLICIT_SYNC_WAIT=1
export QT_QPA_PLATFORM=wayland
exec dbus-run-session startplasma-wayland