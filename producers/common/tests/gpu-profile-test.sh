#!/bin/bash
# shellcheck disable=SC2030,SC2031
#
# gpu-profile-test.sh — unit tests for producers/common/startup/gpu-profile.sh
#
# Runs entirely against a mock root (ANLAND_GPU_ROOT), so it needs no GPU and
# no container. Each case runs in its own subshell to keep the exported
# environment isolated.
#
# Usage: ./gpu-profile-test.sh [-v]
set -uo pipefail

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
PROFILE_SH=$HERE/../startup/gpu-profile.sh
VERBOSE=${1:-}
PASS=0
FAIL=0
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

ok() {
    PASS=$((PASS + 1))
    [[ $VERBOSE == -v ]] && printf 'ok   %s\n' "$1"
    return 0
}

fail() {
    FAIL=$((FAIL + 1))
    printf 'FAIL %s\n' "$1" >&2
    return 0
}

# assert_eq <name> <expected> <actual>
assert_eq() {
    if [[ $2 == "$3" ]]; then ok "$1"; else fail "$1 (expected '$2', got '$3')"; fi
}

# assert_empty <name> <value>
assert_empty() {
    if [[ -z $2 ]]; then ok "$1"; else fail "$1 (expected empty, got '$2')"; fi
}

# assert_nonempty <name> <value>
assert_nonempty() {
    if [[ -n $2 ]]; then ok "$1"; else fail "$1 (expected non-empty)"; fi
}

new_root() {
    local root
    root=$TMP/$1
    mkdir -p "$root"
    printf '%s\n' "$root"
}

# Every case starts from a clean environment: the launcher may have exported
# kgsl values already, and detection must not depend on them.
case_env() {
    unset ANLAND_GPU_PROFILE ANLAND_GPU_KEEP_ENV ANLAND_ALLOW_NO_DRM
    unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER TURNIP_KMD FD_FORCE_KGSL
    unset PANVK_KBASE_DEVICE PAN_KMOD_RESTRICT_TO_BACKENDS PANVK_KBASE_WSI_NATIVE
    unset PANVK_KBASE_DRI3 VK_ICD_FILENAMES LIBGL_ALWAYS_SOFTWARE
    unset ANLAND_DRM_DEVICE XWAYLAND_GBM_DEVICE KWIN_RENDER_NODES
    unset WLR_RENDERER_ALLOW_SOFTWARE
    export ANLAND_GPU_QUIET=1
}

run_detect() {
    # shellcheck source=/dev/null
    . "$PROFILE_SH"
    anland_gpu_detect
}

# --- 1. nothing present -> software -------------------------------------
root=$(new_root empty)
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root
    run_detect
)
assert_eq 'empty root detects software' software "$out"

# --- 2. kgsl node -> adreno-kgsl, freedreno env -------------------------
root=$(new_root kgsl)
mkdir -p "$root/dev" "$root/dev/dri" "$root/sys/class/drm/renderD128/device"
: >"$root/dev/kgsl-3d0"
: >"$root/dev/dri/renderD128"
printf 'DRIVER=msm\n' >"$root/sys/class/drm/renderD128/device/uevent"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root
    # shellcheck source=/dev/null
    . "$PROFILE_SH"
    anland_gpu_apply >/dev/null
    printf '%s\n' "$ANLAND_GPU_PROFILE"
    printf '%s\n' "${MESA_LOADER_DRIVER_OVERRIDE:-}" "${GALLIUM_DRIVER:-}" "${FD_FORCE_KGSL:-}"
    printf '%s\n' "${ANLAND_DRM_DEVICE:-}"
    printf '%s\n' "${ANLAND_ALLOW_NO_DRM:-unset}"
)
assert_eq 'kgsl: profile' adreno-kgsl "$(sed -n 1p <<<"$out")"
assert_eq 'kgsl: MESA_LOADER_DRIVER_OVERRIDE' kgsl "$(sed -n 2p <<<"$out")"
assert_eq 'kgsl: GALLIUM_DRIVER' freedreno "$(sed -n 3p <<<"$out")"
assert_eq 'kgsl: FD_FORCE_KGSL' 1 "$(sed -n 4p <<<"$out")"
assert_eq 'kgsl: ANLAND_DRM_DEVICE' /dev/dri/renderD128 "$(sed -n 5p <<<"$out")"
assert_eq 'kgsl: no ANLAND_ALLOW_NO_DRM' unset "$(sed -n 6p <<<"$out")"

# --- 3. mali0 -> mali-kbase, zink + panvk env ---------------------------
root=$(new_root mali)
mkdir -p "$root/dev" "$root/usr/share/vulkan/icd.d"
: >"$root/dev/mali0"
: >"$root/usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root
    # shellcheck source=/dev/null
    . "$PROFILE_SH"
    anland_gpu_apply >/dev/null
    printf '%s\n' "$ANLAND_GPU_PROFILE"
    printf '%s\n' "${MESA_LOADER_DRIVER_OVERRIDE:-}" "${GALLIUM_DRIVER:-}" \
        "${PANVK_KBASE_DEVICE:-}" "${PAN_KMOD_RESTRICT_TO_BACKENDS:-}" \
        "${PANVK_KBASE_WSI_NATIVE:-}" "${PANVK_KBASE_DRI3:-}" "${VK_ICD_FILENAMES:-}" \
        "${ANLAND_ALLOW_NO_DRM:-}" "${ANLAND_DRM_DEVICE:-unset}" "${KWIN_RENDER_NODES:-unset}"
)
assert_eq 'mali: profile' mali-kbase "$(sed -n 1p <<<"$out")"
assert_eq 'mali: MESA_LOADER_DRIVER_OVERRIDE' zink "$(sed -n 2p <<<"$out")"
assert_eq 'mali: GALLIUM_DRIVER' zink "$(sed -n 3p <<<"$out")"
assert_eq 'mali: PANVK_KBASE_DEVICE' /dev/mali0 "$(sed -n 4p <<<"$out")"
assert_eq 'mali: PAN_KMOD_RESTRICT_TO_BACKENDS' kbase "$(sed -n 5p <<<"$out")"
assert_eq 'mali: PANVK_KBASE_WSI_NATIVE' 1 "$(sed -n 6p <<<"$out")"
assert_eq 'mali: PANVK_KBASE_DRI3' raw "$(sed -n 7p <<<"$out")"
assert_eq 'mali: ICD path' /usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json "$(sed -n 8p <<<"$out")"
assert_eq 'mali: ANLAND_ALLOW_NO_DRM' 1 "$(sed -n 9p <<<"$out")"
assert_eq 'mali: no ANLAND_DRM_DEVICE' unset "$(sed -n 10p <<<"$out")"
assert_eq 'mali: no KWIN_RENDER_NODES' unset "$(sed -n 11p <<<"$out")"

