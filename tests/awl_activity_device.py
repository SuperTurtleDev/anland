#!/usr/bin/env python3
"""Bionic Activity protocol tests against the installed daemon and APK."""
import pathlib
import re
import shlex
import subprocess
from awl_feature_device import root, wait_text

logs = pathlib.Path('build/logs')
logs.mkdir(parents=True, exist_ok=True)


def run(mode):
    path = logs / f'activity-{mode}.log'
    command = ('XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 '
               f'/data/local/tmp/awlactivitytest {mode}')
    with path.open('w') as output:
        proc = subprocess.Popen(['adb', 'shell', 'su -c ' + shlex.quote(command)],
                                stdout=output, stderr=subprocess.STDOUT)
        try:
            if mode == 'external':
                wait_text(proc, path, 'WAIT_EXTERNAL')
                window = re.search(r'WAIT_EXTERNAL (\d+)', path.read_text()).group(1)
                root('input keyevent KEYCODE_HOME', stdout=subprocess.DEVNULL)
                wait_text(proc, path, 'WAIT_RESUME')
                root('am start -n com.anlandnext/com.anlandnext.awl.AwlWindowActivity '
                     f'-d anland://win/{window} --el id {window} -f 0x10080000',
                     stdout=subprocess.DEVNULL)
            assert proc.wait(timeout=60) == 0, path.read_text()
            assert 'PASS' in path.read_text(), path.read_text()
            print('PASS', mode, flush=True)
        finally:
            if proc.poll() is None:
                proc.terminate()
                root('killall awlactivitytest', stdout=subprocess.DEVNULL)


if __name__ == '__main__':
    subprocess.run(['adb', 'push', 'build/libawlactivitytest.so', '/data/local/tmp/awlactivitytest'], check=True)
    root('chmod 755 /data/local/tmp/awlactivitytest')
    for mode in ('normal', 'external'):
        run(mode)
