#!/usr/bin/env python3
"""Requires the three standalone .awlplug packages imported and touchpad mode enabled.

Build touchpad, probe-first and probe-second independently with their Gradle
Wrappers and -PawlPluginSdk=...aar. Install the host APK/daemon first.
"""
import pathlib
import re
import shlex
import subprocess
import time
from awl_feature_device import root, wait_text

logs = pathlib.Path('build/logs')
logs.mkdir(parents=True, exist_ok=True)
subprocess.run(['adb', 'push', 'build/libawlactivitytest.so', '/data/local/tmp/awlactivitytest'], check=True)
root('chmod 755 /data/local/tmp/awlactivitytest')


def touch_until(proc, path, marker, *args):
    """Injects `input args` until the test reports `marker`: MIUI drops a touch that lands while its launcher is still animating."""
    for _ in range(5):
        root('input ' + ' '.join(args), stdout=subprocess.DEVNULL)
        deadline = time.monotonic() + 3
        while marker not in path.read_text():
            assert proc.poll() is None, path.read_text()
            if time.monotonic() >= deadline:
                break
            time.sleep(.1)
        else:
            return
    raise AssertionError(f'{marker} missing after repeated input {args}: {path.read_text()}')


path = logs / 'plugins-device.log'
command = ('XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 '
           '/data/local/tmp/awlactivitytest plugins')
with path.open('w') as output:
    proc = subprocess.Popen(['adb', 'shell', 'su -c ' + shlex.quote(command)],
                            stdout=output, stderr=subprocess.STDOUT)
    try:
        wait_text(proc, path, 'PLUGIN_CONTROLS_READY')
        time.sleep(1.5)  # the host Activity has only just opened: let it settle before the first touch
        # Inside both buttons and a non-consuming control above them. Coordinates
        # are physical pixels; the host Activity is fullscreen on the test device.
        touch_until(proc, path, 'PLUGIN_KEYS_READY', 'tap', '130', '210')
        root('input keyevent KEYCODE_A', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_CONSUME_READY')
        root('input keyevent KEYCODE_X', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_CONTROLS_REMOVED')
        touch_until(proc, path, 'PLUGIN_TOUCHPAD_READY', 'tap', '130', '210')
        root('input swipe 450 800 750 950 400', stdout=subprocess.DEVNULL)
        root('input tap 600 900', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_TOUCHPAD_REMOVED')
        root('input tap 600 900', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_PAUSE_READY')
        window = re.search(r'PLUGIN_PAUSE_READY (\d+)', path.read_text()).group(1)
        root('input keyevent KEYCODE_HOME', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_RESUME_READY')
        root('am start -n com.anlandnext/com.anlandnext.awl.AwlWindowActivity '
             f'-d anland://win/{window} --el id {window} -f 0x10080000', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_RESUMED_DIRECT')
        # The Activity has just been reopened, so its opening animation may swallow the first touch.
        for _ in range(5):
            root('input tap 600 900', stdout=subprocess.DEVNULL)
            try:
                code = proc.wait(timeout=3)
                break
            except subprocess.TimeoutExpired:
                pass
        assert code == 0, path.read_text()
        assert 'PASS plugin packages' in path.read_text(), path.read_text()
        print(path.read_text())
    finally:
        if proc.poll() is None:
            proc.terminate()
            root('killall awlactivitytest', stdout=subprocess.DEVNULL)
