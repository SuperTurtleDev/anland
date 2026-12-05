#!/usr/bin/env python3
"""Run after installing the current APK, daemon and module SELinux rules.
Uses the connected rooted device and briefly presses HOME for the pause test.
"""
import pathlib
import subprocess
import time

logs = pathlib.Path('build/logs')
logs.mkdir(parents=True, exist_ok=True)


def run(fmt, camera=0, ending='destroy'):
    path = logs / f'camera-shm-{fmt}-{camera}-{ending}.log'
    with path.open('w') as output:
        command = ('XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 '
                   f'/data/local/tmp/awlcamtest {fmt} {camera} 2 {ending}')
        proc = subprocess.Popen(['adb', 'shell', 'su', '-c', command],
                                stdout=output, stderr=subprocess.STDOUT)
        try:
            if ending == 'external':
                deadline = time.monotonic() + 20
                while 'WAIT_EXTERNAL' not in path.read_text():
                    assert proc.poll() is None and time.monotonic() < deadline, path.read_text()
                    time.sleep(.1)
                subprocess.run(['adb', 'shell', 'su', '-c', 'input keyevent KEYCODE_HOME'], check=True)
            assert proc.wait(timeout=30) == 0, path.read_text()
            assert path.read_text().endswith('PASS\n'), path.read_text()
            print(f'PASS {fmt} camera={camera} {ending}', flush=True)
        finally:
            if proc.poll() is None:
                proc.terminate()
                subprocess.run(['adb', 'shell', 'su', '-c', 'killall awlcamtest'], check=False)


if __name__ == '__main__':
    subprocess.run(['adb', 'push', 'build/libawlcamtest.so', '/data/local/tmp/awlcamtest'], check=True)
    subprocess.run(['adb', 'shell', 'su', '-c', 'chmod 755 /data/local/tmp/awlcamtest'], check=True)
    for fmt, camera, ending in [('i420', 0, 'destroy'), ('nv12', 0, 'destroy'),
                               ('i420', 1, 'destroy'), ('nv12', 1, 'destroy'),
                               ('i420', 0, 'service'), ('nv12', 0, 'cancel'),
                               ('i420', 0, 'external')]:
        run(fmt, camera, ending)
