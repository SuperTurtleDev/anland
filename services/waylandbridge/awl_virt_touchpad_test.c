/* Root-window virtual touchpad test with a client-defined cursor. */
#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-virt-touchpad-protocol-v1-client-protocol.h"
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
static struct awl_virt_touchpad_protocol_v1 *manager;
static struct wl_seat *seat;
static const struct wl_seat_listener seat_l;
static struct wl_pointer *pointer;
static struct wl_touch *touch;
static struct wl_surface *cursor_surface;
static struct wl_buffer *cursor_buffer;
static struct wl_surface *surface;
static struct xdg_toplevel *toplevel;
static struct wl_buffer *pixels;
static int mapped, command_fd = -1, window_closed;
static uint64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static void die(const char *s) { perror(s); exit(1); }
/* Multiplex Wayland events and test commands from stdin. */
static short pump(int ms, short events) {
    while (wl_display_prepare_read(display) != 0)
        if (wl_display_dispatch_pending(display) < 0) die("dispatch");
    int flush = wl_display_flush(display);
    if (flush < 0 && errno != EAGAIN) die("flush");
    struct pollfd p[2] = {{wl_display_get_fd(display), POLLIN | (flush < 0 ? POLLOUT : 0), 0},
                         {command_fd, events, 0}};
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
    if (!strcmp(iface, "awl_virt_touchpad_protocol_v1")) manager = wl_registry_bind(r, name, &awl_virt_touchpad_protocol_v1_interface, 1);
    if (!strcmp(iface, "wl_seat")) { seat = wl_registry_bind(r, name, &wl_seat_interface, v < 8 ? v : 8); wl_seat_add_listener(seat, &seat_l, NULL); }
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
static void enter(void *d,struct wl_pointer *p,uint32_t serial,struct wl_surface *s,wl_fixed_t x,wl_fixed_t y) {
    printf("enter %.2f %.2f\n",wl_fixed_to_double(x),wl_fixed_to_double(y));
    wl_pointer_set_cursor(p,serial,cursor_surface,3,3);
    wl_surface_attach(cursor_surface,cursor_buffer,0,0);wl_surface_damage_buffer(cursor_surface,0,0,24,24);wl_surface_commit(cursor_surface);
    printf("custom cursor set\n");
}
static void leave(void *d,struct wl_pointer *p,uint32_t serial,struct wl_surface *s){printf("leave\n");}
static void motion(void *d,struct wl_pointer *p,uint32_t t,wl_fixed_t x,wl_fixed_t y){printf("motion %.2f %.2f\n",wl_fixed_to_double(x),wl_fixed_to_double(y));}
static void button(void *d,struct wl_pointer *p,uint32_t serial,uint32_t t,uint32_t b,uint32_t state){printf("button %u %u\n",b,state);}
static void axis(void *d,struct wl_pointer *p,uint32_t t,uint32_t a,wl_fixed_t v){printf("axis %u %.2f\n",a,wl_fixed_to_double(v));}
static void pframe(void *d,struct wl_pointer *p){}
static void source(void *d,struct wl_pointer *p,uint32_t s){printf("axis_source %u\n",s);}
static void stop(void *d,struct wl_pointer *p,uint32_t t,uint32_t a){printf("axis_stop %u\n",a);}
static void discrete(void *d,struct wl_pointer *p,uint32_t a,int32_t n){}
static void value120(void *d,struct wl_pointer *p,uint32_t a,int32_t n){}
static const struct wl_pointer_listener pointer_l={.enter=enter,.leave=leave,.motion=motion,.button=button,.axis=axis,.frame=pframe,.axis_source=source,.axis_stop=stop,.axis_discrete=discrete,.axis_value120=value120};
static void tdown(void *d,struct wl_touch *t,uint32_t serial,uint32_t time,struct wl_surface *s,int32_t id,wl_fixed_t x,wl_fixed_t y){printf("touch_down %d %.2f %.2f\n",id,wl_fixed_to_double(x),wl_fixed_to_double(y));}
static void tup(void *d,struct wl_touch *t,uint32_t serial,uint32_t time,int32_t id){printf("touch_up %d\n",id);}
static void tmove(void *d,struct wl_touch *t,uint32_t time,int32_t id,wl_fixed_t x,wl_fixed_t y){printf("touch_motion %d %.2f %.2f\n",id,wl_fixed_to_double(x),wl_fixed_to_double(y));}
static void tframe(void *d,struct wl_touch *t){}
static void tcancel(void *d,struct wl_touch *t){printf("touch_cancel\n");}
static void tshape(void*d,struct wl_touch*t,int32_t id,wl_fixed_t a,wl_fixed_t b){}
static void torientation(void*d,struct wl_touch*t,int32_t id,wl_fixed_t angle){}
static const struct wl_touch_listener touch_l={tdown,tup,tmove,tframe,tcancel,tshape,torientation};
static void capabilities(void*d,struct wl_seat*s,uint32_t caps){
    if((caps&WL_SEAT_CAPABILITY_POINTER)&&!pointer){pointer=wl_seat_get_pointer(s);wl_pointer_add_listener(pointer,&pointer_l,NULL);}
    if((caps&WL_SEAT_CAPABILITY_TOUCH)&&!touch){touch=wl_seat_get_touch(s);wl_touch_add_listener(touch,&touch_l,NULL);}
}
static void seat_name(void*d,struct wl_seat*s,const char*n){}
static const struct wl_seat_listener seat_l={capabilities,seat_name};
static struct wl_buffer *make_pixels(int w,int h,int cursor){
    int fd=memfd_create("awl-touchpad-test",MFD_CLOEXEC);if(fd<0||ftruncate(fd,w*h*4))die("shm");
    uint32_t *map=mmap(NULL,w*h*4,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);if(map==MAP_FAILED)die("mmap");
    for(int y=0;y<h;y++)for(int x=0;x<w;x++)map[y*w+x]=cursor?
        ((x==3||y==3)?0xffff3050:((x<y/2+3&&y<20)?0xff30ffe0:0)):
        (((x/20+y/20)%2)?0xff304050:0xff405060);
    struct wl_shm_pool *pool=wl_shm_create_pool(shm,fd,w*h*4);
    struct wl_buffer *b=wl_shm_pool_create_buffer(pool,0,w,h,w*4,cursor?WL_SHM_FORMAT_ARGB8888:WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);munmap(map,w*h*4);close(fd);return b;
}
int main(void){
    alarm(180);setvbuf(stdout,NULL,_IOLBF,0);signal(SIGPIPE,SIG_IGN);
    display=wl_display_connect(NULL);if(!display)die("connect");
    struct wl_registry *reg=wl_display_get_registry(display);wl_registry_add_listener(reg,&registry_l,NULL);
    wl_display_roundtrip(display);wl_display_roundtrip(display);
    if(!manager||!compositor||!shm||!wm||!seat)die("globals");
    pixels=make_pixels(320,240,0);cursor_buffer=make_pixels(24,24,1);cursor_surface=wl_compositor_create_surface(compositor);
    surface=wl_compositor_create_surface(compositor);
    struct xdg_surface *xs=xdg_wm_base_get_xdg_surface(wm,surface);xdg_surface_add_listener(xs,&xs_l,NULL);
    toplevel=xdg_surface_get_toplevel(xs);xdg_toplevel_add_listener(toplevel,&tl_l,NULL);
    xdg_toplevel_set_title(toplevel,"AWL virtual touchpad custom cursor");xdg_toplevel_set_app_id(toplevel,"com.anlandtest.touchpad");
    struct awl_virt_touchpad_v1 *first=awl_virt_touchpad_protocol_v1_get_touchpad(manager,surface);
    struct awl_virt_touchpad_v1 *second=awl_virt_touchpad_protocol_v1_get_touchpad(manager,surface);
    wl_surface_commit(surface);wait_flag(&mapped);printf("READY declarations=2\n");
    command_fd=STDIN_FILENO;
    while(!window_closed){
        if(pump(50,POLLIN)&POLLIN){
            char command[64];if(!fgets(command,sizeof(command),stdin))break;
            command[strcspn(command,"\r\n")]=0;
            if(!strcmp(command,"drop-one")&&first){awl_virt_touchpad_v1_destroy(first);first=NULL;}
            if(!strcmp(command,"direct")&&second){awl_virt_touchpad_v1_destroy(second);second=NULL;}
            if(!strcmp(command,"enable")&&!first)first=awl_virt_touchpad_protocol_v1_get_touchpad(manager,surface);
            if(!strcmp(command,"quit"))break;
            wl_display_roundtrip(display);printf("ACK %s\n",command);
        }
    }
    if(first)awl_virt_touchpad_v1_destroy(first);if(second)awl_virt_touchpad_v1_destroy(second);
    wl_surface_destroy(cursor_surface);wl_buffer_destroy(cursor_buffer);
    xdg_toplevel_destroy(toplevel);xdg_surface_destroy(xs);wl_surface_destroy(surface);wl_buffer_destroy(pixels);
    wl_display_roundtrip(display);wl_display_disconnect(display);printf("DONE\n");return 0;
}
