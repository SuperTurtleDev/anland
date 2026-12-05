#define _GNU_SOURCE
#include "display_consumer.h"
#include "anland_de_backend.h"
#include "anland_hdr.h"
#include "display_daemon.h"

#include <dirent.h>
#include <errno.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <unistd.h>

#define CHECK(expr) do { \
    if (!(expr)) { \
        fprintf(stderr, "%s:%d: %s (errno=%d)\n", __FILE__, __LINE__, #expr, errno); \
        exit(EXIT_FAILURE); \
    } \
} while (0)

static char g_test_dir[64];
static char g_test_sock[108];

static void cleanup_test_dir(void)
{
    if (g_test_sock[0])
        unlink(g_test_sock);
    if (g_test_dir[0])
        rmdir(g_test_dir);
}

struct pre_release_probe {
    anland_device *device;
    int count;
};

static void count_pre_release(void *userdata)
{
    struct pre_release_probe *probe = userdata;
    probe->count++;
    /* The hook must run while the consumer fds are still open, so the
     * compositor can detach them from its event loop before they close. */
    CHECK(anland_device_data_fd(probe->device) >= 0);
    CHECK(anland_device_direct_fence_fd(probe->device) >= 0);
}

static unsigned count_fds(void)
{
    DIR *dir = opendir("/proc/self/fd");
    CHECK(dir);
    unsigned count = 0;
    while (readdir(dir))
        count++;
    closedir(dir);
    return count;
}

static void *run_daemon(void *arg)
{
    daemon_run(arg);
    return NULL;
}

static void send_pool(display_ctx *consumer, int buffer, struct screen_info mode)
{
    struct buf_info info = {
        .width = mode.width, .height = mode.height, .format = mode.format,
        .stride = mode.width * 4,
    };
    CHECK(push_dmabufs(consumer, &buffer, &info, 1) == 0);
}

static anland_de_backend *add_display(display_ctx *primary, anland_device *primary_device,
                                     display_ctx **out, uint32_t id, uint32_t serial,
                                     const char *name, struct screen_info mode, int buffer)
{
    struct InputEvent add = {
        .type = INPUT_TYPE_DISPLAY_EVENT,
        .display_event = { .id = id, .action = DISPLAY_EVENT_ADD, .format = mode.format,
            .width = mode.width, .height = mode.height, .refresh_mhz = mode.refresh },
    };
    CHECK(push_input_event(primary, &add) == 0);
    anland_device_input_t event;
    CHECK(anland_device_poll_input(primary_device, &event, 1000) == 1);
    CHECK(event.type == INPUT_TYPE_DISPLAY_EVENT && event.display_event.id == id &&
          event.display_event.format == mode.format);

    const uint32_t args[] = { id, serial, 0 };
    CHECK(anland_device_request_resources(primary_device, SERVICE_TYPE_DISPLAY, args) == 0);
    struct OutputEvent request;
    CHECK(poll_output_event(primary, &request, 1000) == 1);
    CHECK(request.type == OUTPUT_TYPE_RESOURCES_REQUEST);
    CHECK(request.resources_request.type == SERVICE_TYPE_DISPLAY &&
          request.resources_request.args[0] == id && request.resources_request.args[1] == serial);

    int sent[DISPLAY_DIRECT_FDS], got[DISPLAY_DIRECT_FDS], count;
    CHECK(create_display_ctx_direct(out, sent) == 0);
    CHECK(get_audio_fd(*out) == -1);
    CHECK(send_display_resources(primary, id, serial, sent) == 0);
    for (int i = 0; i < DISPLAY_DIRECT_FDS; i++)
        close(sent[i]);

    CHECK(anland_device_poll_input(primary_device, &event, 1000) == 1);
    CHECK(event.type == INPUT_TYPE_RESOURCE && event.resource.type == SERVICE_TYPE_DISPLAY);
    CHECK(event.resource.fdnum == DISPLAY_DIRECT_FDS && event.resource.id == id &&
          event.resource.serial == serial);
    CHECK(anland_device_read_fds(primary_device, got, DISPLAY_DIRECT_FDS, &count, 1000) == 1);
    CHECK(count == DISPLAY_DIRECT_FDS);
    anland_de_backend *display = anland_de_backend_create_from_fds(got, &mode, name);
    CHECK(display);
    anland_device *device = anland_de_backend_device(display);
    CHECK(!anland_device_is_primary(device));
    CHECK(anland_device_direct_fence_fd(device) >= 0);
    CHECK(anland_device_connect_result(device) == ANLAND_DEVICE_CONNECT_NO_CONSUMER);
    CHECK(anland_de_backend_reconnect(display) == -1 && errno == EAGAIN);
    send_pool(*out, buffer, mode);
    CHECK(anland_de_backend_reconnect(display) == 0);

    CHECK(!anland_device_is_daemon_alive(device) && anland_device_audio_fd(device) == -1);
    anland_device_output_t output;
    CHECK(anland_device_get_outputs(device, &output, 1) == 1);
    CHECK(output.connected && !output.primary && output.refresh_mhz == mode.refresh &&
          output.format == mode.format);
    CHECK(strcmp(output.name, name) == 0 && output.width == mode.width && output.height == mode.height);
    return display;
}

