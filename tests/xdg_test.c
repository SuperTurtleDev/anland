/* Observe actual server events, substituting only the surrounding compositor. */
#include "awl_xdg.c"
#include <assert.h>
#include <sys/socket.h>
#include <unistd.h>

struct awl_server g_srv;
static struct awl_surface root = {.id = 1};
struct awl_surface *awl_surface_by_id(uint64_t id) { return id == root.id ? &root : NULL; }
uint32_t awl_zoom_preferred_scale(void) { return 120; }
void awl_input_constr_remap(uint64_t id) {}
void awl_renderer_window_resized(uint64_t id) {}
void awl_screen_surface_gone(uint64_t id) {}
void awl_screen_root_created(struct wl_client *c, struct awl_surface *s, int *w, int *h) {}
void awl_surface_set_title(struct awl_surface *s, const char *title) {}
struct awl_surface *awl_subsurface_root(struct awl_surface *s) {
    while (s->sub_parent) s = s->sub_parent;
    return s;
}
void awl_subsurface_link_immediate_above_locked(struct awl_surface *s, struct awl_surface *p) {
    s->sub_parent = p;
    wl_list_insert(&p->sub_children, &s->sub_child_link);
}
void awl_subsurface_unlink_locked(struct awl_surface *s) {
    wl_list_remove(&s->sub_child_link);
    s->sub_parent = NULL;
}
void awl_surface_content_size(struct awl_surface *s, float *w, float *h) {
    *w = s->geom_w;
    *h = s->geom_h;
}
int awl_surface_get_layers(uint64_t id, awl_layer_info_t *layers, int max) { return 0; }

enum {
    ACTIVE = 1 << XDG_TOPLEVEL_STATE_ACTIVATED,
    MAX = 1 << XDG_TOPLEVEL_STATE_MAXIMIZED,
    FULL = 1 << XDG_TOPLEVEL_STATE_FULLSCREEN
};
static int width, height, states, events, pairs;
static uint32_t serial;
static void observe(void *data, enum wl_protocol_logger_type dir,
                    const struct wl_protocol_logger_message *msg) {
    if (dir != WL_PROTOCOL_LOGGER_EVENT) return;
    if (strcmp(msg->message->name, "configure")) return;
    const union wl_argument *args = msg->arguments;
    if (msg->resource == root.u.xdg.role_res) {
        assert(events == pairs);
        ++events;
        width = args[0].i;
        height = args[1].i;
        states = 0;
        uint32_t *value;
        wl_array_for_each(value, args[2].a) {
            assert(*value < 31 && !(states & (1 << *value)));
            states |= 1 << *value;
        }
    } else {
        assert(msg->resource == root.xdg_surface_res && events == pairs + 1);
        assert(args[0].u > serial);
        serial = args[0].u;
        ++pairs;
    }
}

static int failures;
static void expect(int n, int w, int h, int mask) {
    if (pairs != n || events != n || width != w || height != h || states != mask) {
        fprintf(stderr, "expected #%d %dx%d states=%d, got #%d %dx%d states=%d\n",
                n, w, h, mask, pairs, width, height, states);
        ++failures;
    }
}

int main(void) {
    int fd[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, fd) == 0);
    pthread_rwlock_init(&g_srv.rwl, NULL);
    pthread_mutex_init(&root.ev_lock, NULL);
    wl_list_init(&root.sub_children);
    g_srv.display = wl_display_create();
    struct wl_client *c = wl_client_create(g_srv.display, fd[0]);
    struct wl_protocol_logger *logger = wl_display_add_protocol_logger(g_srv.display, observe, NULL);
    struct wl_resource *xdg = wl_resource_create(c, &xdg_surface_interface, 3, 0);
    wl_resource_set_user_data(xdg, &root);
    awl_display_set_init_size(800, 600);
    xdg_surface_get_toplevel(c, xdg, 0);
    struct wl_resource *t = root.u.xdg.role_res;
    expect(1, 800, 600, 0);
    root.mapped = 1;
    awl_window_set_activated(1, 1);
    expect(2, 800, 600, ACTIVE);
    awl_window_resize(1, 900, 700);
    expect(3, 900, 700, ACTIVE);
    toplevel_set_maximized(c, t);
    expect(4, 800, 600, MAX | ACTIVE);
    awl_window_set_activated(1, 0);
    expect(5, 800, 600, MAX);
    toplevel_set_fullscreen(c, t, NULL);
    expect(6, 800, 600, FULL);
    awl_window_set_activated(1, 1);
    expect(7, 800, 600, FULL | ACTIVE);
    awl_window_resize(1, 1000, 750);
    expect(8, 1000, 750, FULL | ACTIVE);
    toplevel_unset_fullscreen(c, t);
    expect(9, 800, 600, MAX | ACTIVE);
    wl_resource_destroy(t);
    xdg_surface_get_toplevel(c, xdg, 0);
    expect(10, 800, 600, 0);
    awl_window_resize(1, 600, 400);
    root.mapped = 1;
    awl_window_resize(1, 800, 600);
    awl_xdg_flush_pending(1);
    expect(10, 800, 600, 0);
    awl_window_set_activated(1, 1);
    expect(11, 800, 600, ACTIVE);
    t = root.u.xdg.role_res;
    toplevel_set_fullscreen(c, t, NULL);
    awl_window_resize(1, 900, 700);
    toplevel_set_maximized(c, t);
    expect(14, 900, 700, FULL | ACTIVE);
    toplevel_unset_maximized(c, t);
    expect(15, 900, 700, FULL | ACTIVE);
    toplevel_unset_fullscreen(c, t);
    expect(16, 0, 0, ACTIVE);
    wl_resource_destroy(t);
    xdg_surface_get_toplevel(c, xdg, 0);
    awl_window_resize(1, 650, 450);
    root.mapped = 1;
    awl_window_set_activated(1, 1);
    awl_xdg_flush_pending(1);
    expect(19, 650, 450, ACTIVE);
    wl_resource_destroy(root.u.xdg.role_res);
    wl_resource_destroy(xdg);
    wl_protocol_logger_destroy(logger);
    wl_client_destroy(c);
    close(fd[1]);
    wl_display_destroy(g_srv.display);
    pthread_mutex_destroy(&root.ev_lock);
    pthread_rwlock_destroy(&g_srv.rwl);
    if (failures) return 1;
    puts("PASS xdg configure serials, state, role reuse and pending resize");
    return 0;
}
