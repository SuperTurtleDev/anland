/* Real socketpair and libwayland requests. Only the Android producer and the
 * compositor allocating our two root surfaces are substituted. */
#include "awl_internal.h"
#include <wayland-client.h>
#include <assert.h>
#include <sys/socket.h>
#include <unistd.h>
#include <string.h>

struct awl_server g_srv;
static struct awl_surface roots[2];
struct awl_surface *awl_surface_by_id(uint64_t id) {
    struct awl_surface *s;
    wl_list_for_each(s, &g_srv.surfaces, link) if (id == s->id) return s;
    return NULL;
}
static void destroy_resource(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_surface_interface surface_impl = {.destroy = destroy_resource};
static void create(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    pthread_rwlock_wrlock(&g_srv.rwl);
    int n = wl_list_length(&g_srv.surfaces);
    assert(n < 2);
    struct awl_surface *s = &roots[n];
    s->id = n + 1;
    s->resource = wl_resource_create(c, &wl_surface_interface, 1, id);
    wl_resource_set_implementation(s->resource, &surface_impl, s, NULL);
    wl_list_insert(&g_srv.surfaces, &s->link);
    pthread_rwlock_unlock(&g_srv.rwl);
}
static const struct wl_compositor_interface comp_impl = {.create_surface = create};
static void bind_comp(struct wl_client *c, void *d, uint32_t version, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_compositor_interface, version, id);
    wl_resource_set_implementation(r, &comp_impl, NULL, NULL);
}
static void *serve(void *data) { wl_display_run(g_srv.display); return NULL; }

struct output_log {
    struct wl_output *proxy;
    int id, rate, modes, done, width, height;
};
static void geometry(void *data, struct wl_output *o, int x, int y, int w, int h,
                     int sub, const char *make, const char *model, int transform) {
    assert(sscanf(model, "android-%d", &((struct output_log *)data)->id) == 1);
}
static void mode(void *data, struct wl_output *o, uint32_t flags, int w, int h, int rate) {
    struct output_log *log = data;
    assert(flags == (WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED));
    log->modes++; log->rate = rate; log->width = w; log->height = h;
}
static void done(void *data, struct wl_output *o) {
    struct output_log *log = data;
    log->done++;
    assert(log->done == log->modes);
}
static void scale(void *d, struct wl_output *o, int scale) { assert(scale == 1); }
static const struct wl_output_listener output_l = {geometry, mode, done, scale};
static struct wl_compositor *compositor;
static struct wl_registry *registry;
static uint32_t names[128], removed;
static int count;
static void global(void *d, struct wl_registry *r, uint32_t n, const char *iface, uint32_t v) {
    if (!strcmp(iface, "wl_output")) { assert(v == 3 && count < 128); names[count++] = n; }
    if (!strcmp(iface, "wl_compositor")) compositor = wl_registry_bind(r,n,&wl_compositor_interface,1);
}
static void remove_name(void *d, struct wl_registry *r, uint32_t n) { removed = n; }
static const struct wl_registry_listener registry_l = {global, remove_name};
static void bind_log(struct output_log *log, uint32_t n, uint32_t v) {
    log->proxy = wl_registry_bind(registry, n, &wl_output_interface, v);
    wl_output_add_listener(log->proxy, &output_l, log);
}
struct root_log { struct wl_output *current; int enters, leaves; };
static void enter(void *d, struct wl_surface *s, struct wl_output *o) {
    struct root_log *root = d;
    assert(!root->current && o);
    root->enters++; root->current = o;
}
static void leave(void *d, struct wl_surface *s, struct wl_output *o) {
    struct root_log *root = d;
    assert(root->current == o);
    root->leaves++; root->current = NULL;
}
static const struct wl_surface_listener root_l = {enter, leave};

int main(void) {
    alarm(15);
    int fds[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, fds));
    g_srv.display = wl_display_create();
    g_srv.info = (awl_display_info_t){.width=800, .height=600, .scale=1, .refresh_hz=60};
    pthread_rwlock_init(&g_srv.rwl, NULL);
    wl_list_init(&g_srv.surfaces);
    awl_screen_setup();
    awl_output_setup();
    g_srv.running = 1;
    assert(wl_global_create(g_srv.display, &wl_compositor_interface, 1, NULL, bind_comp));
    assert(wl_client_create(g_srv.display, fds[0]));
    assert(!pthread_create(&g_srv.thread, NULL, serve, NULL));
    struct wl_display *client = wl_display_connect_to_fd(fds[1]);
    registry = wl_display_get_registry(client);
    wl_registry_add_listener(registry, &registry_l, NULL);
