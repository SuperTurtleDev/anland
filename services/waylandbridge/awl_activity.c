#include "awl_internal.h"
#include "awl-activity-protocol-v1-server-protocol.h"
#include <errno.h>
#include <sys/socket.h>
#include <unistd.h>

struct subscription {
    struct wl_list link;
    struct wl_resource *resource;
    struct wl_event_source *completion;
    int fd;
    uint32_t serial, hi, lo, enabled;
};
static struct wl_list subscriptions;
/* Lock order: topology rwl -> lock. Resource lifetime and all async sends
 * share lock; never call the Android adapter while holding either lock. */
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

void awl_activity_state(uint64_t id, int ready, int enabled, uint64_t generation) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *root = awl_surface_by_id(id);
    if (root) {
        pthread_mutex_lock(&lock);
        bool changed = root->activity_ready != !!ready;
        root->activity_ready = !!ready;
        root->activity_egl = !!enabled;
        root->activity_generation = generation;
        struct subscription *s;
        wl_list_for_each(s, &subscriptions, link) {
            if (!changed || wl_resource_get_client(s->resource) != wl_resource_get_client(root->resource)) continue;
            if (ready) awl_activity_protocol_v1_send_ready(s->resource, root->resource, id >> 32, id, enabled);
            else awl_activity_protocol_v1_send_left(s->resource, id >> 32, id);
            wl_client_flush(wl_resource_get_client(s->resource));
        }
        pthread_mutex_unlock(&lock);
    }
    pthread_rwlock_unlock(&g_srv.rwl);
}

uint64_t awl_activity_query_root(struct wl_client *client, int *count) {
    uint64_t id=0;*count=0;
    pthread_rwlock_rdlock(&g_srv.rwl);pthread_mutex_lock(&lock);
    struct awl_surface *root;
    wl_list_for_each(root,&g_srv.surfaces,link)
        if(root->activity_ready && wl_resource_get_client(root->resource)==client){id=root->id;(*count)++;}
    pthread_mutex_unlock(&lock);pthread_rwlock_unlock(&g_srv.rwl);return id;
}

static void close_completion(struct subscription *s) {
    if (s->completion) { wl_event_source_remove(s->completion); s->completion = NULL; }
    if (s->fd >= 0) { close(s->fd); s->fd = -1; }
}
static int complete(int fd, uint32_t mask, void *data) {
    struct subscription *s = data;
    uint32_t status = AWL_ACTIVITY_PROTOCOL_V1_STATUS_FAILED;
    ssize_t n;
    do { n = recv(fd, &status, sizeof(status), MSG_DONTWAIT); } while (n < 0 && errno == EINTR);
    if (n < 0 && errno == EAGAIN && !(mask & (WL_EVENT_HANGUP | WL_EVENT_ERROR))) return 0;
    if (n != sizeof(status) || status > AWL_ACTIVITY_PROTOCOL_V1_STATUS_FAILED)
        status = AWL_ACTIVITY_PROTOCOL_V1_STATUS_FAILED;
    close_completion(s);
    awl_activity_protocol_v1_send_egl_result(s->resource, s->serial, s->hi, s->lo, status, status ? 0 : s->enabled);
    wl_client_flush(wl_resource_get_client(s->resource));
    return 0;
}
static void destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void set_egl(struct wl_client *c, struct wl_resource *r,
                    uint32_t serial, uint32_t hi, uint32_t lo, uint32_t enabled) {
    struct subscription *s = wl_resource_get_user_data(r);
    uint64_t id = ((uint64_t)hi << 32) | lo;
    uint32_t status = 0;
    uint64_t generation = 0;
    pthread_rwlock_rdlock(&g_srv.rwl);
    pthread_mutex_lock(&lock);
    struct awl_surface *root = awl_surface_by_id(id);
    if (enabled > 1) status = AWL_ACTIVITY_PROTOCOL_V1_STATUS_INVALID_ARGS;
    else if (!root || wl_resource_get_client(root->resource) != c ||
             (root->role != AWL_ROLE_TOPLEVEL && root->role != AWL_ROLE_XWAYLAND))
        status = AWL_ACTIVITY_PROTOCOL_V1_STATUS_INVALID_ROOT;
    else if (!root->activity_ready) status = AWL_ACTIVITY_PROTOCOL_V1_STATUS_UNAVAILABLE;
    else if (s->completion) status = AWL_ACTIVITY_PROTOCOL_V1_STATUS_BUSY;
    else generation = root->activity_generation;
    pthread_mutex_unlock(&lock);
    pthread_rwlock_unlock(&g_srv.rwl);
    if (!status) {
        s->fd = awl_activity_set_egl_start(id, enabled, generation);
        if (s->fd < 0) status = AWL_ACTIVITY_PROTOCOL_V1_STATUS_UNAVAILABLE;
        else {
            s->serial = serial; s->hi = hi; s->lo = lo; s->enabled = enabled;
            s->completion = wl_event_loop_add_fd(awl_client_loop(c), s->fd, WL_EVENT_READABLE, complete, s);
            if (!s->completion) { close_completion(s); wl_resource_post_no_memory(r); }
            return;
        }
    }
    awl_activity_protocol_v1_send_egl_result(r, serial, hi, lo, status, 0);
}
static const struct awl_activity_protocol_v1_interface impl = { destroy, set_egl };
static void free_subscription(struct wl_resource *r) {
    struct subscription *s = wl_resource_get_user_data(r);
    pthread_mutex_lock(&lock);
    wl_list_remove(&s->link);
    pthread_mutex_unlock(&lock);
    close_completion(s);
    free(s);
}
static void bind_activity(struct wl_client *c, void *data, uint32_t version, uint32_t id) {
    struct subscription *s = calloc(1, sizeof(*s));
    if (!s) { wl_client_post_no_memory(c); return; }
    s->resource = wl_resource_create(c, &awl_activity_protocol_v1_interface, 1, id);
    if (!s->resource) { free(s); wl_client_post_no_memory(c); return; }
    s->fd = -1;
    wl_resource_set_implementation(s->resource, &impl, s, free_subscription);
    pthread_rwlock_rdlock(&g_srv.rwl);
    pthread_mutex_lock(&lock);
    wl_list_insert(&subscriptions, &s->link);
    struct awl_surface *root;
    wl_list_for_each(root, &g_srv.surfaces, link)
        if (root->activity_ready && wl_resource_get_client(root->resource) == c)
            awl_activity_protocol_v1_send_ready(s->resource, root->resource, root->id >> 32, root->id, root->activity_egl);
    pthread_mutex_unlock(&lock);
    pthread_rwlock_unlock(&g_srv.rwl);
}
void awl_activity_setup(void) {
    wl_list_init(&subscriptions);
    if (!wl_global_create(g_srv.display, &awl_activity_protocol_v1_interface, 1, NULL, bind_activity))
        LOGE("activity global create failed");
}
