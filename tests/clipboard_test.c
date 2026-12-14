/* Use real Wayland resources, pipes and sealed memfds. Intercept only the
 * send event (so a test can withhold EOF), credentials and short pread. */
#define _GNU_SOURCE
#include "awl_internal.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

struct awl_server g_srv;
static struct wl_client *foreign;
static int sender = -1;
static char requested[64];
static void capture_send(struct wl_resource *res, const char *mime, int fd) {
    assert(sender < 0 && res && strlen(mime) < sizeof(requested));
    strcpy(requested, mime);
    sender = dup(fd);
    assert(sender >= 0);
}
static void credentials(struct wl_client *c, pid_t *pid, uid_t *uid, gid_t *gid) {
    wl_client_get_credentials(c, pid, uid, gid);
    if (c == foreign) ++*uid;
}
static enum { NORMAL, SHORT_READ, INTERRUPT, REPLACE, REVOKE } mode;
static ssize_t snapshot_read(int fd, void *data, size_t len, off_t offset) {
    switch (mode) {
    case SHORT_READ: return offset ? 0 : pread(fd, data, 1, 0);
    case INTERRUPT: mode = NORMAL; errno = EINTR; return -1;
    case REPLACE: awl_datadev_android_clip("newer"); break;
    case REVOKE: awl_datadev_clip_focus(1, 0); break;
    default: break;
    }
    return pread(fd, data, len, offset);
}
#define wl_data_source_send_send capture_send
#define wl_client_get_credentials credentials
#define pread snapshot_read
#include "awl_data_device.c"

struct awl_surface *awl_surface_by_id(uint64_t id) {
    struct awl_surface *s;
    wl_list_for_each(s, &g_srv.surfaces, link) if (s->id == id) return s;
    return NULL;
}
struct awl_surface *awl_subsurface_root(struct awl_surface *s) { return s; }
void awl_subsurface_link_immediate_above_locked(struct awl_surface *a, struct awl_surface *b) { abort(); }
void awl_subsurface_unlink_locked(struct awl_surface *s) { abort(); }

static int borrowed = -1;
static size_t text_len, file_len;
static uint64_t grant = 41;
static void text_callback(void *unused, uint64_t win, const char *text) {
    assert(win == 1);
    text_len = strlen(text);
}
static void file_callback(void *unused, uint64_t win, uint64_t epoch, const char *mime, int fd) {
    assert(win == 1 && epoch == grant && !strcmp(mime, "image/png"));
    assert(lseek(fd, 0, SEEK_CUR) == 0 && (fcntl(fd, F_GET_SEALS) & F_SEAL_WRITE));
    borrowed = fd;
    unsigned char chunk[8192];
    ssize_t n;
    while ((n = read(fd, chunk, sizeof chunk)) > 0) {
        for (int i = 0; i < n; i++) assert(chunk[i] == (unsigned char)(file_len + i));
        file_len += n;
    }
    assert(n == 0);
}
static void drained(void) {
    pthread_mutex_lock(&g_worker_lock);
    while (g_clip_workers) pthread_cond_wait(&g_workers_done, &g_worker_lock);
    pthread_mutex_unlock(&g_worker_lock);
    if (borrowed >= 0) {
        assert(fcntl(borrowed, F_GETFD) == -1 && errno == EBADF);
        borrowed = -1;
    }
}
static void finish_send(void) {
    close(sender);
    sender = -1;
    drained();
}
static void transfer(struct awl_data_source *src, bool binary, size_t len, size_t expected) {
    text_len = file_len = 0;
    dd_set_selection(src->client, NULL, src->res, 1);
    assert(sender >= 0 && !strcmp(requested, binary ? "image/png" : "text/plain;charset=utf-8"));
    struct clip_write *w = malloc(sizeof(*w) + len);
    w->len = len;
    w->fd = sender;
    sender = -1;
    for (size_t i = 0; i < len; i++) w->text[i] = binary ? (char)i : 'x';
    assert(clip_reserve());
    clip_write_thread(w);
    drained();
    assert(text_len == (binary ? 0 : expected) && file_len == (binary ? expected : 0));
}
static struct wl_client *client(int *peer) {
    int fds[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, fds));
    *peer = fds[1];
    struct wl_client *c = wl_client_create(g_srv.display, fds[0]);
    assert(c);
    return c;
}
static struct awl_data_source *source(struct wl_client *c) {
    struct wl_resource *mgr = wl_resource_create(c, &wl_data_device_manager_interface, 3, 0);
    assert(mgr);
    ddm_create_data_source(c, mgr, 0);
    struct awl_data_source *src = wl_container_of(g_srv.data_sources.prev, src, link);
    assert(src->res && src->client == c);
    source_add_mime(src, "image/png");
    return src;
}

