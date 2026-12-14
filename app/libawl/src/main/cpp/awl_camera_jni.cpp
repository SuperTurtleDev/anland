/* Activity-side NDK Camera2. Copy CPU-readable YUV planes directly into client SHM. */
#include <jni.h>
#include <android/hardware_buffer.h>
#include "awl_camera_shm.h"
#include "awl_camera_group.hpp"
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>
#include <android/log.h>
#include <camera/NdkCameraManager.h>
#include <camera/NdkCameraMetadataTags.h>
#include <media/NdkImageReader.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>
#include <thread>
#include <condition_variable>
#include <chrono>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "AwlCamera", __VA_ARGS__)
namespace {
constexpr int SNAPSHOT=1, COUNT=2, INFO=3, SPECS=4, OPEN=5, NEXT=8, CLOSE=9, RELEASE=11, TORCH=12;
struct Failure { int status; };
void require(bool value,int status=6) { if(!value) throw Failure{status}; }
constexpr int RECONFIGURE = 3; // Internal interruption only, never sent on the wire.
struct Signals {
    std::atomic<int> refs{1}, reason{-1};
    std::condition_variable changed;
    uint64_t generation=0;
    std::mutex mutex;
    ACameraCaptureSession *session=nullptr;
    void ref() { ++refs; }
    void unref() { if (--refs == 0) delete this; }
    void end(int why) {
        { std::lock_guard<std::mutex> lock(mutex);
          int expected=-1; reason.compare_exchange_strong(expected,why); }
        changed.notify_all();
    }
};
void disconnected(void *p, ACameraDevice*) { static_cast<Signals*>(p)->end(2); }
void error(void *p, ACameraDevice*, int code) { static_cast<Signals*>(p)->end(2); }
void sessionClosed(void *p, ACameraCaptureSession*) {
    auto *s=static_cast<Signals*>(p);
    { std::lock_guard<std::mutex> lk(s->mutex); s->session=nullptr; }
    s->end(2);
    s->unref();
}
void sessionState(void*, ACameraCaptureSession*) {}
void imageAvailable(void *p, AImageReader*) {
    auto *s=static_cast<Signals*>(p);
    { std::lock_guard<std::mutex> lock(s->mutex); ++s->generation; }
    s->changed.notify_all();
}
struct Stream {
    int endpoint, token;
    std::string cameraId;
    int32_t fps[2]{};
    bool retired=false;
    int resultFd=-1, pendingFd=-1;
    std::thread worker;
    Signals *signals=new Signals;
    ACameraDevice *device=nullptr;
    AImageReader *reader=nullptr;
    ACaptureRequest *request=nullptr;
    ACameraOutputTarget *target=nullptr;
    ACaptureSessionOutput *output=nullptr;
    ACaptureSessionOutputContainer *outputs=nullptr;
    int format=0, width=0, height=0;
    bool flash=false;
    uint8_t flashMode=ACAMERA_FLASH_MODE_OFF;
    int nextFrame=1;
    const char *stage="idle";
    Stream(int e,int t):endpoint(e),token(t){}
    void openDevice(ACameraManager *manager);
    void configure();
    void launch() { worker=std::thread([this]{run();}); }
    void suspend() { stop(RECONFIGURE); }
    void stop(int reason) {
        signals->end(reason);
        ACameraCaptureSession *session;
        {
            std::lock_guard<std::mutex> lk(signals->mutex);
            session=signals->session; signals->session=nullptr;
        }
        if (worker.joinable()) worker.join();
        if (session) ACameraCaptureSession_close(session);
        if (device) { ACameraDevice_close(device); device=nullptr; }
        if (request) { ACaptureRequest_free(request); request=nullptr; }
        if (target) { ACameraOutputTarget_free(target); target=nullptr; }
        if (output) { ACaptureSessionOutput_free(output); output=nullptr; }
        if (outputs) { ACaptureSessionOutputContainer_free(outputs); outputs=nullptr; }
        if (reader) { AImageReader_delete(reader); reader=nullptr; }
        // A failed rollback may leave a suspended poll without a worker.
        if (reason != RECONFIGURE) {
            if (signals->reason == RECONFIGURE) signals->reason = reason;
            if (pendingFd >= 0) {
                close(pendingFd); pendingFd=-1;
                uint32_t result[4]={uint32_t(signals->reason == 1 ? 1 : 2),0,0,0};
                send(resultFd,result,sizeof(result),MSG_NOSIGNAL);
            }
        }
    }
    void capture(int fd,uint32_t result[4]) {
        stage="acquire";
        AImage *raw=nullptr;
        media_status_t st;
        const auto deadline=std::chrono::steady_clock::now()+std::chrono::seconds(5);
        for (;;) {
            uint64_t generation;
            { std::lock_guard<std::mutex> lock(signals->mutex); generation=signals->generation; }
            if(signals->reason>=0)throw Failure{signals->reason==1?10:6};
            st=AImageReader_acquireLatestImage(reader,&raw);
            if(st!=AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE)break;
            std::unique_lock<std::mutex> lock(signals->mutex);
            if(!signals->changed.wait_until(lock,deadline,[&]{return signals->reason>=0 || signals->generation!=generation;}))
                throw Failure{6};
        }
        require(st==AMEDIA_OK && raw);
        std::unique_ptr<AImage,decltype(&AImage_delete)> img(raw,AImage_delete);
        stage="image layout";
        awl_camera_plane planes[3]{};
        int iw=0,ih=0,count=0;int64_t stamp=0;AImageCropRect crop{};
        require(AImage_getWidth(raw,&iw)==AMEDIA_OK && AImage_getHeight(raw,&ih)==AMEDIA_OK &&
                iw==width && ih==height &&
                AImage_getNumberOfPlanes(raw,&count)==AMEDIA_OK && count==3 &&
                AImage_getCropRect(raw,&crop)==AMEDIA_OK && crop.left==0 && crop.top==0 &&
                crop.right==width && crop.bottom==height && AImage_getTimestamp(raw,&stamp)==AMEDIA_OK);
        stage="plane data";
        for(int i=0;i<3;i++) {
            uint8_t *data=nullptr;int len=0;
            require(AImage_getPlaneData(raw,i,&data,&len)==AMEDIA_OK && len>0 &&
                    AImage_getPlaneRowStride(raw,i,&planes[i].row)==AMEDIA_OK &&
                    AImage_getPlanePixelStride(raw,i,&planes[i].pixel)==AMEDIA_OK);
            planes[i].data=data;planes[i].size=(size_t)len;
        }
        stage="SHM validation";
        size_t size=awl_camera_size(format,width,height);
        require(awl_camera_shm_valid(fd,size),8);
        stage="SHM mmap";
        void *dest=mmap(nullptr,size,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);
        require(dest!=MAP_FAILED,8);
        stage="plane copy";
        bool copied=awl_camera_copy(static_cast<uint8_t*>(dest),size,format,width,height,planes);
        munmap(dest,size);require(copied);
        require(nextFrame<INT32_MAX);
        if(signals->reason>=0)throw Failure{signals->reason==1?10:6};
        result[0]=0;result[1]=nextFrame++;result[2]=(uint64_t)stamp>>32;result[3]=stamp;
    }
    void run() {
        for (;;) {
            int fd;
            {
                std::unique_lock<std::mutex> lock(signals->mutex);
                signals->changed.wait(lock,[&]{return pendingFd>=0 || signals->reason>=0;});
                fd=pendingFd;
                if(fd<0)return;
            }
            uint32_t result[4]={2,0,0,0};
            try { capture(fd,result); }
            catch(Failure f) {
                if(signals->reason==RECONFIGURE)return; // Preserve this SHM poll for the next session.
                if(f.status!=10)LOG("stream %d poll failed at %s status=%d errno=%d",token,stage,f.status,errno);
                result[0]=f.status==10?1:2;
                if(f.status!=8)signals->end(result[0]);
            } catch(...) { signals->end(2); }
            close(fd);
            { std::lock_guard<std::mutex> lock(signals->mutex); pendingFd=-1; }
            if(send(resultFd,result,sizeof(result),MSG_NOSIGNAL)!=sizeof(result)) {LOG("stream %d result send failed errno=%d",token,errno);signals->end(2);return;}
        }
    }
    ~Stream() {
        stop(1);
        if(resultFd>=0)close(resultFd);
        signals->unref();
        LOG("stream %d released",token);
    }
};
struct Service {
    std::mutex mutex;
    bool active=false, ownerGone=false;
    ACameraManager *manager=ACameraManager_create();
    std::map<int,std::vector<std::string>> endpoints;
    std::map<int,std::unique_ptr<Stream>> streams;
    ~Service() { streams.clear(); if(manager) ACameraManager_delete(manager); }
    void stopAll() { active=false; for(auto &v:streams) v.second->stop(1); }
    void collect() {
        for(auto i=streams.begin();i!=streams.end();) {
            if(i->second->retired) i=streams.erase(i); else ++i;
        }
    }
};
std::mutex registryMutex;
std::map<jlong,std::shared_ptr<Service>> services;
jlong nextHandle=1;
std::shared_ptr<Service> lookup(jlong h) {
    std::lock_guard<std::mutex> lk(registryMutex);
    auto i=services.find(h); return i==services.end()?nullptr:i->second;
}
void collectService(jlong h,Service &s) {
    s.collect();
    if(s.ownerGone && s.streams.empty()) { std::lock_guard<std::mutex> lk(registryMutex); services.erase(h); }
}
int cameraStatus(camera_status_t st) {
    if(st==ACAMERA_ERROR_PERMISSION_DENIED) return 4;
    if(st==ACAMERA_ERROR_CAMERA_IN_USE || st==ACAMERA_ERROR_MAX_CAMERA_IN_USE) return 5;
    if(st==ACAMERA_ERROR_CAMERA_DISCONNECTED) return 1;
    return 6;
}
void check(camera_status_t st) { if(st!=ACAMERA_OK) throw Failure{cameraStatus(st)}; }
using Metadata=std::unique_ptr<ACameraMetadata,decltype(&ACameraMetadata_free)>;
Metadata metadata(Service &s,const std::string &id) {
    ACameraMetadata *m=nullptr; check(ACameraManager_getCameraCharacteristics(s.manager,id.c_str(),&m));
    return Metadata(m,ACameraMetadata_free);
}
int property(const ACameraMetadata *m,uint32_t tag,bool byte) {
    ACameraMetadata_const_entry e{};
    if(ACameraMetadata_getConstEntry(m,tag,&e)!=ACAMERA_OK || !e.count) return -1;
    return byte?e.data.u8[0]:e.data.i32[0];
}
std::array<int32_t,2> maxOutput(const ACameraMetadata *m) {
    std::array<int32_t,2> best{-1,-1};uint64_t area=0;
    for(uint32_t tag : {ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS,
                       ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS_MAXIMUM_RESOLUTION}) {
        ACameraMetadata_const_entry cfg{};
        if(ACameraMetadata_getConstEntry(m,tag,&cfg)!=ACAMERA_OK)continue;
        for(uint32_t i=0;i+3<cfg.count;i+=4) {
            int32_t w=cfg.data.i32[i+1],h=cfg.data.i32[i+2];
            if(cfg.data.i32[i+3] || w<=0 || h<=0)continue;
            uint64_t pixels=(uint64_t)w*h;
            if(pixels>area){area=pixels;best={w,h};}
        }
    }
    return best;
}
using Spec=std::array<int32_t,5>;
std::vector<Spec> specs(const ACameraMetadata *m) {
    ACameraMetadata_const_entry cfg{}, fps{}, duration{};
    if(ACameraMetadata_getConstEntry(m,ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS,&cfg)!=ACAMERA_OK ||
       ACameraMetadata_getConstEntry(m,ACAMERA_CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,&fps)!=ACAMERA_OK) return {};
    ACameraMetadata_getConstEntry(m,ACAMERA_SCALER_AVAILABLE_MIN_FRAME_DURATIONS,&duration);
    std::vector<Spec> out;
    for(uint32_t i=0;i+3<cfg.count;i+=4) {
        int f=cfg.data.i32[i],w=cfg.data.i32[i+1],h=cfg.data.i32[i+2];
        if(f!=AIMAGE_FORMAT_YUV_420_888 || cfg.data.i32[i+3]!=0 || !awl_camera_size(AWL_CAMERA_I420,w,h)) continue;
        int64_t minimum=0;
        for(uint32_t j=0;j+3<duration.count;j+=4)
            if(duration.data.i64[j]==f && duration.data.i64[j+1]==w && duration.data.i64[j+2]==h)
                minimum=duration.data.i64[j+3];
        for(uint32_t j=0;j+1<fps.count;j+=2) {
            int low=fps.data.i32[j],high=fps.data.i32[j+1];
            if(low<=0 || high<low || (minimum>0 && minimum*high>1000000000LL+high)) continue;
            for(uint32_t format:{AWL_CAMERA_I420,AWL_CAMERA_NV12}) {
                Spec item{(int32_t)format,w,h,low,high};
                if(std::find(out.begin(),out.end(),item)==out.end()) out.push_back(item);
            }
        }
    }
    return out;
}
/* Java Parcel access keeps the Activity library compatible with API 29. */
struct Parcel {
    JNIEnv *env; jobject object; jclass cls;
    jmethodID read, write, string, position;
    Parcel(JNIEnv *e,jobject o):env(e),object(o),cls(e->GetObjectClass(o)) {
        read=e->GetMethodID(cls,"readInt","()I"); write=e->GetMethodID(cls,"writeInt","(I)V");
        string=e->GetMethodID(cls,"writeString","(Ljava/lang/String;)V");
        position=e->GetMethodID(cls,"setDataPosition","(I)V");
    }
    ~Parcel(){env->DeleteLocalRef(cls);}
    int32_t readInt(){int32_t v=env->CallIntMethod(object,read);require(!env->ExceptionCheck());return v;}
    void writeInt(int32_t v){env->CallVoidMethod(object,write,v);}
    void writeString(const std::string &s){jstring str=env->NewStringUTF(s.c_str());env->CallVoidMethod(object,string,str);env->DeleteLocalRef(str);}
    void rewind(){env->CallVoidMethod(object,position,0);}
};
void reply(Parcel &out,const std::vector<int32_t>& values={},const std::string &name={}) {
    out.writeInt(0); out.writeInt((int32_t)values.size());
    for(auto n:values) out.writeInt(n);
    out.writeString(name);
}
void Stream::openDevice(ACameraManager *manager) {
    if (signals->reason>=0) {
        auto *fresh=new Signals;
        signals->unref(); signals=fresh;
    }
    ACameraDevice_stateCallbacks devCallbacks{signals,disconnected,error};
    check(ACameraManager_openCamera(manager,cameraId.c_str(),&devCallbacks,&device));
}
void Stream::configure() {
    require(AImageReader_newWithUsage(width,height,AIMAGE_FORMAT_YUV_420_888,AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,4,&reader)==AMEDIA_OK);
    AImageReader_ImageListener listener{signals,imageAvailable};
    require(AImageReader_setImageListener(reader,&listener)==AMEDIA_OK);
    ANativeWindow *window=nullptr;require(AImageReader_getWindow(reader,&window)==AMEDIA_OK);
    check(ACaptureSessionOutputContainer_create(&outputs));
    check(ACaptureSessionOutput_create(window,&output));
    check(ACaptureSessionOutputContainer_add(outputs,output));
    check(ACameraDevice_createCaptureRequest(device,TEMPLATE_PREVIEW,&request));
    check(ACameraOutputTarget_create(window,&target));check(ACaptureRequest_addTarget(request,target));
    uint8_t ae=ACAMERA_CONTROL_AE_MODE_ON;
    check(ACaptureRequest_setEntry_u8(request,ACAMERA_CONTROL_AE_MODE,1,&ae));
    if(flash)check(ACaptureRequest_setEntry_u8(request,ACAMERA_FLASH_MODE,1,&flashMode));
    check(ACaptureRequest_setEntry_i32(request,ACAMERA_CONTROL_AE_TARGET_FPS_RANGE,2,fps));
    ACameraCaptureSession_stateCallbacks callbacks{signals,sessionClosed,sessionState,sessionState};
    signals->ref();
    camera_status_t st;
    { std::lock_guard<std::mutex> lk(signals->mutex);
      st=ACameraDevice_createCaptureSession(device,outputs,&callbacks,&signals->session); }
    if(st!=ACAMERA_OK){signals->unref();check(st);}
    {
        std::lock_guard<std::mutex> lock(signals->mutex);
        int sequence;require(signals->session!=nullptr && signals->reason<0);
        check(ACameraCaptureSession_setRepeatingRequest(signals->session,nullptr,1,&request,&sequence));
    }
}
bool concurrent(JNIEnv *env, jobject owner, const std::vector<Stream*> &group, const std::string &id) {
    jclass cls=env->GetObjectClass(owner);
    auto allow=env->GetMethodID(cls,"supportsConcurrent","([Ljava/lang/String;)Z");
    require(allow!=nullptr,5);
    auto strings=env->FindClass("java/lang/String");
    require(strings!=nullptr);
    auto ids=env->NewObjectArray((jsize)group.size()+1,strings,nullptr);
    require(ids!=nullptr);
    for (size_t i=0;i<=group.size();++i) {
        auto value=env->NewStringUTF((i==group.size()?id:group[i]->cameraId).c_str());
        require(value!=nullptr);
        env->SetObjectArrayElement(ids,(jsize)i,value);
        env->DeleteLocalRef(value);
        require(!env->ExceptionCheck());
    }
    bool ok=env->CallBooleanMethod(owner,allow,ids);
    return !env->ExceptionCheck() && ok;
}
void dispatch(Service &s,Parcel &in,Parcel &out,int fd,jobject owner) {
    int32_t fields[9];for(auto &v:fields) v=in.readInt();
    int op=fields[0],ep=fields[1],token=fields[2];int32_t *a=fields+3;
    auto it=s.streams.find(token);Stream *stream=it==s.streams.end()?nullptr:it->second.get();
    if(op==CLOSE || op==RELEASE) {
        for(auto &v:s.streams) if((op==CLOSE && v.first==token)||(op==RELEASE && v.second->endpoint==ep)) {
            v.second->stop(1);v.second->retired=true;
        }
        if(op==RELEASE)s.endpoints.erase(ep);
        s.collect();reply(out);return;
    }
    if(op==NEXT) {
        require(stream && stream->endpoint==ep,10);
        if(stream->signals->reason>=0)throw Failure{stream->signals->reason==1?10:6};
        require(awl_camera_shm_valid(fd,awl_camera_size(stream->format,stream->width,stream->height)),8);
        std::lock_guard<std::mutex> lock(stream->signals->mutex);
        if(stream->signals->reason>=0)throw Failure{stream->signals->reason==1?10:6};
        require(stream->pendingFd<0,5);
        stream->pendingFd=fcntl(fd,F_DUPFD_CLOEXEC,0);require(stream->pendingFd>=0);
        stream->signals->changed.notify_all();reply(out);return;
    }
    require(s.active && s.manager,1);
    if(op==TORCH) {
        require(stream && stream->endpoint==ep && stream->signals->reason<0,1);
        require(!a[0] || stream->flash,3);
        if(!stream->flash){reply(out);return;}
        uint8_t mode=a[0]?ACAMERA_FLASH_MODE_TORCH:ACAMERA_FLASH_MODE_OFF;
        std::lock_guard<std::mutex> lock(stream->signals->mutex);
        require(stream->signals->session && stream->signals->reason<0,1);
        check(ACaptureRequest_setEntry_u8(stream->request,ACAMERA_FLASH_MODE,1,&mode));
        int sequence;
        camera_status_t status=ACameraCaptureSession_setRepeatingRequest(
            stream->signals->session,nullptr,1,&stream->request,&sequence);
        if(status!=ACAMERA_OK) {
            ACaptureRequest_setEntry_u8(stream->request,ACAMERA_FLASH_MODE,1,&stream->flashMode);
            check(status);
        }
        stream->flashMode=mode;reply(out);return;
    }
    if(op==SNAPSHOT) {
        require(ep>0 && s.endpoints.size()<16,5);
        ACameraIdList *list=nullptr;check(ACameraManager_getCameraIdList(s.manager,&list));
        std::vector<std::string> ids;for(int i=0;i<list->numCameras;i++)ids.emplace_back(list->cameraIds[i]);
        ACameraManager_deleteCameraIdList(list);s.endpoints.emplace(ep,std::move(ids));reply(out);return;
    }
    auto endpoint=s.endpoints.find(ep);require(endpoint!=s.endpoints.end(),1);
    if(op==COUNT) {reply(out,{(int32_t)endpoint->second.size()});return;}
    require(a[0]>=0 && (size_t)a[0]<endpoint->second.size(),2);
    const std::string &id=endpoint->second[a[0]];auto m=metadata(s,id);
    if(op==INFO) {
        auto maximum=maxOutput(m.get());
        reply(out,{property(m.get(),ACAMERA_LENS_FACING,true),property(m.get(),ACAMERA_SENSOR_ORIENTATION,false),
            property(m.get(),ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL,true),property(m.get(),ACAMERA_FLASH_INFO_AVAILABLE,true),maximum[0],maximum[1]},id);return;
    }
    auto options=specs(m.get());
    if(op==SPECS) {
        require(a[1]>=0);std::vector<int32_t> values;
        for(size_t i=(size_t)a[1];i<options.size() && values.size()<4000;i++)
            values.insert(values.end(),options[i].begin(),options[i].end());
        reply(out,values);return;
    }
    require(op==OPEN);Spec wanted{a[1],a[2],a[3],a[4],a[5]};
    require(std::find(options.begin(),options.end(),wanted)!=options.end(),3);
    require(token>0 && !stream && s.streams.size()<16,5);
    std::vector<Stream*> group;
    for(auto &v:s.streams) {
        auto *existing=v.second.get();
        if(existing->signals->reason<0)group.push_back(existing);
        else if(existing->device)existing->stop(2);
    }
    if(!group.empty())require(concurrent(in.env,owner,group,id),5);
    auto created=std::make_unique<Stream>(ep,token);auto *p=created.get();
    p->cameraId=id;p->fps[0]=a[4];p->fps[1]=a[5];
    p->flash=property(m.get(),ACAMERA_FLASH_INFO_AVAILABLE,true)==1;
    p->format=a[1];p->width=a[2];p->height=a[3];
    p->resultFd=fcntl(fd,F_DUPFD_CLOEXEC,0);require(p->resultFd>=0);
    awl_camera_add(s.manager,std::move(group),p);
    s.streams.emplace(token,std::move(created));reply(out);LOG("stream %d camera=%s %dx%d created",token,id.c_str(),a[2],a[3]);
}
}
extern "C" JNIEXPORT jlong JNICALL Java_com_anlandnext_awl_AwlCamera_create(JNIEnv*,jclass) {
    auto s=std::make_shared<Service>();std::lock_guard<std::mutex> lk(registryMutex);
    jlong h=nextHandle++;services.emplace(h,std::move(s));return h;
}
extern "C" JNIEXPORT void JNICALL Java_com_anlandnext_awl_AwlCamera_setActive(JNIEnv*,jclass,jlong h,jboolean active) {
    auto s=lookup(h);if(!s)return;std::lock_guard<std::mutex> lk(s->mutex);
    if(active && !s->ownerGone)s->active=true;else s->stopAll();
}
extern "C" JNIEXPORT void JNICALL Java_com_anlandnext_awl_AwlCamera_ownerGone(JNIEnv*,jclass,jlong h) {
    auto s=lookup(h);if(!s)return;std::lock_guard<std::mutex> lk(s->mutex);
    s->stopAll();s->ownerGone=true;s->endpoints.clear();
    collectService(h,*s);
}
extern "C" JNIEXPORT void JNICALL Java_com_anlandnext_awl_AwlCamera_transact(JNIEnv *env,jobject owner,jlong h,jobject data,jobject replyObj,jint fd) {
    Parcel in(env,data),out(env,replyObj);
    auto s=lookup(h);
    if(s) {
        std::lock_guard<std::mutex> lk(s->mutex);
        try{dispatch(*s,in,out,fd,owner);}catch(Failure f){if(env->ExceptionCheck())env->ExceptionClear();out.rewind();out.writeInt(f.status);LOG("request failed status=%d",f.status);}
        catch(...){if(env->ExceptionCheck())env->ExceptionClear();out.rewind();out.writeInt(6);}
        collectService(h,*s);
    }else out.writeInt(1);
}

extern "C" JNIEXPORT void JNICALL Java_com_anlandnext_awl_AwlCamera_peerGone(JNIEnv*,jclass) {
    std::map<jlong,std::shared_ptr<Service>> abandoned;
    { std::lock_guard<std::mutex> lk(registryMutex); abandoned.swap(services); }
    for(auto &v:abandoned) {
        auto &s=*v.second; std::lock_guard<std::mutex> lk(s.mutex);
        s.stopAll(); s.ownerGone=true; s.endpoints.clear(); s.streams.clear();
    }
}
