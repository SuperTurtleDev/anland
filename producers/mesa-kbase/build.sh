#!/usr/bin/env bash
#
# build.sh — build and install the PanVK kbase Mesa fork for MediaTek Dimensity
# (Arm Mali) SoCs, which expose the GPU only through /dev/mali0 and have no DRM
# render node for anland's compositors.
#
# The fork is https://github.com/Alhkxsj/mesa (docs/panvk-kbase/). It provides
# libvulkan_panfrost_kbase.so + panfrost_kbase_icd.aarch64.json; GL/GLES is
# reached through Zink on top of that Vulkan driver.
#
# Usage:
#   ./build.sh --check            verify tools and source tree only
#   ./build.sh                    build the release .deb (no install)
#   ./build.sh --install          build, install, apt-mark hold
#   ./build.sh --ref dimensity-9300
#   ./build.sh --clean
#
# Environment:
#   MESA_KBASE_REPO   git URL (default https://github.com/Alhkxsj/mesa)
#   MESA_KBASE_REF    branch or tag (default main)
#   MESA_KBASE_SRC    source checkout (default ../mesa-kbase-src)
#   JOBS              parallel build jobs
set -euo pipefail

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO=${MESA_KBASE_REPO:-https://github.com/Alhkxsj/mesa}
REF=${MESA_KBASE_REF:-main}
SRC=${MESA_KBASE_SRC:-$HERE/../mesa-kbase-src}
JOBS=${JOBS:-$(nproc 2>/dev/null || echo 4)}
ICD=/usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json

MODE=build
for arg in "$@"; do
    case $arg in
    --check) MODE=check ;;
    --install) MODE=install ;;
    --clean) MODE=clean ;;
    --help | -h)
        sed -n '2,25p' "$0"
        exit 0
        ;;
    --ref)
        shift
        REF=${1:?--ref needs a value}
        ;;
    --ref=*) REF=${arg#--ref=} ;;
    *)
        printf 'mesa-kbase: unknown argument: %s\n' "$arg" >&2
        exit 2
        ;;
    esac
done

log() { printf 'mesa-kbase: %s\n' "$*" >&2; }
die() {
    printf 'mesa-kbase: %s\n' "$*" >&2
    exit 1
}

need() {
    command -v "$1" >/dev/null 2>&1 || die "missing tool: $1"
}

check_deps() {
    local missing=0 t
    for t in git meson ninja python3 pkg-config; do
        if ! command -v "$t" >/dev/null 2>&1; then
            printf 'missing: %s\n' "$t" >&2
            missing=1
        fi
    done
    python3 -c 'import mako, yaml' 2>/dev/null || {
        printf 'missing: python modules mako and yaml (pip install mako pyyaml)\n' >&2
        missing=1
    }
    [[ -e /dev/mali0 ]] || log 'warning: /dev/mali0 is absent; the build can still run'
    [[ $missing == 0 ]] || die 'install the missing build dependencies first'
    log 'dependencies look complete'
}

case $MODE in
check)
    check_deps
    if [[ -d $SRC/.git ]]; then
        log "source tree: $SRC ($(git -C "$SRC" rev-parse --short HEAD 2>/dev/null || echo unknown))"
    else
        log "source tree: $SRC (not cloned yet; ./build.sh will clone $REPO#$REF)"
    fi
    if [[ -f $ICD ]]; then log "installed ICD: $ICD"; else log "installed ICD: absent"; fi
    exit 0
    ;;
clean)
    [[ -d $SRC ]] || {
        log 'nothing to clean'
        exit 0
    }
    log "removing $SRC"
    rm -rf -- "$SRC"
    exit 0
    ;;
esac

check_deps

if [[ ! -d $SRC/.git ]]; then
    log "cloning $REPO ($REF) into $SRC"
    git clone --depth 1 --branch "$REF" "$REPO" "$SRC" ||
        die "clone failed; check MESA_KBASE_REPO/MESA_KBASE_REF"
else
    log "updating $SRC to $REF"
    git -C "$SRC" fetch --depth 1 origin "$REF" || die 'fetch failed'
    git -C "$SRC" checkout -q FETCH_HEAD || die 'checkout failed'
fi

[[ -x $SRC/build.sh ]] || die "fork build script missing: $SRC/build.sh"
log "building Mesa PanVK kbase (jobs=$JOBS)"
(cd -- "$SRC" && JOBS="$JOBS" ./build.sh --deb) || die 'Mesa build failed'

deb=$(find "$SRC/build/packages" -maxdepth 1 -name 'mesa-panvk-kbase_*_arm64.deb' -print -quit 2>/dev/null || true)
[[ -n $deb ]] || die 'build produced no mesa-panvk-kbase .deb'
log "package: $deb"

if [[ $MODE == install ]]; then
    [[ $(id -u) == 0 ]] || die '--install needs root (dpkg -i)'
    dpkg -i "$deb" || die 'dpkg install failed'
    apt-mark hold mesa-panvk-kbase >/dev/null 2>&1 || log 'warning: apt-mark hold failed'
    [[ -f $ICD ]] || die "installed package did not provide $ICD"
    log "installed; ICD at $ICD"
    log 'anland launchers pick this up automatically via gpu-profile.sh (mali-kbase)'
else
    log 'not installed; re-run with --install or install the .deb manually'
fi
