"""Use real pipes to check the clipboard fetcher's lifetime, cap and UTF-8 checks."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ClipboardTest(unittest.TestCase):
    def test_clip(self):
        source = (ROOT / 'services/waylandbridge/awl_data_device.c').read_text()
        def part(a, b):
            return source[source.index(a):source.index(b, source.index(a))]
        body = r'''
#define _GNU_SOURCE
#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include <stdlib.h>
#include <assert.h>
#include <poll.h>
#include <unistd.h>
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <time.h>
#define LOGE(...) ((void)0)
static uint32_t awl_now_ms(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint32_t)(t.tv_sec * 1000 + t.tv_nsec / 1000000);
}
static size_t received;
static void callback(void* unused, uint64_t win, const char* text) {
    assert(win == 1); received = strlen(text);
}
struct { pthread_mutex_t dd_lock; struct {void* user; void (*clipboard_text)(void*,uint64_t,const char*);} cbs; }
    g_srv = {PTHREAD_MUTEX_INITIALIZER, {NULL,callback}};
''' + part('static uint64_t g_clip_generation', 'static struct awl_data_source* g_clip_src') + \
            part('struct clip_write {', 'static void clip_fill_fd(') + \
            part('static bool clip_utf8', '/* After set_selection') + r'''
static void check(size_t len, int old, size_t expected) {
    received = 0;
    int p[2]; assert(pipe(p)==0);
    struct clip_write *w = malloc(sizeof(*w)+len);
    w->len = len; w->fd = p[1]; memset(w->text,'x',len);
    struct clip_fetch *f = calloc(1,sizeof(*f));
    f->fd=p[0]; f->win=1; f->generation=old ? 0 : 1;
    pthread_t sender;
    assert(!pthread_create(&sender,NULL,clip_write_thread,w));
    clip_fetch_thread(f);
    pthread_join(sender,NULL);
    assert(received==expected);
}
int main(void) {
    g_clip_generation=1;
    check(120,0,120); check(120,1,0);
    check(AWL_CLIP_MAX,0,AWL_CLIP_MAX); check(AWL_CLIP_MAX+1,0,0);
    assert(clip_utf8((const unsigned char*)"字🙂",7));
    assert(!clip_utf8((const unsigned char*)"字🙂",6));
    assert(!clip_utf8((const unsigned char*)"a\0b",3));
    assert(!clip_utf8((const unsigned char*)"\xed\xa0\x80",3));
    assert(!clip_utf8((const unsigned char*)"\xf4\x90\x80\x80",4));
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            code = Path(tmp) / 'clip.c'
            code.write_text(body)
            subprocess.run(['cc', '-std=c11', '-pthread',
                            '-fsanitize='+os.environ.get('AWL_SANITIZERS', 'address,undefined'),
                            str(code), '-o', str(code.with_suffix(''))], check=True)
            subprocess.run([str(code.with_suffix(''))], check=True, timeout=15)


if __name__ == '__main__':
    unittest.main()
