#!/usr/bin/env python3
"""Requires the three standalone .awlplug packages imported and touchpad mode enabled.

Build touchpad, probe-first and probe-second independently with their Gradle
Wrappers and -PawlPluginSdk=...aar. Install the host APK/daemon first.
"""
import pathlib
import re
import shlex
import subprocess
from awl_feature_device import root, wait_text

logs = pathlib.Path('build/logs')
logs.mkdir(parents=True, exist_ok=True)
subprocess.run(['adb', 'push', 'build/libawlactivitytest.so', '/data/local/tmp/awlactivitytest'], check=True)
root('chmod 755 /data/local/tmp/awlactivitytest')
path = logs / 'plugins-device.log'
command = ('XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 '
           '/data/local/tmp/awlactivitytest plugins')
with path.open('w') as output:
    proc = subprocess.Popen(['adb', 'shell', 'su -c ' + shlex.quote(command)],
                            stdout=output, stderr=subprocess.STDOUT)
    try:
        wait_text(proc, path, 'PLUGIN_CONTROLS_READY')
        # Inside both buttons and a non-consuming control above them. Coordinates
        # are physical pixels; the host Activity is fullscreen on the test device.
        root('input tap 130 210', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_KEYS_READY')
        root('input keyevent KEYCODE_A', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_CONSUME_READY')
        root('input keyevent KEYCODE_X', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_CONTROLS_REMOVED')
        root('input tap 130 210', stdout=subprocess.DEVNULL)
        wait_text(proc, path, 'PLUGIN_TOUCHPAD_READY')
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
        root('input tap 600 900', stdout=subprocess.DEVNULL)
        assert proc.wait(timeout=25) == 0, path.read_text()
        assert 'PASS plugin packages' in path.read_text(), path.read_text()
        print(path.read_text())
    finally:
        if proc.poll() is None:
            proc.terminate()
            root('killall awlactivitytest', stdout=subprocess.DEVNULL)
