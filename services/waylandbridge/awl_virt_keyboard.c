#include "awl_internal.h"
#include "awl_keyboard_config.h"
#include "awl-virt-keyboard-protocol-v1-server-protocol.h"
#include <string.h>

/* Serializes resource lifetime, config snapshots and Binder event delivery.
 * Never hold this lock while calling back into the host/topology layer. */
struct keyboard {
    struct wl_list link;
    struct wl_resource *resource;
    uint64_t root, revision;
    uint32_t serial, last_serial;
    bool seen_serial;
    char *json;
};
static struct wl_list keyboards;
static pthread_mutex_t lock=PTHREAD_MUTEX_INITIALIZER;
static uint64_t revision;
static struct keyboard *find(uint64_t root){
    struct keyboard*k;wl_list_for_each(k,&keyboards,link)if(root&&k->root==root)return k;return NULL;
}
static void notify(uint64_t root){if(root&&g_srv.cbs.virt_keyboard)g_srv.cbs.virt_keyboard(g_srv.cbs.user,root);}
char *awl_virt_keyboard_snapshot(uint64_t root,uint64_t *rev,uint32_t *serial){
    pthread_mutex_lock(&lock);struct keyboard*k=find(root);
    *rev=k?k->revision:revision;*serial=k?k->serial:0;
    char *json=strdup(k&&k->json?k->json:"{}");pthread_mutex_unlock(&lock);return json;
}
void awl_virt_keyboard_event(uint64_t root,uint64_t rev,int type,uint32_t mods,const char *text){
    if(type<0||type>1||!text||(type==0&&(strlen(text)>1024||mods>15)))return;
    pthread_mutex_lock(&lock);struct keyboard*k=find(root);
    if(k&&k->json&&k->revision==rev){
        if(type==0)awl_virt_keyboard_v1_send_text(k->resource,k->serial,text,mods);
        else awl_virt_keyboard_v1_send_awl_customkey(k->resource,k->serial,mods);
        wl_client_flush(wl_resource_get_client(k->resource));
    }
    pthread_mutex_unlock(&lock);
}
static void destroy(struct wl_client*c,struct wl_resource*r){wl_resource_destroy(r);}
static void free_keyboard(struct wl_resource*r){
    struct keyboard*k=wl_resource_get_user_data(r);
    pthread_mutex_lock(&lock);uint64_t root=k->root;wl_list_remove(&k->link);++revision;pthread_mutex_unlock(&lock);
    free(k->json);free(k);notify(root);
}
static void configure(struct wl_client*c,struct wl_resource*r,uint32_t serial,const char *json){
    struct keyboard*k=wl_resource_get_user_data(r);
    pthread_mutex_lock(&lock);
    if(!k->root){awl_virt_keyboard_v1_send_rejected(r,serial,2,"window gone");pthread_mutex_unlock(&lock);return;}
    if(k->seen_serial&&serial<=k->last_serial){awl_virt_keyboard_v1_send_rejected(r,serial,0,"serial must increase");pthread_mutex_unlock(&lock);return;}
    k->seen_serial=true;k->last_serial=serial;pthread_mutex_unlock(&lock);
    int result=awl_keyboard_config_validate(json);
    if(result<0){wl_client_post_no_memory(c);return;}
    if(result){awl_virt_keyboard_v1_send_rejected(r,serial,result==2?1:0,"invalid keyboard configuration");return;}
    char *copy=strdup(json);if(!copy){wl_client_post_no_memory(c);return;}
    pthread_mutex_lock(&lock);
    free(k->json);k->json=copy;k->serial=serial;k->revision=++revision;
    uint64_t root=k->root;awl_virt_keyboard_v1_send_configured(r,serial);pthread_mutex_unlock(&lock);
    notify(root);
}
static const struct awl_virt_keyboard_v1_interface keyboard_impl={destroy,configure};
static void get_keyboard(struct wl_client*c,struct wl_resource*r,uint32_t id,struct wl_resource*surface){
    pthread_rwlock_rdlock(&g_srv.rwl);struct awl_surface*s=wl_resource_get_user_data(surface);
    bool valid=s&&wl_resource_get_client(surface)==c&&(s->role==AWL_ROLE_TOPLEVEL||s->role==AWL_ROLE_XWAYLAND);
    uint64_t root=valid?s->id:0;pthread_rwlock_unlock(&g_srv.rwl);
    if(!valid){wl_resource_post_error(r,0,"keyboard requires own root window");return;}
    pthread_mutex_lock(&lock);bool exists=find(root)!=NULL;pthread_mutex_unlock(&lock);
    if(exists){wl_resource_post_error(r,1,"keyboard already exists");return;}
    struct keyboard*k=calloc(1,sizeof(*k));struct wl_resource*obj=wl_resource_create(c,&awl_virt_keyboard_v1_interface,1,id);
    if(!k||!obj){free(k);if(obj)wl_resource_destroy(obj);wl_client_post_no_memory(c);return;}
    k->root=root;k->resource=obj;pthread_mutex_lock(&lock);k->revision=++revision;wl_list_insert(&keyboards,&k->link);pthread_mutex_unlock(&lock);
    wl_resource_set_implementation(obj,&keyboard_impl,k,free_keyboard);
}
static const struct awl_virt_keyboard_protocol_v1_interface manager_impl={destroy,get_keyboard};
static void bind_keyboard(struct wl_client*c,void*d,uint32_t version,uint32_t id){
    struct wl_resource*r=wl_resource_create(c,&awl_virt_keyboard_protocol_v1_interface,1,id);
    if(!r){wl_client_post_no_memory(c);return;}wl_resource_set_implementation(r,&manager_impl,NULL,NULL);
}
void awl_virt_keyboard_setup(void){
    wl_list_init(&keyboards);
    if(!wl_global_create(g_srv.display,&awl_virt_keyboard_protocol_v1_interface,1,NULL,bind_keyboard))LOGE("keyboard global create failed");
}
void awl_virt_keyboard_surface_gone(uint64_t root){
    pthread_mutex_lock(&lock);struct keyboard*k=find(root);if(k){k->root=0;k->revision=++revision;}pthread_mutex_unlock(&lock);
}
