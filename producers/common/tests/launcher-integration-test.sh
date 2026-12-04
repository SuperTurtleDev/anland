#!/bin/bash
# shellcheck disable=SC2030,SC2031
#
# launcher-integration-test.sh — checks that every producer launcher routes its
# GPU environment through gpu-profile.sh instead of hardcoding the Adreno/kgsl
# stack, and that the injected block actually exports the Mali environment.
#
# Usage: ./launcher-integration-test.sh [-v]
set -uo pipefail

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(cd -- "$HERE/../../.." && pwd)
PROFILE_SH=$HERE/../startup/gpu-profile.sh
VERBOSE=${1:-}
PASS=0
FAIL=0
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

ok() { PASS=$((PASS + 1)); [[ $VERBOSE == -v ]] && printf 'ok   %s\n' "$1"; return 0; }
fail() { FAIL=$((FAIL + 1)); printf 'FAIL %s\n' "$1" >&2; return 0; }

LAUNCHERS=(
    producers/common/startup/kde-fedora.sh
    producers/common/startup/gnome-deb.sh
    producers/common/startup/niri.sh
    producers/common/startup/mango-deb.sh
    producers/common/startup/mango-arch-fedora.sh
    producers/common/startup/hyprland-fedora.sh
    producers/common/startup/denial.sh
    producers/kde/Arch_v5/startup.sh
    producers/gnome/Arch_v5/startup.sh
    producers/niri/Arch_v5/startup.sh
    producers/hyprland/Arch_v5/startup.sh
    producers/hyprland/Debian13_v5/startup.sh
    producers/hyprland/Ubuntu2604_v5/startup.sh
    producers/denial/Ubuntu2604_v5/startup.sh
    producers/gamescope/ArmadaOS_v5/startup.sh
    producers/kde/Debian13_v5/startup.sh
    producers/kde/ubuntu2604_v5/startup.sh
    producers/gnome/Fedora43_v5/startup.sh
    producers/gnome/Fedora44_v5/startup.sh
)

for rel in "${LAUNCHERS[@]}"; do
    f=$ROOT/$rel
    if [[ ! -f $f ]]; then
        fail "$rel: missing"
        continue
    fi
    if grep -q 'anland_gpu_apply' "$f" && grep -q 'gpu-profile.sh' "$f"; then
        ok "$rel: routes through gpu-profile.sh"
    else
        fail "$rel: does not source gpu-profile.sh"
    fi
    # The only permitted kgsl literal is the documented fallback branch.
    if grep -q 'MESA_LOADER_DRIVER_OVERRIDE=kgsl' "$f"; then
        if grep -q "gpu-profile.sh not found" "$f"; then
            ok "$rel: kgsl literal confined to the fallback branch"
        else
            fail "$rel: hardcodes kgsl without a fallback guard"
        fi
    else
        ok "$rel: no hardcoded kgsl"
    fi
done

# Execute the injected block of one launcher against a mock Mali root and
# assert that it really exports the kbase/Zink environment.
block=$(sed -n '/^# GPU stack: Adreno/,/^fi$/p' "$ROOT/producers/kde/Arch_v5/startup.sh")
if [[ -z $block ]]; then
    fail 'could not extract the injected GPU block from kde/Arch_v5/startup.sh'
else
    ok 'extracted the injected GPU block'
fi

mock=$TMP/mali
mkdir -p "$mock/dev"
: >"$mock/dev/mali0"
out=$(
    unset ANLAND_GPU_PROFILE ANLAND_GPU_KEEP_ENV MESA_LOADER_DRIVER_OVERRIDE
    unset GALLIUM_DRIVER PANVK_KBASE_DEVICE ANLAND_DRM_DEVICE
    export ANLAND_GPU_ROOT=$mock ANLAND_GPU_LIB=$PROFILE_SH ANLAND_GPU_QUIET=1
    # shellcheck disable=SC2086
    eval "$block" >/dev/null
    printf '%s %s %s %s\n' \
        "$ANLAND_GPU_PROFILE" "$MESA_LOADER_DRIVER_OVERRIDE" \
        "$GALLIUM_DRIVER" "${ANLAND_DRM_DEVICE:-unset}"
)
if [[ $out == 'mali-kbase zink zink unset' ]]; then
    ok 'injected block exports the Mali kbase environment'
else
    fail "injected block exports the Mali kbase environment (got '$out')"
fi

# The block must not abort under `set -euo pipefail` when the profile is Mali.
if (
    unset ANLAND_GPU_PROFILE MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER
    export ANLAND_GPU_ROOT=$mock ANLAND_GPU_LIB=$PROFILE_SH ANLAND_GPU_QUIET=1
    set -euo pipefail
    # shellcheck disable=SC2086
    eval "$block" >/dev/null
); then
    ok 'injected block survives set -euo pipefail'
else
    fail 'injected block survives set -euo pipefail'
fi

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
[[ $FAIL -eq 0 ]]