# --- 4. panthor render node -> mali-panthor -----------------------------
root=$(new_root panthor)
mkdir -p "$root/dev/dri" "$root/sys/class/drm/renderD128/device"
: >"$root/dev/dri/renderD128"
printf 'DRIVER=panthor\n' >"$root/sys/class/drm/renderD128/device/uevent"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root
    # shellcheck source=/dev/null
    . "$PROFILE_SH"
    anland_gpu_apply >/dev/null
    printf '%s\n' "$ANLAND_GPU_PROFILE"
    printf '%s\n' "${MESA_LOADER_DRIVER_OVERRIDE:-}" "${GALLIUM_DRIVER:-}" "${ANLAND_DRM_DEVICE:-}"
)
assert_eq 'panthor: profile' mali-panthor "$(sed -n 1p <<<"$out")"
assert_eq 'panthor: MESA_LOADER_DRIVER_OVERRIDE' panfrost "$(sed -n 2p <<<"$out")"
assert_eq 'panthor: GALLIUM_DRIVER' panfrost "$(sed -n 3p <<<"$out")"
assert_eq 'panthor: ANLAND_DRM_DEVICE' /dev/dri/renderD128 "$(sed -n 4p <<<"$out")"

# --- 5. SoC identity without nodes: mediatek -> mali-kbase --------------
root=$(new_root mtk)
mkdir -p "$root/proc/device-tree"
printf 'mediatek,mt6991\0' >"$root/proc/device-tree/compatible"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root
    run_detect
)
assert_eq 'mediatek DT without node detects mali-kbase' mali-kbase "$out"

# --- 6. SoC identity without nodes: qcom -> adreno-kgsl -----------------
root=$(new_root qcom)
mkdir -p "$root/proc/device-tree"
printf 'qcom,sm8750\0' >"$root/proc/device-tree/compatible"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root
    run_detect
)
assert_eq 'qcom DT without node detects adreno-kgsl' adreno-kgsl "$out"

# --- 7. invalid override is ignored, detection continues ----------------
root=$(new_root invalid)
mkdir -p "$root/dev"
: >"$root/dev/mali0"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root ANLAND_GPU_PROFILE=powervr
    run_detect
)
assert_eq 'invalid profile override falls through' mali-kbase "$out"

# --- 8. explicit override wins over detection ---------------------------
root=$(new_root pinned)
mkdir -p "$root/dev"
: >"$root/dev/mali0"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root ANLAND_GPU_PROFILE=software
    run_detect
)
assert_eq 'explicit profile override wins' software "$out"

# --- 9. KEEP_ENV preserves the caller's Mesa environment ----------------
root=$(new_root keep)
mkdir -p "$root/dev"
: >"$root/dev/mali0"
out=$(
    case_env
    export ANLAND_GPU_ROOT=$root ANLAND_GPU_KEEP_ENV=1
    export MESA_LOADER_DRIVER_OVERRIDE=kgsl GALLIUM_DRIVER=freedreno
    # shellcheck source=/dev/null
    . "$PROFILE_SH"
    anland_gpu_apply >/dev/null
    printf '%s %s\n' "${MESA_LOADER_DRIVER_OVERRIDE:-}" "${GALLIUM_DRIVER:-}"
)
assert_eq 'KEEP_ENV keeps caller values' 'kgsl freedreno' "$out"

# --- 10. check fails when the profile node is missing -------------------
root=$(new_root missing)
mkdir -p "$root/proc/device-tree"
printf 'mediatek,mt6991\0' >"$root/proc/device-tree/compatible"
if (
    case_env
    export ANLAND_GPU_ROOT=$root
    # shellcheck source=/dev/null
    . "$PROFILE_SH"
    anland_gpu_check
); then
    fail 'check rejects mali-kbase without /dev/mali0'
else
    ok 'check rejects mali-kbase without /dev/mali0'
fi

# --- 11. report contains the profile and limitation notes --------------
root=$(new_root report)
mkdir -p "$root/dev"
: >"$root/dev/mali0"
report=$(
    case_env
    export ANLAND_GPU_ROOT=$root
    # shellcheck source=/dev/null
    . "$PROFILE_SH"
    anland_gpu_report
)
case $report in
*'profile:      mali-kbase'*) ok 'report prints mali-kbase profile' ;;
*) fail 'report prints mali-kbase profile' ;;
esac
case $report in
*'zink -> panvk'*) ok 'report documents the zink/panvk stack' ;;
*) fail 'report documents the zink/panvk stack' ;;
esac

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
[[ $FAIL -eq 0 ]]
