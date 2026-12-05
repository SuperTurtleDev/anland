#!/usr/bin/env python3
"""Standard wl_output refresh/lifecycle tests on a rooted Android device.

Deploy the current APK, daemon and Bionic awlscreentest first. Run from repo root.
Temporarily requests 60/120 Hz and restores both Android settings in finally.
"""
import re
import time

from awl_screen_device import Client, LOGS, eventually, root, setting, set_setting


def modes(text):
    return re.findall(r'^output_mode (\d+) (\d+) (\d+) (\d+)\noutput_done$', text, re.M)


def wait_rate(client, rate, start=0):
    return eventually(lambda: any(int(m[2]) == rate for m in modes(client.text()[start:])))


def request_rate(hz):
    # Avoid a transient min > peak constraint when switching in either direction.
    keys = ('min_refresh_rate', 'peak_refresh_rate') if hz == 60 else ('peak_refresh_rate', 'min_refresh_rate')
    for key in keys:
        set_setting('system', key, str(hz))
    # Adaptive-refresh devices may remain at their idle rate until input occurs.
    if hz == 120:
        root('input tap 600 1200')


def main():
    saved = {key: setting('system', key) for key in ('min_refresh_rate', 'peak_refresh_rate')}
    clients = []
    try:
        a = Client('output-refresh'); clients.append(a)
        b = Client('output-unbound'); clients.append(b)
        initial = a.command('output')
        assert modes(initial), initial
        print('PASS bind mode/done:', modes(initial)[-1], flush=True)

        a.command('new 0')
        start = len(a.text()); a.command('map 0')
        eventually(lambda: modes(a.text()[start:]))
        activities = root('dumpsys activity activities')
        (LOGS / 'output-refresh-activities.txt').write_text(activities)
        roots = re.findall(r'anland://win/(\d+)', activities)
        assert roots and len(set(roots)) == 1, 'expected exactly one test root'
        root_id = roots[0]
        print('PASS attached mode/done:', modes(a.text()[start:])[-1], flush=True)
        assert 'output_mode ' not in b.text()
        print('PASS client without wl_output binding receives no mode events', flush=True)

        # A second bound client observes the shared output without its own Activity.
        assert modes(b.command('output'))
        for hz in (60, 120):
            start_a, start_b = len(a.text()), len(b.text())
            request_rate(hz)
            wait_rate(a, hz * 1000, start_a)
            wait_rate(b, hz * 1000, start_b)
            print(f'PASS display changed {hz} Hz -> {hz * 1000} mHz, both clients', flush=True)

        b.command('unoutput'); start_b = len(b.text())
        start_a = len(a.text()); request_rate(60); wait_rate(a, 60000, start_a)
        time.sleep(.5)
        assert 'output_mode ' not in b.text()[start_b:]
        assert modes(b.command('output'))[-1][2] == '60000'
        b.command('unoutput'); start_b = len(b.text())
        print('PASS output release stops events and rebind returns cached 60000 mHz', flush=True)

        # Paused Activity must stop reporting. The ROM may boost on re-attach,
        # regardless of the requested policy, so observe the actual published rate.
        resumed_rates = []
        for _ in range(2):
            root('input keyevent KEYCODE_HOME')
            eventually(lambda: not re.search(r'(?:topResumedActivity|mResumedActivity).*com\.anlandnext/',
                                             root('dumpsys activity activities')))
            time.sleep(.5)
            start_a = len(a.text())
            time.sleep(.5)
            assert 'output_mode ' not in a.text()[start_a:]
            root(f'am start -n com.anlandnext/com.anlandnext.awl.AwlWindowActivity '
                 f'-d anland://win/{root_id} --el id {root_id} -f 0x90000000')
            events = eventually(lambda: modes(a.text()[start_a:]))
            resumed_rates.append(int(events[-1][2]))
        assert 'output_mode ' not in b.text()[start_b:]
        print('PASS pause stops reporting; two re-attaches send mode/done:', resumed_rates, flush=True)

        # Destroy the Activity and let the remaining output resource keep the last mode.
        a.command('destroy 0')
        time.sleep(.5)
        cached = modes(a.text())[-1][2]
        a.command('unoutput')
        assert modes(a.command('output'))[-1][2] == cached
        assert all(int(m[3]) == 3 for m in modes(a.text()))
        assert a.text().count('output_mode ') == a.text().count('output_done\n')
        print('PASS cached mode after root destruction; every mode has CURRENT|PREFERRED and done', flush=True)
    finally:
        try:
            for key, value in saved.items():
                set_setting('system', key, value)
        finally:
            for client in reversed(clients):
                client.close()


if __name__ == '__main__':
    main()
