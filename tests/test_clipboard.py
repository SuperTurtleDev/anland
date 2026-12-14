"""Compile the whole Wayland clipboard bridge with a host-side test client."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
BRIDGE = ROOT / 'services/waylandbridge'


class ClipboardTest(unittest.TestCase):
    def test_clip(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            (work / 'android').mkdir()
            (work / 'android/log.h').write_text('#define __android_log_print(...) ((void)0)')
            subprocess.run(['wayland-scanner', 'server-header', '-c',
                            ROOT / 'third_party/wayland/protocol/wayland.xml',
                            work / 'wayland-server-protocol-core.h'], check=True)
            for proto in ['xdg-shell', 'linux-dmabuf-unstable-v1']:
                subprocess.run(['wayland-scanner', 'server-header', BRIDGE / f'protocols/{proto}.xml',
                                work / f'{proto}-server-protocol.h'], check=True)
            subprocess.run(['cc', '-std=gnu11', '-pthread', '-Wall', '-Werror',
                            '-I', work, '-I', BRIDGE, '-I', ROOT / 'include',
                            '-fsanitize=' + os.environ.get('AWL_SANITIZERS', 'address,undefined'),
                            ROOT / 'tests/clipboard_test.c', '-lwayland-server', '-lm',
                            '-o', work / 'clip'], check=True)
            subprocess.run([work / 'clip'], check=True, timeout=20)

    def test_file_grants(self):
        """Run actual Binder transaction handlers against legacy and new Parcel layouts."""
        source = (BRIDGE / 'waylandbridge.cpp').read_text()

        def section(start, end):
            at = source.index(start)
            return source[at:source.index(end, at)]

        body = r'''
#include <algorithm>
#include <cassert>
#include <cstring>
#include <fcntl.h>
#include <map>
#include <mutex>
#include <string>
#include <unistd.h>
#include <vector>
#include "awl.h"
#define LOGI(...) ((void)0)
#define LOGE(...) ((void)0)
using transaction_code_t = unsigned;
using binder_status_t = int;
constexpr int STATUS_OK = 0, STATUS_BAD_VALUE = -1, STATUS_PERMISSION_DENIED = -2;
struct AParcel {
    std::vector<int64_t> values;
    mutable size_t pos = 0;
    std::string mime = "image/png";
};
static int fd, borrowed = -1;
static int AParcel_readInt64(const AParcel *p, int64_t *v) {
    if (p->pos == p->values.size()) return STATUS_BAD_VALUE;
    *v = p->values[p->pos++]; return STATUS_OK;
}
static int AParcel_readInt32(const AParcel *p, int32_t *v) {
    int64_t n;
    if (AParcel_readInt64(p, &n)) return STATUS_BAD_VALUE;
    *v = n; return STATUS_OK;
}
static int AParcel_writeInt32(AParcel *p, int32_t v) { p->values.push_back(v); return STATUS_OK; }
static int AParcel_readString(const AParcel *p, void *str, bool (*alloc)(void *, int32_t, char**)) {
    char *s;
    size_t len = p->mime.size() + 1;
    assert(alloc(str, len, &s)); memcpy(s, p->mime.c_str(), len); return STATUS_OK;
}
static int AParcel_readParcelFileDescriptor(const AParcel *p, int *out) {
    borrowed = *out = dup(fd); assert(borrowed >= 0); return STATUS_OK;
}
static uid_t uid = 10001;
static uid_t AIBinder_getCallingUid() { return uid; }
static bool caller_allowlisted() { return uid == 10001; }
static bool window_ok(uint64_t id) { return id == 1 || id == 2; }
using AIBinder = int;
using ANativeWindow = int;
void awl_window_set_activated(uint64_t, int) {}
static void xwm_activate_window(uint64_t, bool) {}
static uint64_t focus, current;
void awl_input_dispatch(const awl_input_ev_t *ev) {
    if (ev->type == AWL_IN_KBD_ENTER) focus = ev->id;
    else if (focus == ev->id) focus = 0;
}
void awl_datadev_clip_focus(uint64_t id, uint64_t generation) {
    if (!focus || id == focus) current = generation;
}
int awl_datadev_android_file(uint64_t win, uint64_t grant, const char *mime, int f) {
    assert(grant && grant == current && win == focus && f == borrowed);
    assert(!strcmp(mime, "image/png")); return 0;
}
''' + section('enum {\n    AWL_T_SURFACE', '/* ---- window lifecycle events') + \
            section('struct awl_win_state {', '/* death token → associated windows') + \
            section('static bool wl_str_alloc(', 'static void* host_on_create') + \
            section('static bool caller_ok(', 'static binder_status_t host_on_transact') + r'''
static int transact(int code, const AParcel *in, AParcel *out) {
    if (!caller_ok(code)) return STATUS_PERMISSION_DENIED;
    switch (code) {
''' + section('    case AWL_T_FOCUS:', '    case AWL_T_INPUT:') + \
            section('    case AWL_T_CLIP_FILE:', '    case AWL_T_CLIPBOARD:') + r'''
    default: abort();
    }
}
static bool ok(int code, AParcel p) {
    AParcel out;
    int status = transact(code, &p, &out);
    if (borrowed >= 0) {
        assert(fcntl(borrowed, F_GETFD) == -1 && errno == EBADF);
        borrowed = -1;
    }
    assert(fcntl(fd, F_GETFD) >= 0);
    return status == STATUS_OK && out.values.size() == 1 && out.values[0] == 0;
}
int main() {
    fd = open("/dev/null", O_RDONLY); assert(fd >= 0);
    for (int id : {1, 2}) {
        auto& ws = g_wins[id];
        ws.attached = true; ws.host = id * 10; ws.host_uid = uid; ws.ctrl = &fd;
    }
    assert(ok(8, {{1, 1}}) && focus == 1 && !current);
    assert(!ok(23, {{1, 10}}));
    assert(!ok(8, {{1, 1, 1}}) && !ok(8, {{1, 1, 1, 99}}));
    assert(ok(8, {{1, 1, 1, 10}}) && current);
    uint64_t first = current;
    assert(ok(23, {{1, 10}}));
    assert(!ok(23, {{1, 99}}) && !ok(23, {{1}}));
    assert(!ok(23, {{1, 10}, 0, std::string("image/png\0x", 11)}));
    assert(!ok(8, {{1, 0, 0, 99}}) && current == first);
    uid = 10002;
    assert(!ok(23, {{1, 10}}) && !ok(8, {{1, 1, 1, 10}}));
    uid = 10001;
    assert(ok(8, {{2, 1, 1, 20}}) && current != first);
    assert(!ok(23, {{1, 10}}) && ok(23, {{2, 20}}));
    assert(ok(8, {{2, 0, 0, 20}}) && !ok(23, {{2, 20}}));
    assert(ok(8, {{1, 1, 1, 10}}) && current != first);
    assert(ok(8, {{1, 1}}) && !ok(23, {{1, 10}}));
    close(fd);
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            (work / 'binder.cpp').write_text(body)
            subprocess.run(['c++', '-std=c++17', '-pthread', '-I', ROOT / 'include',
                            '-fsanitize=' + os.environ.get('AWL_SANITIZERS', 'address,undefined'),
                            work / 'binder.cpp', '-o', work / 'binder'], check=True)
            subprocess.run([work / 'binder'], check=True, timeout=10)


if __name__ == '__main__':
    unittest.main()
