"""Smoke test the unmodified CI APK on a fresh, English-language emulator."""
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

if not os.environ.get('ANDROID_SERIAL', '').startswith('emulator-'):
    sys.exit('Select a fresh emulator with ANDROID_SERIAL')
out = Path('ui')
out.mkdir(exist_ok=True)


def adb(*args, timeout=30):
    return subprocess.check_output(['adb', *args], timeout=timeout)


def screen(name, label):
    for _ in range(6):
        time.sleep(1)
        try:
            adb('shell', 'rm', '-f', '/sdcard/awl.xml')
            adb('shell', 'uiautomator', 'dump', '/sdcard/awl.xml')
            data = adb('exec-out', 'cat', '/sdcard/awl.xml')
            nodes = list(ET.fromstring(data).iter('node'))
        except (subprocess.SubprocessError, ET.ParseError):
            continue
        (out / (name + '.xml')).write_bytes(data)
        (out / (name + '.png')).write_bytes(adb('exec-out', 'screencap', '-p'))
        own = [n for n in nodes if n.get('package') == 'com.anlandnext']
        if any(label.lower() in n.get('text', '').lower() for n in own):
            print('PASS', name, flush=True)
            return own
    raise RuntimeError('Missing ' + label)


def tap(nodes, label):
    for node in nodes:
        if node.get('text', '').lower() == label.lower() and node.get('clickable') == 'true':
            x, y, r, b = map(int, re.findall(r'\d+', node.get('bounds')))
            adb('shell', 'input', 'tap', str((x + r) // 2), str((y + b) // 2))
            return
    raise RuntimeError('Cannot tap ' + label)


adb('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
adb('shell', 'wm', 'dismiss-keyguard')
print('ABIs:', adb('shell', 'getprop', 'ro.product.cpu.abilist').decode())
print(adb('install', sys.argv[1], timeout=90).decode())
print(adb('shell', 'am', 'start', '-W', '-n', 'com.anlandnext/.MainActivity').decode())
tap(screen('home', 'Window Settings'), 'Window Settings')
settings = screen('settings', 'Sync images')
for label in ('Sync images', 'Keep playing'):
    if not any(n.get('text', '').startswith(label) and n.get('checkable') == 'true'
               and n.get('checked') == 'false' for n in settings):
        raise RuntimeError('Missing or enabled by default: ' + label)
tap(settings, 'Activity plugins')
plugins = screen('plugins', 'Built in')
for plugin_id in ('touchpad', 'shortcut-keys'):
    if not any(n.get('text', '').startswith(plugin_id + ' · Built in') for n in plugins):
        raise RuntimeError('Missing bundled plugin: ' + plugin_id)
switches = [n for n in plugins if n.get('class') == 'android.widget.Switch']
if len(switches) != 2 or any(n.get('checked') != 'false' for n in switches):
    raise RuntimeError('Expected two inactive autostart switches')
print('PASS launcher, opt-in defaults and both bundled plugins')
