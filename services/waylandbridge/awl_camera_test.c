/* Bionic camera protocol client. Display and consumer synchronization are
 * test-app logic; the camera service sees only acquire/return ownership. */
#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-camera-v1-client-protocol.h"
#include "linux-explicit-synchronization-unstable-v1-client-protocol.h"
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static struct wl_display *display;
static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct awl_camera_protcol_v1 *camera;
static struct zwp_linux_explicit_synchronization_v1 *explicit_sync;
static struct zwp_linux_surface_synchronization_v1 *surface_sync;
static struct wl_surface *surface;
static struct xdg_toplevel *toplevel;
static struct wl_buffer *pixels;
static int mapped, endpoint_state, stream_state, audio_fd = -1, response, device_count;
static int stream_status, failed, window_closed;
static uint64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static void die(const char *s) { perror(s); exit(1); }
/* Multiplex Wayland and the PCM socket, registering it before start_stream. */
static short pump(int ms, short events) {
    while (wl_display_prepare_read(display) != 0)
        if (wl_display_dispatch_pending(display) < 0) die("dispatch");
    int flush = wl_display_flush(display);
    if (flush < 0 && errno != EAGAIN) die("flush");
    struct pollfd p[2] = {{wl_display_get_fd(display), POLLIN | (flush < 0 ? POLLOUT : 0), 0},
                         {audio_fd, events, 0}};
    int n = poll(p, 2, ms);
    if (n < 0 && errno != EINTR) die("poll");
    if (n > 0 && (p[0].revents & POLLIN)) {
        if (wl_display_read_events(display) < 0) die("read events");
    } else wl_display_cancel_read(display);
    if (wl_display_dispatch_pending(display) < 0) die("dispatch pending");
    if (p[0].revents & (POLLHUP | POLLERR)) die("Wayland disconnected");
    return n > 0 ? p[1].revents : 0;
}
static void wait_flag(int *flag) {
    uint64_t until = now_ms() + 5000;
    while (!*flag && now_ms() < until) pump(50, 0);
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
    if (!strcmp(iface, "zwp_linux_explicit_synchronization_v1")) explicit_sync = wl_registry_bind(r, name, &zwp_linux_explicit_synchronization_v1_interface, 2);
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
struct frame_buffer { struct wl_buffer *buffer; int owned, uses, displayed; };
static struct frame_buffer buffers[64];
static int buffer_count, frames, reused, returns, hold, no_display, ended_count, reason;
static int chosen[5], spec_count, printing, frame_callbacks;
static uint64_t last_timestamp;
static uint32_t last_sequence;
static void ep_ready(void *d, struct awl_camera_service_v1 *w) { endpoint_state = 1; }
static void ep_failed(void *d, struct awl_camera_service_v1 *w, uint32_t s) { endpoint_state = -(int)s; }
static void count(void *d, struct awl_camera_service_v1 *w, uint32_t n) { device_count = n; response = 1; }
static void info(void *d, struct awl_camera_service_v1 *w, const char *id, uint32_t facing, uint32_t orientation, uint32_t level, uint32_t flash) {
    printf("  android_id=%s facing=%u orientation=%u hardware=%u flash=%u\n", id, facing, orientation, level, flash);
}
static void done(void *d, struct awl_camera_service_v1 *w, uint32_t status) { response=1; if(status) failed=status; }
static void spec(void *d, struct awl_camera_service_v1 *w, uint32_t fmt, uint32_t width, uint32_t height, uint32_t low, uint32_t high) {
    ++spec_count;
    if (!chosen[0] || (width == 640 && height == 480 && high <= 30)) {
        chosen[0]=fmt; chosen[1]=width; chosen[2]=height; chosen[3]=low; chosen[4]=high;
    }
    if (printing) printf("    format=%u %ux%u fps=%u..%u\n",fmt,width,height,low,high);
}
static const struct awl_camera_service_v1_listener ep_l = {ep_ready,ep_failed,count,info,done,spec,done};
static void return_buffer(struct frame_buffer *b) {
    if (!b->owned) { fprintf(stderr,"double return\n"); exit(1); }
    awl_camera_stream_v1_release_buffer(stream,b->buffer); b->owned=0; b->displayed=0; ++returns;
}
static void fenced(void *d, struct zwp_linux_buffer_release_v1 *r, int32_t fd) {
    struct pollfd p={fd,POLLIN,0}; int n;
    do { n=poll(&p,1,5000); } while(n<0 && errno==EINTR);
    if(n<=0 || !(p.revents&POLLIN)) {fprintf(stderr,"consumer fence failed\n");exit(1);}
    close(fd); zwp_linux_buffer_release_v1_destroy(r); return_buffer(d);
}
static void immediate(void *d, struct zwp_linux_buffer_release_v1 *r) {
    zwp_linux_buffer_release_v1_destroy(r); return_buffer(d);
}
static const struct zwp_linux_buffer_release_v1_listener release_l={fenced,immediate};
static void presented(void *d,struct wl_callback *cb,uint32_t stamp) { ++frame_callbacks;wl_callback_destroy(cb); }
static const struct wl_callback_listener callback_l={presented};
static void show(struct frame_buffer *b) {
    struct zwp_linux_buffer_release_v1 *r=zwp_linux_surface_synchronization_v1_get_release(surface_sync);
    zwp_linux_buffer_release_v1_add_listener(r,&release_l,b);
    wl_surface_attach(surface,b->buffer,0,0);
    wl_surface_damage_buffer(surface,0,0,INT32_MAX,INT32_MAX);
    struct wl_callback *cb=wl_surface_frame(surface);wl_callback_add_listener(cb,&callback_l,NULL);
    wl_surface_commit(surface); b->displayed=1;
}
static void released(void *d,struct wl_buffer *b) { /* consumer fence event drives return */ }
static const struct wl_buffer_listener buffer_l={released};
static void ready(void *d,struct awl_camera_stream_v1 *s) {stream_state=1;}
static void stream_failed(void *d,struct awl_camera_stream_v1 *s,uint32_t status) {stream_state=-1;stream_status=status;}
static void new_buffer(void *d,struct awl_camera_stream_v1 *s,struct wl_buffer *b) {
    if(buffer_count==64){fprintf(stderr,"unbounded buffer publication\n");exit(1);}
    struct frame_buffer *f=&buffers[buffer_count++];f->buffer=b;
    wl_buffer_add_listener(b,&buffer_l,f);
    printf("buffer wl_id=%u published total=%d\n",wl_proxy_get_id((struct wl_proxy*)b),buffer_count);
}
static void frame(void *d,struct awl_camera_stream_v1 *s,struct wl_buffer *b,uint32_t seq,uint32_t hi,uint32_t lo) {
    struct frame_buffer *f=wl_buffer_get_user_data(b);
    uint64_t stamp=((uint64_t)hi<<32)|lo;
    if(!f || f->owned || ended_count || seq<=last_sequence || stamp<=last_timestamp) {
        fprintf(stderr,"invalid frame ownership/order\n");exit(1);
    }
    f->owned=1;if(f->uses++)++reused;++frames;last_sequence=seq;last_timestamp=stamp;
    if(frames==1) printf("frames active\n");
    if(!hold) {if(no_display)return_buffer(f);else show(f);}
}
static void ended(void *d,struct awl_camera_stream_v1 *s,uint32_t why) { ++ended_count;reason=why;printf("ended reason=%u count=%d\n",why,ended_count); }
static const struct awl_camera_stream_v1_listener stream_l={ready,stream_failed,new_buffer,frame,ended};
static void run_for(int ms) {uint64_t until=now_ms()+ms;while(now_ms()<until)pump(10,0);}
int main(int argc,char **argv) {
    const char *mode=argc>1?argv[1]:"display", *end=argc>4?argv[4]:"stop";
    int dev=argc>2?atoi(argv[2]):0, seconds=argc>3?atoi(argv[3]):3;
    if(seconds<1||seconds>60)return 1;
    hold=!strcmp(mode,"hold");no_display=!strcmp(mode,"return");printing=!strcmp(mode,"list");
    alarm(seconds+40);signal(SIGPIPE,SIG_IGN);setvbuf(stdout,NULL,_IOLBF,0);
    display=wl_display_connect(NULL);if(!display)die("connect");
    struct wl_registry *reg=wl_display_get_registry(display);wl_registry_add_listener(reg,&registry_l,NULL);
    if(wl_display_roundtrip(display)<0)die("registry");
    if(!compositor||!shm||!wm||!camera||!explicit_sync){fprintf(stderr,"missing globals\n");return 1;}
    int fd=memfd_create("awl-camera-window",MFD_CLOEXEC);
    if(fd<0||ftruncate(fd,320*240*4))die("shm");
    uint32_t *map=mmap(NULL,320*240*4,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);if(map==MAP_FAILED)die("mmap");
    for(int i=0;i<320*240;i++)map[i]=0xff203040;
    struct wl_shm_pool *pool=wl_shm_create_pool(shm,fd,320*240*4);
    pixels=wl_shm_pool_create_buffer(pool,0,320,240,1280,WL_SHM_FORMAT_XRGB8888);wl_shm_pool_destroy(pool);close(fd);
    surface=wl_compositor_create_surface(compositor);
    struct xdg_surface *xs=xdg_wm_base_get_xdg_surface(wm,surface);xdg_surface_add_listener(xs,&xs_l,NULL);
    toplevel=xdg_surface_get_toplevel(xs);xdg_toplevel_add_listener(toplevel,&tl_l,NULL);
    xdg_toplevel_set_title(toplevel,"AWL Camera2 buffer test");xdg_toplevel_set_app_id(toplevel,"com.anlandtest.camera");
    wl_surface_commit(surface);wait_flag(&mapped);
    surface_sync=zwp_linux_explicit_synchronization_v1_get_synchronization(explicit_sync,surface);
    struct awl_camera_service_v1 *ep=NULL;
    for(int i=0;i<50;i++) {
        endpoint_state=0;ep=awl_camera_protcol_v1_start_service(camera,surface);
        awl_camera_service_v1_add_listener(ep,&ep_l,NULL);wait_flag(&endpoint_state);
        if(endpoint_state==1)break;
        awl_camera_service_v1_destroy(ep);ep=NULL;run_for(100);
    }
    if(!ep){fprintf(stderr,"Activity unavailable %d\n",endpoint_state);return 1;}
    response=0;awl_camera_service_v1_get_camera_count(ep);wait_flag(&response);printf("camera count=%d\n",device_count);
    if(printing) {
        for(int i=0;i<device_count;i++) {
            printf("camera id=%d\n",i);response=0;awl_camera_service_v1_get_camera(ep,i);wait_flag(&response);
            response=0;awl_camera_service_v1_get_output_specs(ep,i);wait_flag(&response);
        }
    } else {
        response=0;awl_camera_service_v1_get_camera(ep,dev);wait_flag(&response);
        response=0;awl_camera_service_v1_get_output_specs(ep,dev);wait_flag(&response);
        if(failed||!chosen[0]){fprintf(stderr,"no usable specs\n");return 1;}
        printf("specs=%d selected=%d %dx%d fps=%d..%d\n",spec_count,chosen[0],chosen[1],chosen[2],chosen[3],chosen[4]);
        stream=awl_camera_service_v1_create_stream(ep,!strcmp(mode,"invalid-id")?UINT32_MAX:dev,
            !strcmp(mode,"invalid-spec")?99:chosen[0],chosen[1],chosen[2],chosen[3],chosen[4]);
        awl_camera_stream_v1_add_listener(stream,&stream_l,NULL);wait_flag(&stream_state);
        if(!strcmp(mode,"invalid-id")||!strcmp(mode,"invalid-spec")) {
            int expected=!strcmp(mode,"invalid-id")?2:3;failed=stream_status!=expected;printf("failed status=%d expected=%d\n",stream_status,expected);
        } else if(stream_state!=1){fprintf(stderr,"stream failed=%d\n",stream_status);failed=1;}
        else {
            run_for(300);if(frames||ended_count){fprintf(stderr,"stream before start\n");return 1;}
            printf("PASS no frames before start\n");awl_camera_stream_v1_start_stream(stream);awl_camera_stream_v1_start_stream(stream);
            if(hold) {
                uint64_t until=now_ms()+5000;while(frames<4&&now_ms()<until)pump(10,0);
                run_for(300);if(frames!=4){fprintf(stderr,"backpressure frames=%d\n",frames);return 1;}
                printf("PASS four-frame backpressure\n");hold=0;
                for(int i=0;i<buffer_count;i++)if(buffers[i].owned)show(&buffers[i]);
            }
            uint64_t until=now_ms()+seconds*1000;
            while(now_ms()<until&&!ended_count)pump(10,0);
            if(!strcmp(end,"window")){xdg_toplevel_destroy(toplevel);toplevel=NULL;}
            else if(!strcmp(end,"service")){awl_camera_service_v1_destroy(ep);ep=NULL;}
            else if(strcmp(end,"external")){awl_camera_stream_v1_stop_stream(stream);awl_camera_stream_v1_stop_stream(stream);}
            wait_flag(&ended_count);int stopped_frames=frames;run_for(250);
            if(ended_count!=1||frames!=stopped_frames||frames<8||!reused||(!no_display&&!frame_callbacks))failed=1;
            if((!strcmp(end,"stop")&&reason!=0)||((!strcmp(end,"window")||!strcmp(end,"service"))&&reason!=1))failed=1;
            /* Replace the last displayed buffer with the initial SHM content.
             * Its compositor release lets this app return the final camera frame. */
            wl_surface_attach(surface,pixels,0,0);wl_surface_commit(surface);
            until=now_ms()+3000;while(returns<frames&&now_ms()<until)pump(10,0);
            if(returns!=frames)failed=1;
            printf("frames=%d buffers=%d reused=%d returned=%d compositor_callbacks=%d\n",frames,buffer_count,reused,returns,frame_callbacks);
        }
        awl_camera_stream_v1_destroy(stream);
        for(int i=0;i<buffer_count;i++)wl_buffer_destroy(buffers[i].buffer);
    }
    if(ep)awl_camera_service_v1_destroy(ep);
    zwp_linux_surface_synchronization_v1_destroy(surface_sync);
    if(toplevel)xdg_toplevel_destroy(toplevel);
    xdg_surface_destroy(xs);wl_surface_destroy(surface);wl_buffer_destroy(pixels);
    wl_display_roundtrip(display);wl_display_disconnect(display);munmap(map,320*240*4);
    printf("%s\n",failed?"FAIL":"PASS");return failed?1:0;
}
