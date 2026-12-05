/* Camera control and resource creation run on the client's dispatch loop.
 * Stable wl_buffers wrap AHB storage; per-frame ownership ends on app return. */
#include "awl_internal.h"
#include "awl_audio_bridge.h"
#include "awl_camera_bridge.h"
#include "awl-camera-v1-server-protocol.h"

struct camera_service {
    void *host;
    int token, failed;
    struct wl_listener surface_gone;
    struct wl_list streams;
};
struct camera_stream {
    struct camera_service *service;
    struct wl_resource *resource;
    struct wl_list link, buffers;
    struct wl_event_source *timer;
    int token, failed, ended;
};
struct camera_buffer {
    struct camera_stream *stream;
    struct wl_resource *resource;
    struct wl_list link;
    uint64_t id;
    void *lease;
};
static void destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void call(struct camera_service *s, int op, int token, const int32_t *args, struct awl_camera_reply *r) {
    awl_camera_call(s->host, op, s->token, token, args, r);
}
static void end(struct camera_stream *s, int reason) {
    if (s->ended || s->failed) return;
    s->ended = 1;
    if (s->timer) { wl_event_source_remove(s->timer); s->timer = NULL; }
    if (s->service) { struct awl_camera_reply r; call(s->service, CAMERA_CLOSE, s->token, NULL, &r); }
    awl_camera_stream_v1_send_ended(s->resource, reason);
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
static void buffer_free(struct wl_resource *r) {
    struct awl_buffer *b = wl_resource_get_user_data(r);
    struct camera_buffer *cb = b->native_owner;
    if (cb->stream && !cb->stream->ended) end(cb->stream, 5);
    if (cb->lease) awl_camera_return(cb->lease);
    wl_list_remove(&cb->link); free(cb);
    awl_surface_buffer_gone(r);
    pthread_mutex_lock(&g_bufref_lock); b->resource = NULL; pthread_mutex_unlock(&g_bufref_lock);
    wl_resource_set_user_data(r, NULL); awl_buffer_unref(b);
}
static const struct wl_buffer_interface buffer_impl = {destroy};
static int poll_frame(void *data) {
    struct camera_stream *s = data;
    struct camera_service *w = s->service;
    struct awl_camera_reply r; call(w, CAMERA_NEXT, s->token, NULL, &r);
    if (r.status || r.count == 1) { end(s, r.status ? 2 : r.values[0]); return 0; }
    if (r.count == 3 && r.buffer) {
        struct wl_client *c = wl_resource_get_client(s->resource);
        uint64_t id = awl_camera_buffer_id(r.buffer);
        struct camera_buffer *cb, *found = NULL;
        wl_list_for_each(cb, &s->buffers, link) if (cb->id == id) { found = cb; break; }
        if (!id || (found && found->lease)) {
            awl_camera_drop(w->host, w->token, s->token, r.values[0], r.buffer);
            end(s, 5); return 0;
        }
        void *lease = awl_camera_lease(w->host, w->token, s->token, r.values[0], r.buffer);
        if (!lease) {
            awl_camera_drop(w->host, w->token, s->token, r.values[0], r.buffer);
            end(s, 5); wl_client_post_no_memory(c); return 0;
        }
        if (!found) {
            struct awl_buffer *b = calloc(1, sizeof(*b));
            cb = calloc(1, sizeof(*cb));
            struct wl_resource *obj = b && cb ? wl_resource_create(c, &wl_buffer_interface, 1, 0) : NULL;
            if (!obj) {
                free(b); free(cb); awl_camera_return(lease);
                end(s, 5); wl_client_post_no_memory(c); return 0;
            }
            cb->id = id; cb->stream = s; cb->resource = obj;
            wl_list_insert(&s->buffers, &cb->link);
            b->resource = obj; atomic_init(&b->refs, 1); b->dmabuf_fd = -1;
            awl_camera_buffer_ref(r.buffer); /* wrapper lifetime, independent of each acquire */
            b->native_buffer = r.buffer; b->native_cookie = r.buffer;
            b->native_destroy = awl_camera_buffer_unref; b->native_owner = cb;
            awl_camera_buffer_size(r.buffer, &b->width, &b->height);
            b->drm_format = 0x34325258; /* opacity only; storage stays a native PRIVATE AHB */
            wl_resource_set_implementation(obj, &buffer_impl, b, buffer_free);
            awl_camera_stream_v1_send_buffer(s->resource, obj);
            found = cb;
        }
        found->lease = lease;
        awl_camera_stream_v1_send_frame(s->resource, found->resource, r.values[0], r.values[1], r.values[2]);
    } else if (r.count) { end(s, 5); return 0; }
    wl_client_flush(wl_resource_get_client(s->resource));
    wl_event_source_timer_update(s->timer, 10);
    return 0;
}
static void stream_free(struct wl_resource *r) {
    struct camera_stream *s = wl_resource_get_user_data(r);
    if (s->timer) wl_event_source_remove(s->timer);
    if (s->service) { struct awl_camera_reply reply; call(s->service, CAMERA_CLOSE, s->token, NULL, &reply); }
    struct camera_buffer *cb, *tmp;
    wl_list_for_each_safe(cb, tmp, &s->buffers, link) {
        if (cb->lease) { awl_camera_return(cb->lease); cb->lease = NULL; }
        cb->stream = NULL; wl_list_remove(&cb->link); wl_list_init(&cb->link);
    }
    wl_list_remove(&s->link); free(s);
}
static void start(struct wl_client *c, struct wl_resource *r) {
    struct camera_stream *s = wl_resource_get_user_data(r);
    if (s->failed) { wl_resource_post_error(r, 1, "failed camera stream"); return; }
    if (s->ended) return;
    struct awl_camera_reply reply; call(s->service, CAMERA_START, s->token, NULL, &reply);
    if (reply.status) end(s, reply.status == 4 ? 4 : 3);
}
static void stop(struct wl_client *c, struct wl_resource *r) {
    struct camera_stream *s = wl_resource_get_user_data(r);
    if (s->failed) { wl_resource_post_error(r, 1, "failed camera stream"); return; }
    if (s->ended) return;
    struct awl_camera_reply reply; call(s->service, CAMERA_STOP, s->token, NULL, &reply);
    /* Pull the first terminal reason; Android may already have ended it. */
    call(s->service, CAMERA_NEXT, s->token, NULL, &reply);
    end(s, !reply.status && reply.count == 1 ? reply.values[0] : 2);
}
static void release_buffer(struct wl_client *c, struct wl_resource *r, struct wl_resource *buffer) {
    struct camera_stream *s = wl_resource_get_user_data(r);
    if (!wl_resource_instance_of(buffer, &wl_buffer_interface, &buffer_impl)) {
        wl_resource_post_error(r, 2, "not a camera buffer"); return;
    }
    struct awl_buffer *b = wl_resource_get_user_data(buffer);
    struct camera_buffer *cb = b->native_owner;
    if (cb->stream != s || !cb->lease) { wl_resource_post_error(r, 2, "buffer is not owned by this stream's client"); return; }
    /* The app owns consumer synchronization. Returning is immediate, regardless
     * of compositor references: the camera service never waits for a GPU. */
    awl_camera_return(cb->lease); cb->lease = NULL;
}
bool awl_camera_buffer_valid(struct wl_resource *r) {
    if (!r || !wl_resource_instance_of(r, &wl_buffer_interface, &buffer_impl)) return true;
    struct awl_buffer *b = wl_resource_get_user_data(r);
    struct camera_buffer *cb = b->native_owner;
    if (cb->lease) return true;
    wl_resource_post_error(r, 2, "camera buffer has not been acquired by the app"); return false;
}
static const struct awl_camera_stream_v1_interface stream_impl = {start, stop, destroy, release_buffer};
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
    if (!reply.status && reply.count != 4) reply.status = 6;
    if (!reply.status) awl_camera_service_v1_send_camera(r, reply.name, reply.values[0], reply.values[1], reply.values[2], reply.values[3]);
    awl_camera_service_v1_send_camera_done(r, reply.status);
}
static void specs(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    if (!valid(r)) return;
    int32_t a[6] = {(int32_t)id}; struct awl_camera_reply reply;
    call(wl_resource_get_user_data(r), CAMERA_SPECS, 0, a, &reply);
    if (!reply.status && reply.count % 5) reply.status = 6;
    if (!reply.status) for (int i=0; i<reply.count; i+=5)
        awl_camera_service_v1_send_output_spec(r, reply.values[i], reply.values[i+1], reply.values[i+2], reply.values[i+3], reply.values[i+4]);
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
    wl_list_init(&s->buffers);
    wl_list_insert(&w->streams, &s->link);
    wl_resource_set_implementation(obj, &stream_impl, s, stream_free);
    int32_t a[6] = {(int32_t)camera, (int32_t)format, (int32_t)width, (int32_t)height, (int32_t)low, (int32_t)high};
    struct awl_camera_reply reply; call(w, CAMERA_OPEN, s->token, a, &reply);
    if (!reply.status) {
        s->timer = wl_event_loop_add_timer(awl_client_loop(c), poll_frame, s);
        if (!s->timer) { call(w, CAMERA_CLOSE, s->token, NULL, &reply); reply.status = 6; }
    }
    s->failed = reply.status;
    if (s->failed) awl_camera_stream_v1_send_failed(obj, s->failed);
    else { awl_camera_stream_v1_send_ready(obj); wl_event_source_timer_update(s->timer, 10); }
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
