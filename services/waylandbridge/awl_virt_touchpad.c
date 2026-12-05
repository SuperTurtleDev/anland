#include "awl_internal.h"
#include "awl-virt-touchpad-protocol-v1-server-protocol.h"

struct pad {
    uint64_t root;
    struct wl_list link;
};
static struct wl_list pads;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int count(uint64_t root) {
    struct pad *p; int n=0;
    wl_list_for_each(p, &pads, link) if (p->root == root) ++n;
    return n;
}
int awl_virt_touchpad_enabled(uint64_t root) {
    pthread_mutex_lock(&lock); int on=root && count(root)>0; pthread_mutex_unlock(&lock);
    return on;
}
static void notify(uint64_t root) {
    if (root && g_srv.cbs.virt_touchpad) g_srv.cbs.virt_touchpad(g_srv.cbs.user, root);
}
static void destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void pad_free(struct wl_resource *r) {
    struct pad *p=wl_resource_get_user_data(r);
    pthread_mutex_lock(&lock); uint64_t root=p->root; wl_list_remove(&p->link); pthread_mutex_unlock(&lock);
    free(p); notify(root);
}
static const struct awl_virt_touchpad_v1_interface pad_impl={destroy};
static void get_pad(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *surface) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *s=wl_resource_get_user_data(surface);
    bool valid=s && wl_resource_get_client(surface)==c &&
        (s->role==AWL_ROLE_TOPLEVEL || s->role==AWL_ROLE_XWAYLAND);
    uint64_t root=valid?s->id:0;
    pthread_rwlock_unlock(&g_srv.rwl);
    if (!valid) { wl_resource_post_error(r,0,"touchpad requires own root window"); return; }
    struct pad *p=calloc(1,sizeof(*p));
    struct wl_resource *obj=wl_resource_create(c,&awl_virt_touchpad_v1_interface,1,id);
    if (!p || !obj) { free(p); if(obj)wl_resource_destroy(obj); wl_client_post_no_memory(c); return; }
    p->root=root;
    pthread_mutex_lock(&lock); wl_list_insert(&pads,&p->link); pthread_mutex_unlock(&lock);
    wl_resource_set_implementation(obj,&pad_impl,p,pad_free); notify(root);
}
static const struct awl_virt_touchpad_protocol_v1_interface manager_impl={destroy,get_pad};
static void bind_pad(struct wl_client *c,void *data,uint32_t version,uint32_t id) {
    struct wl_resource *r=wl_resource_create(c,&awl_virt_touchpad_protocol_v1_interface,1,id);
    if (!r) {wl_client_post_no_memory(c);return;}
    wl_resource_set_implementation(r,&manager_impl,NULL,NULL);
}
void awl_virt_touchpad_setup(void) {
    wl_list_init(&pads);
    if(!wl_global_create(g_srv.display,&awl_virt_touchpad_protocol_v1_interface,1,NULL,bind_pad))
        LOGE("virtual touchpad global create failed");
}
/* Surface teardown holds topology lock. The window is going away, so no
 * Activity callback is needed; later declaration destruction is inert. */
void awl_virt_touchpad_surface_gone(uint64_t root) {
    pthread_mutex_lock(&lock); struct pad *p;
    wl_list_for_each(p,&pads,link) if(p->root==root)p->root=0;
    pthread_mutex_unlock(&lock);
}
