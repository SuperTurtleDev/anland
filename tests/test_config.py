"""Run the real config writer in a temporary directory, recording display callbacks."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ConfigTest(unittest.TestCase):
    def test_persist_then_apply(self):
        src = (ROOT / 'services/waylandbridge/waylandbridge.cpp').read_text()
        body = r'''
#include <atomic>
#include <cassert>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <fstream>
#include <map>
#include <mutex>
#include <string>
#include <vector>
#include <sys/stat.h>
#include <unistd.h>
#define LOGE(...) ((void)0)
#define LOGI(...) ((void)0)
#define AWL_CFG_PATH "config.json"
#define AWL_SCALE_STRETCH 0
#define AWL_SCALE_CENTER 2
static std::atomic<bool> g_cfg_xwayland_scale{true}, g_cfg_auto_attach{false};
static int zoom=100, w=800, h=600, mode=0, renders=0, resizes=0;
static std::mutex g_state_lock;
struct Window { bool attached; };
static std::map<int,Window> g_wins{{1,{true}},{2,{false}}};
static void awl_display_set_zoom(int z) {zoom=z;}
static void awl_display_set_init_size(int width,int height) {w=width;h=height;++resizes;}
static void awl_display_set_scale_mode(int m) {mode=m;}
static void awl_renderer_request_render(int id) {assert(id==1);++renders;}
''' + src[src.index('static std::mutex g_cfg_lock;'):src.index('/* ---------------- binder service ---------------- */')] + r'''
int main() {
    std::ofstream(AWL_CFG_PATH) << R"({"runtime_dir":"/custom","socket_listen":0})";
    assert(cfg_set("init_size",(1920<<16)|1080)==0 && resizes==1 && w==1920 && h==1080);
    assert(cfg_set("init_size",(1920<<16)|4321)<0 && cfg_set("init_size",(99<<16)|100)<0 && resizes==1);
    assert(cfg_set("init_size",-1)<0 && cfg_set("zoom",301)<0 && cfg_set("zoom",49)<0);
    assert(cfg_set("runtime_dir",0)<0 && cfg_set("socket_listen",1)<0);
    assert(cfg_set("zoom",125)==0 && zoom==125);
    assert(cfg_set("scale_mode",1)==0 && mode==1 && renders==1);
    assert(cfg_set("auto_attach",1)==0 && cfg_set("xwayland_scale",0)==0);
    assert(cfg_set("init_w",7680)==0 && w==7680 && h==1080);
    zoom=w=h=mode=0;
    cfg_load_sock_cfg(); cfg_load_and_apply();
    assert(zoom==125 && w==7680 && h==1080 && mode==1 && g_cfg_auto_attach && !g_cfg_xwayland_scale);
    assert(!strcmp(cfg_runtime_dir(),"/custom") && !g_sock_listen);
    assert(!unlink(AWL_CFG_PATH) && !mkdir(AWL_CFG_PATH,0700));
    assert(cfg_set("zoom",200)<0 && zoom==125 && g_cfg_zoom==125);
    assert(cfg_set("auto_attach",0)<0 && g_cfg_auto_attach);
    assert(cfg_set("init_size",(120<<16)|150)<0 && w==7680 && h==1080 && g_cfg_init_h==1080);
    assert(cfg_set("scale_mode",0)<0 && mode==1 && renders==1);
    assert(access(AWL_CFG_PATH ".tmp",F_OK)!=0);
    assert(!rmdir(AWL_CFG_PATH) && !mkdir(AWL_CFG_PATH ".tmp",0700));
    assert(cfg_set("zoom",200)<0 && zoom==125);
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            code = Path(tmp) / 'config.cpp'
            code.write_text(body)
            subprocess.run(['c++', '-std=c++17', '-pthread', str(code), '-o', 'config-test'],
                           cwd=tmp, check=True)
            subprocess.run(['./config-test'], cwd=tmp, check=True, timeout=10)


if __name__ == '__main__':
    unittest.main()
