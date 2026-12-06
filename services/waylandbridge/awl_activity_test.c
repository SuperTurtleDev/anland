#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-activity-protocol-v1-client-protocol.h"
#include "awl-feature-protocol-v1-client-protocol.h"
#include "awl-audio-v1-client-protocol.h"
#include "awl-camera-v1-client-protocol.h"
#include <assert.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

struct client;
struct subscription {
    struct client *client;
    struct awl_activity_protocol_v1 *proxy;
    int ready, left, enabled;
    uint64_t id;
};
struct client {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_shm *shm;
    struct xdg_wm_base *wm;
    struct awl_feature_protocol_v1 *feature;
    struct awl_audio_protocol_v1 *audio;
    struct awl_camera_protcol_v1 *camera;
    int audio_ready, camera_ready, output_count, camera_count;
    struct awl_activity_features_v1 *actions;
    struct wl_surface *root;
    struct xdg_surface *xdg;
    struct xdg_toplevel *top;
    struct wl_buffer *buffer;
    struct subscription sub;
    uint32_t global, serial;
    int configured, frame, toast;
    int conf_w,conf_h; // last xdg_toplevel size the compositor configured
    int result[256], enabled[256];
    int fd_result[256], fd_value[256];
};
static uint64_t now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC,&t); return t.tv_sec*1000ull+t.tv_nsec/1000000; }
static void pump(struct client *c, int ms) {
    while (wl_display_prepare_read(c->display)) assert(wl_display_dispatch_pending(c->display)>=0);
    assert(wl_display_flush(c->display)>=0);
    struct pollfd fd={wl_display_get_fd(c->display),POLLIN,0};
    int n=poll(&fd,1,ms);
    if(n>0 && (fd.revents&POLLIN)) assert(wl_display_read_events(c->display)>=0);
    else wl_display_cancel_read(c->display);
    assert(wl_display_dispatch_pending(c->display)>=0);
}
static void wait_count(struct client *c, int *field, int count) {
    uint64_t deadline=now()+15000;
    while(*field<count && now()<deadline) pump(c,50);
    assert(*field==count);
}
static void ready(void *data, struct awl_activity_protocol_v1 *p, struct wl_surface *root,
                  uint32_t hi, uint32_t lo, uint32_t enabled) {
    struct subscription *s=data;
    assert(s->client->root && root==s->client->root);
    uint64_t id=((uint64_t)hi<<32)|lo;
    assert(id && (!s->id || s->id==id) && enabled<=1);
    assert(s->ready==s->left);
    s->id=id; s->enabled=enabled; s->ready++;
    printf("ready %llu egl=%u\n",(unsigned long long)id,enabled);
}
static void left(void *data, struct awl_activity_protocol_v1 *p, uint32_t hi,uint32_t lo) {
    struct subscription *s=data;
    assert(s->id==(((uint64_t)hi<<32)|lo) && s->ready==s->left+1);
    s->left++;
    printf("left %llu\n",(unsigned long long)s->id);
}
static void result(void *data, struct awl_activity_protocol_v1 *p,uint32_t serial,
                   uint32_t hi,uint32_t lo,uint32_t status,uint32_t enabled) {
    struct client *c=((struct subscription*)data)->client;
    assert(serial<256 && c->result[serial]==-1 && status<=5 && enabled<=1);
    assert(!status || enabled==0);
    c->result[serial]=status; c->enabled[serial]=enabled;
    printf("egl_result %u status=%u enabled=%u\n",serial,status,enabled);
}
static const struct awl_activity_protocol_v1_listener listener={ready,left,result};
static void subscribe(struct client *c, struct subscription *s) {
    memset(s,0,sizeof(*s)); s->client=c;
    s->proxy=wl_registry_bind(c->registry,c->global,&awl_activity_protocol_v1_interface,1);
    awl_activity_protocol_v1_add_listener(s->proxy,&listener,s);
}
static void ping(void *data,struct xdg_wm_base *wm,uint32_t serial){xdg_wm_base_pong(wm,serial);}
static const struct xdg_wm_base_listener wm_listener={ping};
static void global(void *data,struct wl_registry *r,uint32_t id,const char *name,uint32_t version) {
    struct client *c=data;
    if(!strcmp(name,"wl_compositor"))c->compositor=wl_registry_bind(r,id,&wl_compositor_interface,4);
    if(!strcmp(name,"wl_shm"))c->shm=wl_registry_bind(r,id,&wl_shm_interface,1);
    if(!strcmp(name,"xdg_wm_base")){c->wm=wl_registry_bind(r,id,&xdg_wm_base_interface,1);xdg_wm_base_add_listener(c->wm,&wm_listener,NULL);}
    if(!strcmp(name,"awl_feature_protocol_v1"))c->feature=wl_registry_bind(r,id,&awl_feature_protocol_v1_interface,1);
    if(!strcmp(name,"awl_activity_protocol_v1"))c->global=id;
    if(!strcmp(name,"awl_audio_protocol_v1"))c->audio=wl_registry_bind(r,id,&awl_audio_protocol_v1_interface,1);
    if(!strcmp(name,"awl_camera_protcol_v1"))c->camera=wl_registry_bind(r,id,&awl_camera_protcol_v1_interface,1);
}
static void removed(void *d,struct wl_registry *r,uint32_t id){}
static const struct wl_registry_listener registry_listener={global,removed};
static void connect_client(struct client *c) {
    memset(c,0,sizeof(*c));for(int i=0;i<256;i++)c->result[i]=-1;
    c->display=wl_display_connect(NULL);assert(c->display);
    c->registry=wl_display_get_registry(c->display);wl_registry_add_listener(c->registry,&registry_listener,c);
    assert(wl_display_roundtrip(c->display)>=0 && c->global && c->feature && c->wm && c->shm && c->compositor);
    subscribe(c,&c->sub);assert(wl_display_roundtrip(c->display)>=0);
    assert(!c->sub.ready && !c->sub.left); // no root needed to subscribe
}
static void configure(void *data,struct xdg_surface *xdg,uint32_t serial) {
    xdg_surface_ack_configure(xdg,serial);((struct client*)data)->configured=1;
}
static const struct xdg_surface_listener surface_listener={configure};
static void size(void *data,struct xdg_toplevel *top,int32_t w,int32_t h,struct wl_array *states){
    struct client *c=data;c->conf_w=w;c->conf_h=h;
}
static void closed(void *data,struct xdg_toplevel *top){}
static const struct xdg_toplevel_listener top_listener={.configure=size,.close=closed};
static void feature_result(void *data,struct awl_activity_features_v1 *f,uint32_t serial,const char *id,uint32_t status) {
    struct client*c=data;c->toast=(int)status;
    if(serial<256&&c->fd_result[serial]==-1)c->fd_result[serial]=(int)status;
    printf("toast %u\n",status);
}
static int plugin_query_status;
static char plugin_query_text[3073];
static void plugin_value(void *data,struct awl_activity_features_v1 *f,uint32_t serial,const char *key,uint32_t status,const char *value) {
    plugin_query_status=status;snprintf(plugin_query_text,sizeof(plugin_query_text),"%s",value);
}
static void plugin_fd(void *data,struct awl_activity_features_v1 *f,uint32_t serial,const char *key,int32_t fd) {
    struct client*c=data;assert(serial<256&&fd>=0&&c->fd_result[serial]==-1);
    c->fd_value[serial]=fd;c->fd_result[serial]=0;
    printf("fd %u %s %d\n",serial,key,fd);
}
static const struct awl_activity_features_v1_listener feature_listener={feature_result,plugin_value,plugin_fd};
static void audio_ready(void *data,struct awl_audio_window_v1 *a){((struct client*)data)->audio_ready=1;}
static void audio_failed(void *data,struct awl_audio_window_v1 *a,uint32_t status){fprintf(stderr,"audio failed %u\n",status);abort();}
static void audio_count(void *data,struct awl_audio_window_v1 *a,uint32_t count){assert(count>0);((struct client*)data)->output_count=count;}
static const struct awl_audio_window_v1_listener audio_listener={.ready=audio_ready,.failed=audio_failed,.device_count=audio_count};
static void camera_ready(void *data,struct awl_camera_service_v1 *s){((struct client*)data)->camera_ready=1;}
static void camera_failed(void *data,struct awl_camera_service_v1 *s,uint32_t status){fprintf(stderr,"camera failed %u\n",status);abort();}
static void camera_count(void *data,struct awl_camera_service_v1 *s,uint32_t count){assert(count>0);((struct client*)data)->camera_count=count;}
static const struct awl_camera_service_v1_listener camera_listener={.ready=camera_ready,.failed=camera_failed,.camera_count=camera_count};
static void check_service(struct client *c) {
    assert(c->audio && c->camera);
    c->audio_ready=c->camera_ready=c->output_count=c->camera_count=0;
    struct awl_audio_window_v1 *audio=awl_audio_protocol_v1_get_audio(c->audio,c->root);
    awl_audio_window_v1_add_listener(audio,&audio_listener,c);
    struct awl_camera_service_v1 *camera=awl_camera_protcol_v1_start_service(c->camera,c->root);
    awl_camera_service_v1_add_listener(camera,&camera_listener,c);
    wait_count(c,&c->audio_ready,1);wait_count(c,&c->camera_ready,1);
    awl_audio_window_v1_get_device_count(audio,AWL_AUDIO_PROTOCOL_V1_DIRECTION_OUTPUT);
    awl_camera_service_v1_get_camera_count(camera);
    assert(wl_display_roundtrip(c->display)>=0 && c->output_count>0 && c->camera_count>0);
    printf("services ready audio_outputs=%d cameras=%d\n",c->output_count,c->camera_count);
    awl_audio_window_v1_destroy(audio);awl_camera_service_v1_destroy(camera);
    c->toast=-1;
    awl_activity_features_v1_setvar(c->actions,1,"awl:toast:show","{\"text\":\"Activity ready / EGL control\"}");
    uint64_t deadline=now()+5000;while(c->toast<0 && now()<deadline)pump(c,50);
    assert(c->toast==0);
}
static void create_root(struct client *c) {
    c->root=wl_compositor_create_surface(c->compositor);
    c->xdg=xdg_wm_base_get_xdg_surface(c->wm,c->root);xdg_surface_add_listener(c->xdg,&surface_listener,c);
    c->top=xdg_surface_get_toplevel(c->xdg);xdg_toplevel_add_listener(c->top,&top_listener,c);
    xdg_toplevel_set_title(c->top,"AWL Activity protocol test");
    xdg_toplevel_set_app_id(c->top,"com.anlandtest.activity");
    c->actions=awl_feature_protocol_v1_get_activity(c->feature,c->root);
    awl_activity_features_v1_add_listener(c->actions,&feature_listener,c);
    wl_surface_commit(c->root);wait_count(c,&c->configured,1);
    assert(!c->sub.ready); // a root role alone is not Activity readiness
    int fd=memfd_create("activity-root",MFD_CLOEXEC);assert(fd>=0 && !ftruncate(fd,320*240*4));
    uint32_t *pixels=mmap(NULL,320*240*4,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);assert(pixels!=MAP_FAILED);
    for(int i=0;i<320*240;i++)pixels[i]=0xff207040;
    struct wl_shm_pool *pool=wl_shm_create_pool(c->shm,fd,320*240*4);
    c->buffer=wl_shm_pool_create_buffer(pool,0,320,240,1280,WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);munmap(pixels,320*240*4);close(fd);
    wl_surface_attach(c->root,c->buffer,0,0);wl_surface_damage_buffer(c->root,0,0,320,240);wl_surface_commit(c->root);
    wait_count(c,&c->sub.ready,1);assert(c->sub.enabled==1);
    check_service(c); // no sleeps or availability retries after ready
}
static uint32_t request(struct client *c,struct subscription *s,uint64_t id,int enabled) {
    uint32_t serial=++c->serial;assert(serial<256);
    awl_activity_protocol_v1_set_egl(s->proxy,serial,id>>32,id,enabled);return serial;
}
static int wait_result(struct client *c,uint32_t serial) {
    uint64_t deadline=now()+10000;while(c->result[serial]<0 && now()<deadline)pump(c,50);
    assert(c->result[serial]>=0);return c->result[serial];
}
static void set_egl(struct client *c,int enabled) {
    uint32_t serial=request(c,&c->sub,c->sub.id,enabled);
    assert(wait_result(c,serial)==0 && c->enabled[serial]==enabled);
}
static void frame(void *data,struct wl_callback *cb,uint32_t time) {
    ((struct client*)data)->frame++;wl_callback_destroy(cb);
}
static const struct wl_callback_listener frame_listener={frame};
static void request_frame(struct client *c) {
    struct wl_callback *cb=wl_surface_frame(c->root);wl_callback_add_listener(cb,&frame_listener,c);wl_surface_commit(c->root);
}
/* Standalone dex integration mode: native Android controls, input hooks,
 * virtual dependencies and touchpad input are checked at the Wayland endpoint. */
