#!/usr/bin/env python3
"""Record requested/configured/Android bounds for a range of initial sizes."""
import json
import re
import time
from awl_screen_device import Client, LOGS, assert_done, assert_root, root, wait_activity

sizes = [(0, 0), (1, 1), (320, 240), (640, 480), (800, 600), (480, 800),
         (1024, 768), (1280, 720), (1920, 1080), (1200, 2608), (2608, 1200), (16384, 16384)]
results = []
client = Client('sizes')
try:
    assert_done(client.command('query 1 0'), 1)
    baseline = client.command('new 63')
    default = tuple(map(int, re.search(r'size 63 (\d+) (\d+)', baseline).groups()))
    client.command('destroy 63')
    for i, (w, h) in enumerate(sizes):
        serial = 100 + i
        assert_done(client.command(f'next {serial} 0 {w} {h}'), serial)
        first = client.command(f'new {i}')
        expected = (w, h) if w and h else default
        assert_root(first, serial, i, expected)
        start = len(client.text())
        client.command(f'map {i}')
        wait_activity(i, 0)
        client.wait(f'size {i} ', start)
        # Let freeform/surface animations settle; require a stable configure.
        until = time.monotonic() + 10
        previous = None
        stable_since = time.monotonic()
        while time.monotonic() < until:
            actual = re.findall(rf'^size {i} (\d+) (\d+)$', client.text()[start:], re.M)[-1]
            if actual != previous:
                previous = actual; stable_since = time.monotonic()
            if time.monotonic() - stable_since >= 1.5:
                break
            time.sleep(.1)
        else:
            raise AssertionError('Surface size did not settle')
        dump = root('dumpsys activity activities')
        (LOGS / f'screen-size-{w}x{h}-activities.txt').write_text(dump)
        activity = next(block for block in re.split(r'(?=    \* Hist\s+#)', dump)
                        if f'taskDescription: label="AWL screen test {i}"' in block)
        config = re.search(r'CurrentConfiguration=.*', activity).group(0)
        bounds = re.search(r'mBounds=Rect\(([^)]+)\)', config).group(1)
        mode = re.search(r'mWindowingMode=(\w+)', config).group(1)
        record = {'request': [w, h], 'initial_configure': list(expected),
                  'surface': list(map(int, actual)), 'android_bounds': bounds, 'mode': mode}
        results.append(record)
        (LOGS / 'screen-sizes.json').write_text(json.dumps(results, indent=2))
        print(json.dumps(record), flush=True)
        client.command(f'destroy {i}')
        time.sleep(.3)
    # Every invalid size must leave the last valid request intact.
    for i, (w, h) in enumerate([(0, 480), (640, 0), (-1, 480), (640, -1), (16385, 480), (640, 16385)]):
        serial = 200 + i * 2
        assert_done(client.command(f'next {serial} 0 641 481'), serial)
        assert_done(client.command(f'next {serial + 1} 0 {w} {h}'), serial + 1, 3)
        assert_root(client.command('new 60'), serial, 60, (641, 481))
        client.command('destroy 60')
    print('PASS 12 valid sizes and 6 invalid sizes; Android bounds and actual Surface recorded', flush=True)
finally:
    client.close()
