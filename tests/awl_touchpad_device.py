#!/usr/bin/env python3
"""Run after deploying awlpadtest and AwlTouchpadInject (see protocol doc)."""
import pathlib
import re
import subprocess
import time

log = pathlib.Path('build/logs/pad-device.log')
def root(command):
    return subprocess.run(['adb', 'shell', 'su', '-c', command], capture_output=True, text=True, timeout=15, check=True)
def wait_text(text, start=0):
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        if text in log.read_text()[start:]:
            return
        time.sleep(.05)
    raise RuntimeError('missing ' + text)

def inject(mode):
    root('CLASSPATH=/data/local/tmp/awl-pad-inject.jar app_process /system/bin AwlTouchpadInject ' + mode)
    time.sleep(.15)

with log.open('w') as output:
    process = subprocess.Popen(['adb', 'shell', 'su', '-c', 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlpadtest'], stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT, text=True)
    try:
        wait_text('READY'); time.sleep(.5)
        def command(cmd):
            start = len(log.read_text())
            process.stdin.write(cmd + '\n'); process.stdin.flush()
            wait_text('ACK ' + cmd, start); time.sleep(.15)
        def gesture(mode, pointer=False, touch=False, button=None, scroll=False):
            command('phase-' + mode)
            start = len(log.read_text()); inject(mode); events = log.read_text()[start:]
            if pointer: assert 'motion ' in events, events
            if touch:
                assert 'touch_down ' in events and 'touch_up ' in events, events
                if mode in ('pinch', 'three'):
                    expected = 2 if mode == 'pinch' else 3
                    assert events.count('touch_down ') == expected and events.count('touch_up ') == expected, events
                    assert 'touch_down 0 106.67 82.82' not in events, 'raw coordinates leaked'
            else: assert 'touch_down ' not in events, events
            if button is not None:
                assert f'button {button} 1' in events and f'button {button} 0' in events, events
            if scroll: assert 'axis 0 ' in events and 'axis_stop 0' in events, events
            print(mode, 'PASS', flush=True)
        gesture('move', pointer=True)
        assert 'custom cursor set' in log.read_text()
        shot = subprocess.run(['adb', 'exec-out', 'screencap', '-p'], capture_output=True, check=True)
        pathlib.Path('build/logs/pad-custom-cursor.png').write_bytes(shot.stdout)
        gesture('tap', button=272)
        gesture('double', button=272)
        gesture('drag', pointer=True, button=272)
        gesture('cancel', pointer=True, button=272)
        gesture('right', button=273)
        gesture('scroll', scroll=True)
        gesture('pinch', touch=True)
        gesture('three', touch=True)
        gesture('pinchcancel', touch=True)
        command('phase-scrollthree')
        start = len(log.read_text()); inject('scrollthree'); events = log.read_text()[start:]
        assert events.index('axis_stop 0') < events.index('touch_down '), events
        assert events.count('touch_down ') == 3 and events.count('touch_up ') == 3, events
        print('scroll to mapped touch PASS', flush=True)
        command('drop-one'); gesture('tap', button=272)
        inject('down'); command('direct')
        start = len(log.read_text()); inject('up')
        assert 'touch_up' not in log.read_text()[start:], 'orphan up across mode switch'
        gesture('tap', touch=True)
        command('enable'); gesture('tap', button=272)
        # Recents interrupts live gestures; reopen this exact document task.
        # Back from Recents is not a reliable way to restore focus on all ROMs.
        top = root('dumpsys activity top').stdout
        matches = re.findall(r'dat=anland://win/(\d+)', top)
        assert len(set(matches)) == 1, 'cannot identify test window: ' + top
        win = matches[0]
        for mode in ('draghold', 'scrollhold', 'threehold'):
            command('phase-pause-' + mode)
            start = len(log.read_text()); inject(mode)
            root('input keyevent KEYCODE_APP_SWITCH'); time.sleep(.7)
            events = log.read_text()[start:]
            if mode == 'draghold':
                assert events.count('button 272 1') == 1 and events.count('button 272 0') == 1, events
            elif mode == 'scrollhold':
                assert 'axis 0 ' in events and 'axis_stop 0' in events, events
            else:
                assert events.count('touch_down ') == 3 and events.count('touch_up ') == 3, events
            root('am start -W -n com.anlandnext/.awl.AwlWindowActivity '
                 f'-d anland://win/{win} --el id {win} -f 0x90000000')
            time.sleep(.7)
            resumed = root('dumpsys activity activities').stdout
            assert any('ResumedActivity' in line and 'AwlWindowActivity' in line for line in resumed.splitlines()), 'window not resumed'
            gesture('tap', button=272)
            print(mode, 'pause/resume PASS', flush=True)
        process.stdin.write('quit\n'); process.stdin.flush()
        assert process.wait(timeout=10) == 0
        print('PASS custom cursor, legacy gestures, multiple declarations and direct restoration', flush=True)
    finally:
        if process.poll() is None:
            process.stdin.close(); process.terminate()
