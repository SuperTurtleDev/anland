#pragma once
/* Android nativebase / system/window.h ABI. Used only for producer connection
 * and native buffer description; all storage export uses mapper metadata. */
#include <android/native_window.h>
#include "mapper/cutils/native_handle.h"
typedef struct android_native_base_t {
    int magic;
    int version;
    void *reserved[4];
    void (*incRef)(struct android_native_base_t *base);
    void (*decRef)(struct android_native_base_t *base);
} android_native_base_t;

typedef struct ANativeWindowBuffer {
    android_native_base_t common;
    int width;
    int height;
    int stride;
    int format;
    int usage_deprecated;
    uintptr_t layerCount;
    void *reserved[1];
    const native_handle_t *handle;
    uint64_t usage;
    void *reserved_proc[8 - (sizeof(uint64_t) / sizeof(void *))];
} ANativeWindowBuffer;

/* perform() ops / API ids (AOSP system/window.h) */
enum {
    ANW_WINDOW_MAGIC   = 0x5f776e64, /* ANDROID_NATIVE_MAKE_MAGIC('_','w','n','d') */
    ANW_API_CONNECT    = 13,
    ANW_API_DISCONNECT = 14,
    ANW_API_CPU        = 2,
};

/* Full ANativeWindow op table. The NDK type is opaque, but dequeueBuffer needs
 * the window connected to an API first (perform(API_CONNECT)) -- ANativeWindow_lock
 * used to do this internally. perform() has no exported C wrapper, so reach it
 * through the struct. Layout must match the platform ABI exactly. */
struct anw_window {
    android_native_base_t common;
    const uint32_t flags;
    const int   minSwapInterval;
    const int   maxSwapInterval;
    const float xdpi;
    const float ydpi;
    intptr_t    oem[4];
    int (*setSwapInterval)(struct anw_window *, int);
    int (*dequeueBuffer_DEPRECATED)(struct anw_window *, ANativeWindowBuffer **);
    int (*lockBuffer_DEPRECATED)(struct anw_window *, ANativeWindowBuffer *);
    int (*queueBuffer_DEPRECATED)(struct anw_window *, ANativeWindowBuffer *);
    int (*query)(const struct anw_window *, int, int *);
    int (*perform)(struct anw_window *, int, ...);
    int (*cancelBuffer_DEPRECATED)(struct anw_window *, ANativeWindowBuffer *);
    int (*dequeueBuffer)(struct anw_window *, ANativeWindowBuffer **, int *fenceFd);
    int (*queueBuffer)(struct anw_window *, ANativeWindowBuffer *, int fenceFd);
    int (*cancelBuffer)(struct anw_window *, ANativeWindowBuffer *, int fenceFd);
};
