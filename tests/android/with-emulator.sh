#!/usr/bin/env bash
# Run COMMAND [ARG ...] against a fresh Google APIs x86_64 image on a Linux CI host.
set -euo pipefail
if (( $# < 2 )) || [[ ! $1 =~ ^[0-9]+$ ]]; then
    echo "Usage: $0 API COMMAND [ARG ...]" >&2
    exit 2
fi
api=$1
shift
sdk=${ANDROID_HOME:?set ANDROID_HOME}
export PATH="$sdk/platform-tools:$PATH"
export ANDROID_SERIAL=emulator-5554
emulator="$sdk/emulator/emulator"
image="system-images;android-$api;google_apis;x86_64"
name="awl-$api"

# Keep the AVD index and its data together even if the SDK tools and the
# emulator disagree on the default user directory.
work=$(mktemp -d "${RUNNER_TEMP:-/tmp}/awl-emulator.XXXXXXXX")
export ANDROID_USER_HOME="$work/.android"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
pid=
cleanup() {
    status=$?
    set +e
    if [[ -n "$pid" ]]; then
        if (( status != 0 )); then
            tail -n 150 "$work/emulator.log" >&2
            if kill -0 "$pid" 2>/dev/null; then
                timeout 10 adb logcat -d -t 200 >&2
            fi
        fi
        if kill -0 "$pid" 2>/dev/null; then
            kill "$pid"
            timeout 10 tail --pid="$pid" -f /dev/null || kill -KILL "$pid" 2>/dev/null
        fi
        wait "$pid" 2>/dev/null
    fi
    rm -rf "$work"
    exit "$status"
}
trap cleanup EXIT
mkdir -p "$ANDROID_AVD_HOME"
"$sdk/cmdline-tools/latest/bin/avdmanager" create avd -n "$name" -d pixel_5 \
    -k "$image" -p "$ANDROID_AVD_HOME/$name.avd" <<< no
if [[ ! -s "$ANDROID_AVD_HOME/$name.ini" || ! -s "$ANDROID_AVD_HOME/$name.avd/config.ini" ]] ||
    ! "$emulator" -list-avds | grep -Fx "$name"; then
    echo "Cannot find $name in $ANDROID_AVD_HOME" >&2
    find "$work" -name '*.ini' >&2
    exit 1
fi

adb start-server
devices=$(adb devices)
if grep -q "^$ANDROID_SERIAL[[:space:]]" <<< "$devices"; then
    echo "$ANDROID_SERIAL is already in use" >&2
    exit 1
fi
"$emulator" -avd "$name" -port 5554 -no-window -no-audio -no-boot-anim -no-snapshot \
    -accel on -gpu swiftshader -cores 2 -memory 2048 > "$work/emulator.log" 2>&1 &
pid=$!
# adb can be offline during boot. Poll the process too so an emulator crash
# is reported immediately instead of timing out in adb wait-for-device.
deadline=$((SECONDS + 480))
while (( SECONDS < deadline )); do
    if ! kill -0 "$pid" 2>/dev/null; then
        echo 'Emulator exited during boot' >&2
        exit 1
    fi
    if timeout 5 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' | grep -Fxq 1; then
        "$@"
        exit 0
    fi
    sleep 2
done
echo 'Emulator boot timed out' >&2
exit 1
