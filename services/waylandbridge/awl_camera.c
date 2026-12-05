/* Camera control and SHM requests run on the client dispatch loop. */
#include "awl_internal.h"
#include "awl_audio_bridge.h"
#include "awl_camera_bridge.h"
#include "awl-camera-v1-server-protocol.h"
#include "awl_camera_shm.h"
#include <sys/socket.h>
#include <unistd.h>

struct camera_service {
    void *host;
    int token, failed;
    struct wl_listener surface_gone;
    struct wl_list streams;
};
struct camera_stream {
    struct camera_service *service;
    struct wl_resource *resource;
    struct wl_list link;
    struct wl_event_source *notification;
    int notify_fd;
    uint32_t format, width, height;
    size_t size;
    int token, failed, ended, pending;
    uint32_t serial;
};
static void destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void call(struct camera_service *s, int op, int token, const int32_t *args, struct awl_camera_reply *r) {
    awl_camera_call(s->host, op, s->token, token, args, -1, r);
}
static void result(struct camera_stream *s, uint32_t status, uint32_t sequence, uint32_t hi, uint32_t lo) {
    if (!s->pending) return;
    awl_camera_stream_v1_send_result(s->resource, s->serial, status, sequence, hi, lo);
    s->pending = 0;
}
static void end(struct camera_stream *s, int status) {
    if (s->ended || s->failed) return;
    s->ended = status;
    /* CLOSE joins the Activity writer before SHM can be reused. */
    if (s->service) { struct awl_camera_reply r; call(s->service, CAMERA_CLOSE, s->token, NULL, &r); }
    if (s->notification) { wl_event_source_remove(s->notification); s->notification = NULL; }
    if (s->notify_fd >= 0) { close(s->notify_fd); s->notify_fd = -1; }
    result(s, status, 0, 0, 0);
}
static void invalidate(struct camera_service *w) {
    struct camera_stream *s;
    wl_list_for_each(s, &w->streams, link) end(s, 1);
    if (w->host) {
        struct awl_camera_reply r; call(w, CAMERA_RELEASE, 0, NULL, &r);
        awl_audio_host_release(w->host); w->host = NULL;
    }
}
static void surface_gone(struct wl_listener *l, void *data) {
    struct camera_service *w = wl_container_of(l, w, surface_gone);
    wl_list_remove(&w->surface_gone.link); wl_list_init(&w->surface_gone.link);
    invalidate(w);
}
static int completed(int fd, uint32_t mask, void *data) {
    struct camera_stream *s = data;
    uint32_t values[4];
    ssize_t n = recv(fd, values, sizeof(values), MSG_DONTWAIT);
    if (n == sizeof(values) && values[0] <= 2) {
        result(s, values[0], values[1], values[2], values[3]);
        /* A failed SHM mapping can be retried. Native terminal errors remain
         * sticky in Camera2 and are reported by the next poll as well. */
    } else if (n >= 0 || (mask & (WL_EVENT_HANGUP | WL_EVENT_ERROR))) end(s, 2);
    wl_client_flush(wl_resource_get_client(s->resource));
    return 0;
}
static void stream_free(struct wl_resource *r) {
    struct camera_stream *s = wl_resource_get_user_data(r);
    if (s->notification) wl_event_source_remove(s->notification);
    if (s->notify_fd >= 0) close(s->notify_fd);
    if (s->service) { struct awl_camera_reply reply; call(s->service, CAMERA_CLOSE, s->token, NULL, &reply); }
    wl_list_remove(&s->link); free(s);
}
static void poll_frame(struct wl_client *c, struct wl_resource *r, uint32_t serial, int32_t fd) {
    struct camera_stream *s = wl_resource_get_user_data(r);
    if (s->pending) {
        close(fd); awl_camera_stream_v1_send_result(r, serial, 2, 0, 0, 0); return;
    }
    s->pending = 1; s->serial = serial;
    if (s->failed || s->ended) {
        close(fd); result(s, s->failed ? 2 : s->ended, 0, 0, 0); return;
    }
    struct awl_camera_reply reply = {.status = 8};
    if (awl_camera_shm_valid(fd, s->size))
        awl_camera_call(s->service->host, CAMERA_NEXT, s->service->token, s->token, NULL, fd, &reply);
    close(fd);
    if (reply.status) {
        result(s, reply.status == 10 ? 1 : 2, 0, 0, 0);
        if (reply.status != 8 && reply.status != 5) end(s, reply.status == 10 ? 1 : 2);
    }
}
static void torch(struct wl_resource *r, int enabled) {
    struct camera_stream *s = wl_resource_get_user_data(r);
    struct awl_camera_reply reply = {.status=1};
    int32_t args[6] = {enabled};
    if (!s->failed && !s->ended && s->service) call(s->service, CAMERA_TORCH, s->token, args, &reply);
    awl_camera_stream_v1_send_torch_result(r, reply.status);
}
static void torch_on(struct wl_client *c, struct wl_resource *r) { torch(r,1); }
static void torch_off(struct wl_client *c, struct wl_resource *r) { torch(r,0); }
static const struct awl_camera_stream_v1_interface stream_impl = {destroy, poll_frame, torch_on, torch_off};
static void service_free(struct wl_resource *r) {
    struct camera_service *w = wl_resource_get_user_data(r);
    invalidate(w);
    struct camera_stream *s, *tmp;
    wl_list_for_each_safe(s, tmp, &w->streams, link) {
        s->service = NULL; wl_list_remove(&s->link); wl_list_init(&s->link);
    }
    wl_list_remove(&w->surface_gone.link); free(w);
}
static bool valid(struct wl_resource *r) {
    struct camera_service *w = wl_resource_get_user_data(r);
    if (!w->failed) return true;
    wl_resource_post_error(r, 1, "failed camera service"); return false;
}
static void count(struct wl_client *c, struct wl_resource *r) {
    if (!valid(r)) return;
    struct awl_camera_reply reply; call(wl_resource_get_user_data(r), CAMERA_COUNT, 0, NULL, &reply);
    awl_camera_service_v1_send_camera_count(r, !reply.status && reply.count == 1 ? reply.values[0] : 0);
}
static void info(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    if (!valid(r)) return;
    int32_t a[6] = {(int32_t)id}; struct awl_camera_reply reply;
    call(wl_resource_get_user_data(r), CAMERA_INFO, 0, a, &reply);
    if (!reply.status && reply.count != 6) reply.status = 6;
    if (!reply.status) awl_camera_service_v1_send_camera(r, reply.name, reply.values[0], reply.values[1], reply.values[2], reply.values[3], reply.values[4], reply.values[5]);
    awl_camera_service_v1_send_camera_done(r, reply.status);
}
static void specs(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    if (!valid(r)) return;
    int32_t a[6] = {(int32_t)id}; struct awl_camera_reply reply;
    do {
        call(wl_resource_get_user_data(r), CAMERA_SPECS, 0, a, &reply);
        if (!reply.status && reply.count % 5) reply.status = 6;
        if (!reply.status) for (int i=0; i<reply.count; i+=5)
            awl_camera_service_v1_send_output_spec(r, reply.values[i], reply.values[i+1], reply.values[i+2], reply.values[i+3], reply.values[i+4]);
        a[1] += reply.count / 5;
    } while (!reply.status && reply.count == 4000);
    awl_camera_service_v1_send_specs_done(r, reply.status);
}
static void create_stream(struct wl_client *c, struct wl_resource *r, uint32_t id,
                          uint32_t camera, uint32_t format, uint32_t width, uint32_t height, uint32_t low, uint32_t high) {
    if (!valid(r)) return;
    struct camera_service *w = wl_resource_get_user_data(r);
    struct camera_stream *s = calloc(1, sizeof(*s));
    struct wl_resource *obj = wl_resource_create(c, &awl_camera_stream_v1_interface, 1, id);
    if (!s || !obj) { free(s); if (obj) wl_resource_destroy(obj); wl_client_post_no_memory(c); return; }
    s->service = w; s->resource = obj; s->token = awl_audio_token();
    s->notify_fd = -1; s->format = format; s->width = width; s->height = height;
    s->size = awl_camera_size(format, width, height);
    wl_list_insert(&w->streams, &s->link);
    wl_resource_set_implementation(obj, &stream_impl, s, stream_free);
    int32_t a[6] = {(int32_t)camera, (int32_t)format, (int32_t)width, (int32_t)height, (int32_t)low, (int32_t)high};
    struct awl_camera_reply reply = {.status = 3};
    int pair[2] = {-1,-1};
    if (s->size) {
        reply.status = 6;
        if (!socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, pair)) {
            awl_camera_call(w->host, CAMERA_OPEN, w->token, s->token, a, pair[1], &reply);
            close(pair[1]);
            if (!reply.status) {
                s->notify_fd = pair[0];
                s->notification = wl_event_loop_add_fd(awl_client_loop(c), pair[0], WL_EVENT_READABLE, completed, s);
                if (!s->notification) {
                    call(w, CAMERA_CLOSE, s->token, NULL, &reply); reply.status = 6;
                    close(s->notify_fd); s->notify_fd = -1;
                }
            } else close(pair[0]);
        }
    }
    s->failed = reply.status;
    if (s->failed) awl_camera_stream_v1_send_failed(obj, s->failed);
    else {
        int planar = format == AWL_CAMERA_I420;
        awl_camera_stream_v1_send_layout(obj, format, width, height, s->size, width,
            planar ? width/2 : width, planar ? width/2 : 0, width*height, planar ? width*height*5/4 : 0);
        awl_camera_stream_v1_send_ready(obj);
    }
}
static const struct awl_camera_service_v1_interface service_impl = {destroy, count, info, specs, create_stream};
static void start_service(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *surface) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *surf = wl_resource_get_user_data(surface);
    bool ok = surf && wl_resource_get_client(surface) == c &&
        (surf->role == AWL_ROLE_TOPLEVEL || surf->role == AWL_ROLE_XWAYLAND);
    uint64_t win = ok ? surf->id : 0;
    pthread_rwlock_unlock(&g_srv.rwl);
    if (!ok) { wl_resource_post_error(r, 0, "camera requires own toplevel surface"); return; }
    struct camera_service *w = calloc(1, sizeof(*w));
    struct wl_resource *obj = wl_resource_create(c, &awl_camera_service_v1_interface, 1, id);
    if (!w || !obj) { free(w); if (obj) wl_resource_destroy(obj); wl_client_post_no_memory(c); return; }
    wl_list_init(&w->streams); w->surface_gone.notify = surface_gone;
    wl_resource_add_destroy_listener(surface, &w->surface_gone);
    w->token = awl_audio_token(); w->host = awl_audio_host_acquire(win);
    wl_resource_set_implementation(obj, &service_impl, w, service_free);
    struct awl_camera_reply reply; call(w, CAMERA_SNAPSHOT, 0, NULL, &reply);
    w->failed = reply.status;
    if (w->failed) awl_camera_service_v1_send_failed(obj, w->failed);
    else awl_camera_service_v1_send_ready(obj);
}
static const struct awl_camera_protcol_v1_interface manager_impl = {destroy, start_service};
static void bind_camera(struct wl_client *c, void *data, uint32_t version, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &awl_camera_protcol_v1_interface, 1, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &manager_impl, NULL, NULL);
}
void awl_camera_setup(void) {
    if (!wl_global_create(g_srv.display, &awl_camera_protcol_v1_interface, 1, NULL, bind_camera)) LOGE("camera global create failed");
}
