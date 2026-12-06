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
    bool manager;
    int op;
    struct wl_event_source *completion;
    int fd;
    uint32_t serial;
    char id[129], key[129];
};
static void destroy(struct wl_client *c,struct wl_resource *r){wl_resource_destroy(r);}
static void value(struct features *s,uint32_t serial,const char *key,uint32_t status,const char *text) {
    if(s->manager)awl_feature_protocol_v1_send_value(s->resource,serial,key,status,text);
    else awl_activity_features_v1_send_value(s->resource,serial,key,status,text);
}
static void close_completion(struct features *s) {
    if(s->completion){wl_event_source_remove(s->completion);s->completion=NULL;}
    if(s->fd>=0){close(s->fd);s->fd=-1;}
}
static int complete(int fd,uint32_t mask,void *data) {
    struct features *s=data;struct awl_feature_reply reply={.status=5};ssize_t n;int received=-1;
    char control[CMSG_SPACE(sizeof(int))];
    struct iovec iov={.iov_base=&reply,.iov_len=sizeof(reply)};
    struct msghdr msg={.msg_iov=&iov,.msg_iovlen=1,.msg_control=control,.msg_controllen=sizeof(control)};
    do {n=recvmsg(fd,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);} while(n<0&&errno==EINTR);
    if(n<0 && errno==EAGAIN && !(mask&(WL_EVENT_HANGUP|WL_EVENT_ERROR)))return 0;
    for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c))
        if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_RIGHTS&&c->cmsg_len>=CMSG_LEN(sizeof(int))) {
            memcpy(&received,CMSG_DATA(c),sizeof(int));break;
        }
    if(n!=sizeof(reply)||reply.status>7){memset(&reply,0,sizeof(reply));reply.status=5;}
    reply.value[sizeof(reply.value)-1]=0;
    close_completion(s);
    if(s->op==2)value(s,s->serial,s->id,reply.status,reply.status?"":reply.value);
    else if(s->op==3) {
        if(reply.status==0&&received>=0)
            awl_activity_features_v1_send_fd(s->resource,s->serial,s->id,s->key,received);
        else awl_activity_features_v1_send_result(s->resource,s->serial,s->id,reply.status?reply.status:7);
    } else awl_activity_features_v1_send_result(s->resource,s->serial,s->id,reply.status);
    if(received>=0)close(received);
    wl_client_flush(wl_resource_get_client(s->resource));return 0;
}
static void root_gone(struct wl_listener *l,void *data) {
    struct features *s=wl_container_of(l,s,root_gone);
    wl_list_remove(&s->root_gone.link);wl_list_remove(&s->role_gone.link);s->root=0;
}
static void role_gone(struct wl_listener *l,void *data) {
    struct features *s=wl_container_of(l,s,role_gone);root_gone(&s->root_gone,data);
}
static void free_features(struct wl_resource *r) {
    struct features *s=wl_resource_get_user_data(r);
    if(s->root&&!s->manager){wl_list_remove(&s->root_gone.link);wl_list_remove(&s->role_gone.link);}
    close_completion(s);free(s);
}
static bool valid_root(uint64_t id,struct wl_client *c) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *root=awl_surface_by_id(id);
    bool valid=root && wl_resource_get_client(root->resource)==c &&
        (root->role==AWL_ROLE_TOPLEVEL || root->role==AWL_ROLE_XWAYLAND);
    pthread_rwlock_unlock(&g_srv.rwl);return valid;
}
static void start(struct features *s,uint64_t root,uint32_t serial,const char *id,const char *key,const char *args,int op) {
    uint32_t status=0;
    if(s->completion)status=6;
    else if(!valid_root(root,wl_resource_get_client(s->resource)))status=5;
    if(!status){
        s->fd=awl_feature_start(root,op,id,key,args);
        if(s->fd<0)status=5;
        else {
            s->op=op;s->serial=serial;memcpy(s->id,id,strlen(id)+1);memcpy(s->key,key,strlen(key)+1);
            s->completion=wl_event_loop_add_fd(awl_client_loop(wl_resource_get_client(s->resource)),s->fd,WL_EVENT_READABLE,complete,s);
            if(!s->completion){close_completion(s);wl_resource_post_no_memory(s->resource);}
            return;
        }
    }
    if(op==2)value(s,serial,id,status,"");
    else awl_activity_features_v1_send_result(s->resource,serial,id,status);
}
static void query(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *key) {
    struct features *s=wl_resource_get_user_data(r);
    if(!*key || strlen(key)>128){value(s,serial,strlen(key)>128?"":key,4,"");return;}
    if(s->manager && !strcmp(key,"awl:version")){value(s,serial,key,0,AWL_MODULE_VERSION);return;}
    if(s->manager && !strcmp(key,"awl:toast")){value(s,serial,key,0,"{\"enable\":true,\"disable\":false}");return;}
    uint64_t root=s->root;
    if(s->manager){
        int count=0;root=awl_activity_query_root(c,&count);
        if(count!=1){value(s,serial,key,count?5:1,"");return;}
    }
    start(s,root,serial,key,"","{}",2);
}
static void apply(struct wl_resource *r,uint32_t serial,const char *id,const char *args,int enabled) {
    struct features *s=wl_resource_get_user_data(r);uint32_t status=0;
    if(!*id || strlen(id)>128 || strlen(args)>3072)status=4;
    else if(!strcmp(id,"awl:toast")&&!enabled)status=3;
    if(status){awl_activity_features_v1_send_result(r,serial,strlen(id)>128?"":id,status);return;}
    start(s,s->root,serial,id,"",args,enabled);
}
static void enable(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id,const char *args){apply(r,serial,id,args,1);}
static void disable(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id,const char *args){apply(r,serial,id,args,0);}
static void request_fd(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id,const char *key) {
    struct features *s=wl_resource_get_user_data(r);uint32_t status=0;
    if(!*id || strlen(id)>128 || !*key || strlen(key)>128)status=4;
    if(status){awl_activity_features_v1_send_result(r,serial,strlen(id)>128?"":id,status);return;}
    start(s,s->root,serial,id,key,"",3);
}
static const struct awl_activity_features_v1_interface features_impl={destroy,enable,disable,query,request_fd};
static void get_activity(struct wl_client *c,struct wl_resource *r,uint32_t id,struct wl_resource *root_resource) {
    struct awl_surface *root=wl_resource_get_user_data(root_resource);
    if(!root || !valid_root(root->id,c)){wl_resource_post_error(r,0,"feature target must be an owned root window");return;}
    struct features *s=calloc(1,sizeof(*s));if(!s){wl_client_post_no_memory(c);return;}
    s->resource=wl_resource_create(c,&awl_activity_features_v1_interface,1,id);
    if(!s->resource){free(s);wl_client_post_no_memory(c);return;}
    s->root=root->id;s->fd=-1;s->root_gone.notify=root_gone;s->role_gone.notify=role_gone;
    wl_list_init(&s->role_gone.link);
    if(root->role==AWL_ROLE_TOPLEVEL && root->u.xdg.role_res)
        wl_resource_add_destroy_listener(root->u.xdg.role_res,&s->role_gone);
    wl_resource_add_destroy_listener(root_resource,&s->root_gone);
    wl_resource_set_implementation(s->resource,&features_impl,s,free_features);
}
static const struct awl_feature_protocol_v1_interface impl={destroy,query,get_activity};
static void bind_feature(struct wl_client *c,void *data,uint32_t version,uint32_t id) {
    struct features *s=calloc(1,sizeof(*s));if(!s){wl_client_post_no_memory(c);return;}
    s->resource=wl_resource_create(c,&awl_feature_protocol_v1_interface,1,id);
    if(!s->resource){free(s);wl_client_post_no_memory(c);return;}
    s->manager=true;s->fd=-1;
    wl_resource_set_implementation(s->resource,&impl,s,free_features);
}
void awl_feature_setup(void) {
    if(!wl_global_create(g_srv.display,&awl_feature_protocol_v1_interface,1,NULL,bind_feature))LOGE("feature global failed");
}
