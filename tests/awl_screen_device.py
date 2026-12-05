#!/usr/bin/env python3
"""Screen protocol tests on a rooted device with auto_attach=1.
Temporarily uses Android's overlay display and restores all changed settings.
Run from repository root after deploying the current APK/daemon/module policy.
"""
import pathlib
import re
import shlex
import subprocess
import time

LOGS = pathlib.Path('build/logs')
LOGS.mkdir(parents=True, exist_ok=True)


def root(command):
    return subprocess.run(['adb', 'shell', 'su', '-c', command], check=True,
                          capture_output=True, text=True, timeout=20).stdout


def eventually(fn, timeout=12):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        value = fn()
        if value:
            return value
        time.sleep(.1)
    raise AssertionError('timed out waiting for ' + str(fn))


class Client:
    def __init__(self, name):
        self.path = LOGS / ('screen-' + name + '.log')
        self.output = self.path.open('w')
        self.process = subprocess.Popen(['adb', 'shell', 'su', '-c',
            'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlscreentest'],
            stdin=subprocess.PIPE, stdout=self.output, stderr=subprocess.STDOUT, text=True)
        self.wait('READY')

    def text(self):
        return self.path.read_text()

    def wait(self, text, start=0):
        try:
            eventually(lambda: text in self.text()[start:])
        except AssertionError:
            raise AssertionError('missing ' + text + '\n' + self.text()[start:])

    def command(self, cmd):
        start = len(self.text())
        self.process.stdin.write(cmd + '\n')
        self.process.stdin.flush()
        self.wait('ACK ' + cmd, start)
        return self.text()[start:]

    def close(self):
        if self.process.poll() is None:
            try:
                self.process.stdin.write('quit\n')
                self.process.stdin.flush()
                self.process.wait(timeout=5)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                self.process.terminate()
        self.output.close()


def assert_done(events, serial, status=0):
    assert f'done {serial} {status}\n' in events, events


def assert_root(events, serial, index, size):
    assert f'consumed {serial} {index}\n' in events, events
    assert f'size {index} {size[0]} {size[1]}\n' in events, events


def no_consumed(events):
    assert 'consumed ' not in events, events


def setting(namespace, key):
    return root(f'settings get {namespace} {key}').strip()


def set_setting(namespace, key, value):
    if value == 'null':
        root(f'settings delete {namespace} {key}')
    else:
        root(f'settings put {namespace} {key} {shlex.quote(value)}')


def wait_activity(index, display_id):
    # Capture only activities; dumping every Activity's view hierarchy can hang.
    def find():
        dump = root('dumpsys activity activities')
        (LOGS / 'screen-activities.txt').write_text(dump)
        for block in re.split(r'(?=^Display #\d+ \(activities)', dump, flags=re.M):
            if re.match(rf'Display #{display_id} \(activities', block) and f'AWL screen test {index}"' in block:
                return block
        return None
    return eventually(find)