#define SYNC() assert(wl_display_roundtrip(client) >= 0)
    SYNC();
    assert(count == 1 && compositor);
    struct output_log primary = {}, external = {}, stale = {}, replacement = {}, legacy = {};
    bind_log(&primary, names[0], 3);
    struct wl_surface *a = wl_compositor_create_surface(compositor);
    struct wl_surface *b = wl_compositor_create_surface(compositor);
    struct root_log first = {}, second = {};
    wl_surface_add_listener(a, &root_l, &first);
    wl_surface_add_listener(b, &root_l, &second);
    SYNC();
    assert(primary.rate == 60000 && primary.done == 1);
    awl_screen_info_t screens[] = {{.id=0, .refresh_mhz=120000}, {.id=7, .refresh_mhz=60000}};
    awl_output_refresh(2, 7, 60000); /* activity beats the snapshot */
    awl_screen_update(screens, 2);
    awl_output_refresh(1, 0, 120000);
    SYNC();
    assert(count == 2 && first.current == primary.proxy && !second.current);
    bind_log(&external, names[1], 3);
    SYNC();
    assert(second.current == external.proxy && external.id == 7 && external.rate == 60000);
    assert(primary.id == 0 && primary.rate == 120000 && primary.done == 3);
    awl_output_refresh(2, 7, 59940);
    awl_output_refresh(2, -1, 90000);
    awl_output_refresh(1, 0, -1);
    awl_output_refresh(500, 0, 90000);
    awl_screen_update(NULL, -1);
    SYNC();
    assert(primary.done == 3 && external.done == 2 && external.rate == 59940 && second.enters == 1);
    awl_output_grow(1500, 900);
    awl_output_grow(500, 300);
    SYNC();
    assert(primary.width == 1500 && external.height == 900 && primary.rate == 120000 && external.rate == 59940);
    awl_output_refresh(1, 7, 59940);
    SYNC();
    assert(first.leaves == 1 && first.current == external.proxy && second.enters == 1);
    awl_output_detach(1);
    awl_screen_update(screens, 1);
    SYNC();
    assert(removed == names[1] && second.leaves == 1 && first.leaves == 2);
    int old = external.done;
    bind_log(&stale, names[1], 3); /* still legal during the global_remove grace period */
    screens[1].refresh_mhz = 90000;
    awl_screen_update(screens, 2);
    SYNC();
    assert(count == 3 && names[2] != removed);
    bind_log(&replacement, names[2], 3);
    bind_log(&legacy, names[0], 1);
    SYNC();
    assert(replacement.rate == 90000 && !second.current && !first.current);
    assert(legacy.rate == 120000 && legacy.modes == 1 && !legacy.done);
    awl_output_refresh(2, 7, 59940);
    SYNC();
    assert(replacement.rate == 59940 && external.done == old && !stale.modes && second.current == replacement.proxy);
    wl_output_release(external.proxy); wl_output_release(stale.proxy); wl_output_release(replacement.proxy);
    second.current = NULL; /* released proxies no longer receive leave */
    SYNC();
    awl_output_refresh(2, 7, 75000);
    struct output_log rebound = {};
    bind_log(&rebound, names[2], 3);
    SYNC();
    assert(rebound.rate == 75000 && rebound.done == 1 && second.current == rebound.proxy);
    for (int i=0; i<72; ++i) {
        awl_screen_update(screens, 1);
        awl_screen_update(screens, 2);
        SYNC();
    }
    assert(!second.current && count == 75);
    wl_output_release(primary.proxy); wl_output_release(rebound.proxy); wl_output_destroy(legacy.proxy);
    wl_surface_destroy(a); wl_surface_destroy(b);
    wl_compositor_destroy(compositor); wl_registry_destroy(registry);
    SYNC();
    wl_display_terminate(g_srv.display);
    pthread_join(g_srv.thread, NULL);
    wl_display_disconnect(client);
    wl_display_destroy_clients(g_srv.display);
    wl_display_destroy(g_srv.display);
    pthread_rwlock_destroy(&g_srv.rwl);
    puts("PASS per-display mode, late bind, migration, detach, hotplug, release, stale bind and rebind");
}