static void start_frame(display_ctx *consumer, anland_de_backend *display)
{
    anland_layer_id layer;
    CHECK(anland_de_backend_add_window(display, 1, "output", &layer) == 0);
    anland_de_target_t target;
    CHECK(anland_de_backend_get_writable_target(display, &target) == -1);
    CHECK(select_dmabuf(consumer, 0) == 0);
    CHECK(anland_de_backend_pump(display, 0) == 0);
    anland_scene_event_t events[ANLAND_SCENE_EVENT_QUEUE];
    size_t count;
    CHECK(anland_de_backend_dispatch(display, events, ANLAND_SCENE_EVENT_QUEUE, &count) == 0);
    CHECK(anland_de_backend_get_writable_target(display, &target) == 0 && target.index == 0);

    int fence = eventfd(1, EFD_CLOEXEC);
    CHECK(fence >= 0);
    anland_layer_state_t state = {
        .layer_id = layer, .buffer_id = 1, .visible = true, .opacity = 1,
        .destination = { .width = target.width, .height = target.height }, .acquire_fence_fd = fence,
    };
    CHECK(anland_de_backend_commit(display, &state, 1, NULL) == 0);
    close(fence);
    CHECK(anland_de_backend_present(display) == 0);
}

static void finish_frame(display_ctx *consumer, anland_de_backend *display)
{
    int fence;
    CHECK(wait_render_done(consumer, -1, &fence) == 1 && fence >= 0);
    eventfd_t value;
    CHECK(eventfd_read(fence, &value) == 0 && value == 1);
    close(fence);
    CHECK(select_dmabuf(consumer, 0) == 0);
    CHECK(anland_de_backend_pump(display, 0) == 0);

    anland_scene_event_t events[ANLAND_SCENE_EVENT_QUEUE];
    size_t count;
    CHECK(anland_de_backend_dispatch(display, events, ANLAND_SCENE_EVENT_QUEUE, &count) == 0);
    bool presented = false;
    for (size_t i = 0; i < count; i++) {
        presented |= events[i].type == ANLAND_SCENE_EVENT_PRESENTED;
        if (events[i].type == ANLAND_SCENE_EVENT_BUFFER_RELEASED && events[i].u.released.release_fence_fd >= 0)
            close(events[i].u.released.release_fence_fd);
    }
    CHECK(presented);
}

struct idle_display {
    display_ctx *consumer;
    atomic_bool done;
};

static void *wait_for_idle_display(void *arg)
{
    struct idle_display *idle = arg;
    int fence;
    CHECK(wait_render_done(idle->consumer, -1, &fence) == -1 && fence == -1);
    atomic_store(&idle->done, true);
    return NULL;
}

