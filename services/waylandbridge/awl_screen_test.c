/* Bionic screen protocol exerciser. stdin commands are documented in docs/. */
#define _GNU_SOURCE
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "awl-screen-protocol-v1-client-protocol.h"
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

static struct wl_display *display;
static struct wl_registry *registry;
static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct awl_screen_protocol_v1 *screen;
static uint32_t screen_name;
static struct output_record {
    uint32_t name;
    struct wl_output *proxy;
} outputs[65];
static int watch_all;
static struct wl_buffer *pixels;
struct window {
    int index, mapped, configured;
    struct wl_surface *surface;
    struct xdg_surface *xdg;
    struct xdg_toplevel *top;
    struct xdg_popup *popup;
};
static struct window windows[64];
static void die(const char *s) {perror(s);exit(1);}
static void added(void*d,struct awl_screen_protocol_v1*s,int32_t id){printf("added %d\n",id);}
static void removed(void*d,struct awl_screen_protocol_v1*s,int32_t id){printf("removed %d\n",id);}
static void changed(void*d,struct awl_screen_protocol_v1*s,int32_t id){printf("changed %d\n",id);}
static void info(void*d,struct awl_screen_protocol_v1*s,uint32_t serial,int32_t id,const char*name,uint32_t kind,
                 int32_t pw,int32_t ph,int32_t lw,int32_t lh,int32_t mw,int32_t mh,uint32_t rot,int32_t dpi){
    printf("screen %u %d %u %d %d %d %d %d %d %u %d %s\n",serial,id,kind,pw,ph,lw,lh,mw,mh,rot,dpi,name);
}
static void done(void*d,struct awl_screen_protocol_v1*s,uint32_t serial,uint32_t status){printf("done %u %u\n",serial,status);}
static void consumed(void*d,struct awl_screen_protocol_v1*s,uint32_t serial,struct wl_surface*surface){
    for(int i=0;i<64;i++)if(windows[i].surface==surface){printf("consumed %u %d\n",serial,i);return;}
    printf("consumed %u unknown\n",serial);
}
static const struct awl_screen_protocol_v1_listener screen_l={added,removed,changed,info,done,consumed};
static void bind_screen(void){screen=wl_registry_bind(registry,screen_name,&awl_screen_protocol_v1_interface,1);awl_screen_protocol_v1_add_listener(screen,&screen_l,NULL);}
static void ping(void*d,struct xdg_wm_base*w,uint32_t s){xdg_wm_base_pong(w,s);}
static const struct xdg_wm_base_listener wm_l={ping};
static void output_geometry(void*d,struct wl_output*o,int32_t x,int32_t y,int32_t mw,int32_t mh,int32_t sub,const char*make,const char*model,int32_t transform){
    if(watch_all)printf("output_model %u %s\n",((struct output_record*)d)->name,model);
}
static void output_mode(void*d,struct wl_output*o,uint32_t flags,int32_t w,int32_t h,int32_t refresh){
    if(watch_all)printf("output %u ",((struct output_record*)d)->name);
    printf("output_mode %d %d %d %u\n",w,h,refresh,flags);
}
static void output_done(void*d,struct wl_output*o){printf("output_done\n");}
static void output_scale(void*d,struct wl_output*o,int32_t scale){}
static const struct wl_output_listener output_l={.geometry=output_geometry,.mode=output_mode,.done=output_done,.scale=output_scale};
static void bind_output(struct output_record *slot){
    if(!slot->name||slot->proxy)return;
    slot->proxy=wl_registry_bind(registry,slot->name,&wl_output_interface,3);
    wl_output_add_listener(slot->proxy,&output_l,slot);
}
static void release_outputs(void){
    for(int i=0;i<65;i++)if(outputs[i].proxy){
        wl_output_release(outputs[i].proxy);outputs[i].proxy=NULL;
    }
    watch_all=0;
}
static void enter(void*d,struct wl_surface*s,struct wl_output*o){
    if(o&&watch_all)printf("enter %d %u\n",((struct window*)d)->index,((struct output_record*)wl_output_get_user_data(o))->name);
}
static void leave(void*d,struct wl_surface*s,struct wl_output*o){
    if(o&&watch_all)printf("leave %d %u\n",((struct window*)d)->index,((struct output_record*)wl_output_get_user_data(o))->name);
}
static const struct wl_surface_listener surface_l={.enter=enter,.leave=leave};
static void global(void*d,struct wl_registry*r,uint32_t n,const char*iface,uint32_t v){
    if(!strcmp(iface,"wl_output"))for(int i=0;i<65;i++)if(!outputs[i].name){
        outputs[i].name=n;
        if(watch_all)bind_output(&outputs[i]);
        break;
    }
    if(!strcmp(iface,"wl_compositor"))compositor=wl_registry_bind(r,n,&wl_compositor_interface,4);
    if(!strcmp(iface,"wl_shm"))shm=wl_registry_bind(r,n,&wl_shm_interface,1);
    if(!strcmp(iface,"xdg_wm_base")){wm=wl_registry_bind(r,n,&xdg_wm_base_interface,1);xdg_wm_base_add_listener(wm,&wm_l,NULL);}
    if(!strcmp(iface,"awl_screen_protocol_v1")){screen_name=n;bind_screen();}
}
static void global_removed(void*d,struct wl_registry*r,uint32_t n){
    for(int i=0;i<65;i++)if(outputs[i].name==n){
        if(watch_all)printf("output_removed %u\n",n);
        if(outputs[i].proxy)wl_output_release(outputs[i].proxy);
        outputs[i]=(struct output_record){0};
    }
}
static const struct wl_registry_listener registry_l={global,global_removed};
static void paint(struct window*w){
    wl_surface_attach(w->surface,pixels,0,0);wl_surface_damage_buffer(w->surface,0,0,320,240);wl_surface_commit(w->surface);
}
static void configure(void*d,struct xdg_surface*s,uint32_t serial){
    struct window*w=d;xdg_surface_ack_configure(s,serial);w->configured=1;if(w->mapped)paint(w);
}
static const struct xdg_surface_listener xdg_l={configure};
static void size(void*d,struct xdg_toplevel*t,int32_t w,int32_t h,struct wl_array*a){printf("size %d %d %d\n",((struct window*)d)->index,w,h);}
static void close_window(void*d,struct xdg_toplevel*t){printf("close %d\n",((struct window*)d)->index);}
static const struct xdg_toplevel_listener top_l={size,close_window};
static void popup_configure(void*d,struct xdg_popup*p,int32_t x,int32_t y,int32_t w,int32_t h){}
static void popup_done(void*d,struct xdg_popup*p){}
static const struct xdg_popup_listener popup_l={popup_configure,popup_done};
static void destroy_window(struct window*w){
    if(w->popup)xdg_popup_destroy(w->popup);
    if(w->top)xdg_toplevel_destroy(w->top);
    if(w->xdg)xdg_surface_destroy(w->xdg);
    if(w->surface)wl_surface_destroy(w->surface);
    memset(w,0,sizeof(*w));
}
static void create_window(int i,int parent,int bare){
    struct window*w=&windows[i];if(w->surface){fprintf(stderr,"window already exists\n");exit(1);}
    w->index=i;w->surface=wl_compositor_create_surface(compositor);
    wl_surface_add_listener(w->surface,&surface_l,w);if(bare)return;
    w->xdg=xdg_wm_base_get_xdg_surface(wm,w->surface);xdg_surface_add_listener(w->xdg,&xdg_l,w);
    if(parent>=0){
        struct xdg_positioner*p=xdg_wm_base_create_positioner(wm);xdg_positioner_set_size(p,40,40);xdg_positioner_set_anchor_rect(p,0,0,40,40);
        w->popup=xdg_surface_get_popup(w->xdg,windows[parent].xdg,p);xdg_popup_add_listener(w->popup,&popup_l,w);xdg_positioner_destroy(p);
    }else{
        w->top=xdg_surface_get_toplevel(w->xdg);xdg_toplevel_add_listener(w->top,&top_l,w);
        char title[64];snprintf(title,sizeof(title),"AWL screen test %d",i);xdg_toplevel_set_title(w->top,title);xdg_toplevel_set_app_id(w->top,"com.anlandtest.screen");
    }
    wl_surface_commit(w->surface);
}
static void make_pixels(void){
    int bytes=320*240*4,fd=memfd_create("awl-screen-test",MFD_CLOEXEC);if(fd<0||ftruncate(fd,bytes))die("shm");
    uint32_t*map=mmap(NULL,bytes,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);if(map==MAP_FAILED)die("mmap");
    for(int y=0;y<240;y++)for(int x=0;x<320;x++)map[y*320+x]=((x/20+y/20)%2)?0xff204870:0xff40a080;
    struct wl_shm_pool*pool=wl_shm_create_pool(shm,fd,bytes);pixels=wl_shm_pool_create_buffer(pool,0,320,240,1280,WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);munmap(map,bytes);close(fd);
}
static int command(const char*cmd){
    unsigned serial;int id,w,h,i,parent;
    if(!strcmp(cmd,"quit"))return 0;
    if(sscanf(cmd,"list %u",&serial)==1&&screen)awl_screen_protocol_v1_get_screens(screen,serial);
    else if(sscanf(cmd,"query %u %d",&serial,&id)==2&&screen)awl_screen_protocol_v1_get_screen(screen,serial,id);
    else if(sscanf(cmd,"next %u %d %d %d",&serial,&id,&w,&h)==4&&screen)awl_screen_protocol_v1_set_next_window(screen,serial,id,w,h);
    else if(!strcmp(cmd,"clear")&&screen)awl_screen_protocol_v1_clear_next_window(screen);
    else if(!strcmp(cmd,"unbind")&&screen){awl_screen_protocol_v1_destroy(screen);screen=NULL;}
    else if(!strcmp(cmd,"bind")&&!screen)bind_screen();
    else if(!strcmp(cmd,"duplicate"))bind_screen();
    else if(!strcmp(cmd,"output")&&outputs[0].name&&!outputs[0].proxy)bind_output(&outputs[0]);
    else if(!strcmp(cmd,"outputs")){
        watch_all=1;
        for(int i=0;i<65;i++)bind_output(&outputs[i]);
    }
    else if(!strcmp(cmd,"unoutput"))release_outputs();
    else if(sscanf(cmd,"new %d",&i)==1&&i>=0&&i<64)create_window(i,-1,0);
    else if(sscanf(cmd,"bare %d",&i)==1&&i>=0&&i<64)create_window(i,-1,1);
    else if(sscanf(cmd,"popup %d %d",&i,&parent)==2&&i>=0&&i<64&&parent>=0&&parent<64&&windows[parent].xdg)create_window(i,parent,0);
    else if(sscanf(cmd,"map %d",&i)==1&&i>=0&&i<64&&windows[i].xdg){windows[i].mapped=1;if(windows[i].configured)paint(&windows[i]);}
    else if(sscanf(cmd,"destroy %d",&i)==1&&i>=0&&i<64)destroy_window(&windows[i]);
    else {fprintf(stderr,"invalid command: %s\n",cmd);exit(1);}
    if(wl_display_roundtrip(display)<0)die("roundtrip");printf("ACK %s\n",cmd);return 1;
}
int main(void){
    alarm(600);signal(SIGPIPE,SIG_IGN);setvbuf(stdout,NULL,_IOLBF,0);
    display=wl_display_connect(NULL);if(!display)die("connect");registry=wl_display_get_registry(display);wl_registry_add_listener(registry,&registry_l,NULL);
    if(wl_display_roundtrip(display)<0||wl_display_roundtrip(display)<0||!screen||!compositor||!shm||!wm)die("globals");
    make_pixels();printf("READY\n");
    char line[256];size_t used=0;int running=1;
    while(running){
        while(wl_display_prepare_read(display))if(wl_display_dispatch_pending(display)<0)die("dispatch");
        int flushed=wl_display_flush(display);if(flushed<0&&errno!=EAGAIN)die("flush");
        struct pollfd p[2]={{wl_display_get_fd(display),POLLIN|(flushed<0?POLLOUT:0),0},{STDIN_FILENO,POLLIN,0}};
        int n=poll(p,2,-1);
        if(n>0&&(p[0].revents&POLLIN)){if(wl_display_read_events(display)<0)die("read events");}else wl_display_cancel_read(display);
        if(n<0&&errno!=EINTR)die("poll");if(wl_display_dispatch_pending(display)<0)die("dispatch");
        if(p[0].revents&(POLLHUP|POLLERR))die("disconnect");
        if(n>0&&(p[1].revents&(POLLIN|POLLHUP))){
            char buf[256];ssize_t len=read(STDIN_FILENO,buf,sizeof(buf));if(len<=0)break;
            for(ssize_t j=0;j<len&&running;j++){
                if(buf[j]=='\n'){line[used]=0;running=command(line);used=0;}
                else if(used<sizeof(line)-1)line[used++]=buf[j];else die("command too long");
            }
        }
    }
    for(int i=63;i>=0;i--)destroy_window(&windows[i]);
    release_outputs();
    if(screen)awl_screen_protocol_v1_destroy(screen);wl_buffer_destroy(pixels);
    wl_display_roundtrip(display);wl_display_disconnect(display);printf("DONE\n");return 0;
}
