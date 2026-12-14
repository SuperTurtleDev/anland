#include "awl_surface_reader.hpp"
#define AWL_TAG "anland-daemon"
#include "awl_log.h"
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <limits.h>
#include <string>
#include <unistd.h>

static int launch_compat() {
    char path[PATH_MAX];
    ssize_t len = readlink("/proc/self/exe", path, sizeof(path));
    if (len <= 0 || size_t(len) >= sizeof(path)) {
        LOGE("Cannot resolve module directory");
        return 1;
    }
    std::string dir(path, len);
    dir.resize(dir.rfind('/') + 1);
    std::string jar = dir + "awl-compat.jar", lib = dir + "libawlbridge.so";
    if (access(jar.c_str(), R_OK) || access(lib.c_str(), R_OK) || setenv("CLASSPATH", jar.c_str(), 1)) {
        LOGE("Cannot load compatibility files from %s: %s", dir.c_str(), strerror(errno));
        return 1;
    }
    LOGI("Using Android 13 Surface reader");
    execl("/system/bin/app_process64", "app_process64", "/system/bin", "--nice-name=waylandbridge",
          "com.anlandnext.bridge.Bridge", lib.c_str(), (char*)nullptr);
    LOGE("app_process64: %s", strerror(errno));
    return 1;
}

int main(int argc, char** argv) {
    if (!(argc > 1 && !strcmp(argv[1], "-f"))) {
        pid_t pid = fork();
        if (pid < 0) { perror("fork"); return 1; }
        if (pid > 0) _exit(0);
        setsid();
        if (chdir("/") != 0) { /* ignore */ }
        int nul = open("/dev/null", O_RDWR);
        if (nul >= 0) { dup2(nul, 0); dup2(nul, 1); dup2(nul, 2); if (nul > 2) close(nul); }
    }
    AwlSurfaceReader reader = awl_native_reader();
    return reader ? awl_run_bridge(reader) : launch_compat();
}
