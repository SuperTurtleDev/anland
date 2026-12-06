#!/usr/bin/env python3
"""Use the installed APK/daemon. External test presses HOME and restores its root."""
import pathlib
import re
import shlex
import subprocess
import time

logs = pathlib.Path('build/logs')
logs.mkdir(parents=True, exist_ok=True)


def root(command, **kwargs):
    return subprocess.run(['adb', 'shell', 'su -c ' + shlex.quote(command)], check=True, **kwargs)


def wait_text(proc, path, marker, seconds=20):
    deadline = time.monotonic() + seconds
    while marker not in path.read_text():
        assert proc.poll() is None and time.monotonic() < deadline, path.read_text()
        time.sleep(.1)


def run(mode):
    path = logs / f'feature-{mode}.log'
    command = ('XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 '
               f'/data/local/tmp/awlfeaturetest {mode}')
    with path.open('w') as output:
        proc = subprocess.Popen(['adb', 'shell', 'su -c ' + shlex.quote(command)],
                                stdout=output, stderr=subprocess.STDOUT)
        try:
            if mode == 'external':
                wait_text(proc, path, 'WAIT_EXTERNAL')
                activities = root('dumpsys activity activities', capture_output=True, text=True).stdout
                ids = re.findall(r'anland://win/(\d+)', activities)
                assert ids, 'Cannot find the test Activity root URI'
                window = ids[0]
                root('input keyevent KEYCODE_HOME', stdout=subprocess.DEVNULL)
                wait_text(proc, path, 'WAIT_RESUME')
                root('am start -n com.anlandnext/com.anlandnext.awl.AwlWindowActivity '
                     f'-d anland://win/{window} --el id {window} -f 0x10080000',
                     stdout=subprocess.DEVNULL)
            elif mode == 'normal':
                deadline = time.monotonic() + 20
                while not re.search(r'^result \d+ awl:toast:show 0$', path.read_text(), re.M):
                    assert proc.poll() is None and time.monotonic() < deadline, path.read_text()
                    time.sleep(.1)
                time.sleep(.6)  # Let the Activity/Toast transition reach the screen.
                with (logs / 'feature-toast.png').open('wb') as screenshot:
                    subprocess.run(['adb', 'exec-out', 'screencap', '-p'], stdout=screenshot, check=True)
            assert proc.wait(timeout=40) == 0, path.read_text()
            assert 'PASS' in path.read_text(), path.read_text()
            print('PASS', mode, flush=True)
        finally:
            if proc.poll() is None:
                proc.terminate()
                root('killall awlfeaturetest', stdout=subprocess.DEVNULL)


if __name__ == '__main__':
    subprocess.run(['adb', 'push', 'build/libawlfeaturetest.so', '/data/local/tmp/awlfeaturetest'], check=True)
    root('chmod 755 /data/local/tmp/awlfeaturetest')
    for mode in ('normal', 'invalid-root', 'external'):
        run(mode)
