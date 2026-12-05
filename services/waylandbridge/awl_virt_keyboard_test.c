/* Root-window extra-keys configuration and input/IME test. */
#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-virt-keyboard-protocol-v1-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"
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
static struct awl_virt_keyboard_protocol_v1 *manager;
static struct wl_keyboard *keyboard;
static struct awl_virt_keyboard_v1 *config;
static struct zwp_text_input_manager_v3 *ime_manager;
static struct zwp_text_input_v3 *ime;
static uint32_t config_serial;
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
    if (!strcmp(iface, "awl_virt_keyboard_protocol_v1")) manager = wl_registry_bind(r, name, &awl_virt_keyboard_protocol_v1_interface, 1);
    if (!strcmp(iface, "zwp_text_input_manager_v3")) ime_manager=wl_registry_bind(r,name,&zwp_text_input_manager_v3_interface,1);
    if (!strcmp(iface, "wl_seat")) { seat = wl_registry_bind(r, name, &wl_seat_interface, v < 8 ? v : 8); wl_seat_add_listener(seat, &seat_l, NULL); }
}
static void removed(void *d, struct wl_registry *r, uint32_t n) {}
static const struct wl_registry_listener registry_l = {global, removed};
static void configure(void *d, struct xdg_surface *s, uint32_t serial) {
    xdg_surface_ack_configure(s, serial);
    if (!mapped) wl_surface_attach(surface, pixels, 0, 0);
    /* Repaint after every resize/IME configure, including the initial IME
     * animation; pixels are immutable and can be reused without rewriting. */
    wl_surface_damage_buffer(surface, 0, 0, 320, 240);
    wl_surface_commit(surface); mapped = 1;
}
static const struct xdg_surface_listener xs_l = {configure};
static void tl_config(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *states) {printf("size %d %d\n",w,h);}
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
static void keymap(void*d,struct wl_keyboard*k,uint32_t format,int fd,uint32_t size){close(fd);}
static void kenter(void*d,struct wl_keyboard*k,uint32_t serial,struct wl_surface*s,struct wl_array*keys){printf("keyboard_enter\n");}
static void kleave(void*d,struct wl_keyboard*k,uint32_t serial,struct wl_surface*s){printf("keyboard_leave\n");}
static void key(void*d,struct wl_keyboard*k,uint32_t serial,uint32_t t,uint32_t code,uint32_t state){printf("key %u %u\n",code,state);}
static void mods(void*d,struct wl_keyboard*k,uint32_t serial,uint32_t dep,uint32_t lat,uint32_t lock,uint32_t group){printf("modifiers %u\n",dep);}
static void repeat(void*d,struct wl_keyboard*k,int32_t rate,int32_t delay){}
static const struct wl_keyboard_listener keyboard_l={keymap,kenter,kleave,key,mods,repeat};
static void configured(void*d,struct awl_virt_keyboard_v1*k,uint32_t serial){printf("configured %u\n",serial);}
static void rejected(void*d,struct awl_virt_keyboard_v1*k,uint32_t serial,uint32_t reason,const char*message){printf("rejected %u %u %s\n",serial,reason,message);}
static void text(void*d,struct awl_virt_keyboard_v1*k,uint32_t serial,const char*t,uint32_t modifiers){printf("text %u %u %s\n",serial,modifiers,t);}
static void customkey(void*d,struct awl_virt_keyboard_v1*k,uint32_t serial,uint32_t id){printf("awl_customkey %u %u\n",serial,id);if(id==0)printf("app settings menu requested\n");}
static const struct awl_virt_keyboard_v1_listener config_l={configured,rejected,text,customkey};
static void ti_enter(void*d,struct zwp_text_input_v3*t,struct wl_surface*s){printf("ime_enter\n");}
static void ti_leave(void*d,struct zwp_text_input_v3*t,struct wl_surface*s){printf("ime_leave\n");}
static void ti_preedit(void*d,struct zwp_text_input_v3*t,const char*s,int32_t a,int32_t b){printf("preedit %s\n",s?s:"");}
static void ti_commit(void*d,struct zwp_text_input_v3*t,const char*s){printf("ime_text %s\n",s?s:"");}
static void ti_delete(void*d,struct zwp_text_input_v3*t,uint32_t a,uint32_t b){}
static void ti_done(void*d,struct zwp_text_input_v3*t,uint32_t serial){}
static const struct zwp_text_input_v3_listener ime_l={ti_enter,ti_leave,ti_preedit,ti_commit,ti_delete,ti_done};
static char *read_config(const char*path){
    FILE*f=fopen(path,"rb");if(!f)die("config file");char*b=calloc(1,20001);if(!b)die("calloc");
    size_t n=fread(b,1,20000,f);if(ferror(f)||!feof(f)){fprintf(stderr,"config too large\n");exit(1);}b[n]=0;fclose(f);return b;
}
static void new_config(void){config=awl_virt_keyboard_protocol_v1_get_keyboard(manager,surface);awl_virt_keyboard_v1_add_listener(config,&config_l,NULL);config_serial=0;}
static void capabilities(void*d,struct wl_seat*s,uint32_t caps){
    if((caps&WL_SEAT_CAPABILITY_KEYBOARD)&&!keyboard){keyboard=wl_seat_get_keyboard(s);wl_keyboard_add_listener(keyboard,&keyboard_l,NULL);}
    if((caps&WL_SEAT_CAPABILITY_POINTER)&&!pointer){pointer=wl_seat_get_pointer(s);wl_pointer_add_listener(pointer,&pointer_l,NULL);}
    if((caps&WL_SEAT_CAPABILITY_TOUCH)&&!touch){touch=wl_seat_get_touch(s);wl_touch_add_listener(touch,&touch_l,NULL);}
}
static void seat_name(void*d,struct wl_seat*s,const char*n){}
static const struct wl_seat_listener seat_l={capabilities,seat_name};
static struct wl_buffer *make_pixels(int w,int h,int cursor){
    int fd=memfd_create("awl-keyboard-test",MFD_CLOEXEC);if(fd<0||ftruncate(fd,w*h*4))die("shm");
    uint32_t *map=mmap(NULL,w*h*4,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);if(map==MAP_FAILED)die("mmap");
    for(int y=0;y<h;y++)for(int x=0;x<w;x++)map[y*w+x]=cursor?
        ((x==3||y==3)?0xffff3050:((x<y/2+3&&y<20)?0xff30ffe0:0)):
        (((x/20+y/20)%2)?0xff304050:0xff405060);
    struct wl_shm_pool *pool=wl_shm_create_pool(shm,fd,w*h*4);
    struct wl_buffer *b=wl_shm_pool_create_buffer(pool,0,w,h,w*4,cursor?WL_SHM_FORMAT_ARGB8888:WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);munmap(map,w*h*4);close(fd);return b;
}
int main(int argc,char**argv){
    alarm(300);setvbuf(stdin,NULL,_IONBF,0);setvbuf(stdout,NULL,_IOLBF,0);signal(SIGPIPE,SIG_IGN);
    display=wl_display_connect(NULL);if(!display)die("connect");
    struct wl_registry *reg=wl_display_get_registry(display);wl_registry_add_listener(reg,&registry_l,NULL);
    wl_display_roundtrip(display);wl_display_roundtrip(display);
    if(!manager||!compositor||!shm||!wm||!seat)die("globals");
    pixels=make_pixels(320,240,0);cursor_buffer=make_pixels(24,24,1);cursor_surface=wl_compositor_create_surface(compositor);
    surface=wl_compositor_create_surface(compositor);
    struct xdg_surface *xs=xdg_wm_base_get_xdg_surface(wm,surface);xdg_surface_add_listener(xs,&xs_l,NULL);
    toplevel=xdg_surface_get_toplevel(xs);xdg_toplevel_add_listener(toplevel,&tl_l,NULL);
    xdg_toplevel_set_title(toplevel,"AWL bottom extra keys test");xdg_toplevel_set_app_id(toplevel,"com.anlandtest.keyboard");
    if(ime_manager){ime=zwp_text_input_manager_v3_get_text_input(ime_manager,seat);zwp_text_input_v3_add_listener(ime,&ime_l,NULL);}
    new_config();
    if(argc>1){char*json=read_config(argv[1]);awl_virt_keyboard_v1_set_config(config,++config_serial,json);free(json);}
    wl_surface_commit(surface);wait_flag(&mapped);printf("READY\n");
    command_fd=STDIN_FILENO;
    while(!window_closed){
        short events=pump(50,POLLIN);
        if(events&(POLLIN|POLLHUP)){
            char command[256];if(!fgets(command,sizeof(command),stdin))break;
            command[strcspn(command,"\r\n")]=0;
            if(!strcmp(command,"quit"))break;
            if(!strcmp(command,"destroy")&&config){awl_virt_keyboard_v1_destroy(config);config=NULL;}
            if(!strcmp(command,"new")&&!config)new_config();
            if(config&&!strcmp(command,"clear"))awl_virt_keyboard_v1_set_config(config,++config_serial,"{}");
            if(config&&!strcmp(command,"invalid"))awl_virt_keyboard_v1_set_config(config,++config_serial,"{\"bar\":{}}");
            if(config&&!strncmp(command,"config ",7)){char*json=read_config(command+7);awl_virt_keyboard_v1_set_config(config,++config_serial,json);free(json);}
            if(ime&&!strcmp(command,"ime-on")){zwp_text_input_v3_enable(ime);zwp_text_input_v3_set_content_type(ime,0,0);zwp_text_input_v3_commit(ime);}
            if(ime&&!strcmp(command,"ime-off")){zwp_text_input_v3_disable(ime);zwp_text_input_v3_commit(ime);}
            wl_display_roundtrip(display);printf("ACK %s\n",command);
        }
    }
    if(config)awl_virt_keyboard_v1_destroy(config);
    if(ime)zwp_text_input_v3_destroy(ime);
    wl_surface_destroy(cursor_surface);wl_buffer_destroy(cursor_buffer);
    xdg_toplevel_destroy(toplevel);xdg_surface_destroy(xs);wl_surface_destroy(surface);wl_buffer_destroy(pixels);
    wl_display_roundtrip(display);wl_display_disconnect(display);printf("DONE\n");return 0;
}
