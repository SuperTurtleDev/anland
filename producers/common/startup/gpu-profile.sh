# shellcheck shell=bash
#
# gpu-profile.sh — SoC GPU stack detection and Mesa/EGL environment selection
#
# Sourced by every producer launcher (KDE, GNOME, niri, mango, gamescope) so a
# single place decides how the compositor reaches the GPU. Two stacks are
# supported today:
#
#   adreno-kgsl   Qualcomm Adreno through /dev/kgsl-3d0, Mesa freedreno/Turnip
#                 (GALLIUM_DRIVER=kgsl|freedreno, FD_FORCE_KGSL=1)
#   mali-kbase    Arm Mali through the vendor mali_kbase CSF node /dev/mali0,
#                 PanVK kbase + Zink (no DRM render node exists on these SoCs)
#   mali-panthor  Arm Mali through the upstream DRM/panthor driver
#   software      llvmpipe, for bring-up and CI
#
# Usage from a launcher:
#
#   . "$(dirname "$0")/gpu-profile.sh"
#   anland_gpu_apply            # detects, exports, prints one line on stderr
#   anland_gpu_report           # full diagnostic, for --gpu-check
#
# Contract:
#   * ANLAND_GPU_PROFILE may pin the profile (adreno-kgsl|mali-kbase|
#     mali-panthor|software). It is validated, never trusted blindly.
#   * ANLAND_GPU_ROOT prefixes every probe path, so the test suite can point
#     detection at a mock tree. It never appears in exported values.
#   * ANLAND_GPU_KEEP_ENV=1 keeps a pre-existing Mesa/EGL environment instead
#     of the profile's values (escape hatch for experiments).
#   * The function only exports variables; it never runs a binary, so it is
#     safe inside a --check path.
#
# shellcheck disable=SC2034  # exported variables are consumed by the launcher

ANLAND_GPU_PROFILE_NAMES="adreno-kgsl mali-kbase mali-panthor software"

_anland_gpu_root() {
    printf '%s' "${ANLAND_GPU_ROOT:-}"
}

_anland_gpu_path() {
    printf '%s%s' "$(_anland_gpu_root)" "$1"
}

_anland_gpu_log() {
    [[ ${ANLAND_GPU_QUIET:-0} == 1 ]] && return 0
    printf 'anland-gpu: %s\n' "$*" >&2
}

_anland_gpu_valid_profile() {
    case ${1:-} in
    adreno-kgsl | mali-kbase | mali-panthor | software) return 0 ;;
    *) return 1 ;;
    esac
}

# Read the NUL-separated device-tree compatible list, one entry per line.
_anland_gpu_compatible() {
    local f
    for f in \
        "$(_anland_gpu_path /proc/device-tree/compatible)" \
        "$(_anland_gpu_path /sys/firmware/devicetree/base/compatible)"; do
        [[ -r $f ]] || continue
        tr '\0' '\n' <"$f" 2>/dev/null | sed '/^$/d'
        return 0
    done
    return 0
}

# Print the DRM driver name behind a render node ("panthor", "msm", ...).
_anland_gpu_render_driver() {
    local uevent
    for uevent in "$(_anland_gpu_path /sys/class/drm)"/renderD*/device/uevent; do
        [[ -r $uevent ]] || continue
        sed -n 's/^DRIVER=//p' "$uevent" 2>/dev/null | head -n1
        return 0
    done
    return 0
}

# Echo the first render node path that exists, or nothing.
_anland_gpu_render_node() {
    local node
    for node in "$(_anland_gpu_path /dev/dri)"/renderD*; do
        [[ -e $node ]] || continue
        printf '/dev/dri/%s\n' "${node##*/}"
        return 0
    done
    return 0
}

_anland_gpu_soc() {
    local line
    while IFS= read -r line; do
        case $line in
        qcom,*) printf '%s\n' "$line"; return 0 ;;
        mediatek,mt*) printf '%s\n' "$line"; return 0 ;;
        esac
    done < <(_anland_gpu_compatible)
    return 0
}

