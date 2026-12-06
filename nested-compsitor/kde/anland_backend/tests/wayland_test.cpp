// wayland_test.cpp — standalone ANW/Activity smoke test for the new transport.
// Build inside the Ubuntu container; run with WAYLAND_DISPLAY pointing at the
// anland daemon socket.  It only paints a CPU pattern to prove the full
// Activity -> ANW -> dmabuf -> queue path.
#define _GNU_SOURCE
#include "anland_wayland.h"

#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>

static uint64_t nowMs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

static void paint(int fd, uint32_t width, uint32_t height, uint32_t stride, uint32_t frame) {
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) return;
    size_t size = static_cast<size_t>(st.st_size);
    void *map = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (map == MAP_FAILED) return;
    struct dma_buf_sync sync{};
    sync.flags = DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE;
    if (ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync) == 0) {
        for (uint32_t y = 0; y < height; ++y) {
            auto *row = reinterpret_cast<uint32_t *>(static_cast<char *>(map) + static_cast<size_t>(y) * stride);
            for (uint32_t x = 0; x < width; ++x) {
                uint32_t r = (x + frame * 7) & 0xff;
                uint32_t g = (y + frame * 3) & 0xff;
                uint32_t b = ((x ^ y) + frame * 5) & 0xff;
                row[x] = 0xff000000u | (r << 16) | (g << 8) | b;
            }
        }
        sync.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE;
        ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync);
    }
    munmap(map, size);
}

int main(int argc, char **argv) {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    const char *display = argc > 1 ? argv[1] : nullptr;
    int seconds = argc > 2 ? std::atoi(argv[2]) : 3;
    bool unlimited = seconds == 0;
    if (seconds < 0 || seconds > 60) return 2;

    anland::WaylandClient client;
    uint32_t serial = 1;
    uint32_t frame = 0;
    uint32_t leaseHandle = 0;
    bool stop = false;

    client.onActivityReady = [&] {
        std::printf("ACTIVITY_READY %dx%d refresh=%d\n", client.width(), client.height(), client.refreshMhz());
        client.setEgl(false);
        if (client.hasAnw()) client.recreateAnw();
        else if (!client.createAnw()) std::printf("createAnw failed: %s\n", client.lastError());
    };
    client.onActivityLeft = [&] { std::printf("ACTIVITY_LEFT\n"); };
    client.onAnwReady = [&] {
        std::printf("ANW_READY instance=%u %dx%d\n", client.anwInstance(), client.width(), client.height());
        if (!client.pop(serial++)) std::printf("pop failed\n");
    };
    client.onPopped = [&](uint32_t handle, int acquireFd) {
        if (acquireFd >= 0) close(acquireFd);
        leaseHandle = handle;
        anland::BufferInfo info;
        if (!client.bufferInfo(static_cast<int>(handle & 0xff), &info)) {
            std::printf("bufferInfo failed handle=%08x\n", handle);
            client.cancel(serial++, handle, -1);
            leaseHandle = 0;
            client.pop(serial++);
            return;
        }
        std::printf("POP handle=%08x %ux%u fmt=%08x stride=%u fd=%d\n",
                    handle, info.width, info.height, info.format, info.stride, info.fd);
        if (info.fd >= 0) {
            paint(info.fd, info.width, info.height, info.stride, frame);
            close(info.fd);
        }
        if (!client.queue(serial++, handle, -1)) std::printf("queue failed\n");
        leaseHandle = 0;
        ++frame;
        if (client.resizePending()) {
            if (client.recreateAnw()) std::printf("ANW_RECREATE (from frame)\n");
            return; // the new ANW's ready restarts the loop
        }
        if (!client.pop(serial++)) std::printf("pop failed\n");
    };
    client.onDone = [&](uint32_t s, uint32_t status) {
        if (status) std::printf("DONE serial=%u status=%u\n", s, status);
    };
    client.onAnwEnded = [&](uint32_t reason) {
        std::printf("ANW_ENDED reason=%u\n", reason);
        if (leaseHandle) {
            client.cancel(serial++, leaseHandle, -1);
            leaseHandle = 0;
        }
        client.destroyAnw();
    };
    client.onOutputChanged = [&] {
        std::printf("OUTPUT %dx%d refresh=%d\n", client.width(), client.height(), client.refreshMhz());
        if (client.hasAnw() && !client.hasLease() && client.resizePending()) {
            if (client.recreateAnw()) std::printf("ANW_RECREATE\n");
        }
    };
    client.onBufferClosed = [&](uint32_t handle) {
        std::printf("CLOSED %08x\n", handle);
    };

    if (!client.connect(display)) {
        std::fprintf(stderr, "connect failed: %s\n", client.lastError());
        return 1;
    }
    std::printf("CONNECTED refresh=%d\n", client.refreshMhz());

    uint64_t until = unlimited ? 0 : nowMs() + static_cast<uint64_t>(seconds) * 1000;
    while (!stop && (unlimited || nowMs() < until)) {
        if (client.dispatch(50) < 0) {
            std::fprintf(stderr, "dispatch failed: %s\n", client.lastError());
            break;
        }
    }
    std::printf("FRAMES %u\n", frame);
    client.disconnect();
    return frame > 0 ? 0 : 1;
}