static int plugin_pointer_moves,plugin_buttons,plugin_touches,plugin_key_down,plugin_key_up,plugin_axes;
static uint32_t plugin_last_key;
static struct wl_seat *plugin_seat;
static void pe(void*d,struct wl_pointer*p,uint32_t serial,struct wl_surface*s,wl_fixed_t x,wl_fixed_t y){}
static void pl(void*d,struct wl_pointer*p,uint32_t serial,struct wl_surface*s){}
static void pm(void*d,struct wl_pointer*p,uint32_t time,wl_fixed_t x,wl_fixed_t y){plugin_pointer_moves++;}
static void pb(void*d,struct wl_pointer*p,uint32_t serial,uint32_t time,uint32_t button,uint32_t state){plugin_buttons++;}
static void pa(void*d,struct wl_pointer*p,uint32_t time,uint32_t axis,wl_fixed_t value){plugin_axes++;}
static void pf(void*d,struct wl_pointer*p){}
static void ps(void*d,struct wl_pointer*p,uint32_t source){}
static void pst(void*d,struct wl_pointer*p,uint32_t time,uint32_t axis){}
static void pd(void*d,struct wl_pointer*p,uint32_t axis,int32_t discrete){}
static const struct wl_pointer_listener plugin_pointer_l={pe,pl,pm,pb,pa,pf,ps,pst,pd};
static void km(void*d,struct wl_keyboard*k,uint32_t format,int fd,uint32_t size){close(fd);}
static void ke(void*d,struct wl_keyboard*k,uint32_t serial,struct wl_surface*s,struct wl_array*keys){}
static void kl(void*d,struct wl_keyboard*k,uint32_t serial,struct wl_surface*s){}
static void kk(void*d,struct wl_keyboard*k,uint32_t serial,uint32_t time,uint32_t key,uint32_t state){plugin_last_key=key;if(state)plugin_key_down++;else plugin_key_up++;printf("plugin key %u %u\n",key,state);}
static void kmod(void*d,struct wl_keyboard*k,uint32_t s,uint32_t dep,uint32_t lat,uint32_t lock,uint32_t group){}
static void kr(void*d,struct wl_keyboard*k,int32_t rate,int32_t delay){}
static const struct wl_keyboard_listener plugin_keyboard_l={km,ke,kl,kk,kmod,kr};
static void td(void*d,struct wl_touch*t,uint32_t serial,uint32_t time,struct wl_surface*s,int32_t id,wl_fixed_t x,wl_fixed_t y){plugin_touches++;}
static void tu(void*d,struct wl_touch*t,uint32_t serial,uint32_t time,int32_t id){}
static void tm(void*d,struct wl_touch*t,uint32_t time,int32_t id,wl_fixed_t x,wl_fixed_t y){}
static void tf(void*d,struct wl_touch*t){}
static void tc(void*d,struct wl_touch*t){}
static const struct wl_touch_listener plugin_touch_l={td,tu,tm,tf,tc};
static void plugin_global(void*d,struct wl_registry*r,uint32_t name,const char*interface,uint32_t v){
    if(!strcmp(interface,"wl_seat")){
        plugin_seat=wl_registry_bind(r,name,&wl_seat_interface,5);
        wl_pointer_add_listener(wl_seat_get_pointer(plugin_seat),&plugin_pointer_l,NULL);
        wl_keyboard_add_listener(wl_seat_get_keyboard(plugin_seat),&plugin_keyboard_l,NULL);
        wl_touch_add_listener(wl_seat_get_touch(plugin_seat),&plugin_touch_l,NULL);
    }
}
static const struct wl_registry_listener plugin_registry_l={plugin_global,removed};
static const char *plugin_text(struct client *c,const char *key){
    plugin_query_status=-1;awl_activity_features_v1_getvar(c->actions,10,key);
    uint64_t end=now()+5000;while(plugin_query_status<0&&now()<end)pump(c,25);
    assert(plugin_query_status==0);return plugin_query_text;
}
static int plugin_status(struct client*c,const char *key,int expected){
    plugin_query_status=-1;awl_activity_features_v1_getvar(c->actions,10,key);
    uint64_t end=now()+5000;while(plugin_query_status<0&&now()<end)pump(c,25);
    assert(plugin_query_status==expected);return plugin_query_status;
}
static void plugin_call(struct client*c,const char *id,int start,int expected){
    c->toast=-1;
    if(start)awl_activity_features_v1_start(c->actions,11,id);else awl_activity_features_v1_stop(c->actions,11,id);
    uint64_t end=now()+5000;while(c->toast<0&&now()<end)pump(c,25);assert(c->toast==expected);
}
static int plugin_last_fd;
static int plugin_fd_call(struct client*c,const char *key){
    static uint32_t next=20;uint32_t serial=next++;assert(serial<256);
    c->fd_result[serial]=-1;c->fd_value[serial]=-1;
    awl_activity_features_v1_get_fd(c->actions,serial,key);
    uint64_t end=now()+5000;while(c->fd_result[serial]<0&&now()<end)pump(c,25);
    assert(c->fd_result[serial]>=0);
    plugin_last_fd=c->fd_result[serial]==0?c->fd_value[serial]:-1;
    return c->fd_result[serial];
}
static void probe_stats(struct client*c,const char*key,int *starts,int *stops,int *clicks,int *keys){assert(sscanf(plugin_text(c,key),"%d,%d,%d,%d",starts,stops,clicks,keys)==4);}
/** A setvar on the second plugin; the status must be success. */
static void plugin_set(struct client*c,const char *key,const char *value){
    c->toast=-1;awl_activity_features_v1_setvar(c->actions,12,key,value);
    uint64_t end=now()+5000;while(c->toast<0&&now()<end)pump(c,25);
    assert(c->toast==0);
}
/** Events the second plugin's input hook saw: keys, touch channel, generic motion. */
static void input_stats(struct client*c,int *keys,int *touches,int *motions){assert(sscanf(plugin_text(c,"awl:probe-second:input"),"%d,%d,%d",keys,touches,motions)==3);}
/** Lets queued input land before a count is compared with an earlier one. */
static void settle(struct client*c){uint64_t end=now()+800;while(now()<end)pump(c,50);}
static int plugin_test(void){
    struct client c;connect_client(&c);
    struct wl_registry *r=wl_display_get_registry(c.display);wl_registry_add_listener(r,&plugin_registry_l,NULL);assert(wl_display_roundtrip(c.display)>=0&&plugin_seat);
    create_root(&c);assert(!strcmp(plugin_text(&c,"awl:touchpad:version"),"1.0"));
    // The host starts the always-on set at every ready; the member got no client request.
    {const char *stats;uint64_t until=now()+5000;
     do{stats=plugin_text(&c,"awl:probe-second:auto");if(strcmp(stats,"1,0"))pump(&c,50);}while(strcmp(stats,"1,0")&&now()<until);
     assert(!strcmp(stats,"1,0"));}
    // Longest id first; an id that does not consume a key lets a shorter one try.
    assert(!strcmp(plugin_text(&c,"awl:probe-first:deep:leaf"),"leaf"));
    assert(!strcmp(plugin_text(&c,"awl:probe-first:shared:x"),"second")); // another plugin owns the nested id
    assert(!strcmp(plugin_text(&c,"awl:probe-first:chain"),"chain"));
    assert(plugin_status(&c,"awl:probe-first:custom",8)==8); // a plugin-defined status travels unchanged
    assert(plugin_fd_call(&c,"awl:probe-first:probe")==5); // known route, its service is not started: error_not_ready
    assert(plugin_fd_call(&c,"awl:no-such:probe")==1); // no id consumed the key
    plugin_call(&c,"awl:no-such-service",1,1);
    plugin_call(&c,"awl:probe-group",1,0);plugin_call(&c,"awl:probe-group",1,0); // every member answers busy: the set still succeeds
    assert(plugin_fd_call(&c,"awl:probe-first:probe")==0);
    char fd_byte;assert(plugin_last_fd>=0&&read(plugin_last_fd,&fd_byte,1)==1&&fd_byte==0);
    close(plugin_last_fd);
    assert(plugin_fd_call(&c,"awl:probe-first:bad")==1); // the route declines and nothing shorter consumes it
    int starts,stops,clicks,keys;probe_stats(&c,"awl:probe-first:stats",&starts,&stops,&clicks,&keys);assert(starts==1&&!stops);
    // Both fall through to awl:probe-first: the nested ids only answer their own keys.
    probe_stats(&c,"awl:probe-first:deep:stats",&starts,&stops,&clicks,&keys);assert(starts==1&&!stops);
    probe_stats(&c,"awl:probe-first:shared:stats",&starts,&stops,&clicks,&keys);assert(starts==1&&!stops);
    assert(plugin_status(&c,"awl:probe-first:deep:missing",1)==1);
    // Insets: the content shrinks by the totals and comes back; zoom is the daemon's display zoom.
    {int zoom=atoi(plugin_text(&c,"awl:probe-second:zoom"));assert(zoom>=50&&zoom<=300);
     int w0=c.conf_w,h0=c.conf_h;assert(w0>0&&h0>0);
     plugin_set(&c,"awl:probe-second:insets","40,50,60,70");
     assert(!strcmp(plugin_text(&c,"awl:probe-second:insets"),"40,50,60,70")); // nothing else reserves: the totals are its own
     uint64_t until=now()+15000;
     while((c.conf_w>=w0||c.conf_h>=h0)&&now()<until)pump(&c,50);
     assert(c.conf_w<w0&&c.conf_h<h0); // 100 px less width, 120 px less height, in Wayland's logical size
     int w1=c.conf_w,h1=c.conf_h;
     plugin_set(&c,"awl:probe-second:insets","0,0,0,0");
     until=now()+15000;
     while((c.conf_w!=w0||c.conf_h!=h0)&&now()<until)pump(&c,50);
     assert(c.conf_w==w0&&c.conf_h==h0);
     printf("plugin insets zoom=%d logical %dx%d -> %dx%d -> %dx%d\n",zoom,w0,h0,w1,h1,c.conf_w,c.conf_h);}
    printf("PLUGIN_CONTROLS_READY %llu\n",(unsigned long long)c.sub.id);
    int ikeys,itouches,imotions,seen; // the second plugin's hook: what it saw per channel
    uint64_t end=now()+20000;
    do{probe_stats(&c,"awl:probe-second:stats",&starts,&stops,&clicks,&keys);input_stats(&c,&ikeys,&itouches,&imotions);if(!clicks)pump(&c,50);}while(!clicks&&now()<end);
    assert(clicks>=1&&starts==1&&!plugin_touches); // at least one tap reached the lower button through the non-consuming control
    assert(itouches>=2&&!imotions); // ...and through the touch hook, which passes it on
    probe_stats(&c,"awl:probe-first:stats",&starts,&stops,&clicks,&keys);assert(!clicks);
    // Hooks run in registration order: ENTER passes both, TAB is consumed by the first.
    // Hooks run in registration order: DPAD_LEFT passes both, PAGE_UP is consumed by the first.
    // ENTER, SPACE and TAB are no good here: the input method bound to the window takes some of theirs first.
    puts("PLUGIN_KEYS_READY");wait_count(&c,&plugin_key_up,1);assert(plugin_key_down==1&&plugin_last_key==0x69);
    puts("PLUGIN_CONSUME_READY");
    end=now()+20000;
    do{probe_stats(&c,"awl:probe-first:stats",&starts,&stops,&clicks,&keys);if(keys<4)pump(&c,50);}while(keys<4&&now()<end);
    input_stats(&c,&ikeys,&itouches,&imotions);
    printf("plugin keys first=%d second=%d wayland down=%d up=%d\n",keys,ikeys,plugin_key_down,plugin_key_up);
    assert(keys==4&&plugin_key_down==1&&plugin_key_up==1); // Wayland never sees the consumed key...
    assert(ikeys==2); // ...and neither does the hook registered after it
    // Touch: a consumed tap never reaches the button under it.
    probe_stats(&c,"awl:probe-second:stats",&starts,&stops,&clicks,&keys);int clicked=clicks;
    input_stats(&c,&ikeys,&itouches,&imotions);seen=itouches;
    plugin_set(&c,"awl:probe-second:hook","touch");puts("PLUGIN_TOUCH_HOOKED");
    end=now()+20000;
    do{input_stats(&c,&ikeys,&itouches,&imotions);if(itouches<seen+2)pump(&c,50);}while(itouches<seen+2&&now()<end);
    assert(itouches>=seen+2); // the hook saw the tap...
    settle(&c);
    probe_stats(&c,"awl:probe-second:stats",&starts,&stops,&clicks,&keys);assert(clicks==clicked); // ...so the button did not click
    puts("PLUGIN_TOUCH_CONSUMED");
    // Generic motion: a wheel event passes to Wayland, and stops there when the hook consumes it.
    plugin_set(&c,"awl:probe-second:hook","none");
    int axes=plugin_axes;input_stats(&c,&ikeys,&itouches,&imotions);seen=imotions;
    puts("PLUGIN_MOTION_PASS_READY");
    end=now()+20000;
    do{input_stats(&c,&ikeys,&itouches,&imotions);if(imotions<=seen||plugin_axes<=axes)pump(&c,50);}while((imotions<=seen||plugin_axes<=axes)&&now()<end);
    assert(imotions>seen&&plugin_axes>axes);
    plugin_set(&c,"awl:probe-second:hook","motion");
    axes=plugin_axes;input_stats(&c,&ikeys,&itouches,&imotions);seen=imotions;
    puts("PLUGIN_MOTION_CONSUME_READY");
    end=now()+20000;
    do{input_stats(&c,&ikeys,&itouches,&imotions);if(imotions<=seen)pump(&c,50);}while(imotions<=seen&&now()<end);
    assert(imotions>seen); // seen by the hook...
    settle(&c);assert(plugin_axes==axes); // ...and never forwarded
    puts("PLUGIN_MOTION_CONSUMED");
    // A pressed pointer shares the touch channel: motion only while the hook passes it.
    plugin_set(&c,"awl:probe-second:hook","none");
    int pointer=plugin_pointer_moves;input_stats(&c,&ikeys,&itouches,&imotions);seen=itouches;
    puts("PLUGIN_MOUSE_PASS_READY");
    end=now()+20000;
    do{input_stats(&c,&ikeys,&itouches,&imotions);if(itouches<=seen||plugin_pointer_moves<=pointer)pump(&c,50);}while((itouches<=seen||plugin_pointer_moves<=pointer)&&now()<end);
    assert(itouches>seen&&plugin_pointer_moves>pointer);
    plugin_set(&c,"awl:probe-second:hook","touch");
    pointer=plugin_pointer_moves;int held=plugin_buttons;seen=itouches;
    puts("PLUGIN_MOUSE_CONSUME_READY");
    end=now()+20000;
    do{input_stats(&c,&ikeys,&itouches,&imotions);if(itouches<=seen)pump(&c,50);}while(itouches<=seen&&now()<end);
    assert(itouches>seen);
    settle(&c);assert(plugin_pointer_moves==pointer&&plugin_buttons==held);
    puts("PLUGIN_MOUSE_CONSUMED");
    plugin_set(&c,"awl:probe-second:hook","none");
    plugin_call(&c,"awl:probe-group",0,0);
    probe_stats(&c,"awl:probe-first:stats",&starts,&stops,&clicks,&keys);assert(stops==1);
    plugin_call(&c,"awl:probe-failing",1,3); // one member refuses: the set answers error_generic...
    probe_stats(&c,"awl:probe-first:stats",&starts,&stops,&clicks,&keys);assert(starts==2&&stops==1); // ...and what it started keeps running
    plugin_call(&c,"awl:probe-failing",0,0);
    probe_stats(&c,"awl:probe-first:stats",&starts,&stops,&clicks,&keys);assert(stops==2);
    assert(!strcmp(plugin_text(&c,"awl:probe-first:api"),"chain,2")); // a plugin drives another plugin through the same routing
    probe_stats(&c,"awl:probe-second:stats",&starts,&stops,&clicks,&keys);assert(starts==2&&stops==2);
    int touches=plugin_touches;puts("PLUGIN_CONTROLS_REMOVED");wait_count(&c,&plugin_touches,touches+1);
    plugin_call(&c,"awl:nested-compsitor-services",1,0);plugin_call(&c,"awl:nested-compsitor-services",1,0); // a busy member still succeeds
    plugin_call(&c,"awl:touchpad",1,2); // a single service answers for itself: busy
    int moves=plugin_pointer_moves,buttons=plugin_buttons;touches=plugin_touches;
    assert(plugin_fd_call(&c,"awl:touchpad:probe")==1); // touchpad registers no getFd handler
    puts("PLUGIN_TOUCHPAD_READY");end=now()+20000;
    while((plugin_pointer_moves<=moves || plugin_buttons<buttons+2)&&now()<end)pump(&c,50);
    assert(plugin_pointer_moves>moves&&plugin_buttons==buttons+2&&plugin_touches==touches);
    plugin_call(&c,"awl:touchpad",0,0); // forwarded to the running instance
    plugin_call(&c,"awl:nested-compsitor-services",0,0); // nothing left: a no-op
    puts("PLUGIN_TOUCHPAD_REMOVED");wait_count(&c,&plugin_touches,touches+1);
    plugin_call(&c,"awl:nested-compsitor-services",1,0);
    printf("PLUGIN_PAUSE_READY %llu\n",(unsigned long long)c.sub.id);
    wait_count(&c,&c.sub.left,1);puts("PLUGIN_RESUME_READY");wait_count(&c,&c.sub.ready,2);
    // A new ready period is a new plugin instance, and the host starts always-on again.
    {const char *stats;uint64_t until=now()+5000;
     do{stats=plugin_text(&c,"awl:probe-second:auto");if(strcmp(stats,"1,0"))pump(&c,50);}while(strcmp(stats,"1,0")&&now()<until);
     assert(!strcmp(stats,"1,0"));}
    assert(!strcmp(plugin_text(&c,"awl:touchpad:version"),"1.0")); // routes answer while no service runs
    touches=plugin_touches;puts("PLUGIN_RESUMED_DIRECT");wait_count(&c,&plugin_touches,touches+1);
    plugin_call(&c,"awl:nested-compsitor-services",1,0);plugin_call(&c,"awl:nested-compsitor-services",0,0);
    xdg_toplevel_destroy(c.top);assert(wl_display_roundtrip(c.display)>=0);wl_display_disconnect(c.display);
    puts("PASS plugin packages, service sets, always-on set, plugin API, native Z/passthrough, input hooks, key routing and touchpad lifecycle");return 0;
}

