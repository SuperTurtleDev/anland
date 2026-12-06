#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-feature-protocol-v1-client-protocol.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

static struct wl_display *display;
static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct awl_feature_protocol_v1 *manager;
static int configured;
static uint32_t next_serial=1;
static int results[512];
static char version[128];
static uint64_t now(void){struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);return t.tv_sec*1000ull+t.tv_nsec/1000000;}
static void pump(int ms) {
    while(wl_display_prepare_read(display))assert(wl_display_dispatch_pending(display)>=0);
    assert(wl_display_flush(display)>=0);
    struct pollfd fd={wl_display_get_fd(display),POLLIN,0};
    int n=poll(&fd,1,ms);
    if(n>0 && (fd.revents&POLLIN))assert(wl_display_read_events(display)>=0);
    else wl_display_cancel_read(display);
    assert(wl_display_dispatch_pending(display)>=0);
}
static uint32_t serial(void){assert(next_serial<512);return next_serial++;}
static int wait_result(uint32_t s){uint64_t end=now()+7000;while(results[s]<0 && now()<end)pump(50);assert(results[s]>=0);return results[s];}
static void result(void *data,struct awl_activity_features_v1 *f,uint32_t s,const char *id,uint32_t status) {
    assert(s>0 && s<512 && results[s]==-1);results[s]=status;printf("result %u %s %u\n",s,id,status);
}
static void fd_event(void *data,struct awl_activity_features_v1 *f,uint32_t s,const char *id,const char *key,int32_t fd) {
    if(fd>=0)close(fd);fprintf(stderr,"unexpected fd %u %s %s\n",s,id,key);abort();
}
static const struct awl_activity_features_v1_listener feature_listener={
    .result=result,.fd=fd_event};