static void test_fetch(struct wl_client *a, struct wl_client *b, struct wl_client *helper) {
    struct awl_data_source *src = source(a);
    source_add_mime(src, "text/plain");
    source_add_mime(src, "text/plain;charset=utf-8");
    transfer(src, false, 120, 120);
    transfer(src, false, AWL_CLIP_MAX, AWL_CLIP_MAX);
    transfer(src, false, AWL_CLIP_MAX + 1, 0);
    assert(clip_utf8((const unsigned char*)"字🙂", 7));
    assert(!clip_utf8((const unsigned char*)"字🙂", 6));
    assert(!clip_utf8((const unsigned char*)"a\0b", 3));
    assert(!clip_utf8((const unsigned char*)"\xed\xa0\x80", 3));
    assert(!clip_utf8((const unsigned char*)"\xf4\x90\x80\x80", 4));
    dd_set_selection(a, NULL, src->res, 1);
    assert(write(sender, "old", 3) == 3);
    awl_datadev_android_clip("new");
    finish_send();
    assert(!text_len);
    awl_datadev_clip_focus(1, grant);
    transfer(src, true, 0, 0);
    transfer(src, true, 1, 1);
    transfer(src, true, AWL_CLIP_FILE_MAX, AWL_CLIP_FILE_MAX);
    transfer(src, true, AWL_CLIP_FILE_MAX + 1, 0);
    transfer(source(helper), true, 4096, 4096);
    dd_set_selection(b, NULL, source(b)->res, 1);
    assert(sender < 0);
    dd_set_selection(foreign, NULL, source(foreign)->res, 1);
    assert(sender < 0);
    file_len = 0;
    dd_set_selection(a, NULL, src->res, 1);
    assert(write(sender, "\0", 1) == 1);
    awl_datadev_focus_leave();
    awl_datadev_focus_enter(1);
    awl_datadev_clip_focus(1, ++grant);
    finish_send();
    assert(!file_len);
    dd_set_selection(a, NULL, src->res, 1);
    assert(write(sender, "\0", 1) == 1);
    awl_datadev_android_clip("newer");
    finish_send();
    assert(!file_len);
    dd_set_selection(a, NULL, src->res, 1);
    assert(write(sender, "\0", 1) == 1);
    drained(); /* still no EOF at the deadline */
    finish_send();
    assert(!file_len);
    awl_datadev_clip_focus(1, 0);
    transfer(src, false, 10, 10);
}

