#!/usr/bin/env python3
"""Installed APK/daemon required. Tests run sequentially on the connected phone."""
import pathlib
import shlex
import subprocess

logs = pathlib.Path("build/logs")
logs.mkdir(parents=True, exist_ok=True)
subprocess.run(["adb", "push", "build/libawlanwtest.so", "/data/local/tmp/awlanwtest"], check=True)
subprocess.run(["adb", "shell", "su -c 'chmod 755 /data/local/tmp/awlanwtest'"], check=True)
cases = [("fence", fmt, color) for fmt in ("argb8888", "abgr8888", "xbgr8888", "abgr2101010")
         for color in ("srgb", "p3")]
cases += [("fence", "abgr2101010", "pq"), ("fence", "abgr2101010", "hlg"),
          ("reject", "argb8888", "pq"), ("reject", "argb2101010", "srgb"),
          ("reject", "abgr8888", "invalid"), ("cancel", "abgr2101010", "pq"),
          ("root", "abgr2101010", "pq")]
for mode, fmt, color in cases:
    path = logs / f"anw-format-{mode}-{fmt}-{color}.log"
    command = ("XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 "
               f"/data/local/tmp/awlanwtest {mode} 2 {fmt} {color}")
    result = subprocess.run(["adb", "shell", "su -c " + shlex.quote(command)],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, timeout=45)
    path.write_text(result.stdout)
    if result.returncode == 77:
        print(f"SKIP {mode} {fmt} {color} (device/layout unsupported)", flush=True)
    else:
        assert result.returncode == 0 and "PASS" in result.stdout, path.read_text()
        print(f"PASS {mode} {fmt} {color}", flush=True)
