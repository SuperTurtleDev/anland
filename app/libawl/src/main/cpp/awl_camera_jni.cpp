/* Activity-side NDK Camera2. Acquired AImages stay leased until the app
 * returns them. Consumer synchronization belongs entirely to the app. */
#include <jni.h>
#include <android/hardware_buffer_jni.h>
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

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "AwlCamera", __VA_ARGS__)
namespace {
constexpr int SNAPSHOT=1, COUNT=2, INFO=3, SPECS=4, OPEN=5, START=6, STOP=7,
              NEXT=8, CLOSE=9, RETURN=10, RELEASE=11;
struct Signals {
    std::atomic<int> refs{1}, reason{-1};
    std::mutex mutex;
    ACameraCaptureSession *session=nullptr;
    void ref() { ++refs; }
    void unref() { if (--refs == 0) delete this; }
    void end(int why) { int expected=-1; reason.compare_exchange_strong(expected,why); }
};
void disconnected(void *p, ACameraDevice*) { static_cast<Signals*>(p)->end(2); }
void error(void *p, ACameraDevice*, int code) { static_cast<Signals*>(p)->end(code == ERROR_CAMERA_DISABLED ? 4 : 3); }
void sessionClosed(void *p, ACameraCaptureSession*) {
    auto *s=static_cast<Signals*>(p);
    { std::lock_guard<std::mutex> lk(s->mutex); s->session=nullptr; s->end(3); }
    s->unref();
}
void sessionState(void*, ACameraCaptureSession*) {}
struct Stream {
    int endpoint, token;
    bool started=false, retired=false;
    Signals *signals=new Signals;
    ACameraDevice *device=nullptr;
    AImageReader *reader=nullptr;
    ACaptureRequest *request=nullptr;
    ACameraOutputTarget *target=nullptr;
    ACaptureSessionOutput *output=nullptr;
    ACaptureSessionOutputContainer *outputs=nullptr;
    std::map<int,AImage*> images;
    int nextFrame=1;
    Stream(int e,int t):endpoint(e),token(t){}
    void stop(int reason) {
        signals->end(reason);
        ACameraCaptureSession *session;
        {
            std::lock_guard<std::mutex> lk(signals->mutex);
            session=signals->session; signals->session=nullptr;
        }
        if (session) ACameraCaptureSession_close(session);
        if (device) { ACameraDevice_close(device); device=nullptr; }
    }
    ~Stream() {
        stop(0);
        for (auto &v:images) AImage_delete(v.second);
        if (request) ACaptureRequest_free(request);
        if (target) ACameraOutputTarget_free(target);
        if (output) ACaptureSessionOutput_free(output);
        if (outputs) ACaptureSessionOutputContainer_free(outputs);
        if (reader) AImageReader_delete(reader);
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
            if(i->second->retired && i->second->images.empty()) i=streams.erase(i); else ++i;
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
struct Failure { int status; };
void require(bool value,int status=6) { if(!value) throw Failure{status}; }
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
    if(ACameraMetadata_getConstEntry(m,tag,&e)!=ACAMERA_OK || !e.count) return 0;
    return byte?e.data.u8[0]:e.data.i32[0];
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
        if(f!=AIMAGE_FORMAT_PRIVATE || cfg.data.i32[i+3]!=0) continue;
        int64_t minimum=0;
        for(uint32_t j=0;j+3<duration.count;j+=4)
            if(duration.data.i64[j]==f && duration.data.i64[j+1]==w && duration.data.i64[j+2]==h)
                minimum=duration.data.i64[j+3];
        for(uint32_t j=0;j+1<fps.count;j+=2) {
            int low=fps.data.i32[j],high=fps.data.i32[j+1];
            if(low<=0 || high<low || (minimum>0 && minimum*high>1000000000LL+high)) continue;
            Spec item{f,w,h,low,high};
            if(std::find(out.begin(),out.end(),item)==out.end() && out.size()<800) out.push_back(item);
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
void dispatch(JNIEnv *env,Service &s,Parcel &in,Parcel &out,jobject javaOut) {
    int32_t fields[9];for(auto &v:fields) v=in.readInt();
    int op=fields[0],ep=fields[1],token=fields[2];int32_t *a=fields+3;
    auto it=s.streams.find(token);Stream *stream=it==s.streams.end()?nullptr:it->second.get();
    if(op==RETURN) {
        if(stream) {
            auto img=stream->images.find(a[0]);
            if(img!=stream->images.end()) { AImage_delete(img->second);stream->images.erase(img); }
        }
        s.collect();reply(out);return;
    }
    if(op==CLOSE || op==RELEASE) {
        for(auto &v:s.streams) if((op==CLOSE && v.first==token)||(op==RELEASE && v.second->endpoint==ep)) {
            v.second->stop(op==CLOSE?0:1);v.second->retired=true;
        }
        if(op==RELEASE)s.endpoints.erase(ep);
        s.collect();reply(out);return;
    }
    if(op==NEXT && stream) {
        if(stream->signals->reason>=0) { stream->stop(stream->signals->reason);reply(out,{stream->signals->reason.load()});return; }
        if(!stream->started || stream->images.size()>=4) {reply(out);return;}
        AImage *img=nullptr;media_status_t st=AImageReader_acquireNextImage(stream->reader,&img);
        if(st==AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE || st==AMEDIA_IMGREADER_MAX_IMAGES_ACQUIRED) {reply(out);return;}
        if(st!=AMEDIA_OK) {stream->stop(5);reply(out,{5});return;}
        AHardwareBuffer *buffer=nullptr;int64_t stamp=0;
        if(AImage_getHardwareBuffer(img,&buffer)!=AMEDIA_OK || !buffer || AImage_getTimestamp(img,&stamp)!=AMEDIA_OK) {
            AImage_delete(img);stream->stop(5);reply(out,{5});return;
        }
        if(stream->nextFrame==INT32_MAX) {AImage_delete(img);stream->stop(5);reply(out,{5});return;}
        int frame=stream->nextFrame++;stream->images.emplace(frame,img);
        reply(out,{frame,(int32_t)((uint64_t)stamp>>32),(int32_t)stamp});
        jobject hb=AHardwareBuffer_toHardwareBuffer(env,buffer);
        if(!hb) {AImage_delete(img);stream->images.erase(frame);stream->stop(5);throw Failure{6};}
        jclass cls=env->GetObjectClass(hb);
        env->CallVoidMethod(hb,env->GetMethodID(cls,"writeToParcel","(Landroid/os/Parcel;I)V"),javaOut,0);
        bool parcelFailed=env->ExceptionCheck();
        if(parcelFailed)env->ExceptionClear();
        env->CallVoidMethod(hb,env->GetMethodID(cls,"close","()V"));
        env->DeleteLocalRef(cls);env->DeleteLocalRef(hb);
        if(parcelFailed || env->ExceptionCheck()) {AImage_delete(img);stream->images.erase(frame);stream->stop(5);throw Failure{6};}
        return;
    }
    require(s.active && s.manager,1);
    if(op==SNAPSHOT) {
        require(ep>0 && s.endpoints.size()<16,5);
        ACameraIdList *list=nullptr;check(ACameraManager_getCameraIdList(s.manager,&list));
        std::vector<std::string> ids;for(int i=0;i<list->numCameras;i++)ids.emplace_back(list->cameraIds[i]);
        ACameraManager_deleteCameraIdList(list);s.endpoints.emplace(ep,std::move(ids));reply(out);return;
    }
    auto endpoint=s.endpoints.find(ep);require(endpoint!=s.endpoints.end(),1);
    if(op==COUNT) {reply(out,{(int32_t)endpoint->second.size()});return;}
    if(op==START || op==STOP) {
        require(stream && stream->endpoint==ep,1);
        if(op==STOP) stream->stop(0);
        else if(!stream->started && stream->signals->reason<0) {
            std::lock_guard<std::mutex> lk(stream->signals->mutex);
            int sequence;
            if(!stream->signals->session || ACameraCaptureSession_setRepeatingRequest(
                    stream->signals->session,nullptr,1,&stream->request,&sequence)!=ACAMERA_OK) stream->signals->end(3);
            else {stream->started=true;LOG("stream %d started",token);}
        }
        reply(out);return;
    }
    require(a[0]>=0 && (size_t)a[0]<endpoint->second.size(),2);
    const std::string &id=endpoint->second[a[0]];auto m=metadata(s,id);
    if(op==INFO) {
        reply(out,{property(m.get(),ACAMERA_LENS_FACING,true),property(m.get(),ACAMERA_SENSOR_ORIENTATION,false),
            property(m.get(),ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL,true),property(m.get(),ACAMERA_FLASH_INFO_AVAILABLE,true)},id);return;
    }
    auto options=specs(m.get());
    if(op==SPECS) {std::vector<int32_t> values;for(auto spec:options)values.insert(values.end(),spec.begin(),spec.end());reply(out,values);return;}
    require(op==OPEN);Spec wanted{a[1],a[2],a[3],a[4],a[5]};
    require(std::find(options.begin(),options.end(),wanted)!=options.end(),3);
    for(auto &v:s.streams) require(v.second->signals->reason>=0,5); // one active device per Activity
    require(token>0 && s.streams.size()<16,5);
    auto created=std::make_unique<Stream>(ep,token);auto *p=created.get();
    ACameraDevice_stateCallbacks devCallbacks{p->signals,disconnected,error};
    check(ACameraManager_openCamera(s.manager,id.c_str(),&devCallbacks,&p->device));
    require(AImageReader_newWithUsage(a[2],a[3],a[1],AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE,4,&p->reader)==AMEDIA_OK);
    ANativeWindow *window=nullptr;require(AImageReader_getWindow(p->reader,&window)==AMEDIA_OK);
    check(ACaptureSessionOutputContainer_create(&p->outputs));
    check(ACaptureSessionOutput_create(window,&p->output));
    check(ACaptureSessionOutputContainer_add(p->outputs,p->output));
    check(ACameraDevice_createCaptureRequest(p->device,TEMPLATE_PREVIEW,&p->request));
    check(ACameraOutputTarget_create(window,&p->target));check(ACaptureRequest_addTarget(p->request,p->target));
    int32_t fps[2]={a[4],a[5]};check(ACaptureRequest_setEntry_i32(p->request,ACAMERA_CONTROL_AE_TARGET_FPS_RANGE,2,fps));
    ACameraCaptureSession_stateCallbacks callbacks{p->signals,sessionClosed,sessionState,sessionState};
    p->signals->ref();
    camera_status_t st;
    { std::lock_guard<std::mutex> lk(p->signals->mutex);
      st=ACameraDevice_createCaptureSession(p->device,p->outputs,&callbacks,&p->signals->session); }
    if(st!=ACAMERA_OK){p->signals->unref();check(st);}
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
    for(auto &v:s->streams)v.second->retired=true;
    collectService(h,*s);
}
extern "C" JNIEXPORT void JNICALL Java_com_anlandnext_awl_AwlCamera_transact(JNIEnv *env,jclass,jlong h,jobject data,jobject replyObj) {
    Parcel in(env,data),out(env,replyObj);
    auto s=lookup(h);
    if(s) {
        std::lock_guard<std::mutex> lk(s->mutex);
        try{dispatch(env,*s,in,out,replyObj);}catch(Failure f){if(env->ExceptionCheck())env->ExceptionClear();out.rewind();out.writeInt(f.status);LOG("request failed status=%d",f.status);}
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
