#include "awl_anw_bridge.h"
#include "awl_anw_native.h"
#include "awl_anw_format.h"
#include <android/data_space.h>
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <memory>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <sys/eventfd.h>
#include <poll.h>
#include <unistd.h>
#include <cerrno>
#include <atomic>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <new>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {
struct Api {
    void *lib=dlopen("libnativewindow.so",RTLD_NOW|RTLD_LOCAL);
    int (*dequeue)(ANativeWindow*,ANativeWindowBuffer**,int*);
    int (*queue)(ANativeWindow*,ANativeWindowBuffer*,int);
    int (*cancel)(ANativeWindow*,ANativeWindowBuffer*,int);
    int (*usage)(ANativeWindow*,uint64_t);
    int (*timeout)(ANativeWindow*,int64_t);
    int (*clone)(const AHardwareBuffer_Desc*,const native_handle_t*,int32_t,AHardwareBuffer**);
    Api() {
#define LOAD(member,symbol) member=reinterpret_cast<decltype(member)>(lib?dlsym(lib,symbol):nullptr)
        LOAD(dequeue,"ANativeWindow_dequeueBuffer");LOAD(queue,"ANativeWindow_queueBuffer");
        LOAD(cancel,"ANativeWindow_cancelBuffer");LOAD(usage,"ANativeWindow_setUsage");
        LOAD(timeout,"ANativeWindow_setDequeueTimeout");LOAD(clone,"AHardwareBuffer_createFromHandle");
#undef LOAD
    }
    bool valid(){return dequeue&&queue&&cancel&&usage&&timeout&&clone;}
};
Api api;
// Binder callbacks may outlive the worker. Shutdown closes the wake fd under
// the same lock as callbacks, so late notifications cannot hit a reused fd.
struct Events {
    int fd;
    std::mutex mutex;
    std::atomic<bool> ended{false};
    bool changed=false;
    int32_t geometry[4]{};
    explicit Events(int f):fd(f){}
    ~Events(){if(fd>=0)close(fd);}
    void notify_locked(){if(fd>=0){uint64_t one=1;write(fd,&one,sizeof(one));}}
    void signal(){std::lock_guard<std::mutex> lock(mutex);notify_locked();}
    void stop() {
        std::lock_guard<std::mutex> lock(mutex);
        if(fd>=0){close(fd);fd=-1;}changed=false;
    }
    void update(bool end,const int32_t *g) {
        std::lock_guard<std::mutex> lock(mutex);
        if(fd<0)return;
        if(end)ended=true;
        if(g)memcpy(geometry,g,sizeof(geometry));
        changed=true;notify_locked();
    }
};
using EventRef=std::shared_ptr<Events>;
void *event_create(void *p){return p;}
void event_destroy(void *p){delete static_cast<EventRef*>(p);}
binder_status_t event_call(AIBinder *binder,transaction_code_t code,const AParcel *in,AParcel*) {
    if(code!=1)return STATUS_UNKNOWN_TRANSACTION;
    int32_t ended,g[4];
    if(AParcel_readInt32(in,&ended)!=STATUS_OK)return STATUS_BAD_VALUE;
    for(auto &v:g)if(AParcel_readInt32(in,&v)!=STATUS_OK)return STATUS_BAD_VALUE;
    auto state=*static_cast<EventRef*>(AIBinder_getUserData(binder));
    state->update(ended!=0,g);return STATUS_OK;
}
AIBinder_Class *event_class=AIBinder_Class_define("anland.IAnwEvents",event_create,event_destroy,event_call);
void host_died(void *p){(*static_cast<EventRef*>(p))->update(true,nullptr);}
void host_unlinked(void *p){delete static_cast<EventRef*>(p);}
struct Worker {
    AIBinder *host;
    uint32_t instance;
    EventRef events;
    AIBinder *callback=nullptr;
    AIBinder_DeathRecipient *death=nullptr;
    std::mutex mutex;
    std::condition_variable wake;
    bool quit=false, pending=false, completed=false;
    int op=0, fence=-1;
    uint32_t handle=0;
    int32_t geometry[4]{};
    awl_anw_result result{};
    ANativeWindow *window=nullptr;
    bool connected=false;
    int selected_hal=1;
    ANativeWindowBuffer *leased=nullptr;
    uint32_t leasedHandle=0;
    std::vector<ANativeWindowBuffer*> buffers;
    std::unordered_map<ANativeWindowBuffer*,uint32_t> indices;
    Worker(AIBinder *h,uint32_t id,EventRef e):host(h),instance(id),events(std::move(e)){
        AIBinder_incStrong(host);result.fence=-1;
    }
    bool listen() {
        auto *cookie=new(std::nothrow) EventRef(events);
        if(!cookie || !event_class){delete cookie;return false;}
        callback=AIBinder_new(event_class,cookie);
        if(!callback){delete cookie;return false;}
        death=AIBinder_DeathRecipient_new(host_died);
        if(!death)return false;
        AIBinder_DeathRecipient_setOnUnlinked(death,host_unlinked);
        cookie=new(std::nothrow) EventRef(events);if(!cookie)return false;
        // onUnlinked owns the cookie even if linking fails.
        return AIBinder_linkToDeath(host,death,cookie)==STATUS_OK;
    }
    ~Worker() {
        events->stop();
        if(result.fence>=0)close(result.fence);
        if(result.buffer)AHardwareBuffer_release(static_cast<AHardwareBuffer*>(result.buffer));
        if(fence>=0)close(fence);
        // Disconnect abandons this producer; never fake a completion fence on lost clients.
        if(connected){auto *w=reinterpret_cast<anw_window*>(window);w->perform(w,ANW_API_DISCONNECT,ANW_API_CPU);}
        if(window)ANativeWindow_release(window);
        for(auto *b:buffers)b->common.decRef(&b->common);
        int32_t g[4];if(instance)awl_anw_host_call(host,ANW_CLOSE,instance,nullptr,g,nullptr,nullptr);
        if(death)AIBinder_DeathRecipient_delete(death);
        if(callback)AIBinder_decStrong(callback);
        AIBinder_decStrong(host);
    }
    int capabilities(int32_t masks[4]) {
        int32_t display[4]{};
        int status=awl_anw_host_call(host,ANW_CAPS,0,nullptr,display,nullptr,nullptr);
        if(status)return status;
        if(display[2]<=0 || display[3]<=0)return 1;
        for(int i=0;i<AWL_ANW_FORMAT_COUNT;++i) {
            AHardwareBuffer_Desc d{};
            d.width=display[2];d.height=display[3];d.layers=1;d.format=awl_anw_formats[i].hal;
            d.usage=AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER|AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
            masks[i]=AHardwareBuffer_isSupported(&d)?(display[0] & (d.format==43?15:3)):0;
        }
        return 0;
    }
    void execute(int command,uint32_t h,int f,const int32_t *g,awl_anw_result &r) {
        r={};r.op=command;r.fence=-1;
        if(command==ANW_CAPS){r.status=capabilities(r.geometry);return;}
        if(command==ANW_OPEN) {
            int index=-1;
            for(int i=0;i<AWL_ANW_FORMAT_COUNT;++i)if(awl_anw_formats[i].fourcc==(uint32_t)g[0])index=i;
            if(index<0 || g[1]<0 || g[1]>3){r.status=4;return;}
            int32_t masks[4]{};r.status=capabilities(masks);
            if(r.status)return;
            if(!(masks[index] & (1<<g[1]))){r.status=4;return;}
            selected_hal=awl_anw_formats[index].hal;
            const int32_t host_args[4]={selected_hal,g[1],0,0};
            if(!api.valid()){r.status=4;return;}
            if(!listen()){r.status=1;return;}
            r.status=awl_anw_host_call(host,ANW_OPEN,instance,host_args,r.geometry,reinterpret_cast<void**>(&window),callback);
            if(r.status){__android_log_print(ANDROID_LOG_WARN,"anland-anw","host ANW_OPEN failed status=%d",r.status);return;}
            auto *w=reinterpret_cast<anw_window*>(window);
            if(w->common.magic!=ANW_WINDOW_MAGIC || w->common.version<static_cast<int>(sizeof(anw_window)) || !w->perform){
                __android_log_print(ANDROID_LOG_WARN,"anland-anw","invalid ANativeWindow magic=0x%x version=%d expected>=%zu perform=%p",
                    w->common.magic,w->common.version,sizeof(anw_window),(void*)w->perform);
                r.status=4;return;
            }
            if(int err=w->perform(w,ANW_API_CONNECT,ANW_API_CPU)){
                __android_log_print(ANDROID_LOG_WARN,"anland-anw","API_CONNECT failed err=%d",err);
                r.status=5;return;
            }
            connected=true;
            uint64_t usage=AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER|AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
            if(api.usage(window,usage) || api.timeout(window,250000000LL) ||
                ANativeWindow_setBuffersGeometry(window,0,0,selected_hal)){
                __android_log_print(ANDROID_LOG_WARN,"anland-anw","setUsage/timeout/geometry failed hal=%d",selected_hal);
                r.status=4;
            }
            const int dataspaces[]={ADATASPACE_SRGB,ADATASPACE_DISPLAY_P3,ADATASPACE_BT2020_PQ,ADATASPACE_BT2020_HLG};
            if(!r.status && ANativeWindow_setBuffersDataSpace(window,dataspaces[g[1]])){
                __android_log_print(ANDROID_LOG_WARN,"anland-anw","setBuffersDataSpace failed ds=%d",dataspaces[g[1]]);
                r.status=4;
            }
            return;
        }
        if(command==ANW_GEOMETRY) {
            r.status=awl_anw_host_call(host,command,instance,g,r.geometry,nullptr,nullptr);
            if(r.status==1 || r.status==6)events->ended=true;return;
        }
        if(!window || !connected){if(f>=0)close(f);r.status=6;return;}
        if(command==ANW_POP) {
            if(events->ended){r.status=6;return;}
            if(leased){r.status=3;return;}
            ANativeWindowBuffer *b=nullptr;int acquire=-1;
            int status=api.dequeue(window,&b,&acquire);
            if(status){if(acquire>=0)close(acquire);r.status=status==-ETIMEDOUT||status==-EAGAIN?3:5;return;}
            // The Android/BQ side owns the dequeue fence and waits for it before
            // handing the buffer to the producer, exactly like the legacy
            // consumer's poll() in native_consumer.c. The client only receives a
            // ready buffer; KWin must not add a second acquire wait.
            if(acquire>=0) {
                struct pollfd pfd{acquire,POLLIN,0};
                int n;
                do { n=poll(&pfd,1,3000); } while(n<0 && errno==EINTR);
                if(n<=0) { api.cancel(window,b,acquire); r.status=5; return; }
                close(acquire);
                acquire=-1;
            }
            if(b->format!=selected_hal){api.cancel(window,b,acquire);r.status=4;return;}
            auto found=indices.find(b);
            uint32_t index;
            if(found==indices.end()) {
                if(buffers.size()>=256){api.cancel(window,b,acquire);r.status=5;return;}
                AHardwareBuffer_Desc d{};d.width=b->width;d.height=b->height;d.stride=b->stride;
                d.layers=b->layerCount;d.format=b->format;d.usage=b->usage;
                AHardwareBuffer *ahb=nullptr;
                if(api.clone(&d,b->handle,3,&ahb)){api.cancel(window,b,acquire);r.status=5;return;}
                index=buffers.size();
                try{buffers.push_back(b);indices.emplace(b,index);}
                catch(...){if(buffers.size()>index)buffers.pop_back();AHardwareBuffer_release(ahb);api.cancel(window,b,acquire);r.status=5;return;}
                b->common.incRef(&b->common);r.buffer=ahb;
            }else index=found->second;
            leased=b;leasedHandle=(2u<<24)|(instance<<8)|index;
            r.handle=leasedHandle;r.fence=acquire;return;
        }
        if(command==ANW_QUEUE || command==ANW_CANCEL) {
            if(!leased || leasedHandle!=h){if(f>=0)close(f);r.status=5;return;}
            // Native queue/cancel consumes the received fd, including error paths.
            // Never poll, duplicate or close it after handing it to native.
            int st=command==ANW_CANCEL||events->ended.load()?api.cancel(window,leased,f):api.queue(window,leased,f);
            leased=nullptr;leasedHandle=0;r.status=st?5:0;return;
        }
        if(f>=0)close(f);r.status=5;
    }
    void run() {
        for(;;) {
            std::unique_lock<std::mutex> lock(mutex);wake.wait(lock,[&]{return quit||pending;});
            if(quit)break;
            int command=op,f=fence;uint32_t h=handle;int32_t g[4];memcpy(g,geometry,sizeof(g));fence=-1;
            lock.unlock();awl_anw_result r{};
            execute(command,h,f,g,r);
            lock.lock();result=r;pending=false;completed=true;
            events->signal();
            wake.wait(lock,[&]{return quit||!completed;});
            if(quit)break;
        }
        delete this;
    }
};
}
extern "C" void *awl_anw_worker_create(void *host,uint32_t instance,int *completion) {
    if(!host)return nullptr;
    int fd=eventfd(0,EFD_CLOEXEC|EFD_NONBLOCK);if(fd<0)return nullptr;
    EventRef events;
    try{events=std::make_shared<Events>(fd);}catch(...){close(fd);return nullptr;}
    auto *w=new(std::nothrow) Worker(static_cast<AIBinder*>(host),instance,events);
    if(!w)return nullptr;
    try{std::thread([w]{w->run();}).detach();}catch(...){delete w;return nullptr;}
    *completion=fd;return w;
}
extern "C" int awl_anw_submit(void *p,int op,uint32_t h,int fence,const int32_t geometry[4]) {
    auto *w=static_cast<Worker*>(p);std::lock_guard<std::mutex> lock(w->mutex);
    if(w->quit||w->pending||w->completed)return 0;
    w->op=op;w->handle=h;w->fence=fence;
    if(geometry)memcpy(w->geometry,geometry,sizeof(w->geometry));else memset(w->geometry,0,sizeof(w->geometry));
    w->pending=true;w->wake.notify_one();return 1;
}
extern "C" int awl_anw_take(void *p,awl_anw_result *r) {
    auto *w=static_cast<Worker*>(p);std::lock_guard<std::mutex> lock(w->mutex);
    uint64_t n;read(w->events->fd,&n,sizeof(n));
    // Lifecycle precedes a late dequeue so ended never exposes another lease.
    {std::lock_guard<std::mutex> eventLock(w->events->mutex);
        if(w->events->changed) {
            w->events->changed=false;*r={};r->op=ANW_EVENT;r->fence=-1;
            r->status=w->events->ended?6:0;
            memcpy(r->geometry,w->events->geometry,sizeof(r->geometry));return 1;
        }
    }
    if(!w->completed)return 0;
    *r=w->result;w->result.buffer=nullptr;w->result.fence=-1;
    w->completed=false;w->wake.notify_one();return 1;
}
extern "C" void awl_anw_worker_end(void *p) {
    if(p)static_cast<Worker*>(p)->events->ended=true;
}
extern "C" void awl_anw_worker_destroy(void *p) {
    if(!p)return;auto *w=static_cast<Worker*>(p);std::lock_guard<std::mutex> lock(w->mutex);
    w->quit=true;w->wake.notify_one();
}
extern "C" void awl_anw_buffer_release(void *buffer) {if(buffer)AHardwareBuffer_release(static_cast<AHardwareBuffer*>(buffer));}
