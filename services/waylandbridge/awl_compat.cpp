#include "awl_surface_reader.hpp"
#include <android/binder_parcel_jni.h>
#include <android/native_window_jni.h>
#define AWL_TAG "anland-compat"
#include "awl_log.h"

namespace {
JavaVM* vm;
jclass bridge;
jmethodID readSurface;

binder_status_t read_compat(const AParcel* source, ANativeWindow** result) {
    *result = nullptr;
    JNIEnv* env = nullptr;
    jint state = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    bool attach = state == JNI_EDETACHED;
    if (attach) state = vm->AttachCurrentThread(&env, nullptr);
    if (state != JNI_OK) return STATUS_FAILED_TRANSACTION;
    jlong ptr = env->CallStaticLongMethod(bridge, readSurface, reinterpret_cast<jlong>(source));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGE("Could not decode Surface parcel");
    } else *result = reinterpret_cast<ANativeWindow*>(ptr);
    if (attach) vm->DetachCurrentThread();
    return *result ? STATUS_OK : STATUS_BAD_VALUE;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_anlandnext_bridge_Bridge_copyRemaining(JNIEnv* env, jclass, jlong ptr, jobject parcel) {
    auto* source = reinterpret_cast<const AParcel*>(ptr);
    int32_t pos = AParcel_getDataPosition(source), size = AParcel_getDataSize(source);
    if (pos < 0 || pos >= size) return false;
    auto* copy = AParcel_fromJavaParcel(env, parcel);
    if (!copy) return false;
    auto status = AParcel_appendFrom(source, copy, pos, size - pos);
    AParcel_delete(copy);
    return status == STATUS_OK;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_anlandnext_bridge_Bridge_acquire(JNIEnv* env, jclass, jlong ptr, jobject surface, jint consumed) {
    auto* source = reinterpret_cast<const AParcel*>(ptr);
    int32_t pos = AParcel_getDataPosition(source), size = AParcel_getDataSize(source);
    if (pos < 0 || size < pos || consumed <= 0 || consumed > size - pos) return 0;
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (!window) return 0;
    if (AParcel_setDataPosition(source, pos + consumed) != STATUS_OK) {
        ANativeWindow_release(window);
        return 0;
    }
    return reinterpret_cast<jlong>(window);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_anlandnext_bridge_Bridge_run(JNIEnv* env, jclass clazz) {
    if (env->GetJavaVM(&vm) != JNI_OK) return 1;
    bridge = reinterpret_cast<jclass>(env->NewGlobalRef(clazz));
    if (!bridge) return 1;
    readSurface = env->GetStaticMethodID(bridge, "read", "(J)J");
    if (!readSurface) return 1;
    return awl_run_bridge(read_compat);
}