int main(void)
{
    const unsigned initial_fds = count_fds();
    char directory[] = "/tmp/anland-direct-test-XXXXXX";
    CHECK(mkdtemp(directory));
    snprintf(g_test_dir, sizeof(g_test_dir), "%s", directory);
    char path[108];
    CHECK(snprintf(path, sizeof(path), "%s/display.sock", directory) < (int)sizeof(path));
    snprintf(g_test_sock, sizeof(g_test_sock), "%s", path);
    atexit(cleanup_test_dir);
    daemon_ctx *daemon;
    CHECK(daemon_create(&daemon, path) == 0);
    pthread_t worker;
    CHECK(pthread_create(&worker, NULL, run_daemon, daemon) == 0);

    int buffer = memfd_create("test-buffer", MFD_CLOEXEC);
    CHECK(buffer >= 0);
    display_ctx *primary;
    CHECK(connect_to_deamon(&primary, path) == 0);
    struct screen_info primary_mode = { 640, 480, 1, 120000 };
    CHECK(set_screen_info(primary, primary_mode.width, primary_mode.height, primary_mode.format, primary_mode.refresh) == 0);
    send_pool(primary, buffer, primary_mode);

    anland_de_backend_config_t config = { .present.endpoint = path };
    anland_de_backend *primary_display = anland_de_backend_create(&config);
    CHECK(primary_display);
    for (int attempt = 0; ; ++attempt) {
        /* Generous bound: sanitizer/slow CI hosts can take well over 200ms. */
        CHECK(attempt < 2000);
        if (anland_de_backend_reconnect(primary_display) == 0)
            break;
        CHECK(select_dmabuf(primary, 0) == 0);
        usleep(1000);
    }
    anland_device *primary_device = anland_de_backend_device(primary_display);
    CHECK(anland_device_is_primary(primary_device));
    CHECK(anland_device_direct_fence_fd(primary_device) == -1);
    CHECK(anland_device_is_daemon_alive(primary_device) && anland_device_audio_fd(primary_device) >= 0);

    /* Invalid peer_fds must fail cleanly without tearing down the primary channel. */
    int bad_fds[DISPLAY_DIRECT_FDS] = { -1, -1, -1, -1 };
    CHECK(send_display_resources(primary, 99, 1, bad_fds) == -1 && errno == EBADF);
    CHECK(anland_device_is_connected(primary_device));

    /* Active primary can report unavailable resources via INPUT_TYPE_RESOURCE_INVALID. */
    CHECK(send_display_resources(primary, 99, 2, NULL) == 0);
    anland_device_input_t invalid_ev;
    CHECK(anland_device_poll_input(primary_device, &invalid_ev, 1000) == 1);
    CHECK(invalid_ev.type == ANLAND_DEVICE_IN_RESOURCE_INVALID &&
          invalid_ev.resource.type == ANLAND_DEVICE_SERVICE_DISPLAY &&
          invalid_ev.resource.id == 99 && invalid_ev.resource.serial == 2);

    /* Direct context creation/pre-release edge cases: NULL out closes fds, pre_release fires on fallback. */
    {
        display_ctx *tmp_consumer = NULL;
        int tmp_peers[DISPLAY_DIRECT_FDS];
        CHECK(create_display_ctx_direct(&tmp_consumer, tmp_peers) == 0);
        CHECK(set_screen_info(tmp_consumer, 640, 480, 1, 60000) == -1 && errno == ENOTSUP);
        anland_de_backend *tmp_display = anland_de_backend_create_from_fds(
            tmp_peers, &(struct screen_info){640, 480, 1, 60000}, "ANLAND-TMP");
        CHECK(tmp_display);
        anland_device *tmp_dev = anland_de_backend_device(tmp_display);
        struct pre_release_probe probe = { .device = tmp_dev };
        anland_device_set_pre_release_cb(tmp_dev, count_pre_release, &probe);
        /* Pre-connect failure on direct channel must fire pre_release_cb before closing fds. */
        disconnect(tmp_consumer);
        CHECK(anland_device_connect_result(tmp_dev) == ANLAND_DEVICE_CONNECT_DAEMON_LOST);
        CHECK(probe.count == 1);
        anland_de_backend_destroy(tmp_display);

        /* display_ctx_from_fds(NULL, fds, ...) must still take and close all 4 fds. */
        extern int display_ctx_from_fds(display_ctx **out, const int fds[DISPLAY_DIRECT_FDS],
                                        const struct screen_info *info);
        CHECK(create_display_ctx_direct(&tmp_consumer, tmp_peers) == 0);
        CHECK(display_ctx_from_fds(NULL, tmp_peers, &(struct screen_info){640, 480, 1, 60000}) == -1 &&
              errno == EINVAL);
        disconnect(tmp_consumer);
    }

    display_ctx *secondary, *third;
    anland_de_backend *second_display = add_display(primary, primary_device, &secondary, 4, 10,
        "ANLAND-2", (struct screen_info){1280, 720, 43, 60000}, buffer);
    anland_de_backend *third_display = add_display(primary, primary_device, &third, 9, 11,
        "ANLAND-3", (struct screen_info){720, 1280, 1, 90000}, buffer);

    anland_device *second_device = anland_de_backend_device(second_display);
    struct InputEvent white = {
        .type = INPUT_TYPE_ACTION,
        .input_action = { .action = ANLAND_HDR_ACTION_SDR_WHITE, .value = 300 },
    };
    CHECK(push_input_event(secondary, &white) == 0);
    anland_device_input_t action;
    CHECK(anland_device_poll_input(second_device, &action, 1000) == 1);
    CHECK(action.type == ANLAND_DEVICE_IN_ACTION);
    CHECK(anland_device_hdr_sdr_white_nits(second_device) == 300);
    CHECK(anland_device_hdr_sdr_white_nits(primary_device) == ANLAND_HDR_SDR_WHITE_NITS);
    CHECK(anland_device_hdr_sdr_white_nits(anland_de_backend_device(third_display)) ==
          ANLAND_HDR_SDR_WHITE_NITS);

    /* Reopen on a direct secondary must fail without destroying the active session. */
    CHECK(anland_de_backend_reopen(second_display, path) == -1 && errno == ENOTSUP);
    CHECK(anland_device_is_connected(anland_de_backend_device(second_display)));

    start_frame(primary, primary_display);
    start_frame(secondary, second_display);
    start_frame(third, third_display);
    finish_frame(third, third_display);
    finish_frame(secondary, second_display);
    finish_frame(primary, primary_display);

    disconnect(secondary);
    CHECK(anland_device_poll_buffer_ready(second_device, 0) == -1);
    CHECK(!anland_device_is_connected(second_device));
    CHECK(anland_de_backend_reconnect(second_display) == -1 && errno == ENOTCONN);
    CHECK(anland_device_is_connected(primary_device));
    CHECK(anland_device_is_connected(anland_de_backend_device(third_display)));

    anland_de_backend_destroy(second_display);
    struct idle_display idle = { .consumer = third, .done = ATOMIC_VAR_INIT(false) };
    pthread_t idle_thread;
    CHECK(pthread_create(&idle_thread, NULL, wait_for_idle_display, &idle) == 0);
    usleep(5250000);
    CHECK(!atomic_load(&idle.done));
    anland_de_backend_destroy(third_display);
    CHECK(pthread_join(idle_thread, NULL) == 0);
    /* A torn-down direct channel has no way back: report ENOTCONN, not a
     * stale errno from an earlier call. */
    errno = 0;
    CHECK(select_dmabuf(third, 0) == -1 && errno == ENOTCONN);
    CHECK(send_display_resources(third, 9, 12, NULL) == -1 && errno == ENOTCONN);
    disconnect(third);
    disconnect(primary);
    anland_de_backend_destroy(primary_display);
    close(buffer);
    daemon_stop(daemon);
    CHECK(pthread_join(worker, NULL) == 0);
    daemon_destroy(daemon);
    CHECK(rmdir(directory) == 0);
    g_test_dir[0] = '\0';
    g_test_sock[0] = '\0';
    CHECK(count_fds() == initial_fds);
}