static void test_snapshot(struct wl_client *a, struct wl_client *b) {
    const char *png = "image/png";
    const char *types[] = {png, "image/jpeg", "image/webp", "image/gif",
                           "application/pdf", "application/octet-stream"};
    int fd = memfd_create("source", MFD_CLOEXEC);
    assert(fd >= 0);
    awl_datadev_android_clip("preserve");
    awl_datadev_clip_focus(1, ++grant);
    assert(awl_datadev_android_file(1, grant, png, fd) < 0);
    assert(!ftruncate(fd, AWL_CLIP_FILE_MAX + 1));
    assert(awl_datadev_android_file(1, grant, png, fd) < 0);
    int p[2];
    assert(!pipe(p));
    assert(awl_datadev_android_file(1, grant, png, p[0]) < 0);
    close(p[0]); close(p[1]);
    assert(!ftruncate(fd, 0) && write(fd, "a\0b", 3) == 3);
    assert(awl_datadev_android_file(1, grant, "text/uri-list", fd) < 0);
    assert(awl_datadev_android_file(1, grant, "image/png;foo", fd) < 0);
    assert(awl_datadev_android_file(1, grant, "file:///tmp/x", fd) < 0);
    assert(awl_datadev_android_file(1, grant - 1, png, fd) < 0);
    assert(awl_datadev_android_file(2, grant, png, fd) < 0);
    mode = SHORT_READ;
    assert(awl_datadev_android_file(1, grant, png, fd) < 0);
    assert(g_selection == g_clip_src && !strcmp(g_clip_text, "preserve"));
    mode = REPLACE;
    assert(awl_datadev_android_file(1, grant, png, fd) < 0);
    assert(g_selection == g_clip_src && !strcmp(g_clip_text, "newer"));
    /* Repeating the current text during pread also supersedes the file,
     * without re-announcing an identical text selection. */
    uint64_t generation = g_clip_generation;
    assert(awl_datadev_android_file(1, grant, png, fd) < 0);
    assert(g_clip_generation == generation && g_selection == g_clip_src && !g_file_data);
    mode = REVOKE;
    assert(awl_datadev_android_file(1, grant, png, fd) < 0);
    mode = NORMAL;
    assert(awl_datadev_android_file(1, grant, png, fd) < 0);
    awl_datadev_clip_focus(1, ++grant);
    mode = INTERRUPT;
    for (unsigned i = 0; i < sizeof(types) / sizeof(*types); i++) {
        assert(!awl_datadev_android_file(1, grant, types[i], fd));
        assert(!strcmp(g_file_type->name, types[i]));
        assert(g_file_len == 3 && !memcmp(g_file_data, "a\0b", 3));
        assert(lseek(fd, 0, SEEK_CUR) == 3);
    }
    struct awl_data_offer *old = offer_create(a, 3, g_file_src, 0);
    assert(!ftruncate(fd, AWL_CLIP_FILE_MAX));
    assert(!awl_datadev_android_file(1, grant, png, fd) && g_file_len == AWL_CLIP_FILE_MAX);
    assert(!ftruncate(fd, 3));
    assert(!awl_datadev_android_file(1, grant, png, fd));
    assert(pwrite(fd, "xyz", 3, 0) == 3);
    close(fd);
    struct awl_data_offer *current = offer_create(a, 3, g_file_src, 0);
    char data[4];
    assert(!pipe(p));
    offer_receive(a, old->res, png, p[1]);
    assert(read(p[0], data, 4) == 0); close(p[0]);
    assert(!pipe(p));
    offer_receive(b, current->res, png, p[1]);
    assert(read(p[0], data, 4) == 0); close(p[0]);
    assert(!pipe(p));
    offer_receive(a, current->res, png, p[1]);
    awl_datadev_android_clip("back to text");
    assert(!g_file_data && g_selection == g_clip_src);
    assert(read(p[0], data, 4) == 3 && !memcmp(data, "a\0b", 3));
    assert(read(p[0], data, 4) == 0); close(p[0]);
    drained();
}

int main(void) {
    int peers[4];
    g_srv.display = wl_display_create();
    g_srv.cbs.clipboard_text = text_callback;
    g_srv.cbs.clipboard_file = file_callback;
    pthread_rwlock_init(&g_srv.rwl, NULL);
    wl_list_init(&g_srv.surfaces);
    awl_datadev_setup();
    struct wl_client *a = client(peers), *b = client(peers + 1), *helper = client(peers + 2);
    foreign = client(peers + 3);
    struct awl_surface surfaces[2] = {};
    for (int i = 0; i < 2; i++) {
        struct awl_surface *s = &surfaces[i];
        s->id = i + 1;
        s->resource = wl_resource_create(i ? b : a, &wl_surface_interface, 1, 0);
        s->role = AWL_ROLE_TOPLEVEL;
        s->mapped = 1;
        wl_list_insert(&g_srv.surfaces, &s->link);
    }
    awl_datadev_focus_enter(1);
    test_fetch(a, b, helper);
    test_snapshot(a, b);
    awl_datadev_surface_gone(&surfaces[0]);
    assert(!g_dd_focus_client && !g_file_generation);
    wl_display_destroy_clients(g_srv.display);
    awl_datadev_shutdown();
    wl_display_destroy(g_srv.display);
    pthread_rwlock_destroy(&g_srv.rwl);
    for (int i = 0; i < 4; i++) close(peers[i]);
}
