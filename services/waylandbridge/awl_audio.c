/* Window-scoped audio control. PCM never enters the daemon. All resources
 * and listeners below run on their client's Wayland dispatch thread. */
#include "awl_internal.h"
#include "awl_audio_bridge.h"
#include "awl-audio-v1-server-protocol.h"
#include <unistd.h>

struct audio_window {
    void *host;
    int token, failed;
    struct wl_listener surface_gone;
    struct wl_list streams;
};
struct audio_stream {
    struct audio_window *window;
    struct wl_list link;
    int token, failed;
};
static void destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void call(struct audio_window *w, int op, int token, const int32_t *args,
                 struct awl_audio_reply *reply) {
    awl_audio_call(w->host, op, w->token, token, args, reply);
}
static void invalidate(struct audio_window *w) {
    if (w->host) {
        struct awl_audio_reply r;
        call(w, AUDIO_RELEASE, 0, NULL, &r);
        awl_audio_host_release(w->host);
        w->host = NULL;
    }
}
static void surface_gone(struct wl_listener *l, void *data) {
    struct audio_window *w = wl_container_of(l, w, surface_gone);
    wl_list_remove(&w->surface_gone.link);
    wl_list_init(&w->surface_gone.link);
    invalidate(w);
}
static void stream_free(struct wl_resource *res) {
    struct audio_stream *s = wl_resource_get_user_data(res);
    if (s->window) {
        struct awl_audio_reply r;
        call(s->window, AUDIO_CLOSE, s->token, NULL, &r);
    }
    wl_list_remove(&s->link);
    free(s);
}
static void stream_start(struct wl_client *c, struct wl_resource *res) {
    struct audio_stream *s = wl_resource_get_user_data(res);
    if (s->failed) { wl_resource_post_error(res, 3, "failed audio stream"); return; }
    if (s->window) {
        struct awl_audio_reply r;
        call(s->window, AUDIO_START, s->token, NULL, &r);
        /* Failure after ready is represented ONLY by socket closure. */
        if (r.status) call(s->window, AUDIO_CLOSE, s->token, NULL, &r);
    }
}
static const struct awl_audio_stream_v1_interface stream_impl = {stream_start, destroy};
static void window_free(struct wl_resource *res) {
    struct audio_window *w = wl_resource_get_user_data(res);
    invalidate(w);
    struct audio_stream *s, *tmp;
    wl_list_for_each_safe(s, tmp, &w->streams, link) {
        s->window = NULL;
        wl_list_remove(&s->link); wl_list_init(&s->link);
    }
    wl_list_remove(&w->surface_gone.link);
    free(w);
}
static bool valid(struct wl_resource *res, uint32_t dir) {
    struct audio_window *w = wl_resource_get_user_data(res);
    if (w->failed) { wl_resource_post_error(res, 3, "failed audio endpoint"); return false; }
    if (dir > 1) { wl_resource_post_error(res, 1, "invalid audio direction"); return false; }
    return true;
}
static void count(struct wl_client *c, struct wl_resource *res, uint32_t dir) {
    if (!valid(res, dir)) return;
    int32_t args[5] = {(int32_t)dir}; struct awl_audio_reply r;
    call(wl_resource_get_user_data(res), AUDIO_COUNT, 0, args, &r);
    awl_audio_window_v1_send_device_count(res, !r.status && r.count == 1 ? r.values[0] : 0);
}
static void query(struct wl_client *c, struct wl_resource *res, uint32_t dir, uint32_t id) {
    if (!valid(res, dir)) return;
    int32_t args[5] = {(int32_t)dir, (int32_t)id}; struct awl_audio_reply r;
    call(wl_resource_get_user_data(res), AUDIO_QUERY, 0, args, &r);
    if (!r.status && (r.count < 1 || (r.count - 1) % 3)) r.status = 6;
    if (!r.status) {
        awl_audio_window_v1_send_device(res, r.name, r.values[0]);
        for (int i = 1; i < r.count; i += 3)
            awl_audio_window_v1_send_spec(res, r.values[i], r.values[i+1], r.values[i+2]);
    }
    awl_audio_window_v1_send_device_done(res, r.status);
}
static void open_stream(struct wl_client *c, struct wl_resource *res, uint32_t id,
                        uint32_t dir, uint32_t dev, uint32_t fmt, uint32_t rate, uint32_t mask) {
    if (!valid(res, dir)) return;
    struct audio_window *w = wl_resource_get_user_data(res);
    struct audio_stream *s = calloc(1, sizeof(*s));
    struct wl_resource *obj = wl_resource_create(c, &awl_audio_stream_v1_interface, 1, id);
    if (!s || !obj) {
        free(s); if (obj) wl_resource_destroy(obj); wl_client_post_no_memory(c); return;
    }
    s->window = w; s->token = awl_audio_token();
    wl_list_insert(&w->streams, &s->link);
    wl_resource_set_implementation(obj, &stream_impl, s, stream_free);
    int32_t args[5] = {(int32_t)dir, (int32_t)dev, (int32_t)fmt, (int32_t)rate, (int32_t)mask};
    struct awl_audio_reply r;
    call(w, AUDIO_OPEN, s->token, args, &r);
    s->failed = r.status;
    if (r.status) awl_audio_stream_v1_send_failed(obj, r.status);
    else { awl_audio_stream_v1_send_ready(obj, r.fd); close(r.fd); }
}
static const struct awl_audio_window_v1_interface window_impl = {destroy, count, query, open_stream};
static void get_audio(struct wl_client *c, struct wl_resource *res, uint32_t id,
                      struct wl_resource *surface) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *surf = wl_resource_get_user_data(surface);
    bool ok = surf && wl_resource_get_client(surface) == c &&
              (surf->role == AWL_ROLE_TOPLEVEL || surf->role == AWL_ROLE_XWAYLAND);
    uint64_t win = ok ? surf->id : 0;
    pthread_rwlock_unlock(&g_srv.rwl);
    if (!ok) { wl_resource_post_error(res, 0, "audio requires own toplevel surface"); return; }
    struct audio_window *w = calloc(1, sizeof(*w));
    struct wl_resource *obj = wl_resource_create(c, &awl_audio_window_v1_interface, 1, id);
    if (!w || !obj) {
        free(w); if (obj) wl_resource_destroy(obj); wl_client_post_no_memory(c); return;
    }
    wl_list_init(&w->streams);
    w->surface_gone.notify = surface_gone;
    wl_resource_add_destroy_listener(surface, &w->surface_gone);
    w->token = awl_audio_token(); w->host = awl_audio_host_acquire(win);
    wl_resource_set_implementation(obj, &window_impl, w, window_free);
    struct awl_audio_reply r; call(w, AUDIO_SNAPSHOT, 0, NULL, &r);
    w->failed = r.status;
    if (r.status) awl_audio_window_v1_send_failed(obj, r.status);
    else awl_audio_window_v1_send_ready(obj);
}
static const struct awl_audio_protocol_v1_interface manager_impl = {destroy, get_audio};
static void bind_audio(struct wl_client *c, void *data, uint32_t version, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &awl_audio_protocol_v1_interface, 1, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &manager_impl, NULL, NULL);
}
void awl_audio_setup(void) {
    if (!wl_global_create(g_srv.display, &awl_audio_protocol_v1_interface, 1, NULL, bind_audio))
        LOGE("audio global create failed");
}
