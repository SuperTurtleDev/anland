/* Bionic camera SHM client; RGB preview is test-app logic only. */
#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-camera-v1-client-protocol.h"
#include "awl_camera_shm.h"
#include <assert.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
static struct wl_display *display;
static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct awl_camera_protcol_v1 *camera;
static struct wl_surface *surface;
static struct xdg_toplevel *toplevel;
static struct wl_buffer *pixels;
static int mapped, endpoint_state, stream_state, response, device_count;
static int stream_status, window_closed;
static uint64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static void die(const char *s) { perror(s); exit(1); }
/* Wait for Wayland while preserving prepare_read/cancel_read pairing. */
static void pump(int ms) {
    while (wl_display_prepare_read(display) != 0)
        if (wl_display_dispatch_pending(display) < 0) die("dispatch");
    int flush = wl_display_flush(display);
    if (flush < 0 && errno != EAGAIN) die("flush");
    struct pollfd p[1] = {{wl_display_get_fd(display), POLLIN | (flush < 0 ? POLLOUT : 0), 0}};
    int n = poll(p, 1, ms);
    if (n < 0 && errno != EINTR) die("poll");
    if (n > 0 && (p[0].revents & POLLIN)) {
        if (wl_display_read_events(display) < 0) die("read events");
    } else wl_display_cancel_read(display);
    if (wl_display_dispatch_pending(display) < 0) die("dispatch pending");
    if (p[0].revents & (POLLHUP | POLLERR)) die("Wayland disconnected");
}
static void wait_flag(int *flag) {
    uint64_t until = now_ms() + 8000;
    while (!*flag && now_ms() < until) pump(50);
    if (!*flag) { fprintf(stderr, "event timeout\n"); exit(1); }
}
static void ping(void *d, struct xdg_wm_base *w, uint32_t serial) { xdg_wm_base_pong(w, serial); }
static const struct xdg_wm_base_listener wm_l = {ping};
static void global(void *d, struct wl_registry *r, uint32_t name, const char *iface, uint32_t v) {
    if (!strcmp(iface, "wl_compositor")) compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    if (!strcmp(iface, "wl_shm")) shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    if (!strcmp(iface, "xdg_wm_base")) {
        wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(wm, &wm_l, NULL);
    }
    if (!strcmp(iface, "awl_camera_protcol_v1")) camera = wl_registry_bind(r, name, &awl_camera_protcol_v1_interface, 1);
}
static void removed(void *d, struct wl_registry *r, uint32_t n) {}
static const struct wl_registry_listener registry_l = {global, removed};
static void configure(void *d, struct xdg_surface *s, uint32_t serial) {
    xdg_surface_ack_configure(s, serial);
    if (!mapped) {
        wl_surface_attach(surface, pixels, 0, 0);
        wl_surface_damage_buffer(surface, 0, 0, 320, 240);
        wl_surface_commit(surface); mapped = 1;
    }
}
static const struct xdg_surface_listener xs_l = {configure};
static void tl_config(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *states) {}
static void tl_close(void *d, struct xdg_toplevel *t) { window_closed = 1; }
static const struct xdg_toplevel_listener tl_l = {tl_config, tl_close};