static void value(void *data,struct awl_feature_protocol_v1 *f,uint32_t s,const char *key,uint32_t status,const char *v) {
    assert(s>0 && s<512 && results[s]==-1);results[s]=status;
    if(!strcmp(key,"awl:version") && !status){assert(*v);snprintf(version,sizeof(version),"%s",v);}
    if(!strcmp(key,"awl:toast") && !status)assert(!strcmp(v,"{\"enable\":true,\"disable\":false}"));
    if(status)assert(!*v);
    printf("value %u %s %u %s\n",s,key,status,v);
}
static const struct awl_feature_protocol_v1_listener manager_listener={value};
static void ping(void*d,struct xdg_wm_base*w,uint32_t s){xdg_wm_base_pong(w,s);}
static const struct xdg_wm_base_listener wm_listener={ping};
static void global(void*d,struct wl_registry*r,uint32_t n,const char*name,uint32_t v) {
    assert(strcmp(name,"awl_virt_keyboard_protocol_v1") && strcmp(name,"awl_virt_touchpad_protocol_v1"));
    if(!strcmp(name,"wl_compositor"))compositor=wl_registry_bind(r,n,&wl_compositor_interface,4);
    if(!strcmp(name,"wl_shm"))shm=wl_registry_bind(r,n,&wl_shm_interface,1);
    if(!strcmp(name,"xdg_wm_base")){wm=wl_registry_bind(r,n,&xdg_wm_base_interface,1);xdg_wm_base_add_listener(wm,&wm_listener,NULL);}
    if(!strcmp(name,"awl_feature_protocol_v1")){manager=wl_registry_bind(r,n,&awl_feature_protocol_v1_interface,1);awl_feature_protocol_v1_add_listener(manager,&manager_listener,NULL);}
}
static void removed(void*d,struct wl_registry*r,uint32_t n){}
static const struct wl_registry_listener registry_listener={global,removed};
static void configure(void*d,struct xdg_surface*s,uint32_t serial){xdg_surface_ack_configure(s,serial);configured=1;}
static const struct xdg_surface_listener surface_listener={configure};
static void size(void*d,struct xdg_toplevel*t,int32_t w,int32_t h,struct wl_array*a){}
static void closed(void*d,struct xdg_toplevel*t){}
static const struct xdg_toplevel_listener top_listener={.configure=size,.close=closed};
static void query(const char *key,int expected){uint32_t s=serial();awl_feature_protocol_v1_query(manager,s,key);assert(wait_result(s)==expected);}
static int call(struct awl_activity_features_v1 *f,const char *id,const char *args,int enabled) {
    uint32_t s=serial();
    if(enabled)awl_activity_features_v1_enable(f,s,id,args);else awl_activity_features_v1_disable(f,s,id,args);
    return wait_result(s);
}
static int fd_call(struct awl_activity_features_v1 *f,const char *id,const char *key) {
    uint32_t s=serial();awl_activity_features_v1_request_fd(f,s,id,key);return wait_result(s);
}
int main(int argc,char **argv) {
    alarm(60);setvbuf(stdout,NULL,_IOLBF,0);for(int i=0;i<512;i++)results[i]=-1;
    display=wl_display_connect(NULL);assert(display);
    struct wl_registry *registry=wl_display_get_registry(display);wl_registry_add_listener(registry,&registry_listener,NULL);
    assert(wl_display_roundtrip(display)>=0);assert(manager&&compositor&&shm&&wm);
    query("awl:version",0);query("awl:toast",0);query("awl:unknown",1);query("",4);
    char big_key[130];memset(big_key,'x',129);big_key[129]=0;query(big_key,4);
    struct wl_surface *root=wl_compositor_create_surface(compositor);
    if(argc>1 && !strcmp(argv[1],"invalid-root")) {
        awl_feature_protocol_v1_get_activity(manager,root);
        assert(wl_display_roundtrip(display)<0 && wl_display_get_error(display)==EPROTO);
        const struct wl_interface *interface=NULL;uint32_t object=0;
        assert(wl_display_get_protocol_error(display,&interface,&object)==0);
        assert(interface && !strcmp(interface->name,"awl_feature_protocol_v1"));
        wl_display_disconnect(display);puts("PASS invalid root rejected");return 0;
    }
    struct xdg_surface *xdg=xdg_wm_base_get_xdg_surface(wm,root);xdg_surface_add_listener(xdg,&surface_listener,NULL);
    struct xdg_toplevel *top=xdg_surface_get_toplevel(xdg);xdg_toplevel_add_listener(top,&top_listener,NULL);
    xdg_toplevel_set_title(top,"AWL feature protocol test");xdg_toplevel_set_app_id(top,"com.anlandtest.feature");
    struct awl_activity_features_v1 *features=awl_feature_protocol_v1_get_activity(manager,root);
    awl_activity_features_v1_add_listener(features,&feature_listener,NULL);
    assert(call(features,"awl:toast","{\"text\":\"not mapped\"}",1)==5);
    assert(call(features,"awl:toast","{}",0)==3);
    assert(call(features,"awl:missing","{}",1)==5);
    assert(fd_call(features,"awl:missing","probe")==5);
    assert(fd_call(features,"","probe")==4);
    assert(fd_call(features,"awl:missing","")==4);
    wl_surface_commit(root);uint64_t deadline=now()+5000;while(!configured && now()<deadline)pump(50);assert(configured);
    int fd=memfd_create("feature-root",MFD_CLOEXEC);assert(fd>=0 && !ftruncate(fd,320*240*4));
    uint32_t *pixels=mmap(NULL,320*240*4,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);assert(pixels!=MAP_FAILED);
    for(int i=0;i<320*240;i++)pixels[i]=0xff305070;
    struct wl_shm_pool *pool=wl_shm_create_pool(shm,fd,320*240*4);
    struct wl_buffer *buffer=wl_shm_pool_create_buffer(pool,0,320,240,1280,WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);close(fd);wl_surface_attach(root,buffer,0,0);wl_surface_damage_buffer(root,0,0,320,240);wl_surface_commit(root);
    int status=5;deadline=now()+10000;
    while(status==5 && now()<deadline){status=call(features,"awl:toast","{\"text\":\"AWL 功能测试 ✓\",\"duration\":\"short\"}",1);if(status==5)pump(100);}
    assert(status==0);
    const char *bad[]={"{}","[]","null","{", "{\"text\":4}","{\"text\":\"\"}","{\"text\":\"x\",\"duration\":1}","{\"text\":\"x\",\"duration\":\"forever\"}","{\"text\":\"x\",\"extra\":1}","{\"text\":\"x\"} true","{\"text\":\"a\\u0000b\"}"};
    for(size_t i=0;i<sizeof(bad)/sizeof(*bad);i++)assert(call(features,"awl:toast",bad[i],1)==4);
    char oversized[3074];memset(oversized,'x',3073);oversized[3073]=0;assert(call(features,"awl:toast",oversized,1)==4);
    char long_text[1100];memset(long_text,'x',sizeof(long_text));
    memcpy(long_text,"{\"text\":\"",9);strcpy(long_text+1034,"\"}");
    assert(call(features,"awl:toast",long_text,1)==4);
    assert(call(features,big_key,"{}",1)==4);
    assert(fd_call(features,"awl:missing","probe")==2);
    assert(fd_call(features,"awl:always-on-services","probe")==3); // virtual service, no FdRequestHandler
    assert(fd_call(features,"awl:always-on-services",big_key)==4);
    assert(fd_call(features,big_key,"probe")==4);
    uint32_t a=serial(),b=serial(),q=serial();
    awl_activity_features_v1_enable(features,a,"awl:toast","{\"text\":\"AWL feature long\",\"duration\":\"long\"}");
    awl_activity_features_v1_enable(features,b,"awl:toast","{\"text\":\"busy\"}");
    awl_feature_protocol_v1_query(manager,q,"awl:version");
    assert(wait_result(a)==0);assert(wait_result(b)==6);assert(wait_result(q)==0);
    uint32_t f=serial(),t=serial();
    awl_activity_features_v1_request_fd(features,f,"awl:always-on-services","probe");
    awl_activity_features_v1_enable(features,t,"awl:toast","{\"text\":\"busy fd\"}");
    assert(wait_result(f)==3);assert(wait_result(t)==6);
    if(argc>1 && !strcmp(argv[1],"external")) {
        puts("WAIT_EXTERNAL");deadline=now()+5000;while(now()<deadline)pump(50);
        assert(call(features,"awl:toast","{\"text\":\"paused\"}",1)==5);
        puts("WAIT_RESUME");deadline=now()+12000;status=5;
        while(status==5 && now()<deadline){status=call(features,"awl:toast","{\"text\":\"AWL resumed\"}",1);if(status==5)pump(150);}
        assert(status==0);
    } else {deadline=now()+2500;while(now()<deadline)pump(50);}
    struct awl_activity_features_v1 *pending=awl_feature_protocol_v1_get_activity(manager,root);
    awl_activity_features_v1_enable(pending,serial(),"awl:toast","{\"text\":\"discard result\"}");
    awl_activity_features_v1_destroy(pending);assert(wl_display_roundtrip(display)>=0);
    xdg_toplevel_destroy(top);assert(wl_display_roundtrip(display)>=0);
    assert(call(features,"awl:toast","{\"text\":\"role gone\"}",1)==5);
    xdg_surface_destroy(xdg);wl_surface_destroy(root);
    assert(call(features,"awl:toast","{\"text\":\"root gone\"}",1)==5);
    awl_feature_protocol_v1_destroy(manager);
    assert(call(features,"awl:missing","{}",1)==2); // manager lifetime is independent
    awl_activity_features_v1_destroy(features);wl_buffer_destroy(buffer);
    assert(wl_display_roundtrip(display)>=0);wl_display_disconnect(display);munmap(pixels,320*240*4);
    printf("PASS version=%s\n",version);return 0;
}
