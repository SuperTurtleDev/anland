#!/usr/bin/env python3
"""Deploy libawlkbdtest.so and run against a connected rooted Android device."""
import json
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET

logs = pathlib.Path('build/logs')
logs.mkdir(parents=True, exist_ok=True)
log = logs / 'keyboard-device.log'
base = json.loads(pathlib.Path('tests/keyboard-example.json').read_text())

def root(cmd):
    return subprocess.run(['adb', 'shell', 'su', '-c', cmd], check=True,
                          capture_output=True, text=True, timeout=20).stdout

def wait(text, start=0):
    until = time.monotonic() + 10
    while time.monotonic() < until:
        if text in log.read_text()[start:]:
            return
        time.sleep(.05)
    raise AssertionError('missing ' + text + '\n' + log.read_text()[start:])

def buttons():
    root('uiautomator dump /data/local/tmp/awl-keyboard-ui.xml')
    xml = root('cat /data/local/tmp/awl-keyboard-ui.xml')
    out = {}
    for node in ET.fromstring(xml).iter('node'):
        desc = node.get('content-desc', '')
        if desc.startswith('AWL key '):
            x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.get('bounds')))
            out[desc[8:]] = ((x1+x2)//2, (y1+y2)//2)
    return out

def size():
    matches = re.findall(r'^size (\d+) (\d+)$', log.read_text(), re.M)
    assert matches, log.read_text()
    return tuple(map(int, matches[-1]))

with log.open('w') as output:
    process = subprocess.Popen(['adb', 'shell', 'su', '-c',
        'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlkbdtest /data/local/tmp/awl-keyboard.json'],
        stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT, text=True)
    try:
        wait('READY'); wait('configured 1'); wait('keyboard_enter'); time.sleep(.5)
        def command(cmd):
            start = len(log.read_text())
            process.stdin.write(cmd+'\n'); process.stdin.flush()
            wait('ACK '+cmd, start); time.sleep(.4)
            return log.read_text()[start:]
        def config(value):
            path = logs / 'keyboard-config.json'
            path.write_text(json.dumps(value, ensure_ascii=False))
            subprocess.run(['adb','push',str(path),'/data/local/tmp/awl-keyboard-config.json'],check=True,capture_output=True)
            events = command('config /data/local/tmp/awl-keyboard-config.json')
            assert 'configured ' in events, events
        positions = buttons()
        assert len(positions) == 16, positions
        def tap(label, duration=0):
            x,y = positions[label]
            start = len(log.read_text())
            root(f'input swipe {x} {y} {x} {y} {duration}' if duration else f'input tap {x} {y}')
            time.sleep(.15)
            events = log.read_text()[start:]
            assert 'touch_down ' not in events and 'motion ' not in events, events
            return events
        full = size()
        events = tap('ESC'); assert 'key 1 1' in events and 'key 1 0' in events, events
        events = tap('/'); assert re.search(r'text \d+ 0 /',events), events
        events = tap('设置'); assert re.search(r'awl_customkey \d+ 0', events) and 'app settings menu requested' in events, events
        tap('CTRL'); events = tap('TAB')
        for e in ('key 29 1','key 15 1','key 15 0','key 29 0','modifiers 4','modifiers 0'): assert e in events, events
        assert 'key 29 ' not in tap('TAB')
        tap('ALT',650)
        for _ in range(2):
            events=tap('TAB'); assert 'key 56 1' in events and 'key 56 0' in events, events
        tap('ALT'); assert 'key 56 ' not in tap('TAB')
        events=tap('↑',850)
        assert events.count('key 103 1') >= 2 and events.count('key 103 1') == events.count('key 103 0'), events
        x,y=positions['-']; start=len(log.read_text());root(f'input swipe {x} {y} {x} {y-70} 160');time.sleep(.2)
        events=log.read_text()[start:]; assert re.search(r'text \d+ 0 \|',events) and not re.search(r'text \d+ 0 -',events),events
        shot=subprocess.run(['adb','exec-out','screencap','-p'],check=True,capture_output=True)
        (logs/'keyboard-two-rows.png').write_bytes(shot.stdout)
        print('PASS key/text/customkey, modifiers, repeat, popup and touch isolation',flush=True)
        assert 'rejected ' in command('invalid')
        assert 'key 1 1' in tap('ESC')
        inset=json.loads(json.dumps(base)); inset['bar']['mode']='inset'
        config(inset); short=size(); assert short[1] < full[1], (short,full)
        config({'bar': {'mode':'overlay','rows':[[{'label':'ONE','type':'key','code':1}]]}})
        assert list(buttons()) == ['ONE']; assert size()==full,(size(),full)
        config(base); positions=buttons()
        command('ime-on'); time.sleep(1)
        ime_inset=size(); assert ime_inset[1] < full[1],(ime_inset,full)
        for bar_mode, ime_mode in [('overlay','overlay'),('inset','overlay'),('inset','inset'),('overlay','inset')]:
            value=json.loads(json.dumps(base));value['bar']['mode']=bar_mode;value['ime_mode']=ime_mode
            config(value); time.sleep(.4); current=size()
            if bar_mode==ime_mode=='overlay': assert current==full,(current,full)
            elif bar_mode=='inset': assert current[1]<ime_inset[1],(current,ime_inset)
            else: assert current==ime_inset,(current,ime_inset)
            print('PASS layout',bar_mode,ime_mode,current,flush=True)
        # Omitted IME mode inherits the window preference (default inset on this device).
        inherited=json.loads(json.dumps(base)); inherited.pop('ime_mode')
        config(inherited); assert size()==ime_inset,(size(),ime_inset)
        command('ime-off'); time.sleep(.5)
        assert size()==full,(size(),full)
        config({'bar':{'mode':'overlay','rows':[[{'label':'MAX','type':'customkey','id':4294967295}]]}})
        positions=buttons(); events=tap('MAX')
        assert re.search(r'awl_customkey \d+ 4294967295',events),events
        print('PASS customkey uint32 maximum ID',flush=True)
        command('clear'); assert not buttons(); assert size()==full
        config(base); assert len(buttons())==16
        command('destroy'); assert not buttons(); assert size()==full
        command('new'); config(base); assert len(buttons())==16
        process.stdin.write('quit\n'); process.stdin.flush(); assert process.wait(timeout=10)==0
        print('PASS invalid config preservation, row replacement, IME modes, clear/destroy/recreate',flush=True)
    finally:
        if process.poll() is None:
            try: process.stdin.write('quit\n');process.stdin.flush();process.wait(timeout=5)
            except (BrokenPipeError, subprocess.TimeoutExpired): process.terminate()
