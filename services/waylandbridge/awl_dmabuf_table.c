/* All table events and producer calls run on the owning client's dispatch loop. */
#include "awl_internal.h"
#include <unistd.h>
#include "awl_dmabuf.h"
#include "awl-dmabuf-v1-server-protocol.h"

struct awl_dmabuf_table {
    struct wl_resource *resource, *root;
    struct wl_listener root_gone;
    unsigned refs, mappings;
};
void awl_dmabuf_unref(struct awl_dmabuf_table *t) {
    if (t && !--t->refs) free(t);
}
static void detach_root(struct awl_dmabuf_table *t) {
    if (!t->root) return;
    pthread_rwlock_wrlock(&g_srv.rwl);
    struct awl_surface *s = wl_resource_get_user_data(t->root);
    if (s && s->dmabuf_table == t) s->dmabuf_table = NULL;
    pthread_rwlock_unlock(&g_srv.rwl);
    wl_list_remove(&t->root_gone.link); t->root = NULL;
}
static void root_gone(struct wl_listener *l, void *data) {
    struct awl_dmabuf_table *t = wl_container_of(l, t, root_gone);
    detach_root(t);
}
static void table_free(struct wl_resource *r) {
    struct awl_dmabuf_table *t = wl_resource_get_user_data(r);
    detach_root(t); t->resource = NULL; awl_dmabuf_unref(t);
}
static void table_destroy(struct wl_client *c, struct wl_resource *r) {
    struct awl_dmabuf_table *t = wl_resource_get_user_data(r);
    if (t->refs != 1 || t->mappings) {
        wl_resource_post_error(r, 2, "table still has producers or mappings"); return;
    }
    wl_resource_destroy(r);
}
static const struct awl_dmabuf_table_v1_interface table_impl = {table_destroy};
void awl_dmabuf_ref(struct awl_dmabuf_table *t) { ++t->refs; }
struct awl_dmabuf_table *awl_dmabuf_acquire(struct wl_resource *root) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *s = wl_resource_get_user_data(root);
    struct awl_dmabuf_table *t = s ? s->dmabuf_table : NULL;
    if (t && t->resource) ++t->refs; else t = NULL;
    pthread_rwlock_unlock(&g_srv.rwl);
    return t;
}
uint32_t awl_dmabuf_instance(struct awl_dmabuf_table *t) {
    if (!t->root || !t->resource) return 0;
    pthread_rwlock_wrlock(&g_srv.rwl);
    struct awl_surface *s = wl_resource_get_user_data(t->root);
    uint32_t ns = s && s->dmabuf_highwater < 65535 ? ++s->dmabuf_highwater : 0;
    pthread_rwlock_unlock(&g_srv.rwl);
    return ns;
}
void awl_dmabuf_created(struct awl_dmabuf_table *t, uint32_t handle, void *ahb) {
    ++t->mappings;
    if (!t->resource) return;
    struct awl_dmabuf_desc d; awl_dmabuf_export(ahb, &d);
    awl_dmabuf_table_v1_send_created(t->resource, handle, d.width, d.height, d.format,
                                    d.modifier >> 32, d.modifier, d.count, d.known);
    for (uint32_t i = 0; i < d.count; ++i) {
        awl_dmabuf_table_v1_send_plane(t->resource, handle, i, d.planes[i].offset,
                                      d.planes[i].stride, d.planes[i].known);
        if (d.planes[i].fd >= 0) {
            awl_dmabuf_table_v1_send_plane_fd(t->resource, handle, i, d.planes[i].fd);
            close(d.planes[i].fd);
        }
    }
    awl_dmabuf_table_v1_send_created_done(t->resource, handle);
}
void awl_dmabuf_closed(struct awl_dmabuf_table *t, uint32_t handle) {
    if (t->resource) awl_dmabuf_table_v1_send_closed(t->resource, handle);
    --t->mappings;
}
static void get_table(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *root) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *s = wl_resource_get_user_data(root);
    bool valid = s && wl_resource_get_client(root) == c &&
        (s->role == AWL_ROLE_TOPLEVEL || s->role == AWL_ROLE_XWAYLAND);
    bool duplicate = valid && s->dmabuf_table;
    pthread_rwlock_unlock(&g_srv.rwl);
    if (!valid || duplicate) { wl_resource_post_error(r, duplicate ? 1 : 0, "invalid root or duplicate table"); return; }
    struct awl_dmabuf_table *t = calloc(1, sizeof(*t));
    struct wl_resource *obj = wl_resource_create(c, &awl_dmabuf_table_v1_interface, 1, id);
    if (!t || !obj) { free(t); if (obj) wl_resource_destroy(obj); wl_client_post_no_memory(c); return; }
    t->resource = obj; t->root = root; t->refs = 1; t->root_gone.notify = root_gone;
    wl_resource_add_destroy_listener(root, &t->root_gone);
    wl_resource_set_implementation(obj, &table_impl, t, table_free);
    pthread_rwlock_wrlock(&g_srv.rwl); s->dmabuf_table = t; pthread_rwlock_unlock(&g_srv.rwl);
}
static void destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct awl_dmabuf_protocol_v1_interface manager_impl = {destroy, get_table};
static void bind_table(struct wl_client *c, void *data, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &awl_dmabuf_protocol_v1_interface, 1, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &manager_impl, NULL, NULL);
}
void awl_dmabuf_table_setup(void) {
    if (!wl_global_create(g_srv.display, &awl_dmabuf_protocol_v1_interface, 1, NULL, bind_table)) LOGE("dmabuf table global failed");
}
