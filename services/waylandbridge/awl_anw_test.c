/* Bionic ANW client: all drawing and acquire-fence waits belong to this app. */
#define _GNU_SOURCE
#include <wayland-client.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include "xdg-shell-client-protocol.h"
#include "awl-anw-v1-client-protocol.h"
#include "awl-dmabuf-v1-client-protocol.h"
#include "awl_anw_format.h"
#include "awl-activity-protocol-v1-client-protocol.h"
#include <sys/stat.h>
#include <sys/ioctl.h>
#include <linux/dma-buf.h>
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

static struct awl_activity_protocol_v1 *activity;
static int test_egl, activity_ready, egl_done;
static uint64_t activity_root;
static uint32_t egl_status, egl_enabled;
static struct wl_display *display;
static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct awl_anw_protcol_v1 *manager;
static struct awl_anw_v1 *anw;
static struct awl_dmabuf_protocol_v1 *storage;
static struct awl_dmabuf_table_v1 *table;
static struct wl_surface *surface;
static struct xdg_toplevel *toplevel;
static struct wl_buffer *pixels;
static int mapped, response;
static uint32_t awaiting;
static int returns_pending, fenced_frames;
static int window_closed, ready_state, ended_count, response_status, mapped_count, closed_count, frames, reused;
static uint32_t instance, serial=1, acquired;
static int acquire_fd=-1;
static uint32_t requested_format=0x34324241u, requested_color;
static int explicit_format, format_seen, format_status=-1, caps_done, caps_status;
static unsigned caps_masks[AWL_ANW_FORMAT_COUNT];
static void caps_supported(void *d,struct awl_anw_capabilities_v1 *c,uint32_t f,uint32_t color) {
    if(color>3)exit(1);
    int index=-1;for(int i=0;i<AWL_ANW_FORMAT_COUNT;++i)if(awl_anw_formats[i].fourcc==f)index=i;
    if(index<0 || (caps_masks[index]&(1u<<color)))exit(1);
    caps_masks[index]|=1u<<color;
    printf("supported format=%08x color_space=%u\n",f,color);
}
static void caps_finished(void *d,struct awl_anw_capabilities_v1 *c,uint32_t status) {
    if(caps_done)exit(1);caps_done=1;caps_status=status;
}
static const struct awl_anw_capabilities_v1_listener caps_l={caps_supported,caps_finished};
static int32_t actual[4];
static uint64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static void die(const char *s) { perror(s); exit(1); }
/* Dispatch lifecycle and buffer events while waiting for a request. */
static short pump(int ms, short events) {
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
    return 0;
}
static void wait_flag(int *flag) {
    uint64_t until = now_ms() + 5000;
    while (!*flag && now_ms() < until) pump(50, 0);
    if (!*flag) { fprintf(stderr, "event timeout\n"); exit(1); }
}
static void ping(void *d, struct xdg_wm_base *w, uint32_t serial) { xdg_wm_base_pong(w, serial); }
static const struct xdg_wm_base_listener wm_l = {ping};
static void activity_ready_event(void *d,struct awl_activity_protocol_v1 *a,struct wl_surface *root,uint32_t hi,uint32_t lo,uint32_t enabled) {
    if(root!=surface)exit(1);
    activity_root=((uint64_t)hi<<32)|lo;activity_ready=1;
}
static void activity_left_event(void *d,struct awl_activity_protocol_v1 *a,uint32_t hi,uint32_t lo){activity_ready=0;}
static void activity_result(void *d,struct awl_activity_protocol_v1 *a,uint32_t serial,uint32_t hi,uint32_t lo,uint32_t status,uint32_t enabled) {
    egl_status=status;egl_enabled=enabled;egl_done=1;
}
static const struct awl_activity_protocol_v1_listener activity_l={activity_ready_event,activity_left_event,activity_result};
static void activity_egl(int enabled) {
    egl_done=0;awl_activity_protocol_v1_set_egl(activity,1,activity_root>>32,activity_root,enabled);wait_flag(&egl_done);
    if(egl_status || egl_enabled!=(uint32_t)enabled || !activity_ready || ended_count)die("EGL control affected ANW/Activity");
    printf("AWL EGL %s; ANW remains live\n",enabled?"on":"off");
}
static void global(void *d, struct wl_registry *r, uint32_t name, const char *iface, uint32_t v) {
    if (test_egl && !strcmp(iface,"awl_activity_protocol_v1")) {
        activity=wl_registry_bind(r,name,&awl_activity_protocol_v1_interface,1);
        awl_activity_protocol_v1_add_listener(activity,&activity_l,NULL);
    }
    if (!strcmp(iface, "wl_compositor")) compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    if (!strcmp(iface, "wl_shm")) shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    if (!strcmp(iface, "xdg_wm_base")) {
        wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(wm, &wm_l, NULL);
    }
    if (!strcmp(iface, "awl_dmabuf_protocol_v1")) storage = wl_registry_bind(r, name, &awl_dmabuf_protocol_v1_interface, 1);
    if (!strcmp(iface, "awl_anw_protcol_v1")) manager = wl_registry_bind(r, name, &awl_anw_protcol_v1_interface, 1);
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
struct buffer {
    uint32_t handle,width,height,format,known,count,offset,stride,plane_known;
    uint64_t modifier;
    int fd,complete,uses,closed;
    void *map;size_t length;
};
static struct buffer *buffers;
static size_t capacity;
static struct buffer *lookup(uint32_t h) {
    if((h>>8)!=(0x20000u|instance)||(h&255)>=capacity){fprintf(stderr,"bad handle %08x\n",h);exit(1);}
    return &buffers[h&255];
}
static void created(void *d,struct awl_dmabuf_table_v1 *t,uint32_t h,uint32_t w,uint32_t z,uint32_t f,uint32_t hi,uint32_t lo,uint32_t n,uint32_t known) {
    if((h>>8)!=(0x20000u|instance)||n>4)exit(1);
    size_t index=h&255;
    if(index>=capacity){size_t next=capacity?capacity:8;while(next<=index)next*=2;
        void *p=realloc(buffers,next*sizeof(*buffers));if(!p)die("realloc");buffers=p;
        memset(buffers+capacity,0,(next-capacity)*sizeof(*buffers));capacity=next;}
    struct buffer *b=&buffers[index];if(b->handle)exit(1);
    *b=(struct buffer){.handle=h,.width=w,.height=z,.format=f,.modifier=((uint64_t)hi<<32)|lo,.count=n,.known=known,.fd=-1};
    if((known&4) && f!=requested_format){fprintf(stderr,"wrong FourCC: %08x expected %08x\n",f,requested_format);exit(1);}
    ++mapped_count;
}
static void plane(void *d,struct awl_dmabuf_table_v1 *t,uint32_t h,uint32_t i,uint32_t o,uint32_t stride,uint32_t known) {
    struct buffer *b=lookup(h);if(i==0){b->offset=o;b->stride=stride;b->plane_known=known;}
}
static void plane_fd(void *d,struct awl_dmabuf_table_v1 *t,uint32_t h,uint32_t i,int fd) {
    struct buffer *b=lookup(h);if(i==0){if(b->fd>=0)exit(1);b->fd=fd;}else close(fd);
}
static void created_done(void *d,struct awl_dmabuf_table_v1 *t,uint32_t h) {
    struct buffer *b=lookup(h);if(b->complete)exit(1);b->complete=1;
    printf("created %08x %ux%u format=%08x modifier=%016llx planes=%u known=%u fd=%d\n",h,b->width,b->height,b->format,(unsigned long long)b->modifier,b->count,b->known,b->fd);
}
static void closed(void *d,struct awl_dmabuf_table_v1 *t,uint32_t h) {
    struct buffer *b=lookup(h);if(b->closed||!b->complete||acquired==h)exit(1);
    if(b->map)munmap(b->map,b->length);if(b->fd>=0)close(b->fd);b->closed=1;++closed_count;
}
static const struct awl_dmabuf_table_v1_listener table_l={created,plane,plane_fd,created_done,closed};
static void ready(void *d,struct awl_anw_v1 *a,uint32_t id,uint32_t w,uint32_t h){instance=id;actual[2]=w;actual[3]=h;ready_state=1;if(explicit_format && (format_seen!=1||format_status))exit(1);printf("ready instance=%u %ux%u\n",id,w,h);}
static void configured(void *d,struct awl_anw_v1 *a,uint32_t s,int32_t x,int32_t y,uint32_t w,uint32_t h,uint32_t status) {
    actual[0]=x;actual[1]=y;actual[2]=w;actual[3]=h;
    if(s && s==awaiting){response=1;response_status=status;}
    printf("configured serial=%u %d,%d %ux%u status=%u\n",s,x,y,w,h,status);
}
static void popped_fenced(void *d,struct awl_anw_v1 *a,uint32_t s,uint32_t h,int fd) {
    struct buffer *b=lookup(h);if(!b->complete||b->closed||acquired)exit(1);
    if(s!=awaiting)exit(1);
    acquired=h;acquire_fd=fd;if(b->uses++)++reused;response=1;response_status=0;
}
static void popped(void *d,struct awl_anw_v1 *a,uint32_t s,uint32_t h){popped_fenced(d,a,s,h,-1);}
static void done(void *d,struct awl_anw_v1 *a,uint32_t s,uint32_t status) {
    if(s==awaiting){response=1;response_status=status;}
    else {if(!returns_pending || status){fprintf(stderr,"return serial=%u status=%u pending=%d\n",s,status,returns_pending);exit(1);}--returns_pending;}
}
static void ended(void *d,struct awl_anw_v1 *a,uint32_t reason){++ended_count;ready_state=-1;printf("ended reason=%u\n",reason);}
static void format_result(void *d,struct awl_anw_v1 *a,uint32_t f,uint32_t color,uint32_t status) {
    if(!explicit_format || format_seen++ || f!=requested_format || color!=requested_color)exit(1);
    format_status=status;
    printf("format=%08x color_space=%u status=%u\n",f,color,status);
}
static const struct awl_anw_v1_listener anw_l={ready,configured,popped,popped_fenced,done,ended,format_result};
static void run_for(int ms){uint64_t end=now_ms()+ms;while(now_ms()<end)pump(10,0);}
static void wait_response(void){wait_flag(&response);if(response_status){fprintf(stderr,"request failed=%d\n",response_status);exit(1);}}
static void wait_acquire(void) {
    if(acquire_fd<0)return;
    struct pollfd p={acquire_fd,POLLIN,0};int n;do{n=poll(&p,1,3000);}while(n<0&&errno==EINTR);
    if(n<=0||!(p.revents&POLLIN))die("acquire fence");close(acquire_fd);acquire_fd=-1;
}
static void query_caps(void) {
    caps_done=0;memset(caps_masks,0,sizeof(caps_masks));
    struct awl_anw_capabilities_v1 *caps=awl_anw_protcol_v1_get_capabilities(manager,surface);
    awl_anw_capabilities_v1_add_listener(caps,&caps_l,NULL);wait_flag(&caps_done);
    awl_anw_capabilities_v1_destroy(caps);
}
static unsigned encode10(unsigned v) {
    if(requested_color<2)return (v*1023u+127u)/255u;
    double x=v/255.0;
    x=x<=0.04045?x/12.92:pow((x+0.055)/1.055,2.4);
    if(requested_color==2) {
        // Test SDR-like patches at 203 nit inside an explicitly PQ frame.
        x=pow(x*203.0/10000.0,2610.0/16384.0);
        x=pow((3424.0/4096.0+(2413.0/128.0)*x)/(1.0+(2392.0/128.0)*x),2523.0/32.0);
    } else {
        x=x<=1.0/12.0?sqrt(3*x):0.17883277*log(12*x-0.28466892)+0.55991073;
    }
    return (unsigned)lround(fmin(1.0,fmax(0.0,x))*1023.0);
}
static int paint(struct buffer *b) {
    if(b->known!=31||b->plane_known!=3||b->count!=1||b->modifier||b->fd<0||
       (b->format!=0x34324241 && b->format!=0x34325241 && b->format!=0x34324258 && b->format!=0x30334241))return 0;
    if(!b->map){struct stat st;if(fstat(b->fd,&st)||st.st_size<=0)return 0;
        if((uint64_t)b->offset+(uint64_t)(b->height-1)*b->stride+(uint64_t)b->width*4>(uint64_t)st.st_size)return 0;
        b->length=st.st_size;b->map=mmap(NULL,b->length,PROT_READ|PROT_WRITE,MAP_SHARED,b->fd,0);
        if(b->map==MAP_FAILED){b->map=NULL;return 0;}}
    struct dma_buf_sync sync={.flags=DMA_BUF_SYNC_START|DMA_BUF_SYNC_WRITE};
    if(ioctl(b->fd,DMA_BUF_IOCTL_SYNC,&sync))die("DMA-BUF begin write");
    unsigned lut[256];for(unsigned i=0;i<256;++i)lut[i]=encode10(i);
    for(uint32_t y=0;y<b->height;++y){uint32_t *row=(uint32_t*)((char*)b->map+b->offset+(size_t)y*b->stride);
        for(uint32_t x=0;x<b->width;++x){unsigned r=(x*255/b->width+frames*3)&255,g=y*255/b->height,blue=((x/48+y/48)&1)?220:40;
            if(y<b->height/4){unsigned band=x*4/b->width;r=band==0||band==3?255:0;g=band==1||band==3?255:0;blue=band==2||band==3?255:0;}
            if(b->format==0x30334241)row[x]=0xc0000000u|(lut[blue]<<20)|(lut[g]<<10)|lut[r];
            else if(b->format==0x34325241)row[x]=0xff000000u|(r<<16)|(g<<8)|blue;
            else row[x]=0xff000000u|(blue<<16)|(g<<8)|r;}}
    sync.flags=DMA_BUF_SYNC_END|DMA_BUF_SYNC_WRITE;if(ioctl(b->fd,DMA_BUF_IOCTL_SYNC,&sync))die("DMA-BUF end write");return 1;
}
static EGLDisplay egl_display;
static EGLSurface egl_surface;
static EGLContext egl_context;
static PFNEGLCREATESYNCKHRPROC create_sync;
static PFNEGLDESTROYSYNCKHRPROC destroy_sync;
static PFNEGLDUPNATIVEFENCEFDANDROIDPROC dup_fence;
static void init_fences(void) {
    egl_display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if(!eglInitialize(egl_display,NULL,NULL))die("eglInitialize");
    const char *ext=eglQueryString(egl_display,EGL_EXTENSIONS);
    if(!ext || !strstr(ext,"EGL_ANDROID_native_fence_sync")){fprintf(stderr,"native fence unavailable\n");exit(77);}
    EGLint attrs[]={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,EGL_NONE};
    EGLConfig config;EGLint count;
    if(!eglChooseConfig(egl_display,attrs,&config,1,&count)||!count)die("eglChooseConfig");
    EGLint size[]={EGL_WIDTH,16,EGL_HEIGHT,16,EGL_NONE},ctx[]={EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE};
    egl_surface=eglCreatePbufferSurface(egl_display,config,size);
    egl_context=eglCreateContext(egl_display,config,EGL_NO_CONTEXT,ctx);
    if(!eglMakeCurrent(egl_display,egl_surface,egl_surface,egl_context))die("eglMakeCurrent");
    create_sync=(PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");
    destroy_sync=(PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");
    dup_fence=(PFNEGLDUPNATIVEFENCEFDANDROIDPROC)eglGetProcAddress("eglDupNativeFenceFDANDROID");
    if(!create_sync||!destroy_sync||!dup_fence)exit(77);
}
static int render_fence(void) {
    // A real GPU sync_file exercises fence forwarding. Pixel painting is still
    // CPU DMA-BUF access; this pbuffer is not a DMA-BUF import/render test.
    glClearColor(1,0,0,1);glClear(GL_COLOR_BUFFER_BIT);
    EGLSyncKHR sync=create_sync(egl_display,EGL_SYNC_NATIVE_FENCE_ANDROID,NULL);
    if(sync==EGL_NO_SYNC_KHR)die("create native fence");
    glFlush();int fd=dup_fence(egl_display,sync);destroy_sync(egl_display,sync);
    if(fd<0)die("dup native fence");++fenced_frames;return fd;
}
static void start_pop(void){response=0;awaiting=serial++;awl_anw_v1_pop(anw,awaiting);}
static void return_buffer(int cancel_buffer,int fence) {
    uint32_t h=acquired;acquired=0;++returns_pending;
    if(cancel_buffer) {
        if(fence>=0)awl_anw_v1_cancel_fenced(anw,serial++,h,fence);
        else awl_anw_v1_cancel(anw,serial++,h);
    } else {
        if(fence>=0)awl_anw_v1_queue_fenced(anw,serial++,h,fence);
        else awl_anw_v1_queue(anw,serial++,h);
    }
    if(fence>=0)close(fence);
}
static void drain_returns(void) {
    uint64_t until=now_ms()+5000;
    while(returns_pending && now_ms()<until)pump(50,0);
    if(returns_pending)die("return timeout");
}
int main(int argc,char **argv) {
    const char *mode=argc>1?argv[1]:"display";int seconds=argc>2?atoi(argv[2]):3;
    if(strcmp(mode,"display") && strcmp(mode,"fence") && strcmp(mode,"cancel") && strcmp(mode,"idle") &&
       strcmp(mode,"held") && strcmp(mode,"root") && strcmp(mode,"disconnect") && strcmp(mode,"reject") && strcmp(mode,"egl-off"))return 1;
    test_egl=!strcmp(mode,"egl-off");
    int use_fence=test_egl||!strcmp(mode,"fence"), lifecycle=!strcmp(mode,"idle")||!strcmp(mode,"held")||!strcmp(mode,"root");
    if(argc>3) {
        explicit_format=1;
        const char *names[]={"argb8888","abgr8888","xbgr8888","abgr2101010"};
        int index=-1;for(int i=0;i<4;++i)if(!strcmp(argv[3],names[i]))index=i;
        requested_format=index>=0?awl_anw_formats[index].fourcc:0x30335241u; // unsupported AR30
        if(argc>4){const char *colors[]={"srgb","p3","pq","hlg"};int found=-1;
            for(int i=0;i<4;++i)if(!strcmp(argv[4],colors[i]))found=i;
            requested_color=found<0?99:(uint32_t)found;}
    }
    if(use_fence)init_fences();
    if(seconds<1||seconds>60)return 1;alarm(seconds+40);signal(SIGPIPE,SIG_IGN);setvbuf(stdout,NULL,_IOLBF,0);
    display=wl_display_connect(NULL);if(!display)die("connect");
    struct wl_registry *reg=wl_display_get_registry(display);wl_registry_add_listener(reg,&registry_l,NULL);
    wl_display_roundtrip(display);if(!compositor||!shm||!wm||!manager||!storage)return 1;
    int fd=memfd_create("anw-root",MFD_CLOEXEC);if(fd<0||ftruncate(fd,320*240*4))die("shm");
    uint32_t *map=mmap(NULL,320*240*4,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);if(map==MAP_FAILED)die("mmap");
    for(int i=0;i<320*240;++i)map[i]=0xff202020;
    struct wl_shm_pool *pool=wl_shm_create_pool(shm,fd,320*240*4);pixels=wl_shm_pool_create_buffer(pool,0,320,240,1280,WL_SHM_FORMAT_XRGB8888);wl_shm_pool_destroy(pool);close(fd);
    surface=wl_compositor_create_surface(compositor);struct xdg_surface *xs=xdg_wm_base_get_xdg_surface(wm,surface);
    xdg_surface_add_listener(xs,&xs_l,NULL);toplevel=xdg_surface_get_toplevel(xs);xdg_toplevel_add_listener(toplevel,&tl_l,NULL);
    xdg_toplevel_set_title(toplevel,"AWL ANW direct DMA-BUF test");xdg_toplevel_set_app_id(toplevel,"com.anlandtest.anw");
    wl_surface_commit(surface);wait_flag(&mapped);table=awl_dmabuf_protocol_v1_get_table(storage,surface);awl_dmabuf_table_v1_add_listener(table,&table_l,NULL);
    if(test_egl){if(!activity)die("activity protocol missing");wait_flag(&activity_ready);}
    for(int i=0;i<30;++i){query_caps();if(!caps_status)break;run_for(150);}
    if(caps_status){fprintf(stderr,"capabilities unavailable=%d\n",caps_status);return 1;}
    int advertised=0;
    for(int i=0;i<4;++i)if(requested_format==awl_anw_formats[i].fourcc && requested_color<4)
        advertised=!!(caps_masks[i]&(1u<<requested_color));
    // Destroy pending queries; they must never close the active presentation instance.
    for(int i=0;i<3;++i){struct awl_anw_capabilities_v1 *c=awl_anw_protcol_v1_get_capabilities(manager,surface);awl_anw_capabilities_v1_destroy(c);}
    for(int i=0;i<30;++i){ready_state=0;format_seen=0;format_status=-1;
        anw=explicit_format?awl_anw_protcol_v1_create_anw_with_format(manager,surface,requested_format,requested_color):awl_anw_protcol_v1_create_anw(manager,surface);awl_anw_v1_add_listener(anw,&anw_l,NULL);wait_flag(&ready_state);
        if(ready_state==1)break;
        awl_anw_v1_destroy(anw);anw=NULL;
        if(explicit_format && format_status==4){
            if(strcmp(mode,"reject")){
                fprintf(stderr,advertised?"FAIL advertised combination rejected\n":"SKIP unsupported requested combination\n");
                return advertised?1:77;
            }
            puts("rejected unsupported combination; retry default on same root");
            explicit_format=0;requested_format=0x34324241u;requested_color=0;mode="cancel";
            wl_display_roundtrip(display);run_for(100);continue;
        }
        run_for(150);
    }
    if(!strcmp(mode,"reject")){fprintf(stderr,"unsupported combination was accepted\n");return 1;}
    if(!anw){fprintf(stderr,"ANW not available\n");return 1;}ended_count=0;
    response=0;awaiting=serial++;awl_anw_v1_set_geometry(anw,awaiting,20,40,320,240);wait_response();
    int skipped=0;uint64_t until=now_ms()+seconds*1000,total_latency=0,max_latency=0;
    if(strcmp(mode,"idle")){start_pop();wait_response();}
    query_caps();if(caps_status || ended_count)die("query affected active ANW");
    if(test_egl)activity_egl(0);
    if(!strcmp(mode,"disconnect")) {
        wl_display_disconnect(display);printf("PASS disconnected with leased buffer\n");return 0;
    }
    if(lifecycle) {
        printf("LIFECYCLE_READY mode=%s held=%08x\n",mode,acquired);
        if(!strcmp(mode,"root")) {
            xdg_toplevel_destroy(toplevel);xdg_surface_destroy(xs);wl_surface_destroy(surface);
            toplevel=NULL;xs=NULL;surface=NULL;
        }
        uint64_t deadline=now_ms()+seconds*1000;
        while(!ended_count && now_ms()<deadline)pump(50,0);
        if(ended_count!=1){fprintf(stderr,"missing/duplicate ended\n");return 1;}
        if(acquired){return_buffer(1,acquire_fd);acquire_fd=-1;drain_returns();}
    } else while(now_ms()<until&&!ended_count) {
        int cancelling=!strcmp(mode,"cancel"),fd=-1;
        if(cancelling){fd=acquire_fd;acquire_fd=-1;}
        else {
            wait_acquire();
            if(!paint(lookup(acquired))){printf("SKIP unsupported CPU layout\n");skipped=1;return_buffer(1,-1);drain_returns();break;}
            if(use_fence)fd=render_fence();
        }
        uint64_t start=now_ms();
        return_buffer(cancelling,fd);
        // One flush: do not wait for queue/cancel's done before the next pop.
        start_pop();wait_response();
        uint64_t latency=now_ms()-start;total_latency+=latency;if(latency>max_latency)max_latency=latency;
        ++frames;
    }
    if(acquired){return_buffer(1,acquire_fd);acquire_fd=-1;}
    drain_returns();
    if(test_egl)activity_egl(1);
    awl_anw_v1_destroy(anw);wl_display_roundtrip(display);
    int failed=closed_count!=mapped_count||(!skipped&&!lifecycle&&(frames<5||!reused));
    awl_dmabuf_table_v1_destroy(table);if(toplevel)xdg_toplevel_destroy(toplevel);if(xs)xdg_surface_destroy(xs);if(surface)wl_surface_destroy(surface);wl_buffer_destroy(pixels);
    if(wl_display_roundtrip(display)<0)failed=1;wl_display_disconnect(display);munmap(map,320*240*4);free(buffers);
    printf("fenced=%d queue_to_pop_avg_ms=%.3f max_ms=%llu\n",fenced_frames,frames?(double)total_latency/frames:0,(unsigned long long)max_latency);
    printf("frames=%d buffers=%d reused=%d closed=%d\n%s\n",frames,mapped_count,reused,closed_count,failed?"FAIL":skipped?"SKIP":"PASS");
    if(use_fence){eglMakeCurrent(egl_display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
        eglDestroyContext(egl_display,egl_context);eglDestroySurface(egl_display,egl_surface);eglTerminate(egl_display);}
    return failed?1:skipped?77:0;
}