# anland_gpu_detect — echo one profile name. No side effects.
anland_gpu_detect() {
    local root pinned soc driver
    root=$(_anland_gpu_root)
    pinned=${ANLAND_GPU_PROFILE:-}

    if [[ -n $pinned ]]; then
        if _anland_gpu_valid_profile "$pinned"; then
            printf '%s\n' "$pinned"
            return 0
        fi
        _anland_gpu_log "ignoring unknown ANLAND_GPU_PROFILE='$pinned'"
    fi

    if [[ -e ${root}/dev/kgsl-3d0 ]]; then
        printf 'adreno-kgsl\n'
        return 0
    fi
    if [[ -e ${root}/dev/mali0 ]]; then
        printf 'mali-kbase\n'
        return 0
    fi

    driver=$(_anland_gpu_render_driver)
    case $driver in
    panthor | panfrost)
        printf 'mali-panthor\n'
        return 0
        ;;
    msm | kgsl)
        printf 'adreno-kgsl\n'
        return 0
        ;;
    esac

    # No node at all: fall back to the SoC identity so a container that has
    # not passed the GPU through yet still gets the right driver stack (and a
    # clear warning) instead of silently landing on llvmpipe.
    soc=$(_anland_gpu_soc)
    case $soc in
    mediatek,mt*)
        printf 'mali-kbase\n'
        return 0
        ;;
    qcom,*)
        printf 'adreno-kgsl\n'
        return 0
        ;;
    esac

    printf 'software\n'
}

_anland_gpu_set() {
    # Set unless the caller asked to keep its environment.
    [[ ${ANLAND_GPU_KEEP_ENV:-0} == 1 ]] && return 0
    export "$1=$2"
}

_anland_gpu_unset() {
    [[ ${ANLAND_GPU_KEEP_ENV:-0} == 1 ]] && return 0
    unset "$1"
}

# Resolve the PanVK kbase ICD without hardcoding one distro layout.
_anland_gpu_kbase_icd() {
    local root f
    root=$(_anland_gpu_root)
    for f in \
        "$root/usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json" \
        "$root/usr/share/vulkan/icd.d/panfrost_kbase_icd.json" \
        "$root/etc/vulkan/icd.d/panfrost_kbase_icd.aarch64.json"; do
        [[ -r $f ]] || continue
        printf '%s\n' "${f#"$root"}"
        return 0
    done
    return 0
}

_anland_gpu_apply_adreno() {
    local node
    node=$(_anland_gpu_render_node)
    _anland_gpu_set MESA_LOADER_DRIVER_OVERRIDE kgsl
    _anland_gpu_set GALLIUM_DRIVER freedreno
    _anland_gpu_set TURNIP_KMD kgsl
    _anland_gpu_set FD_FORCE_KGSL 1
    if [[ -n $node ]]; then
        _anland_gpu_set ANLAND_DRM_DEVICE "${ANLAND_DRM_DEVICE:-$node}"
        _anland_gpu_set XWAYLAND_GBM_DEVICE "${XWAYLAND_GBM_DEVICE:-$node}"
        _anland_gpu_set KWIN_RENDER_NODES "${KWIN_RENDER_NODES:-$node}"
    fi
    _anland_gpu_unset ANLAND_ALLOW_NO_DRM
}

_anland_gpu_apply_mali_kbase() {
    local icd
    icd=$(_anland_gpu_kbase_icd)
    # No DRM render node on mali_kbase SoCs: GL is Zink on top of PanVK, and
    # every EGL display must be created surfaceless.
    _anland_gpu_set MESA_LOADER_DRIVER_OVERRIDE zink
    _anland_gpu_set GALLIUM_DRIVER zink
    _anland_gpu_set PANVK_KBASE_DEVICE /dev/mali0
    _anland_gpu_set PAN_KMOD_RESTRICT_TO_BACKENDS kbase
    _anland_gpu_set PANVK_KBASE_WSI_NATIVE 1
    _anland_gpu_set PANVK_KBASE_DRI3 raw
    if [[ -n $icd ]]; then
        _anland_gpu_set VK_ICD_FILENAMES "$icd"
    fi
    _anland_gpu_set ANLAND_GPU_PROFILE mali-kbase
    _anland_gpu_set ANLAND_ALLOW_NO_DRM 1
    _anland_gpu_unset ANLAND_DRM_DEVICE
    _anland_gpu_unset KWIN_RENDER_NODES
    # Xwayland has no GBM device here; let its glamor fall back to llvmpipe
    # instead of failing on a nonexistent render node.
    _anland_gpu_unset XWAYLAND_GBM_DEVICE
    _anland_gpu_unset LIBGL_ALWAYS_SOFTWARE
    # wlroots-based producers (mango) need a DRM node for their GL renderer;
    # with none present, let them fall back to the pixman renderer instead of
    # aborting at startup.
    _anland_gpu_set WLR_RENDERER_ALLOW_SOFTWARE 1
}

_anland_gpu_apply_mali_panthor() {
    local node
    node=$(_anland_gpu_render_node)
    _anland_gpu_set MESA_LOADER_DRIVER_OVERRIDE panfrost
    _anland_gpu_set GALLIUM_DRIVER panfrost
    if [[ -n $node ]]; then
        _anland_gpu_set ANLAND_DRM_DEVICE "${ANLAND_DRM_DEVICE:-$node}"
        _anland_gpu_set XWAYLAND_GBM_DEVICE "${XWAYLAND_GBM_DEVICE:-$node}"
        _anland_gpu_set KWIN_RENDER_NODES "${KWIN_RENDER_NODES:-$node}"
    fi
    _anland_gpu_unset ANLAND_ALLOW_NO_DRM
}

