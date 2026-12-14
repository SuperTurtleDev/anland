"""Exercise the production v3 pending state and emitted event grouping."""
from pathlib import Path
import os
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ImeTest(unittest.TestCase):
    def test_wire(self):
        source = (ROOT / 'services/waylandbridge/awl_ime.c').read_text()
        def extract(pattern):
            return re.search(pattern + r'.*?^}', source, re.M | re.S).group()
        body = r'''
#define _POSIX_C_SOURCE 200809L
#include <pthread.h>
#include <assert.h>
#include <string.h>
#include <stdbool.h>
#include <stdlib.h>
#include "awl.h"
#define AWL_IME_TEXT_MAX 4000
struct wl_list { int unused; };
struct wl_client { int unused; } client;
struct wl_resource { void *data; } resource;
struct awl_surface { struct wl_resource *resource; pthread_mutex_t ev_lock; } surface={&resource,PTHREAD_MUTEX_INITIALIZER};
struct { pthread_rwlock_t rwl; } g_srv={PTHREAD_RWLOCK_INITIALIZER};
#define wl_resource_get_user_data(r) ((r)->data)
#define wl_list_for_each(i,list,link) for ((i)=&obj; (i); (i)=NULL)
#define wl_resource_get_client(r) (&client)
#define wl_client_flush(c) ((void)0)
#define awl_surface_by_id(id) (&surface)
#define obj_surface(o) (&surface)
#define awl_subsurface_root(s) (s)
static char events[12];
static int count;
#define emit(e) do {events[count++]=(e);events[count]=0;} while(0)
#define zwp_text_input_v3_send_delete_surrounding_text(r,a,b) emit('D')
#define zwp_text_input_v3_send_commit_string(r,t) emit('C')
#define zwp_text_input_v3_send_preedit_string(r,t,a,b) emit('P')
#define zwp_text_input_v3_send_done(r,s) emit('!')
#define zwp_text_input_v1_send_commit_string(r,s,t) emit('c')
#define zwp_text_input_v1_send_delete_surrounding_text(r,a,b) emit('d')
#define zwp_text_input_v1_send_preedit_cursor(...) emit('i')
#define zwp_text_input_v1_send_preedit_string(...) emit('p')
#define zwp_text_input_v1_send_cursor_position(...) emit('m')
''' + extract('struct awl_ime_obj {') + ' obj;\n' + '\n'.join(extract(p) for p in [
            r'static char\* ime_txt\(', r'static void ti3_send_done\(',
            r'static void ti3_set_surrounding_text\(', r'void awl_ime_text\(']) + r'''
int main(void) {
    resource.data=&obj; obj.pend_enabled=true; obj.ver=3; obj.res=&resource;
    obj.enabled=obj.entered=true;
    ti3_set_surrounding_text(&client, &resource, "abc", 3, 0);
    assert(obj.pend_anchor==0 && obj.pend_cursor==3);
    ti3_set_surrounding_text(&client, &resource, "abc", 0, 3);
    assert(obj.pend_anchor==3 && obj.pend_cursor==0);
    ti3_set_surrounding_text(&client, &resource, "abc", 2, -1);
    assert(obj.pend_anchor==2);
    awl_ime_text(1, AWL_IME_RECOMPOSE, "中文", 3, 3);
    assert(!strcmp(events,"DP!") && obj.pre_cb==3 && obj.pre_ce==3);
    count=0; awl_ime_text(1, AWL_IME_REPLACE, "Xcdef", 6, 0);
    assert(!strcmp(events,"DC!") && !obj.pre_text[0]);
    count=0; awl_ime_text(1, AWL_IME_RECOMPOSE, "abc", 3, 1);
    assert(!count);
    obj.ver=1; awl_ime_text(1, AWL_IME_REPLACE, "Xcdef", 6, 0);
    assert(!strcmp(events,"dc"));
    free(obj.pre_text); free(obj.pend_text);
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            code = Path(tmp) / 'ime.c'
            code.write_text(body)
            subprocess.run(['cc', '-std=c11', '-pthread', '-I'+str(ROOT/'include'),
                            '-fsanitize='+os.environ.get('AWL_SANITIZERS', 'address,undefined'),
                            str(code), '-o', str(code.with_suffix(''))], check=True)
            subprocess.run([str(code.with_suffix(''))], check=True)


if __name__ == '__main__':
    unittest.main()
