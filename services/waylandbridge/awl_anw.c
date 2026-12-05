/* All protocol state lives on the client's dispatch loop; native calls on worker. */
#include "awl_internal.h"
#include "awl_audio_bridge.h"
#include "awl_anw_bridge.h"
#include "awl_anw_format.h"
#include "awl_dmabuf.h"
#include "awl-anw-v1-server-protocol.h"
#include <string.h>
#include <unistd.h>

struct anw {
    struct wl_resource *resource, *root;
    struct wl_listener root_gone;
    struct awl_dmabuf_table *table;
    struct wl_event_source *completion;
    void *worker;
    void **buffers;
    size_t capacity;
    uint32_t instance, lease, serial, format, color_space;
    int report_format;
    int pending, ended, ready, reason;
    int32_t geometry[4];
    int deferred_op, deferred_fence;
    uint32_t deferred_serial, deferred_handle;
    int32_t deferred_geometry[4];
};
static uint32_t handle_of(struct anw *s,size_t i){return (2u<<24)|(s->instance<<8)|i;}
static void close_idle(struct anw *s) {
    for(size_t i=0;i<s->capacity;++i)if(s->buffers[i] && s->lease!=handle_of(s,i)) {
        awl_dmabuf_closed(s->table,handle_of(s,i));awl_anw_buffer_release(s->buffers[i]);s->buffers[i]=NULL;
    }
}
static void report_format(struct anw *s,int status) {
    if(s->report_format) {
        s->report_format=0;
        awl_anw_v1_send_format(s->resource,s->format,s->color_space,status);
    }
}
static void end(struct anw *s,int reason) {
    if(s->ended)return;report_format(s,reason==0?1:6);s->ended=1;s->reason=reason;
    awl_anw_worker_end(s->worker);
    awl_anw_v1_send_ended(s->resource,reason);close_idle(s);
}
static void detach_root(struct anw *s) {
    if(!s->root)return;
    pthread_rwlock_wrlock(&g_srv.rwl);
    struct awl_surface *root=wl_resource_get_user_data(s->root);if(root)root->anw_bound=false;
    pthread_rwlock_unlock(&g_srv.rwl);
    wl_list_remove(&s->root_gone.link);s->root=NULL;
}
static void root_gone(struct wl_listener *l,void *data) {
    struct anw *s=wl_container_of(l,s,root_gone);detach_root(s);end(s,1);
}
static int submit(struct anw *s,int op,uint32_t serial,uint32_t handle,int fence,const int32_t *g) {
    if(!s->deferred_op && op==ANW_POP &&
        (s->pending==ANW_QUEUE || s->pending==ANW_CANCEL)) {
        s->deferred_op=op;s->deferred_serial=serial;s->deferred_handle=handle;s->deferred_fence=fence;
        if(g)memcpy(s->deferred_geometry,g,sizeof(s->deferred_geometry));return 1;
    }
    if(s->pending || !s->worker || !awl_anw_submit(s->worker,op,handle,fence,g))return 0;
    s->pending=op;s->serial=serial;return 1;
}
static void request(struct anw *s,int op,uint32_t serial,uint32_t handle,int fd,const int32_t *g) {
    if(!serial){if(fd>=0)close(fd);wl_resource_post_error(s->resource,2,"serial zero is reserved");return;}
    if((s->ended && op!=ANW_QUEUE && op!=ANW_CANCEL)||!s->worker) {
        if(fd>=0)close(fd);awl_anw_v1_send_done(s->resource,serial,6);return;
    }
    if(!submit(s,op,serial,handle,fd,g)) {
        if(fd>=0)close(fd);awl_anw_v1_send_done(s->resource,serial,3);
    }
}
static int completed(int fd,uint32_t mask,void *data) {
    struct anw *s=data;struct awl_anw_result r;
    while(awl_anw_take(s->worker,&r)) {
    if(r.op==ANW_EVENT) {
        if(r.status)end(s,0);
        else if(s->ready && !s->ended && memcmp(s->geometry,r.geometry,sizeof(s->geometry))) {
            memcpy(s->geometry,r.geometry,sizeof(s->geometry));
            awl_anw_v1_send_configured(s->resource,0,r.geometry[0],r.geometry[1],r.geometry[2],r.geometry[3],0);
        }
        continue;
    }
    int op=s->pending;uint32_t serial=s->serial;s->pending=0;
    if(op==ANW_OPEN) {
        report_format(s,s->ended?6:r.status);
        if(r.status || s->ended)end(s,r.status==1?0:2);
        else {s->ready=1;memcpy(s->geometry,r.geometry,sizeof(s->geometry));
            awl_anw_v1_send_ready(s->resource,s->instance,r.geometry[2],r.geometry[3]);}
    } else if(op==ANW_GEOMETRY) {
        if(r.status==1 || r.status==6)end(s,0);
        {
            if(!r.status)memcpy(s->geometry,r.geometry,sizeof(s->geometry));
            awl_anw_v1_send_configured(s->resource,serial,s->geometry[0],s->geometry[1],s->geometry[2],s->geometry[3],r.status);
        }
    } else if(op==ANW_POP) {
        if(r.status){awl_anw_v1_send_done(s->resource,serial,r.status);if(r.status!=3)end(s,r.status==6?0:3);}
        else if(s->ended) {
            // Never deliver a late dequeue. Return its original acquire dependency.
            if(!submit(s,ANW_CANCEL,0,r.handle,r.fence,NULL)){if(r.fence>=0)close(r.fence);}
            r.fence=-1;awl_anw_v1_send_done(s->resource,serial,6);
        } else {
            uint32_t index=r.handle&255;
            if(index>=s->capacity) {
                size_t n=s->capacity?s->capacity:8;while(n<=index)n*=2;
                void *p=realloc(s->buffers,n*sizeof(*s->buffers));
                if(!p){wl_resource_post_no_memory(s->resource);goto finish;}
                s->buffers=p;memset(s->buffers+s->capacity,0,(n-s->capacity)*sizeof(*s->buffers));s->capacity=n;
            }
            if(r.buffer) {
                s->buffers[index]=r.buffer;r.buffer=NULL;
                awl_dmabuf_created(s->table,r.handle,s->buffers[index]);
            }
            if(!s->buffers[index]){wl_resource_post_error(s->resource,2,"missing storage registration");goto finish;}
            s->lease=r.handle;
            if(r.fence>=0)awl_anw_v1_send_popped_fenced(s->resource,serial,r.handle,r.fence);
            else awl_anw_v1_send_popped(s->resource,serial,r.handle);
        }
    } else if(op==ANW_QUEUE || op==ANW_CANCEL) {
        s->lease=0;
        if(serial)awl_anw_v1_send_done(s->resource,serial,r.status);
        if(r.status)end(s,3);
        if(s->ended)close_idle(s);
    }
finish:
    if(r.fence>=0)close(r.fence);awl_anw_buffer_release(r.buffer);
    if(s->deferred_op) {
        int op=s->deferred_op,fd=s->deferred_fence;s->deferred_op=0;s->deferred_fence=-1;
        request(s,op,s->deferred_serial,s->deferred_handle,fd,s->deferred_geometry);
    }
    }
    wl_client_flush(wl_resource_get_client(s->resource));return 0;
}
static void free_anw(struct wl_resource *r) {
    struct anw *s=wl_resource_get_user_data(r);
    if(s->completion)wl_event_source_remove(s->completion);
    if(s->deferred_fence>=0)close(s->deferred_fence);
    awl_anw_worker_destroy(s->worker);s->lease=0;close_idle(s);free(s->buffers);
    detach_root(s);awl_dmabuf_unref(s->table);free(s);
}
static void destroy_anw(struct wl_client *c,struct wl_resource *r) {
    struct anw *s=wl_resource_get_user_data(r);
    if(s->lease || s->deferred_op || (s->pending && !s->ended)) {
        wl_resource_post_error(r,4,"return buffers and finish pending requests before destroy");return;
    }
    wl_resource_destroy(r);
}
static void geometry(struct wl_client *c,struct wl_resource *r,uint32_t serial,int32_t x,int32_t y,int32_t w,int32_t h) {
    int32_t g[4]={x,y,w,h};request(wl_resource_get_user_data(r),ANW_GEOMETRY,serial,0,-1,g);
}
static void pop(struct wl_client *c,struct wl_resource *r,uint32_t serial) {
    struct anw *s=wl_resource_get_user_data(r);
    if(s->lease && s->pending!=ANW_QUEUE && s->pending!=ANW_CANCEL){awl_anw_v1_send_done(r,serial,3);return;}request(s,ANW_POP,serial,0,-1,NULL);
}
static void give(struct wl_resource *r,int op,uint32_t serial,uint32_t handle,int fence) {
    struct anw *s=wl_resource_get_user_data(r);
    if(!s->lease || s->lease!=handle) {
        if(fence>=0)close(fence);wl_resource_post_error(r,3,"handle not leased from this ANW");return;
    }
    request(s,op,serial,handle,fence,NULL);
}
static void queue(struct wl_client *c,struct wl_resource *r,uint32_t serial,uint32_t handle){give(r,ANW_QUEUE,serial,handle,-1);}
static void queue_fenced(struct wl_client *c,struct wl_resource *r,uint32_t serial,uint32_t handle,int32_t fd){give(r,ANW_QUEUE,serial,handle,fd);}
static void cancel(struct wl_client *c,struct wl_resource *r,uint32_t serial,uint32_t handle){give(r,ANW_CANCEL,serial,handle,-1);}
static void cancel_fenced(struct wl_client *c,struct wl_resource *r,uint32_t serial,uint32_t handle,int32_t fd){give(r,ANW_CANCEL,serial,handle,fd);}
static const struct awl_anw_v1_interface impl={destroy_anw,geometry,pop,queue,queue_fenced,cancel,cancel_fenced};
static void create_common(struct wl_client *c,struct wl_resource *r,uint32_t id,struct wl_resource *root,uint32_t format,uint32_t color_space,int explicit_format) {
    pthread_rwlock_wrlock(&g_srv.rwl);
    struct awl_surface *surface=wl_resource_get_user_data(root);
    bool valid=surface && wl_resource_get_client(root)==c && (surface->role==AWL_ROLE_TOPLEVEL || surface->role==AWL_ROLE_XWAYLAND);
    bool bound=valid && surface->anw_bound;uint64_t win=valid?surface->id:0;
    if(valid&&!bound)surface->anw_bound=true;
    pthread_rwlock_unlock(&g_srv.rwl);
    if(!valid||bound){wl_resource_post_error(r,bound?1:0,"invalid root or existing ANW");return;}
    struct anw *s=calloc(1,sizeof(*s));struct wl_resource *obj=wl_resource_create(c,&awl_anw_v1_interface,1,id);
    if(!s||!obj){free(s);if(obj)wl_resource_destroy(obj);wl_client_post_no_memory(c);return;}
    s->format=format;s->color_space=color_space;s->report_format=explicit_format;
    s->resource=obj;s->root=root;s->deferred_fence=-1;s->root_gone.notify=root_gone;
    wl_resource_add_destroy_listener(root,&s->root_gone);
    wl_resource_set_implementation(obj,&impl,s,free_anw);
    s->table=awl_dmabuf_acquire(root);
    if(!s->table){end(s,0);return;}
    s->instance=awl_dmabuf_instance(s->table);
    void *host=awl_audio_host_acquire(win);int fd=-1;
    s->worker=awl_anw_worker_create(host,s->instance,&fd);if(host)awl_audio_host_release(host);
    if(!s->worker){end(s,0);return;}
    s->completion=wl_event_loop_add_fd(awl_client_loop(c),fd,WL_EVENT_READABLE,completed,s);
    if(!s->completion){wl_client_post_no_memory(c);return;}
    int32_t args[4]={(int32_t)format,(int32_t)color_space,0,0};
    submit(s,ANW_OPEN,0,0,-1,args);
}
static void destroy(struct wl_client *c,struct wl_resource *r){wl_resource_destroy(r);}
static void create(struct wl_client *c,struct wl_resource *r,uint32_t id,struct wl_resource *root) {
    create_common(c,r,id,root,0x34324241u,0,0);
}
static void create_format(struct wl_client *c,struct wl_resource *r,uint32_t id,struct wl_resource *root,uint32_t format,uint32_t color_space) {
    create_common(c,r,id,root,format,color_space,1);
}
struct capabilities {
    struct wl_resource *resource;
    struct wl_event_source *completion;
    void *worker;
};
static void free_caps(struct wl_resource *r) {
    struct capabilities *s=wl_resource_get_user_data(r);
    if(s->completion)wl_event_source_remove(s->completion);
    awl_anw_worker_destroy(s->worker);free(s);
}
static int caps_completed(int fd,uint32_t mask,void *data) {
    struct capabilities *s=data;struct awl_anw_result r;
    if(!awl_anw_take(s->worker,&r))return 0;
    if(!r.status)for(int i=0;i<AWL_ANW_FORMAT_COUNT;++i)
        for(int color=0;color<4;++color)if(r.geometry[i]&(1<<color))
            awl_anw_capabilities_v1_send_supported(s->resource,awl_anw_formats[i].fourcc,color);
    awl_anw_capabilities_v1_send_done(s->resource,r.status);
    wl_event_source_remove(s->completion);s->completion=NULL;
    awl_anw_worker_destroy(s->worker);s->worker=NULL;
    wl_client_flush(wl_resource_get_client(s->resource));return 0;
}
static const struct awl_anw_capabilities_v1_interface caps_impl={destroy};
static void get_caps(struct wl_client *c,struct wl_resource *r,uint32_t id,struct wl_resource *root) {
    pthread_rwlock_rdlock(&g_srv.rwl);
    struct awl_surface *surface=wl_resource_get_user_data(root);
    bool valid=surface && wl_resource_get_client(root)==c && (surface->role==AWL_ROLE_TOPLEVEL || surface->role==AWL_ROLE_XWAYLAND);
    uint64_t win=valid?surface->id:0;
    pthread_rwlock_unlock(&g_srv.rwl);
    if(!valid){wl_resource_post_error(r,0,"capabilities require owned root");return;}
    struct capabilities *s=calloc(1,sizeof(*s));
    struct wl_resource *obj=wl_resource_create(c,&awl_anw_capabilities_v1_interface,1,id);
    if(!s||!obj){free(s);if(obj)wl_resource_destroy(obj);wl_client_post_no_memory(c);return;}
    s->resource=obj;wl_resource_set_implementation(obj,&caps_impl,s,free_caps);
    void *host=awl_audio_host_acquire(win);int fd=-1;
    s->worker=awl_anw_worker_create(host,0,&fd);if(host)awl_audio_host_release(host);
    if(!s->worker){awl_anw_capabilities_v1_send_done(obj,1);return;}
    s->completion=wl_event_loop_add_fd(awl_client_loop(c),fd,WL_EVENT_READABLE,caps_completed,s);
    if(!s->completion){wl_client_post_no_memory(c);return;}
    if(!awl_anw_submit(s->worker,ANW_CAPS,0,-1,NULL))wl_client_post_no_memory(c);
}
static const struct awl_anw_protcol_v1_interface manager={destroy,create,get_caps,create_format};
static void bind_anw(struct wl_client *c,void *data,uint32_t v,uint32_t id) {
    struct wl_resource *r=wl_resource_create(c,&awl_anw_protcol_v1_interface,1,id);
    if(!r){wl_client_post_no_memory(c);return;}wl_resource_set_implementation(r,&manager,NULL,NULL);
}
void awl_anw_setup(void){if(!wl_global_create(g_srv.display,&awl_anw_protcol_v1_interface,1,NULL,bind_anw))LOGE("ANW global failed");}
