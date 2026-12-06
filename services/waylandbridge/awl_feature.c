#include "awl_internal.h"
#include "awl_feature_bridge.h"
#include "awl-feature-protocol-v1-server-protocol.h"
#include <string.h>
#include <errno.h>
#include <sys/socket.h>
#include <unistd.h>

struct features {
    struct wl_resource *resource;
    struct wl_listener root_gone, role_gone;
    uint64_t root;
    struct wl_event_source *completion;
    int fd;
    uint32_t serial;
    char id[129];
};
static void destroy(struct wl_client *c,struct wl_resource *r){wl_resource_destroy(r);}
static void query(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *key) {
    uint32_t status=0;const char *value="";
    if(!*key || strlen(key)>128)status=4;
    else if(!strcmp(key,"awl:version"))value=AWL_MODULE_VERSION;
    else if(!strcmp(key,"awl:toast"))value="{\"enable\":true,\"disable\":false}";
    else status=1;
    awl_feature_protocol_v1_send_value(r,serial,strlen(key)>128?"":key,status,value);
}
static void close_completion(struct features *s) {
    if(s->completion){wl_event_source_remove(s->completion);s->completion=NULL;}
    if(s->fd>=0){close(s->fd);s->fd=-1;}
}
static int complete(int fd,uint32_t mask,void *data) {
    struct features *s=data;uint32_t status=5;
    ssize_t n=recv(fd,&status,sizeof(status),MSG_DONTWAIT);
    if(n<0 && errno==EAGAIN && !(mask&(WL_EVENT_HANGUP|WL_EVENT_ERROR)))return 0;
    if(n!=sizeof(status)||status>7)status=5;
    close_completion(s);
    awl_activity_features_v1_send_result(s->resource,s->serial,s->id,status);
    wl_client_flush(wl_resource_get_client(s->resource));return 0;
}
static void root_gone(struct wl_listener *l,void *data) {
    struct features *s=wl_container_of(l,s,root_gone);
    wl_list_remove(&s->root_gone.link);wl_list_remove(&s->role_gone.link);s->root=0;
}
static void role_gone(struct wl_listener *l,void *data) {
    struct features *s=wl_container_of(l,s,role_gone);
    root_gone(&s->root_gone,data);
}
static void free_features(struct wl_resource *r) {
    struct features *s=wl_resource_get_user_data(r);
    if(s->root){wl_list_remove(&s->root_gone.link);wl_list_remove(&s->role_gone.link);}
    close_completion(s);free(s);
}
static void apply(struct wl_resource *r,uint32_t serial,const char *id,const char *args,int enabled) {
    struct features *s=wl_resource_get_user_data(r);uint32_t status=0;
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *root=awl_surface_by_id(s->root);
    bool valid=root && (root->role==AWL_ROLE_TOPLEVEL || root->role==AWL_ROLE_XWAYLAND);
    pthread_rwlock_unlock(&g_srv.rwl);
    if(!*id || strlen(id)>128 || strlen(args)>3072)status=4;
    else if(strcmp(id,"awl:toast"))status=2;
    else if(!enabled)status=3;
    else if(!valid)status=5;
    else if(s->completion)status=6;
    if(status){awl_activity_features_v1_send_result(r,serial,strlen(id)>128?"":id,status);return;}
    s->fd=awl_feature_start(s->root,enabled,id,args);
    if(s->fd<0){awl_activity_features_v1_send_result(r,serial,id,5);return;}
    s->serial=serial;memcpy(s->id,id,strlen(id)+1);
    s->completion=wl_event_loop_add_fd(awl_client_loop(wl_resource_get_client(r)),s->fd,WL_EVENT_READABLE,complete,s);
    if(!s->completion){close_completion(s);wl_resource_post_no_memory(r);}
}
static void enable(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id,const char *args){apply(r,serial,id,args,1);}
static void disable(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id,const char *args){apply(r,serial,id,args,0);}
static const struct awl_activity_features_v1_interface features_impl={destroy,enable,disable};
static void get_activity(struct wl_client *c,struct wl_resource *r,uint32_t id,struct wl_resource *root_resource) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *root=wl_resource_get_user_data(root_resource);
    bool valid=root && wl_resource_get_client(root_resource)==c &&
        (root->role==AWL_ROLE_TOPLEVEL || root->role==AWL_ROLE_XWAYLAND);
    uint64_t root_id=valid?root->id:0;
    pthread_rwlock_unlock(&g_srv.rwl);
    if(!valid){wl_resource_post_error(r,0,"feature target must be an owned root window");return;}
    struct features *s=calloc(1,sizeof(*s));
    if(!s){wl_client_post_no_memory(c);return;}
    s->resource=wl_resource_create(c,&awl_activity_features_v1_interface,1,id);
    if(!s->resource){free(s);wl_client_post_no_memory(c);return;}
    s->root=root_id;s->fd=-1;s->root_gone.notify=root_gone;s->role_gone.notify=role_gone;
    wl_list_init(&s->role_gone.link);
    if(root->role==AWL_ROLE_TOPLEVEL && root->u.xdg.role_res)
        wl_resource_add_destroy_listener(root->u.xdg.role_res,&s->role_gone);
    wl_resource_add_destroy_listener(root_resource,&s->root_gone);
    wl_resource_set_implementation(s->resource,&features_impl,s,free_features);
}
static const struct awl_feature_protocol_v1_interface impl={destroy,query,get_activity};
static void bind_feature(struct wl_client *c,void *data,uint32_t version,uint32_t id) {
    struct wl_resource *r=wl_resource_create(c,&awl_feature_protocol_v1_interface,1,id);
    if(!r){wl_client_post_no_memory(c);return;}
    wl_resource_set_implementation(r,&impl,NULL,NULL);
}
void awl_feature_setup(void) {
    if(!wl_global_create(g_srv.display,&awl_feature_protocol_v1_interface,1,NULL,bind_feature))LOGE("feature global failed");
}
