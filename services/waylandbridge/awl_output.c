/* wl_output v3. All topology and sends are serialized by g_srv.rwl. */
#include "awl_internal.h"
#include <string.h>

/* The default output also covers startup and temporary monitoring failures.
 * Keep the most recently removed globals bindable for requests in flight.
 * A monotonically increasing token (never a pointer to a recycled slot) is
 * safe even if a bind is delayed while waiting for the topology lock. */
struct output {
    struct wl_global *global;
    uintptr_t token;
    int32_t display, mhz;
    struct wl_list resources;
};
static struct output outputs[65];
static struct wl_global *retired[64];
static size_t retire_index;
static uintptr_t next_token;

struct binding {
    struct wl_list link;
    struct wl_resource *resource;
};

static struct output *find_output(uint32_t target) {
    for (size_t i = 0; i < sizeof(outputs)/sizeof(*outputs); i++)
        if (outputs[i].global && target == (uint32_t)outputs[i].display + 1)
            return &outputs[i];
    return NULL;
}

static void send_mode(struct output *o, struct wl_resource *r, bool full) {
    if (full) {
        int dpi = g_srv.info.dpi > 0 ? g_srv.info.dpi : 420;
        char model[32];
        snprintf(model, sizeof(model), "android-%d", o->display);
        wl_output_send_geometry(r, 0, 0, (int32_t)(g_srv.info.width * 25.4f / dpi),
                (int32_t)(g_srv.info.height * 25.4f / dpi), 0, "anland", model, 0);
        if (wl_resource_get_version(r) >= WL_OUTPUT_SCALE_SINCE_VERSION)
            wl_output_send_scale(r, g_srv.info.scale);
    }
    wl_output_send_mode(r, WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED,
                        g_srv.info.width, g_srv.info.height, o->mhz);
    if (wl_resource_get_version(r) >= WL_OUTPUT_DONE_SINCE_VERSION)
        wl_output_send_done(r);
}

static void broadcast(struct output *o, bool full) {
    struct binding *b;
    wl_list_for_each(b, &o->resources, link) {
        send_mode(o, b->resource, full);
        wl_client_flush(wl_resource_get_client(b->resource));
    }
}

static void membership(struct awl_surface *s, struct output *o, bool enter) {
    if (!o) return;
    struct wl_client *client = wl_resource_get_client(s->resource);
    struct binding *b;
    wl_list_for_each(b, &o->resources, link) {
        if (client != wl_resource_get_client(b->resource)) continue;
        if (enter) wl_surface_send_enter(s->resource, b->resource);
        else wl_surface_send_leave(s->resource, b->resource);
        wl_client_flush(client);
    }
}

static void binding_destroy(struct wl_resource *r) {
    struct binding *b = wl_resource_get_user_data(r);
    pthread_rwlock_wrlock(&g_srv.rwl);
    wl_list_remove(&b->link);
    pthread_rwlock_unlock(&g_srv.rwl);
    free(b);
}

static void release(struct wl_client *c, struct wl_resource *r) {
    wl_resource_destroy(r);
}
static const struct wl_output_interface iface = {.release = release};

static void bind_output(struct wl_client *client, void *data, uint32_t version, uint32_t id) {
    struct wl_resource *r = wl_resource_create(client, &wl_output_interface, version, id);
    if (!r) { wl_client_post_no_memory(client); return; }
    struct binding *b = calloc(1, sizeof(*b));
    if (!b) { wl_resource_destroy(r); wl_client_post_no_memory(client); return; }
    b->resource = r;
    wl_list_init(&b->link); /* an in-flight bind to a retired output stays inert */
    wl_resource_set_implementation(r, &iface, b, binding_destroy);
    pthread_rwlock_wrlock(&g_srv.rwl);
    for (size_t i = 0; i < sizeof(outputs)/sizeof(*outputs); i++) {
        struct output *o = &outputs[i];
        if (!o->global || o->token != (uintptr_t)data) continue;
        wl_list_insert(&o->resources, &b->link);
        send_mode(o, r, true);
        struct awl_surface *s;
        wl_list_for_each(s, &g_srv.surfaces, link)
            if (s->output_target == (uint32_t)o->display + 1 &&
                    wl_resource_get_client(s->resource) == client)
                wl_surface_send_enter(s->resource, r);
        break;
    }
    pthread_rwlock_unlock(&g_srv.rwl);
}