_anland_gpu_apply_software() {
    _anland_gpu_set GALLIUM_DRIVER llvmpipe
    _anland_gpu_set MESA_LOADER_DRIVER_OVERRIDE llvmpipe
    _anland_gpu_set LIBGL_ALWAYS_SOFTWARE 1
    _anland_gpu_set WLR_RENDERER_ALLOW_SOFTWARE 1
    _anland_gpu_set ANLAND_ALLOW_NO_DRM 1
    _anland_gpu_unset ANLAND_DRM_DEVICE
    _anland_gpu_unset KWIN_RENDER_NODES
    _anland_gpu_unset XWAYLAND_GBM_DEVICE
}

# anland_gpu_apply [profile] — export the environment for the detected (or
# given) profile. Echoes the profile name on stdout so callers can log it.
anland_gpu_apply() {
    local profile
    profile=${1:-$(anland_gpu_detect)}
    _anland_gpu_valid_profile "$profile" || profile=software

    export ANLAND_GPU_PROFILE="$profile"
    # Capability flags for launchers: a Mali kbase SoC has no DRM render node,
    # so callers must not hard-require one (they used to `die` on it).
    ANLAND_GPU_HAS_DRM_NODE=0 ANLAND_GPU_HAS_KGSL=0 ANLAND_GPU_HAS_MALI=0
    [[ -e $(_anland_gpu_path /dev/kgsl-3d0) ]] && ANLAND_GPU_HAS_KGSL=1
    [[ -e $(_anland_gpu_path /dev/mali0) ]] && ANLAND_GPU_HAS_MALI=1
    [[ -n $(_anland_gpu_render_node) ]] && ANLAND_GPU_HAS_DRM_NODE=1
    export ANLAND_GPU_HAS_DRM_NODE ANLAND_GPU_HAS_KGSL ANLAND_GPU_HAS_MALI
    case $profile in
    adreno-kgsl) _anland_gpu_apply_adreno ;;
    mali-kbase) _anland_gpu_apply_mali_kbase ;;
    mali-panthor) _anland_gpu_apply_mali_panthor ;;
    software) _anland_gpu_apply_software ;;
    esac

    printf '%s\n' "$profile"
}

# anland_gpu_report — human readable detection summary (stdout).
anland_gpu_report() {
    local profile soc node driver icd
    profile=$(anland_gpu_detect)
    soc=$(_anland_gpu_soc)
    node=$(_anland_gpu_render_node)
    driver=$(_anland_gpu_render_driver)
    icd=$(_anland_gpu_kbase_icd)

    printf 'profile:      %s\n' "$profile"
    printf 'soc:          %s\n' "${soc:-unknown}"
    printf 'kgsl node:    %s\n' "$([[ -e $(_anland_gpu_path /dev/kgsl-3d0) ]] && echo present || echo absent)"
    printf 'mali node:    %s\n' "$([[ -e $(_anland_gpu_path /dev/mali0) ]] && echo present || echo absent)"
    printf 'render node:  %s\n' "${node:-absent}"
    printf 'drm driver:   %s\n' "${driver:-unknown}"
    printf 'panvk icd:    %s\n' "${icd:-absent}"
    case $profile in
    mali-kbase)
        printf 'gl stack:     zink -> panvk (kbase, /dev/mali0)\n'
        printf 'limitations:  no DRM render node; Xwayland glamor falls back to llvmpipe;\n'
        printf '              KWin < 6.8 cannot composite without a DRM device\n'
        ;;
    adreno-kgsl)
        printf 'gl stack:     freedreno (kgsl)\n'
        ;;
    mali-panthor)
        printf 'gl stack:     panfrost (panthor DRM)\n'
        ;;
    software)
        printf 'gl stack:     llvmpipe\n'
        ;;
    esac
}

# anland_gpu_check — exit non-zero when the detected stack cannot work.
anland_gpu_check() {
    local profile root
    profile=$(anland_gpu_detect)
    root=$(_anland_gpu_root)
    case $profile in
    adreno-kgsl)
        [[ -e ${root}/dev/kgsl-3d0 ]] || {
            _anland_gpu_log 'adreno-kgsl detected but /dev/kgsl-3d0 is missing'
            return 1
        }
        ;;
    mali-kbase)
        [[ -e ${root}/dev/mali0 ]] || {
            _anland_gpu_log 'mali-kbase detected but /dev/mali0 is missing'
            return 1
        }
        ;;
    esac
    return 0
}
