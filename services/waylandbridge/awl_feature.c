#include "awl_internal.h"
#include "awl_feature_bridge.h"
#include "awl-feature-protocol-v1-server-protocol.h"
#include <string.h>
#include <errno.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <unistd.h>

/* Statuses the forwarding layer answers with itself; anything else comes from the Activity. */
enum { ST_NOT_READY=5, ST_INVALID_PARAM=6 };

/* The daemon never interprets ids, keys or values: every request is handed to
 * the root's Activity, which routes it. The requests of one object are forwarded
 * one at a time in arrival order; an Activity that is not ready answers not_ready. */
struct request {
    struct request *next;
    int op;
    uint32_t serial;
    char text[]; /* id, its NUL, args, its NUL */
};
struct features {
    struct wl_resource *resource;
    struct wl_listener root_gone, role_gone;
    uint64_t root;
    bool manager;
    struct request *head, **tail; /* head is the request in flight */
    struct wl_event_source *completion;
    int fd;
};
static const char *req_id(const struct request *q){return q->text;}
static const char *req_args(const struct request *q){return q->text+strlen(q->text)+1;}
static void destroy(struct wl_client *c,struct wl_resource *r){wl_resource_destroy(r);}
static void value(struct features *s,uint32_t serial,const char *key,uint32_t status,const char *text) {
    if(s->manager)awl_feature_protocol_v1_send_value(s->resource,serial,key,status,text);
    else awl_activity_features_v1_send_value(s->resource,serial,key,status,text);
}
static void answer(struct features *s,const struct request *q,uint32_t status) {
    if(q->op==2)value(s,q->serial,req_id(q),status,"");
    else awl_activity_features_v1_send_result(s->resource,q->serial,req_id(q),status);
}
/* Too-long ids and keys are never echoed back. */
static void reject(struct features *s,int op,uint32_t serial,const char *id) {
    const char *echo=strlen(id)>128?"":id;
    if(op==2)value(s,serial,echo,ST_INVALID_PARAM,"");
    else awl_activity_features_v1_send_result(s->resource,serial,echo,ST_INVALID_PARAM);
}
static void close_completion(struct features *s) {
    if(s->completion){wl_event_source_remove(s->completion);s->completion=NULL;}
    if(s->fd>=0){close(s->fd);s->fd=-1;}
}
static void pop(struct features *s){struct request *q=s->head;s->head=q->next;if(!s->head)s->tail=&s->head;free(q);}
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
    close_completion(s);while(s->head)pop(s);free(s);
}
static bool valid_root(uint64_t id,struct wl_client *c) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *root=awl_surface_by_id(id);
    bool valid=root && wl_resource_get_client(root->resource)==c &&
        (root->role==AWL_ROLE_TOPLEVEL || root->role==AWL_ROLE_XWAYLAND);
    pthread_rwlock_unlock(&g_srv.rwl);return valid;
}
static void forward(struct features *s);
static int complete(int fd,uint32_t mask,void *data) {
    struct features *s=data;struct awl_feature_reply reply={.status=ST_NOT_READY};ssize_t n;int received=-1;
    char control[CMSG_SPACE(sizeof(int))];
    struct iovec iov={.iov_base=&reply,.iov_len=sizeof(reply)};
    struct msghdr msg={.msg_iov=&iov,.msg_iovlen=1,.msg_control=control,.msg_controllen=sizeof(control)};
    do {n=recvmsg(fd,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);} while(n<0&&errno==EINTR);
    if(n<0 && errno==EAGAIN && !(mask&(WL_EVENT_HANGUP|WL_EVENT_ERROR)))return 0;
    for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c))
        if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_RIGHTS&&c->cmsg_len>=CMSG_LEN(sizeof(int))) {
            memcpy(&received,CMSG_DATA(c),sizeof(int));break;
        }
    /* A reply of the wrong size, or a success that lacks its fd, is unusable. */
    bool usable=n==sizeof(reply) && !(reply.status==0 && s->head->op==3 && received<0);
    if(!usable){memset(&reply,0,sizeof(reply));reply.status=ST_NOT_READY;}
    reply.value[sizeof(reply.value)-1]=0;
    close_completion(s);
    struct request *q=s->head;
    if(q->op==2)value(s,q->serial,req_id(q),reply.status,reply.status?"":reply.value);
    else if(q->op==3&&reply.status==0)awl_activity_features_v1_send_fd(s->resource,q->serial,req_id(q),received);
    else awl_activity_features_v1_send_result(s->resource,q->serial,req_id(q),reply.status);
    if(received>=0)close(received);
    pop(s);forward(s);
    wl_client_flush(wl_resource_get_client(s->resource));return 0;
}
/* op: 0 stop, 1 start, 2 getvar, 3 get fd, 4 setvar. Takes the next request whenever nothing is in flight. */
static void forward(struct features *s) {
    struct wl_client *client=wl_resource_get_client(s->resource);
    while(!s->completion && s->head) {
        struct request *q=s->head;
        uint64_t root=s->root;
        bool ready=valid_root(root,client);
        if(s->manager){int count=0;root=awl_activity_query_root(client,&count);ready=count==1;}
        /* No ready Activity for this root: the request cannot reach a plugin. */
        if(!ready){answer(s,q,ST_NOT_READY);pop(s);continue;}
        s->fd=awl_feature_start(root,q->op,req_id(q),req_args(q));
        if(s->fd<0){answer(s,q,ST_NOT_READY);pop(s);continue;}
        s->completion=wl_event_loop_add_fd(awl_client_loop(client),s->fd,WL_EVENT_READABLE,complete,s);
        if(!s->completion){close_completion(s);wl_resource_post_no_memory(s->resource);}
        return;
    }
}
/* Lengths are the wire contract; an empty or longer string is not forwarded. */
static void submit(struct features *s,int op,uint32_t serial,const char *id,const char *args) {
    if(!*id || strlen(id)>128 || strlen(args)>3072){reject(s,op,serial,id);return;}
    size_t n=strlen(id)+1,m=strlen(args)+1;
    struct request *q=calloc(1,sizeof(*q)+n+m);
    if(!q){wl_resource_post_no_memory(s->resource);return;}
    q->op=op;q->serial=serial;memcpy(q->text,id,n);memcpy(q->text+n,args,m);
    *s->tail=q;s->tail=&q->next;forward(s);
}
static void getvar(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *key) {
    struct features *s=wl_resource_get_user_data(r);
    if(!*key || strlen(key)>128){reject(s,2,serial,key);return;}
    if(s->manager && !strcmp(key,"awl:version")){value(s,serial,key,0,AWL_MODULE_VERSION);return;}
    submit(s,2,serial,key,"");
}
static void service(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id,int op) {
    struct features *s=wl_resource_get_user_data(r);submit(s,op,serial,id,"");
}
static void start_service(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id){service(c,r,serial,id,1);}
static void stop_service(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *id){service(c,r,serial,id,0);}
static void setvar(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *key,const char *text) {
    struct features *s=wl_resource_get_user_data(r);submit(s,4,serial,key,text);
}
static void get_fd(struct wl_client *c,struct wl_resource *r,uint32_t serial,const char *key) {
    struct features *s=wl_resource_get_user_data(r);submit(s,3,serial,key,"");
}
static const struct awl_activity_features_v1_interface features_impl={destroy,start_service,stop_service,getvar,setvar,get_fd};
static void get_activity(struct wl_client *c,struct wl_resource *r,uint32_t id,struct wl_resource *root_resource) {
    struct awl_surface *root=wl_resource_get_user_data(root_resource);
    if(!root || !valid_root(root->id,c)){wl_resource_post_error(r,0,"feature target must be an owned root window");return;}
    struct features *s=calloc(1,sizeof(*s));if(!s){wl_client_post_no_memory(c);return;}
    s->resource=wl_resource_create(c,&awl_activity_features_v1_interface,1,id);
    if(!s->resource){free(s);wl_client_post_no_memory(c);return;}
    s->root=root->id;s->fd=-1;s->tail=&s->head;s->root_gone.notify=root_gone;s->role_gone.notify=role_gone;
    wl_list_init(&s->role_gone.link);
    if(root->role==AWL_ROLE_TOPLEVEL && root->u.xdg.role_res)
        wl_resource_add_destroy_listener(root->u.xdg.role_res,&s->role_gone);
    wl_resource_add_destroy_listener(root_resource,&s->root_gone);
    wl_resource_set_implementation(s->resource,&features_impl,s,free_features);
}
static const struct awl_feature_protocol_v1_interface impl={destroy,getvar,get_activity};
static void bind_feature(struct wl_client *c,void *data,uint32_t version,uint32_t id) {
    struct features *s=calloc(1,sizeof(*s));if(!s){wl_client_post_no_memory(c);return;}
    s->resource=wl_resource_create(c,&awl_feature_protocol_v1_interface,1,id);
    if(!s->resource){free(s);wl_client_post_no_memory(c);return;}
    s->manager=true;s->fd=-1;s->tail=&s->head;
    wl_resource_set_implementation(s->resource,&impl,s,free_features);
}
void awl_feature_setup(void) {
    if(!wl_global_create(g_srv.display,&awl_feature_protocol_v1_interface,1,NULL,bind_feature))LOGE("feature global failed");
}