static struct awl_camera_stream_v1 *stream;
static uint32_t format=AWL_CAMERA_I420, chosen[5], layout_size, width, height;
static uint32_t result_status, result_serial, last_sequence;
static uint64_t last_timestamp;
static int frames, results, pending, spec_count;
static uint32_t camera_flash, torch_status;
static int torch_response;
static uint32_t hash_first, hash_last;
static void ep_ready(void*d,struct awl_camera_service_v1*s){endpoint_state=1;}
static void ep_failed(void*d,struct awl_camera_service_v1*s,uint32_t status){endpoint_state=-(int)status;}
static void count(void*d,struct awl_camera_service_v1*s,uint32_t n){device_count=n;response=1;}
static void info(void*d,struct awl_camera_service_v1*s,const char*id,uint32_t facing,uint32_t orientation,uint32_t level,uint32_t flash,uint32_t maxw,uint32_t maxh){
    camera_flash=flash;
    assert(maxw && maxh);
    printf("camera android_id=%s facing=%u orientation=%u hardware=%u flash=%u maximum=%ux%u pixels=%llu\n",
        id,facing,orientation,level,flash,maxw,maxh,(unsigned long long)(maxw==UINT32_MAX||maxh==UINT32_MAX?0:(uint64_t)maxw*maxh));
}
static void done(void*d,struct awl_camera_service_v1*s,uint32_t status){response=1;assert(!status);}
static void spec(void*d,struct awl_camera_service_v1*s,uint32_t f,uint32_t w,uint32_t h,uint32_t low,uint32_t high){
    ++spec_count;
    if(f==format && (!chosen[0] || (w==640 && h==480 && high<=30))){
        chosen[0]=f;chosen[1]=w;chosen[2]=h;chosen[3]=low;chosen[4]=high;
    }
}
static const struct awl_camera_service_v1_listener ep_l={ep_ready,ep_failed,count,info,done,spec,done};
static void ready(void*d,struct awl_camera_stream_v1*s){stream_state=1;}
static void stream_failed(void*d,struct awl_camera_stream_v1*s,uint32_t status){stream_state=-1;stream_status=status;}
static void layout(void*d,struct awl_camera_stream_v1*s,uint32_t f,uint32_t w,uint32_t h,uint32_t size,uint32_t sy,uint32_t su,uint32_t sv,uint32_t ou,uint32_t ov){
    assert(f==format && size==awl_camera_size(f,w,h) && sy==w && ou==w*h);
    assert(su==(f==AWL_CAMERA_I420?w/2:w) && sv==(f==AWL_CAMERA_I420?w/2:0));
    assert(ov==(f==AWL_CAMERA_I420?w*h*5/4:0));
    width=w;height=h;layout_size=size;
    printf("layout %ux%u size=%u format=%08x\n",w,h,size,f);
}
static void result(void*d,struct awl_camera_stream_v1*s,uint32_t serial,uint32_t status,uint32_t seq,uint32_t hi,uint32_t lo){
    assert(pending && result_serial==serial);pending=0;results++;result_status=status;response=1;
    if(!status){
        uint64_t stamp=((uint64_t)hi<<32)|lo;
        assert(seq>last_sequence && stamp>last_timestamp);
        last_sequence=seq;last_timestamp=stamp;frames++;
    }else assert(!seq && !hi && !lo);
}
static void torch_result(void*d,struct awl_camera_stream_v1*s,uint32_t status){torch_status=status;torch_response=1;}
static const struct awl_camera_stream_v1_listener stream_l={.ready=ready,.failed=stream_failed,.layout=layout,.result=result,.torch_result=torch_result};
static void set_torch(int on,uint32_t expected){
    torch_response=0;
    if(on)awl_camera_stream_v1_torch_on(stream);else awl_camera_stream_v1_torch_off(stream);
    wait_flag(&torch_response);assert(torch_status==expected);
}
static void run_for(int ms){uint64_t until=now_ms()+ms;while(now_ms()<until)pump(10);}
static int new_shm(size_t size,int seal){
    int fd=memfd_create("awl-camera-test",MFD_CLOEXEC|MFD_ALLOW_SEALING);assert(fd>=0);
    assert(!ftruncate(fd,size));if(seal)assert(!fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK));return fd;
}
static void poll_start(int fd){assert(!pending);pending=1;response=0;++result_serial;awl_camera_stream_v1_poll_frame(stream,result_serial,fd);}
static unsigned poll_result(int fd){poll_start(fd);wait_flag(&response);return result_status;}
/* Queue an in-flight poll across OPEN. Each camera has its own sequence and layout. */
static void check_combination(struct awl_camera_service_v1 *ep,int fd,int second,int busy) {
    assert(second>=0 && second<device_count);
    memset(chosen,0,sizeof(chosen));response=0;
    awl_camera_service_v1_get_output_specs(ep,second);wait_flag(&response);assert(chosen[0]);
    uint32_t w=width,h=height,size=layout_size;
    stream_state=0;stream_status=0;
    poll_start(fd);
    struct awl_camera_stream_v1 *other=awl_camera_service_v1_create_stream(ep,second,
        chosen[0],chosen[1],chosen[2],chosen[3],chosen[4]);
    awl_camera_stream_v1_add_listener(other,&stream_l,NULL);
    wait_flag(&stream_state);wait_flag(&response);assert(!result_status);
    if(busy) {
        assert(stream_state==-1 && stream_status==5);
    } else {
        assert(stream_state==1);
        int extra=new_shm(layout_size,1);
        struct awl_camera_stream_v1 *first=stream;
        uint32_t seq=0;uint64_t stamp=0;
        for(int i=0;i<3;i++) {
            assert(!poll_result(fd));
            uint32_t orig_seq=last_sequence;uint64_t orig_stamp=last_timestamp;
            stream=other;last_sequence=seq;last_timestamp=stamp;
            assert(!poll_result(extra));seq=last_sequence;stamp=last_timestamp;
            stream=first;last_sequence=orig_seq;last_timestamp=orig_stamp;
        }
        close(extra);
    }
    awl_camera_stream_v1_destroy_stream(other);
    width=w;height=h;layout_size=size;
    assert(!poll_result(fd));
    printf("PASS second camera=%d expected=%s, first stream preserved\n",second,busy?"busy":"concurrent");
}
struct preview {struct wl_buffer *buffer;uint32_t *map;int busy;};
static struct preview previews[3];
static void released(void*d,struct wl_buffer*b){((struct preview*)d)->busy=0;}
static const struct wl_buffer_listener buffer_l={released};
static int clamp(int v){return v<0?0:v>255?255:v;}
static void show(const uint8_t *yuv){
    struct preview *p=NULL;for(int i=0;i<3;i++)if(!previews[i].busy){p=&previews[i];break;}if(!p)return;
    if(!p->buffer){
        int fd=new_shm(width*height*4,0);p->map=mmap(NULL,width*height*4,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);assert(p->map!=MAP_FAILED);
        struct wl_shm_pool *pool=wl_shm_create_pool(shm,fd,width*height*4);
        p->buffer=wl_shm_pool_create_buffer(pool,0,width,height,width*4,WL_SHM_FORMAT_XRGB8888);
        wl_shm_pool_destroy(pool);close(fd);wl_buffer_add_listener(p->buffer,&buffer_l,p);
    }
    for(unsigned y=0;y<height;y++)for(unsigned x=0;x<width;x++){
        unsigned chroma=(y/2)*(width/2)+x/2;
        int yy=yuv[y*width+x]-16,u,v;
        if(format==AWL_CAMERA_I420){u=yuv[width*height+chroma]-128;v=yuv[width*height*5/4+chroma]-128;}
        else {u=yuv[width*height+chroma*2]-128;v=yuv[width*height+chroma*2+1]-128;}
        p->map[y*width+x]=0xff000000u|(clamp((298*yy+409*v+128)>>8)<<16)|
            (clamp((298*yy-100*u-208*v+128)>>8)<<8)|clamp((298*yy+516*u+128)>>8);
    }
    p->busy=1;wl_surface_attach(surface,p->buffer,0,0);wl_surface_damage_buffer(surface,0,0,width,height);wl_surface_commit(surface);
}
int main(int argc,char **argv){
    const char *mode=argc>1?argv[1]:"i420",*ending=argc>4?argv[4]:"destroy";
    int dev=argc>2?atoi(argv[2]):0,seconds=argc>3?atoi(argv[3]):3;
    format=!strcmp(mode,"nv12")?AWL_CAMERA_NV12:AWL_CAMERA_I420;
    assert(seconds>0 && seconds<=60);alarm(seconds+40);signal(SIGPIPE,SIG_IGN);setvbuf(stdout,NULL,_IOLBF,0);
    display=wl_display_connect(NULL);if(!display)die("connect");
    struct wl_registry *reg=wl_display_get_registry(display);wl_registry_add_listener(reg,&registry_l,NULL);
    assert(wl_display_roundtrip(display)>=0 && compositor && shm && wm && camera);
    int initial_fd=new_shm(320*240*4,0);
    uint32_t *initial=mmap(NULL,320*240*4,PROT_READ|PROT_WRITE,MAP_SHARED,initial_fd,0);assert(initial!=MAP_FAILED);
    for(int i=0;i<320*240;i++)initial[i]=0xff203040;
    struct wl_shm_pool *pool=wl_shm_create_pool(shm,initial_fd,320*240*4);
    pixels=wl_shm_pool_create_buffer(pool,0,320,240,1280,WL_SHM_FORMAT_XRGB8888);wl_shm_pool_destroy(pool);close(initial_fd);
    surface=wl_compositor_create_surface(compositor);
    struct xdg_surface *xs=xdg_wm_base_get_xdg_surface(wm,surface);xdg_surface_add_listener(xs,&xs_l,NULL);
    toplevel=xdg_surface_get_toplevel(xs);xdg_toplevel_add_listener(toplevel,&tl_l,NULL);
    xdg_toplevel_set_title(toplevel,"AWL Camera2 SHM test");xdg_toplevel_set_app_id(toplevel,"com.anlandtest.camera");
    wl_surface_commit(surface);wait_flag(&mapped);
    struct awl_camera_service_v1 *ep=NULL;
    for(int i=0;i<50;i++){
        endpoint_state=0;ep=awl_camera_protcol_v1_start_service(camera,surface);awl_camera_service_v1_add_listener(ep,&ep_l,NULL);wait_flag(&endpoint_state);
        if(endpoint_state==1)break;awl_camera_service_v1_destroy(ep);ep=NULL;run_for(100);
    }
    assert(ep);response=0;awl_camera_service_v1_get_camera_count(ep);wait_flag(&response);printf("camera_count=%d\n",device_count);
    assert(dev>=0 && dev<device_count);
    for(int i=0;i<device_count;i++){
        response=0;awl_camera_service_v1_get_camera(ep,i);wait_flag(&response);
        spec_count=0;response=0;awl_camera_service_v1_get_output_specs(ep,i);wait_flag(&response);printf("camera=%d specs=%d\n",i,spec_count);
    }
    response=0;awl_camera_service_v1_get_camera(ep,dev);wait_flag(&response);
    memset(chosen,0,sizeof(chosen));response=0;awl_camera_service_v1_get_output_specs(ep,dev);wait_flag(&response);assert(chosen[0]);
    for(int invalid=0;invalid<2;invalid++) {
        stream_state=0;stream_status=0;
        stream=awl_camera_service_v1_create_stream(ep,invalid?dev:UINT32_MAX,
            invalid?0:chosen[0],chosen[1],chosen[2],chosen[3],chosen[4]);
        awl_camera_stream_v1_add_listener(stream,&stream_l,NULL);wait_flag(&stream_state);
        assert(stream_state==-1 && stream_status==(invalid?3:2));
        awl_camera_stream_v1_destroy_stream(stream);
    }
    printf("PASS invalid camera/spec rejected\n");stream_state=0;
    stream=awl_camera_service_v1_create_stream(ep,dev,chosen[0],chosen[1],chosen[2],chosen[3],chosen[4]);
    awl_camera_stream_v1_add_listener(stream,&stream_l,NULL);wait_flag(&stream_state);
    if(stream_state!=1){fprintf(stderr,"create failed=%d\n",stream_status);return 1;}
    int fd=new_shm(layout_size+64,1);uint8_t *map=mmap(NULL,layout_size+64,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);assert(map!=MAP_FAILED);
    memset(map,0xa5,layout_size+64);
    int bad=new_shm(layout_size-1,1);assert(poll_result(bad)==2);close(bad);
    bad=new_shm(layout_size,0);assert(poll_result(bad)==2);close(bad);
    char path[64];snprintf(path,sizeof(path),"/proc/self/fd/%d",fd);bad=open(path,O_RDONLY|O_CLOEXEC);assert(bad>=0);assert(poll_result(bad)==2);close(bad);
    int pipes[2];assert(!pipe(pipes));assert(poll_result(pipes[1])==2);close(pipes[0]);close(pipes[1]);
    printf("PASS invalid SHM rejected\n");
    set_torch(1,camera_flash==1?0:3);run_for(200);
    set_torch(1,camera_flash==1?0:3);set_torch(0,0);set_torch(0,0);
    printf("PASS torch on/off flash_available=%u\n",camera_flash);
    uint64_t until=now_ms()+seconds*1000;
    while(now_ms()<until){
        unsigned status=poll_result(fd);if(status){fprintf(stderr,"poll status=%u frames=%d\n",status,frames);return 1;}
        for(unsigned i=layout_size;i<layout_size+64;i++)assert(map[i]==0xa5);
        uint32_t hash=2166136261u;for(unsigned i=0;i<layout_size;i++)hash=(hash^map[i])*16777619u;
        hash_last=hash;if(frames==1){hash_first=hash;printf("frames active\n");}show(map);
    }
    assert(frames>=8);printf("frames=%d first_hash=%08x last_hash=%08x\n",frames,hash_first,hash_last);
    if(!strcmp(ending,"concurrent") || !strcmp(ending,"busy")) {
        assert(argc>5);
        check_combination(ep,fd,atoi(argv[5]),!strcmp(ending,"busy"));
    }
    if(camera_flash==1)set_torch(1,0);
    if(!strcmp(ending,"external")){
        int saved=results;printf("WAIT_EXTERNAL\n");run_for(4000);assert(results==saved);
        assert(poll_result(fd)==1);assert(poll_result(fd)==1);printf("PASS normal end only on poll\n");
    }else if(!strcmp(ending,"service")){
        awl_camera_service_v1_destroy(ep);ep=NULL;assert(poll_result(fd)==1);printf("PASS service destroy -> end\n");
    }else if(!strcmp(ending,"cancel")){
        poll_start(fd);awl_camera_stream_v1_destroy_stream(stream);stream=NULL;pending=0;
        assert(wl_display_roundtrip(display)>=0);printf("PASS destroy pending poll\n");
    }
    if(stream)awl_camera_stream_v1_destroy_stream(stream);
    if(ep)awl_camera_service_v1_destroy(ep);
    xdg_toplevel_destroy(toplevel);xdg_surface_destroy(xs);wl_surface_destroy(surface);wl_buffer_destroy(pixels);
    for(int i=0;i<3;i++)if(previews[i].buffer){wl_buffer_destroy(previews[i].buffer);munmap(previews[i].map,width*height*4);}
    assert(wl_display_roundtrip(display)>=0);wl_display_disconnect(display);
    munmap(initial,320*240*4);munmap(map,layout_size+64);close(fd);printf("PASS\n");return 0;
}
