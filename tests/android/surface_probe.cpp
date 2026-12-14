#include "awl_surface_reader.hpp"
#include <android/binder_parcel_jni.h>
#include <cstdio>
#include <thread>

static AwlSurfaceReader compat;

// Bridge.run() initializes its actual JNI bindings, but the test starts no daemon.
int awl_run_bridge(AwlSurfaceReader reader) {
    compat = reader;
    return reader ? 0 : 1;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_anlandnext_bridge_SurfaceProbe_hasNativeReader(JNIEnv*, jclass) {
    return awl_native_reader() != nullptr;
}

static void fail(JNIEnv* env, const char* message) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/AssertionError"), message);
}

extern "C" JNIEXPORT void JNICALL
Java_com_anlandnext_bridge_SurfaceProbe_decode(JNIEnv* env, jclass, jobject parcel,
        jboolean use_native, jboolean worker, jint width, jint height, jint expected_end) {
    JavaVM* vm = nullptr;
    AwlSurfaceReader reader = use_native ? awl_native_reader() : compat;
    if (!reader || env->GetJavaVM(&vm) != JNI_OK) return fail(env, "reader not initialized");
    AParcel* source = AParcel_fromJavaParcel(env, parcel);
    if (!source) return fail(env, "AParcel_fromJavaParcel failed");
    ANativeWindow* window = nullptr;
    binder_status_t status = STATUS_FAILED_TRANSACTION;
    bool detached = true;
    if (worker) {
        // Only the NDK wrapper crosses the thread boundary. Java keeps the parcel
        // alive and does not access it until this synchronous call returns.
        std::thread thread([&] {
            status = reader(source, &window);
            void* current = nullptr;
            detached = vm->GetEnv(&current, JNI_VERSION_1_6) == JNI_EDETACHED;
        });
        thread.join();
    } else {
        status = reader(source, &window);
    }
    int end = AParcel_getDataPosition(source);
    AParcel_delete(source);
    int w = -1, h = -1;
    bool acquired = window != nullptr;
    if (acquired) {
        w = ANativeWindow_getWidth(window);
        h = ANativeWindow_getHeight(window);
        ANativeWindow_release(window);
    }
    if (!detached) return fail(env, "native worker still attached");
    if (expected_end < 0) {
        if (status == STATUS_OK || acquired) fail(env, "accepted malformed Surface");
        return;
    }
    if (status != STATUS_OK || !acquired || end != expected_end || w != width || h != height) {
        char msg[192];
        std::snprintf(msg, sizeof(msg), "status=%d size=%dx%d expected=%dx%d position=%d expected=%d",
                int(status), w, h, int(width), int(height), end, int(expected_end));
        fail(env, msg);
    }
}
