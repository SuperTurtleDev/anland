#include "awl_internal.h"
#include "awl-screen-protocol-v1-server-protocol.h"
#include <string.h>
#include <stddef.h>

struct subscription {
    struct wl_list link;
    struct wl_resource *resource;
    struct wl_client *client;
    bool pending, initial;
    uint32_t serial;
    int display, width, height;
};
struct placement {
    struct wl_list link;
    uint64_t root;
    int display, width, height;
    bool attached;
};
static struct wl_list subscribers, placements;
static pthread_mutex_t lock=PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t publisher=PTHREAD_MUTEX_INITIALIZER;
static awl_screen_info_t screens[64];
static int screen_count;
static bool available;
static int index_of(const awl_screen_info_t *list,int count,int id){
    for(int i=0;i<count;i++)if(list[i].id==id)return i;return -1;
}
/* All resource lifetime and sends are protected by this lock. Never call the
 * Android adapter or acquire topology locks inside it. */
void awl_screen_update(const awl_screen_info_t *next,int count){
    if(count>64||count< -1||(count>0&&!next))return;
    /* Keep producer order across both protocols without nesting lock and rwl. */
    pthread_mutex_lock(&publisher);
    if(count>=0)awl_output_snapshot(next,count);
    pthread_mutex_lock(&lock);
    struct subscription*s;
    wl_list_for_each(s,&subscribers,link){
        if(count>=0){
            for(int i=0;!s->initial&&i<screen_count;i++)if(index_of(next,count,screens[i].id)<0)
                awl_screen_protocol_v1_send_removed(s->resource,screens[i].id);
            for(int i=0;i<count;i++){
                int old=s->initial?-1:index_of(screens,screen_count,next[i].id);
                if(old<0)awl_screen_protocol_v1_send_added(s->resource,next[i].id);
                else if(memcmp(&screens[old],&next[i],offsetof(awl_screen_info_t,refresh_mhz)))awl_screen_protocol_v1_send_changed(s->resource,next[i].id);
            }
        }
        if(count>=0)s->initial=false;
        wl_client_flush(s->client);
    }
    /* Unknown is not a physical unplug. Keep the last snapshot for comparison,
     * but gate queries until the producer reconnects. */
    available=count>=0;
    if(available){if(count)memcpy(screens,next,(size_t)count*sizeof(*next));screen_count=count;}
    pthread_mutex_unlock(&lock);
    pthread_mutex_unlock(&publisher);
}
static void send_screen(struct wl_resource*r,uint32_t serial,const awl_screen_info_t*s){
    awl_screen_protocol_v1_send_screen(r,serial,s->id,s->name,s->kind,s->physical_w,s->physical_h,
        s->logical_w,s->logical_h,s->mm_w,s->mm_h,s->rotation,s->dpi);
}
static void destroy(struct wl_client*c,struct wl_resource*r){wl_resource_destroy(r);}
static void list(struct wl_client*c,struct wl_resource*r,uint32_t serial){
    pthread_mutex_lock(&lock);
    for(int i=0;available&&i<screen_count;i++)send_screen(r,serial,&screens[i]);
    awl_screen_protocol_v1_send_done(r,serial,!available?1:0);pthread_mutex_unlock(&lock);
}
static void query(struct wl_client*c,struct wl_resource*r,uint32_t serial,int32_t id){
    pthread_mutex_lock(&lock);int i=index_of(screens,screen_count,id);
    if(available&&i>=0)send_screen(r,serial,&screens[i]);
    awl_screen_protocol_v1_send_done(r,serial,!available?1:i<0?2:0);pthread_mutex_unlock(&lock);
}
static void set_next(struct wl_client*c,struct wl_resource*r,uint32_t serial,int32_t id,int32_t w,int32_t h){
    pthread_mutex_lock(&lock);struct subscription*s=wl_resource_get_user_data(r);
    int status=0;
    if(!((w==0&&h==0)||(w>0&&h>0&&w<=16384&&h<=16384)))status=3;
    else if(id< -1)status=2;
    else if(id>=0&&!available)status=1;
    else if(id>=0&&index_of(screens,screen_count,id)<0)status=2;
    if(!status){s->pending=true;s->serial=serial;s->display=id;s->width=w;s->height=h;}
    awl_screen_protocol_v1_send_done(r,serial,status);pthread_mutex_unlock(&lock);
}
static void clear_next(struct wl_client*c,struct wl_resource*r){
    pthread_mutex_lock(&lock);((struct subscription*)wl_resource_get_user_data(r))->pending=false;pthread_mutex_unlock(&lock);
}
static const struct awl_screen_protocol_v1_interface impl={destroy,list,query,set_next,clear_next};
static void free_subscription(struct wl_resource*r){
    struct subscription*s=wl_resource_get_user_data(r);pthread_mutex_lock(&lock);wl_list_remove(&s->link);pthread_mutex_unlock(&lock);free(s);
}
static void bind_screen(struct wl_client*c,void*d,uint32_t version,uint32_t id){
    struct wl_resource*r=wl_resource_create(c,&awl_screen_protocol_v1_interface,1,id);
    if(!r){wl_client_post_no_memory(c);return;}
    struct subscription*s=calloc(1,sizeof(*s));if(!s){wl_resource_destroy(r);wl_client_post_no_memory(c);return;}
    s->resource=r;s->client=c;
    pthread_mutex_lock(&lock);struct subscription*other;
    wl_list_for_each(other,&subscribers,link)if(other->client==c){
        pthread_mutex_unlock(&lock);free(s);wl_resource_post_error(r,0,"one screen subscription per connection");return;
    }
    wl_list_insert(&subscribers,&s->link);wl_resource_set_implementation(r,&impl,s,free_subscription);
    s->initial=!available;
    for(int i=0;available&&i<screen_count;i++)awl_screen_protocol_v1_send_added(r,screens[i].id);
    pthread_mutex_unlock(&lock);
}
/* Called once at root role assignment, before its initial configure. */
void awl_screen_root_created(struct wl_client*c,struct awl_surface*surface,int *w,int *h){
    pthread_mutex_lock(&lock);struct subscription*s;
    wl_list_for_each(s,&subscribers,link)if(s->client==c&&s->pending){
        struct placement*p=calloc(1,sizeof(*p));
        if(!p){pthread_mutex_unlock(&lock);wl_client_post_no_memory(c);return;}
        p->root=surface->id;p->display=s->display;p->width=s->width;p->height=s->height;
        wl_list_insert(&placements,&p->link);s->pending=false;
        if(p->width&&w&&h){*w=p->width;*h=p->height;}
        awl_screen_protocol_v1_send_consumed(s->resource,s->serial,surface->resource);break;
    }
    pthread_mutex_unlock(&lock);
}
int awl_screen_placement(uint64_t root,int *display,int *w,int *h){
    *display=-1;*w=*h=0;int found=0;
    pthread_mutex_lock(&lock);struct placement*p;
    wl_list_for_each(p,&placements,link)if(p->root==root&&!p->attached){
        *display=p->display;*w=p->width;*h=p->height;
        if(*display>=0&&index_of(screens,screen_count,*display)<0)*display=-1;
        found=1;break;
    }
    pthread_mutex_unlock(&lock);return found;
}
void awl_screen_attached(uint64_t root){
    pthread_mutex_lock(&lock);struct placement*p;wl_list_for_each(p,&placements,link)if(p->root==root)p->attached=true;pthread_mutex_unlock(&lock);
}
void awl_screen_surface_gone(uint64_t root){
    pthread_mutex_lock(&lock);struct placement*p,*tmp;
    wl_list_for_each_safe(p,tmp,&placements,link)if(p->root==root){wl_list_remove(&p->link);free(p);}
    pthread_mutex_unlock(&lock);
}
void awl_screen_setup(void){
    wl_list_init(&subscribers);wl_list_init(&placements);
    screen_count=0;available=false;
    if(!wl_global_create(g_srv.display,&awl_screen_protocol_v1_interface,1,NULL,bind_screen))LOGE("screen global create failed");
}
