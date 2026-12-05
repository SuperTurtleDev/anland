/* Bionic/portable Wayland audio exerciser. No Android audio API or Binder here.
 * Creates a real xdg window. Capture is opt-in, reports metrics, stores no PCM. */
#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-audio-v1-client-protocol.h"
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static struct wl_display *display;
static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct awl_audio_protocol_v1 *audio;
static struct wl_surface *surface;
static struct xdg_toplevel *toplevel;
static struct wl_buffer *pixels;
static int mapped, endpoint_state, stream_state, audio_fd = -1, response, device_count;
static int stream_status, failed, window_closed;
static uint64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static void die(const char *s) { perror(s); exit(1); }
/* Multiplex Wayland and the PCM socket, registering it before start_stream. */
static short pump(int ms, short events) {
    while (wl_display_prepare_read(display) != 0)
        if (wl_display_dispatch_pending(display) < 0) die("dispatch");
    int flush = wl_display_flush(display);
    if (flush < 0 && errno != EAGAIN) die("flush");
    struct pollfd p[2] = {{wl_display_get_fd(display), POLLIN | (flush < 0 ? POLLOUT : 0), 0},
                         {audio_fd, events, 0}};
    int n = poll(p, 2, ms);
    if (n < 0 && errno != EINTR) die("poll");
    if (n > 0 && (p[0].revents & POLLIN)) {
        if (wl_display_read_events(display) < 0) die("read events");
    } else wl_display_cancel_read(display);
    if (wl_display_dispatch_pending(display) < 0) die("dispatch pending");
    if (p[0].revents & (POLLHUP | POLLERR)) die("Wayland disconnected");
    return n > 0 ? p[1].revents : 0;
}
static void wait_flag(int *flag) {
    uint64_t until = now_ms() + 5000;
    while (!*flag && now_ms() < until) pump(50, 0);
    if (!*flag) { fprintf(stderr, "event timeout\n"); exit(1); }
}
static void ping(void *d, struct xdg_wm_base *w, uint32_t serial) { xdg_wm_base_pong(w, serial); }
static const struct xdg_wm_base_listener wm_l = {ping};
static void global(void *d, struct wl_registry *r, uint32_t name, const char *iface, uint32_t v) {
    if (!strcmp(iface, "wl_compositor")) compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    if (!strcmp(iface, "wl_shm")) shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    if (!strcmp(iface, "xdg_wm_base")) {
        wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(wm, &wm_l, NULL);
    }
    if (!strcmp(iface, "awl_audio_protocol_v1")) audio = wl_registry_bind(r, name, &awl_audio_protocol_v1_interface, 1);
}
static void removed(void *d, struct wl_registry *r, uint32_t n) {}
static const struct wl_registry_listener registry_l = {global, removed};
static void configure(void *d, struct xdg_surface *s, uint32_t serial) {
    xdg_surface_ack_configure(s, serial);
    if (!mapped) {
        wl_surface_attach(surface, pixels, 0, 0);
        wl_surface_damage_buffer(surface, 0, 0, 320, 240);
        wl_surface_commit(surface); mapped = 1;
    }
}
static const struct xdg_surface_listener xs_l = {configure};
static void tl_config(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *states) {}
static void tl_close(void *d, struct xdg_toplevel *t) { window_closed = 1; }
static const struct xdg_toplevel_listener tl_l = {tl_config, tl_close};
static void ep_ready(void *d, struct awl_audio_window_v1 *w) { endpoint_state = 1; }
static void ep_failed(void *d, struct awl_audio_window_v1 *w, uint32_t s) { endpoint_state = -(int)s; }
static void count(void *d, struct awl_audio_window_v1 *w, uint32_t n) { device_count = n; response = 1; }
static void device(void *d, struct awl_audio_window_v1 *w, const char *name, uint32_t type) {
    printf("  name=%s android_type=%u\n", name, type);
}
static void spec(void *d, struct awl_audio_window_v1 *w, uint32_t fmt, uint32_t rate, uint32_t mask) {
    printf("    format=%u rate=%u channel_mask=0x%x channels=%d\n", fmt, rate, mask, __builtin_popcount(mask));
}
static void device_done(void *d, struct awl_audio_window_v1 *w, uint32_t status) { response = 1; if (status) failed = status; }
static const struct awl_audio_window_v1_listener ep_l = {ep_ready, ep_failed, count, device, spec, device_done};
static void ready(void *d, struct awl_audio_stream_v1 *s, int32_t fd) {
    audio_fd = fd; fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK); stream_state = 1;
}
static void stream_failed(void *d, struct awl_audio_stream_v1 *s, uint32_t status) {
    stream_status = status; stream_state = -1;
}
static const struct awl_audio_stream_v1_listener stream_l = {ready, stream_failed};
static double sample(const unsigned char *p, int fmt) {
    if (fmt == 1) { int16_t v; memcpy(&v, p, 2); return v / 32768.0; }
    if (fmt == 2) { int32_t v = (int32_t)((uint32_t)p[0] << 8 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 24); return v / 2147483648.0; }
    if (fmt == 3) { int32_t v; memcpy(&v, p, 4); return v / 2147483648.0; }
    float v; memcpy(&v, p, 4); return v;
}
int main(int argc, char **argv) {
    if (argc < 2 || (!strcmp(argv[1], "--help"))) {
        fprintf(stderr, "usage: %s list|play|record [device=0] [format=1] [rate=48000] [mask=play:3/record:4] [seconds=2] [endpoint|window|peer|external|no-start|cycles|invalid-id|invalid-spec]\n", argv[0]);
        return argc < 2 ? 1 : 0;
    }
    int list = !strcmp(argv[1], "list"), input = !strcmp(argv[1], "record");
    if (!list && !input && strcmp(argv[1], "play")) return 1;
    int dev = argc > 2 ? strtol(argv[2], NULL, 0) : 0;
    int fmt = argc > 3 ? atoi(argv[3]) : 1, rate = argc > 4 ? atoi(argv[4]) : 48000;
    int mask = argc > 5 ? strtol(argv[5], NULL, 0) : input ? 4 : 3;
    int seconds = argc > 6 ? atoi(argv[6]) : 2;
    const char *end = argc > 7 ? argv[7] : "endpoint";
    if (seconds < 1 || seconds > 60 || fmt < 1 || fmt > 4 || rate < 8000 || rate > 192000 || !mask || (mask & ~0x3ffff)) return 1;
    alarm(seconds + 25); signal(SIGPIPE, SIG_IGN); setvbuf(stdout, NULL, _IOLBF, 0);
    display = wl_display_connect(NULL); if (!display) die("connect");
    struct wl_registry *reg = wl_display_get_registry(display);
    wl_registry_add_listener(reg, &registry_l, NULL);
    if (wl_display_roundtrip(display) < 0) die("registry");
    if (!compositor || !shm || !wm || !audio) { fprintf(stderr, "missing globals\n"); return 1; }
    int fd = memfd_create("awlaudio-window", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, 320 * 240 * 4)) die("shm");
    uint32_t *map = mmap(NULL, 320 * 240 * 4, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (map == MAP_FAILED) die("mmap");
    for (int i = 0; i < 320 * 240; i++) map[i] = input ? 0xff245040 : 0xff244060;
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, 320 * 240 * 4);
    pixels = wl_shm_pool_create_buffer(pool, 0, 320, 240, 1280, WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool); close(fd);
    surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xs = xdg_wm_base_get_xdg_surface(wm, surface);
    xdg_surface_add_listener(xs, &xs_l, NULL);
    toplevel = xdg_surface_get_toplevel(xs); xdg_toplevel_add_listener(toplevel, &tl_l, NULL);
    xdg_toplevel_set_title(toplevel, input ? "AWL microphone test" : "AWL audio test");
    xdg_toplevel_set_app_id(toplevel, "com.anlandtest.audio");
    wl_surface_commit(surface); wait_flag(&mapped);
    struct awl_audio_window_v1 *ep = NULL;
    for (int attempt = 0; attempt < 40; attempt++) {
        endpoint_state = 0; ep = awl_audio_protocol_v1_get_audio(audio, surface);
        awl_audio_window_v1_add_listener(ep, &ep_l, NULL); wait_flag(&endpoint_state);
        if (endpoint_state == 1) break;
        awl_audio_window_v1_destroy(ep); ep = NULL; pump(100, 0);
    }
    if (!ep) { fprintf(stderr, "Activity unavailable status=%d\n", endpoint_state); return 1; }
    printf("endpoint ready\n");
    if (list) {
        for (int dir = 0; dir <= 1; dir++) {
            response = 0; awl_audio_window_v1_get_device_count(ep, dir); wait_flag(&response);
            printf("direction=%s count=%d\n", dir ? "input" : "output", device_count);
            for (int id = 0; id < device_count; id++) {
                printf("id=%d\n", id); response = 0;
                awl_audio_window_v1_get_device(ep, dir, id); wait_flag(&response);
            }
        }
    } else if (!strcmp(end, "cycles")) {
        // Leave each Wayland stream alive until after the fd is closed. This
        // catches leaked duplicate client ends and unstarted capture workers.
        struct awl_audio_stream_v1 *retained[24] = {0};
        for (int i = 0; i < 24; i++) {
            stream_state = 0;
            struct awl_audio_stream_v1 *s = awl_audio_window_v1_create_stream(ep, input, dev, fmt, rate, mask);
            awl_audio_stream_v1_add_listener(s, &stream_l, NULL); wait_flag(&stream_state);
            if (stream_state != 1) { fprintf(stderr, "cycle %d failed status=%d\n", i, stream_status); failed = 1; awl_audio_stream_v1_destroy(s); break; }
            close(audio_fd); audio_fd = -1;
            uint64_t until = now_ms() + 60;
            while (now_ms() < until) pump(10, 0);
            retained[i] = s;
        }
        for (int i = 0; i < 24; i++)
            if (retained[i]) awl_audio_stream_v1_destroy(retained[i]);
        printf("24 create/close cycles without start: %s\n", failed ? "FAIL" : "PASS");
    } else {
        struct awl_audio_stream_v1 *stream = awl_audio_window_v1_create_stream(ep, input,
                !strcmp(end, "invalid-id") ? UINT32_MAX : (uint32_t)dev,
                !strcmp(end, "invalid-spec") ? 99 : fmt, rate, mask);
        awl_audio_stream_v1_add_listener(stream, &stream_l, NULL); wait_flag(&stream_state);
        if (!strcmp(end, "invalid-id") || !strcmp(end, "invalid-spec")) {
            int expected = !strcmp(end, "invalid-id") ? 2 : 3;
            printf("creation status=%d expected=%d\n", stream_status, expected);
            failed = stream_state != -1 || stream_status != expected;
            if (audio_fd >= 0) { close(audio_fd); audio_fd = -1; }
        } else if (stream_state != 1) {
            fprintf(stderr, "creation failed status=%d\n", stream_status); failed = 1;
        } else {
            printf("stream ready direction=%d id=%d format=%d rate=%d mask=0x%x\n", input, dev, fmt, rate, mask);
            if (input) {
                uint64_t until = now_ms() + 300;
                while (now_ms() < until) {
                    if (pump(20, POLLIN) & (POLLIN | POLLHUP | POLLERR)) {
                        fprintf(stderr, "capture data/disconnect before start\n"); return 1;
                    }
                }
                printf("PASS no PCM before start_stream (300 ms)\n");
                // pump has already registered this fd. Start only now.
                if (strcmp(end, "no-start")) {
                    awl_audio_stream_v1_start_stream(stream);
                    awl_audio_stream_v1_start_stream(stream); // idempotence
                    wl_display_flush(display);
                }
            }
            int width = fmt == 1 ? 2 : fmt == 2 ? 3 : 4;
            int channels = __builtin_popcount((unsigned)mask), frame = width * channels;
            unsigned char pcm[65536]; size_t len = 0, offset = 0, carry = 0;
            uint64_t total = 0, samples = 0, generated = 0;
            double squares = 0, peak = 0;
            int disconnected = 0;
            uint64_t until = now_ms() + seconds * 1000;
            while (now_ms() < until && !window_closed) {
                short ev = pump(20, input ? POLLIN : POLLOUT);
                if (ev & (POLLHUP | POLLERR)) {
                    disconnected = 1;
                    if (strcmp(end, "external")) { fprintf(stderr, "unexpected stream disconnect\n"); failed = 1; }
                    break;
                }
                if (input && (ev & POLLIN)) {
                    ssize_t n = read(audio_fd, pcm + carry, sizeof(pcm) - carry);
                    if (n <= 0) { if (n < 0 && errno == EAGAIN) continue; failed = 1; break; }
                    if (!total) printf("PCM active\n");
                    total += n; size_t size = carry + n, whole = size / width * width;
                    for (size_t i = 0; i < whole; i += width) {
                        double v = sample(pcm + i, fmt); squares += v * v; if (fabs(v) > peak) peak = fabs(v); samples++;
                    }
                    carry = size - whole; memmove(pcm, pcm + whole, carry);
                } else if (!input && (ev & POLLOUT)) {
                    if (offset == len) {
                        len = (sizeof(pcm) / frame < 480 ? sizeof(pcm) / frame : 480) * frame; offset = 0;
                        for (size_t i = 0; i < len; i += frame, generated++) {
                            double v = sin(2 * 3.141592653589793 * 440 * generated / rate) * 0.08;
                            for (int ch = 0; ch < channels; ch++) {
                                unsigned char *p = pcm + i + ch * width;
                                if (fmt == 1) { int16_t x = v * 32767; memcpy(p, &x, 2); }
                                else if (fmt == 2) { int32_t x = v * 8388607; p[0] = x; p[1] = x >> 8; p[2] = x >> 16; }
                                else if (fmt == 3) { int32_t x = v * 2147483647; memcpy(p, &x, 4); }
                                else { float x = v; memcpy(p, &x, 4); }
                            }
                        }
                    }
                    ssize_t n = send(audio_fd, pcm + offset, len - offset, MSG_NOSIGNAL);
                    if (n > 0) { if (!total) printf("PCM active\n"); total += n; offset += n; }
                    else if (n < 0 && errno != EAGAIN && errno != EINTR) { failed = 1; break; }
                }
            }
            printf("PCM bytes=%llu rms=%.6f peak=%.6f\n", (unsigned long long)total,
                    samples ? sqrt(squares / samples) : 0, peak);
            if (!strcmp(end, "no-start")) {
                if (total) failed = 1;
                printf("unstarted capture bytes=%llu\n", (unsigned long long)total);
            } else if (!total) failed = 1;
            if (!strcmp(end, "external")) {
                printf("external interruption -> socket HUP: %s\n", disconnected ? "PASS" : "FAIL");
                if (!disconnected) failed = 1;
                close(audio_fd); audio_fd = -1;
            } else if (!strcmp(end, "peer")) {
                close(audio_fd); audio_fd = -1; pump(200, 0);
                printf("client socket closed\n");
            } else {
                if (!strcmp(end, "window")) { xdg_toplevel_destroy(toplevel); toplevel = NULL; }
                else { awl_audio_window_v1_destroy(ep); ep = NULL; }
                wl_display_flush(display);
                int hup = 0; uint64_t deadline = now_ms() + 3000;
                while (!hup && now_ms() < deadline) {
                    short ev = pump(20, POLLIN);
                    if (ev & (POLLHUP | POLLERR)) hup = 1;
                    if (ev & POLLIN) { ssize_t n = recv(audio_fd, pcm, sizeof(pcm), MSG_DONTWAIT); if (n == 0) hup = 1; }
                }
                printf("%s close -> socket HUP: %s\n", end, hup ? "PASS" : "FAIL");
                if (!hup) failed = 1;
                close(audio_fd); audio_fd = -1;
            }
        }
        awl_audio_stream_v1_destroy(stream);
    }
    if (ep) awl_audio_window_v1_destroy(ep);
    if (toplevel) xdg_toplevel_destroy(toplevel);
    xdg_surface_destroy(xs); wl_surface_destroy(surface);
    wl_display_flush(display); wl_display_disconnect(display);
    munmap(map, 320 * 240 * 4);
    printf("%s\n", failed ? "FAIL" : "PASS");
    return failed ? 1 : 0;
}