int main(int argc,char **argv) {
    alarm(120);setvbuf(stdout,NULL,_IOLBF,0);
    if(argc>1&&!strcmp(argv[1],"plugins"))return plugin_test();
    struct client c, other;connect_client(&c);connect_client(&other);
    assert(wait_result(&c,request(&c,&c.sub,0,1))==1);
    create_root(&c);uint64_t id=c.sub.id;
    assert(wl_display_roundtrip(other.display)>=0 && !other.sub.ready);
    assert(wait_result(&other,request(&other,&other.sub,id,0))==1); // same pid/uid is not ownership
    assert(wait_result(&c,request(&c,&c.sub,id,2))==3);
    struct subscription snapshot;subscribe(&c,&snapshot);
    assert(wl_display_roundtrip(c.display)>=0 && snapshot.ready==1 && snapshot.enabled==1);
    awl_activity_protocol_v1_destroy(snapshot.proxy);
    int ready_before=c.sub.ready,left_before=c.sub.left;
    uint32_t first=request(&c,&c.sub,id,0),second=request(&c,&c.sub,id,1);
    assert(wait_result(&c,first)==0 && wait_result(&c,second)==4);
    assert(c.sub.ready==ready_before && c.sub.left==left_before);
    set_egl(&c,0);check_service(&c);
    subscribe(&c,&snapshot);assert(wl_display_roundtrip(c.display)>=0 && snapshot.ready==1 && snapshot.enabled==0);
    awl_activity_protocol_v1_destroy(snapshot.proxy);
    int frames=c.frame;request_frame(&c);
    uint64_t until=now()+350;while(now()<until)pump(&c,50);
    assert(c.frame==frames); // disabling EGL must not fabricate presentation
    set_egl(&c,1);wait_count(&c,&c.frame,frames+1);set_egl(&c,1);
    for(int i=0;i<4;i++){set_egl(&c,0);set_egl(&c,1);}
    assert(c.sub.ready==ready_before && c.sub.left==left_before);
    if(argc>1 && !strcmp(argv[1],"external")) {
        set_egl(&c,0);
        printf("WAIT_EXTERNAL %llu\n",(unsigned long long)id);
        wait_count(&c,&c.sub.left,left_before+1);
        assert(wait_result(&c,request(&c,&c.sub,id,1))==2);
        subscribe(&c,&snapshot);assert(wl_display_roundtrip(c.display)>=0 && !snapshot.ready);
        awl_activity_protocol_v1_destroy(snapshot.proxy);
        printf("WAIT_RESUME %llu\n",(unsigned long long)id);
        wait_count(&c,&c.sub.ready,ready_before+1);assert(!c.sub.enabled);check_service(&c);
        set_egl(&c,1);frames=c.frame;request_frame(&c);wait_count(&c,&c.frame,frames+1);
    }
    // Submitted operations may finish after subscription destruction; no stale resource access.
    subscribe(&c,&snapshot);assert(wl_display_roundtrip(c.display)>=0);
    request(&c,&snapshot,id,0);awl_activity_protocol_v1_destroy(snapshot.proxy);
    assert(wl_display_roundtrip(c.display)>=0);
    int expected_left=c.sub.left+1;
    xdg_toplevel_destroy(c.top);wait_count(&c,&c.sub.left,expected_left);
    assert(wait_result(&c,request(&c,&c.sub,id,1))==1);
    assert(wl_display_roundtrip(other.display)>=0 && !other.sub.ready && !other.sub.left);
    awl_activity_features_v1_destroy(c.actions);xdg_surface_destroy(c.xdg);wl_surface_destroy(c.root);
    wl_buffer_destroy(c.buffer);awl_activity_protocol_v1_destroy(c.sub.proxy);
    wl_display_disconnect(other.display);wl_display_disconnect(c.display);
    puts("PASS activity lifecycle, isolation and EGL control");return 0;
}