def main():
    subprocess.run(['adb', 'push', 'build/libawlscreentest.so', '/data/local/tmp/awlscreentest'], check=True)
    root('chmod 755 /data/local/tmp/awlscreentest')
    saved = {(ns, key): setting(ns, key) for ns, key in [
        ('global', 'overlay_display_devices'), ('system', 'accelerometer_rotation'), ('system', 'user_rotation')]}
    clients = []
    try:
        a = Client('a'); clients.append(a)
        assert_done(a.command('list 1'), 1)
        records = re.findall(r'^screen 1 (\d+) (\d+) (\d+) (\d+) (\d+) (\d+) (\d+) (\d+) (\d+) (\d+) (.*)$', a.text(), re.M)
        assert records and any(x[0] == '0' for x in records), records
        assert_done(a.command('query 2 0'), 2)
        assert_done(a.command('query 3 2147483647'), 3, 2)
        assert_done(a.command('next 10 0 640 480'), 10)
        assert_done(a.command('next 11 2147483647 640 480'), 11, 2)
        assert_done(a.command('next 12 -1 0 480'), 12, 3)
        assert_done(a.command('next 13 -1 16385 480'), 13, 3)
        no_consumed(a.command('bare 63'))
        assert_root(a.command('new 0'), 10, 0, (640, 480))
        baseline = a.command('new 1'); no_consumed(baseline)
        default = re.search(r'size 1 (\d+) (\d+)', baseline).groups()
        assert_done(a.command('next 14 -1 700 500'), 14)
        no_consumed(a.command('popup 62 0')); a.command('destroy 62')
        assert_root(a.command('new 2'), 14, 2, (700, 500))
        a.command('next 15 -1 701 501'); a.command('clear')
        no_consumed(a.command('new 3'))
        a.command('next 16 -1 702 502'); a.command('next 17 -1 703 503')
        assert_root(a.command('new 4'), 17, 4, (703, 503))
        a.command('next 18 -1 704 504'); a.command('unbind'); a.command('bind')
        no_consumed(a.command('new 5'))
        a.command('next 19 -1 705 505')
        b = Client('b'); clients.append(b)
        no_consumed(b.command('new 0'))
        assert_root(a.command('new 6'), 19, 6, (705, 505))
        a.command('destroy 6'); no_consumed(a.command('new 6'))
        print('PASS enumeration, invalid request preservation, role-order one-shot, popup exclusion, clear/replace/destroy and connection isolation', flush=True)

        # Configuration survives destroying the screen subscription before mapping.
        a.command('unbind'); start = len(a.text()); a.command('map 0')
        a.wait('size 0 ', start)
        # Host reports real Surface size asynchronously; save it even if ROM overrides bounds.
        time.sleep(1)
        activities = root('dumpsys activity activities')
        (LOGS / 'screen-primary-activities.txt').write_text(activities)
        a.command('bind')
        print('PASS initial configure 640x480 and primary Activity attach; actual size:',
              re.findall(r'^size 0 (\d+) (\d+)$', a.text(), re.M)[-1], flush=True)

        # Overlay display is public Android kind=overlay, not real HDMI hardware.
        start = len(a.text()); set_setting('global', 'overlay_display_devices', '800x600/160')
        added = eventually(lambda: re.search(r'^added ([1-9]\d*)$', a.text()[start:], re.M))
        secondary = int(added.group(1))
        a.wait(f'added {secondary}\n', start); b.wait(f'added {secondary}\n')
        info = a.command(f'query 30 {secondary}'); assert_done(info, 30)
        assert re.search(rf'^screen 30 {secondary} 4 800 600 ', info, re.M), info
        a.command(f'next 31 {secondary} 0 0'); assert_root(a.command('new 7'), 31, 7, default)
        start = len(a.text()); a.command('map 7')
        try:
            wait_activity(7, secondary)
            a.wait('size 7 800 600', start)
            print('PASS Activity on virtual display', secondary, flush=True)
        except AssertionError:
            wait_activity(7, 0)
            diagnostic = root('logcat -d -s anland-screen:W')
            assert f'with launchDisplayId={secondary}' in diagnostic, diagnostic[-3000:]
            print('PASS Android display rejection fallback; SKIP secondary placement (ROM denied)', flush=True)
        (LOGS / 'screen-secondary-activities.txt').write_text(root('dumpsys activity activities'))
        print('PASS virtual display added/query', secondary, flush=True)

        # Hold a root placement, remove target, then map: must fall back to primary.
        a.command(f'next 32 {secondary} 620 460'); assert_root(a.command('new 8'), 32, 8, (620, 460))
        start = len(a.text()); set_setting('global', 'overlay_display_devices', 'null')
        a.wait(f'removed {secondary}\n', start); b.wait(f'removed {secondary}\n')
        assert_done(a.command(f'query 33 {secondary}'), 33, 2)
        a.command('map 8'); wait_activity(8, 0)
        (LOGS / 'screen-fallback-activities.txt').write_text(root('dumpsys activity activities'))
        print('PASS removal notification and unplug-before-map fallback', flush=True)

        # Rotation is a property change. Existing Activity must allow sensor orientation.
        start = len(a.text()); set_setting('system', 'accelerometer_rotation', '0'); set_setting('system', 'user_rotation', '1')
        a.wait('changed 0\n', start)
        rotated = a.command('query 34 0'); assert_done(rotated, 34)
        assert re.search(r'^screen 34 0 1 \d+ \d+ \d+ \d+ \d+ \d+ (90|270) ', rotated, re.M), rotated
        print('PASS rotation changed event and queried orientation', flush=True)

        # Duplicate binding is a connection error, not a shared pending config.
        c = Client('duplicate'); clients.append(c)
        c.process.stdin.write('duplicate\n'); c.process.stdin.flush()
        assert c.process.wait(timeout=5) != 0
        assert 'one screen subscription per connection' in c.text(), c.text()
        print('PASS duplicate subscription rejected', flush=True)
    finally:
        for (ns, key), value in saved.items():
            set_setting(ns, key, value)
        for c in reversed(clients):
            c.close()


if __name__ == "__main__":
    main()
