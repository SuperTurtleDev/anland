/* Observe actual server events, substituting only the surrounding compositor. */
#include "awl_xdg.c"
#include <assert.h>
#include <sys/socket.h>
#include <unistd.h>

struct awl_server g_srv;
static struct awl_surface root = {.id = 1}, menu = {.id = 2}, submenu = {.id = 3};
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
static uint32_t serial, token;
static int popup_x, popup_events, popup_pairs, submenu_pairs, submenu_x;
static void observe(void *data, enum wl_protocol_logger_type dir,
                    const struct wl_protocol_logger_message *msg) {
    if (dir != WL_PROTOCOL_LOGGER_EVENT) return;
    if (!strcmp(msg->message->name, "repositioned")) {
        assert(msg->resource == menu.u.xdg.role_res);
        token = msg->arguments[0].u;
    }
    if (strcmp(msg->message->name, "configure")) return;
    const union wl_argument *args = msg->arguments;
    if (msg->resource == submenu.u.xdg.role_res) {
        submenu_x = args[0].i;
    } else if (msg->resource == submenu.xdg_surface_res) {
        ++submenu_pairs;
        assert(args[0].u > serial);
        serial = args[0].u;
    } else if (msg->resource == menu.u.xdg.role_res) {
        assert(popup_events == popup_pairs);
        ++popup_events;
        popup_x = args[0].i;
        assert(args[1].i == 10 && args[2].i == 100 && args[3].i == 60);
    } else if (msg->resource == menu.xdg_surface_res) {
        assert(popup_events == popup_pairs + 1);
        ++popup_pairs;
        assert(args[0].u > serial);
        serial = args[0].u;
    } else if (msg->resource == root.u.xdg.role_res) {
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

static struct wl_resource *positioner(struct wl_client *c) {
    struct wl_resource *pos = wl_resource_create(c, &xdg_positioner_interface, 3, 0);
    wl_resource_set_implementation(pos, &positioner_iface, calloc(1, sizeof(struct awl_positioner)),
                                   positioner_res_destroy);
    positioner_iface.set_size(c, pos, 100, 60);
    positioner_iface.set_anchor_rect(c, pos, 700, 10, 10, 10);
    positioner_iface.set_anchor(c, pos, XDG_POSITIONER_ANCHOR_TOP_LEFT);
    positioner_iface.set_gravity(c, pos, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT);
    return pos;
}

static void test_popup(struct wl_client *c) {
    pthread_mutex_init(&menu.ev_lock, NULL);
    wl_list_init(&menu.sub_children);
    root.geom_valid = true;
    root.geom_x = 16;
    root.geom_w = 800;
    root.geom_h = 600;
    struct wl_resource *surface = wl_resource_create(c, &xdg_surface_interface, 3, 0);
    wl_resource_set_user_data(surface, &menu);
    struct wl_resource *pos = positioner(c);
    positioner_iface.set_parent_configure(c, pos, serial);
    positioner_iface.set_parent_size(c, pos, 800, 600);
    positioner_iface.set_reactive(c, pos);
    xdg_surface_get_popup(c, surface, 0, root.xdg_surface_res, pos);
    wl_resource_destroy(pos);
    assert(popup_pairs == 1 && popup_x == 700 && menu.sub_x == 716);
    root.geom_w = 500;
    assert(awl_xdg_reconstrain_popups(&root));
    assert(popup_pairs == 2 && popup_x == 400 && menu.sub_x == 416);
    assert(!awl_xdg_reconstrain_popups(&root));
    root.geom_w = 800;
    assert(awl_xdg_reconstrain_popups(&root));
    assert(popup_pairs == 3 && popup_x == 700);
    /* Shadow-margin changes move the layer, not the protocol position. */
    root.geom_x = 24;
    assert(awl_xdg_reconstrain_popups(&root));
    assert(popup_pairs == 3 && menu.sub_x == 724);

    pthread_mutex_init(&submenu.ev_lock, NULL);
    wl_list_init(&submenu.sub_children);
    struct wl_resource *sub = wl_resource_create(c, &xdg_surface_interface, 3, 0);
    wl_resource_set_user_data(sub, &submenu);
    pos = positioner(c);
    positioner_iface.set_anchor_rect(c, pos, 80, 10, 10, 10);
    positioner_iface.set_reactive(c, pos);
    xdg_surface_get_popup(c, sub, 0, surface, pos);
    wl_resource_destroy(pos);
    assert(submenu_pairs == 1 && submenu_x == 0);
    assert(!popup_parent_valid(&root, &submenu));
    assert(!popup_parent_valid(&menu, &menu));
    assert(popup_parent_valid(&submenu, &menu));
    root.geom_w = 950;
    assert(awl_xdg_reconstrain_popups(&root));
    assert(submenu_pairs == 2 && submenu_x == 80);
    root.geom_w = 800;
    assert(awl_xdg_reconstrain_popups(&root));
    assert(submenu_pairs == 3 && submenu_x == 0 && popup_pairs == 3);
    wl_resource_destroy(submenu.u.xdg.role_res);
    wl_resource_destroy(sub);
    pthread_mutex_destroy(&submenu.ev_lock);

    pos = positioner(c);
    popup_reposition(c, menu.u.xdg.role_res, pos, 42);
    wl_resource_destroy(pos);
    assert(token == 42 && popup_pairs == 4);
    root.geom_w = 500;
    assert(!awl_xdg_reconstrain_popups(&root) && popup_pairs == 4);
    wl_resource_destroy(menu.u.xdg.role_res);
    wl_resource_destroy(surface);
    assert(wl_list_empty(&root.sub_children));
    pthread_mutex_destroy(&menu.ev_lock);
}

int main(void) {
    assert(positioner_iface.set_reactive && positioner_iface.set_parent_size
           && positioner_iface.set_parent_configure);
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
    test_popup(c);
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
    puts("PASS xdg configure serials, state, role reuse, pending resize and reactive popups");
    return 0;
}