static void add_output(int32_t display, int32_t mhz) {
    for (size_t i = 0; i < sizeof(outputs)/sizeof(*outputs); i++) {
        struct output *o = &outputs[i];
        if (o->global) continue;
        wl_list_init(&o->resources);
        o->token = ++next_token;
        o->display = display;
        o->mhz = mhz < 0 ? 0 : mhz;
        o->global = wl_global_create(g_srv.display, &wl_output_interface, 3,
                                     (void *)o->token, bind_output);
        if (!o->global) LOGE("wl_output creation failed for display %d", display);
        return;
    }
}

static void remove_output(struct output *o) {
    struct awl_surface *s;
    wl_list_for_each(s, &g_srv.surfaces, link) {
        if (s->output_target != (uint32_t)o->display + 1) continue;
        membership(s, o, false);
        s->output_target = 0;
    }
    struct binding *b, *tmp;
    wl_list_for_each_safe(b, tmp, &o->resources, link) {
        wl_list_remove(&b->link);
        wl_list_init(&b->link);
    }
    wl_global_remove(o->global);
    if (retired[retire_index]) wl_global_destroy(retired[retire_index]);
    retired[retire_index] = o->global;
    retire_index = (retire_index + 1) % (sizeof(retired)/sizeof(*retired));
    o->global = NULL;
}

void awl_output_snapshot(const awl_screen_info_t *screens, int count) {
    if (!g_srv.running || count < 0 || count > 64 || (count && !screens)) return;
    pthread_rwlock_wrlock(&g_srv.rwl);
    for (size_t i = 0; i < sizeof(outputs)/sizeof(*outputs); i++) {
        struct output *o = &outputs[i];
        if (!o->global || o->display == 0) continue;
        int j = 0;
        while (j < count && screens[j].id != o->display) j++;
        if (j == count) remove_output(o);
    }
    for (int i = 0; i < count; i++) {
        int32_t id = screens[i].id, mhz = screens[i].refresh_mhz;
        struct output *o = find_output((uint32_t)id + 1);
        if (!o) add_output(id, mhz);
        else if (mhz >= 0 && mhz != o->mhz) {
            o->mhz = mhz;
            broadcast(o, false);
        }
    }
    pthread_rwlock_unlock(&g_srv.rwl);
}

void awl_output_setup(void) {
    memset(outputs, 0, sizeof(outputs));
    memset(retired, 0, sizeof(retired));
    retire_index = next_token = 0;
    int64_t mhz = (int64_t)g_srv.info.refresh_hz * 1000;
    add_output(0, mhz > INT32_MAX ? 0 : (int32_t)mhz);
}

/* Xwayland sizes its X screen from output bounds. Every Android window is
 * positioned at the same origin and must remain reachable after hotplug. */
void awl_output_grow(uint32_t w, uint32_t h) {
    if (!g_srv.running) return;
    pthread_rwlock_wrlock(&g_srv.rwl);
    if (w > g_srv.info.width || h > g_srv.info.height) {
        if (w > g_srv.info.width) g_srv.info.width = w;
        if (h > g_srv.info.height) g_srv.info.height = h;
        for (size_t i = 0; i < sizeof(outputs)/sizeof(*outputs); i++)
            if (outputs[i].global) broadcast(&outputs[i], true);
    }
    pthread_rwlock_unlock(&g_srv.rwl);
}

void awl_output_refresh(uint64_t root, int32_t display, int32_t mhz) {
    if (!g_srv.running || display < 0 || mhz < 0) return;
    pthread_rwlock_wrlock(&g_srv.rwl);
    struct awl_surface *s = awl_surface_by_id(root);
    if (s) {
        uint32_t target = (uint32_t)display + 1;
        struct output *o = find_output(target);
        bool moved = target != s->output_target;
        if (moved) {
            membership(s, find_output(s->output_target), false);
            s->output_target = target;
        }
        /* Only the privileged snapshot can create a global. If it arrives
         * later, bind_output will send the delayed enter for this root. */
        if (o) {
            o->mhz = mhz;
            broadcast(o, false);
            if (moved) membership(s, o, true);
        }
    }
    pthread_rwlock_unlock(&g_srv.rwl);
}

void awl_output_detach(uint64_t root) {
    if (!g_srv.running) return;
    pthread_rwlock_wrlock(&g_srv.rwl);
    struct awl_surface *s = awl_surface_by_id(root);
    if (s && s->output_target) {
        membership(s, find_output(s->output_target), false);
        s->output_target = 0;
    }
    pthread_rwlock_unlock(&g_srv.rwl);
}
