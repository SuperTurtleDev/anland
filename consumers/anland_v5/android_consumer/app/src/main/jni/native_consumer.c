#define _GNU_SOURCE
#include <android/log.h>
#include <android/data_space.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/stat.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "anw_hidden.h"
#include "anland_hdr.h"
#include "camera_service.h"
#include "display_consumer.h"
#include "native_audio.h"
#include "protocol.h"
#include "socket_utils.h"
#include "tracy_zones.h"

#define TAG "Anland"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define MAX_COLLECT_BUFS 8
#define CONNECT_DISPLAY_REJECTED -2
#define PACING_REPORT_INTERVAL_NS (5ULL * 1000ULL * 1000ULL * 1000ULL)

struct pacing_sample {
    uint64_t total_ns;
    uint64_t worst_ns;
    uint64_t count;
};

struct consumer_pacing {
    uint64_t interval_start_ns;
    uint64_t producer_waits;
    uint64_t surface_queued;
    uint64_t queue_failures;
    struct pacing_sample producer_wait;
    struct pacing_sample completion_to_queue;
    struct pacing_sample acquire_fence_wait;
    struct pacing_sample buffer_reuse;
};

/* Saved JVM reference for event-thread JNI callbacks. Process-global (the JVM is);
 * the per-thread env is attached as needed. Callback targets are per instance. */
static JavaVM *g_jvm = NULL;

/* ANativeWindow hidden-API function pointers: loaded once, read-only afterwards, so
 * safe to share across instances. */
static struct anw_api api;
static int api_status;
static pthread_once_t api_once = PTHREAD_ONCE_INIT;

static void load_window_api(void) { api_status = anw_api_load(&api); }
static void on_fallback(void *userdata);

static void on_exit_fallback(void *userdata);
struct consumer_state {
    bool is_primary;
    bool remote;
    struct consumer_state *direct_parent; /* UI joins this child before destroying the parent */
    jlong direct_epoch;
    uint32_t direct_id, direct_serial;
    bool direct_sent;

    pthread_mutex_t window_lock;
    pthread_mutex_t ctx_lock; /* publication and interrupt, never held over a join */
    /* Serialises the producer input stream; tablet frames hold it across their
     * four records so the FRAME remains an atomic sample commit. */
    pthread_mutex_t input_lock;
    bool input_hdr_enabled; /* connected stream mode, guarded by input_lock */
    ANativeWindow *window;
    display_ctx *ctx;
    /* Both fields are updated under input_lock then ctx_lock. A ctx can reconnect. */
    uint64_t transport_epoch;
    bool transport_active;
    pthread_t render_thread;
    atomic_bool running;
    bool render_joinable;
    int render_stop_fd;

    int buf_count;
    int dmabuf_fds[MAX_COLLECT_BUFS];
    struct buf_info dmabuf_infos[MAX_COLLECT_BUFS];
    ANativeWindowBuffer *buf_anb[MAX_COLLECT_BUFS];
    uint64_t buffer_queued_at_ns[MAX_COLLECT_BUFS];
    struct consumer_pacing pacing;

    int screen_w;
    int screen_h;
    uint32_t pixel_format;
    int buffer_turns;
    bool retained_surface;
    bool active_hdr_enabled; /* render-thread-owned snapshot, never a live toggle */

    // Latest display refresh rate (milli-Hz) reported from Java. Read on
    // (re)connect to seed the producer; updated live by nativeSetRefreshRate.
    atomic_uint refresh_mhz;

    // Event (output) thread
    pthread_t event_thread;
    atomic_bool event_running;
    bool event_thread_joinable;

    /* Connection config, set from Java via nativeConfigure() and read on each
     * (re)connect in do_connect(). Guarded by cfg_lock. Per-instance. */
    pthread_mutex_t cfg_lock;
    char cfg_socket_path[256];
    bool cfg_use_root;
    bool cfg_hdr_enabled;
    bool cfg_hdr10_supported;
    int cfg_hdr_sdr_white_nits;
    int cfg_hdr_content_gain_percent;
    char cfg_helper_path[512];
    char cfg_bridge_path[512];
    int  cfg_custom_width;
    int  cfg_custom_height;
    /* SurfaceHolder dimensions avoid stale ANativeWindow geometry after rotation. */
    int  cfg_screen_width;
    int  cfg_screen_height;
    bool cfg_topapp_enable;
    char cfg_topapp_path[512];
    int cfg_topapp_mode;
    char cfg_topapp_stops[192];
    /* Snapshot used by the helper lifecycle after do_connect() drops cfg_lock. */
    bool topapp_run_enable;
    char topapp_run_path[512];
    int topapp_run_mode;
    char topapp_run_stops[192];

    /* Set before starting the event worker and restored after it is joined. */
    pid_t topapp_root_pid;

    /* Pointer-motion delta tracking (per-instance). */
    bool  motion_has_last;
    float motion_last_x, motion_last_y;

    /* Per-instance Java clipboard callback target. */
    jobject clipboard_obj;

    /* Owning MainActivity: on_fallback() calls its onFallback() when the display lib
     * drops the connection, so Java can probe the daemon socket and close the window
     * if the daemon is gone (per-instance global ref). */
    jobject activity_obj;

    /* Per-instance audio bridge (own AAudio streams, own producer). */
    audio_bridge *audio;

    /* Per-instance camera service registration; userdata points back at this state
     * so the camera layer can tell instances apart (see camera_service.c). */
    struct service_info camera_svc;
};

static void topapp_handle_scheduling_event(struct consumer_state *s,
                                           const struct OutputEvent *event);

static bool clear_jni_exception(JNIEnv *env)
{
    if (!(*env)->ExceptionCheck(env))
        return false;
    (*env)->ExceptionDescribe(env);
    (*env)->ExceptionClear(env);
    return true;
}

static jmethodID callback_method(JNIEnv *env, jobject target, const char *name,
                                 const char *signature)
{
    if (!target)
        return NULL;
    jclass cls = (*env)->GetObjectClass(env, target);
    jmethodID method = cls ? (*env)->GetMethodID(env, cls, name, signature) : NULL;
    if (cls)
        (*env)->DeleteLocalRef(env, cls);
    return clear_jni_exception(env) ? NULL : method;
}

static void call_display_error(JNIEnv *env, jobject activity, int error)
{
    jmethodID method = callback_method(env, activity, "onDisplayError", "(I)V");
    if (method) {
        (*env)->CallVoidMethod(env, activity, method, (jint)error);
        clear_jni_exception(env);
    }
}

static void set_clip_transport(JNIEnv *env, jobject clipboard, jlong epoch)
{
    jmethodID method = callback_method(env, clipboard, "nativeClipTransport", "(J)V");
    if (method) {
        (*env)->CallVoidMethod(env, clipboard, method, epoch);
        clear_jni_exception(env);
    }
}

static int reject_display(struct consumer_state *s, int error)
{
    if (error == 3)
        LOGE("Could not apply projection buffer rotation");
    else
        LOGE("HDR connection rejected (error=%d)", error);
    JNIEnv *env = NULL;
    if (!s->direct_parent && s->running && g_jvm &&
            (*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == 0) {
        call_display_error(env, s->activity_obj, error);
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
    return CONNECT_DISPLAY_REJECTED;
}

static int send_input_event(struct consumer_state *s, const struct InputEvent *event)
{
    pthread_mutex_lock(&s->input_lock);
    int rc = s->ctx ? push_input_event(s->ctx, event) : 0;
    pthread_mutex_unlock(&s->input_lock);
    return rc;
}

static int send_input_payload(struct consumer_state *s, const struct InputEvent *event,
                              void *payload, size_t size)
{
    pthread_mutex_lock(&s->input_lock);
    int rc = s->ctx ? push_input_event_with_length(s->ctx, event, payload, size) : 0;
    pthread_mutex_unlock(&s->input_lock);
    return rc;
}

/* Caller holds input_lock. Read the latest preference only after acquiring that
 * lock: reconnect and live updates cannot send an older saved value last. No
 * path holds cfg_lock while acquiring input_lock. */
static void send_hdr_sdr_white_locked(struct consumer_state *s)
{
    if (!s->ctx || !s->input_hdr_enabled)
        return;
    pthread_mutex_lock(&s->cfg_lock);
    int nits = s->cfg_hdr_sdr_white_nits;
    pthread_mutex_unlock(&s->cfg_lock);
    struct InputEvent event = {
        .type = INPUT_TYPE_ACTION,
        .input_action = {
            .action = ANLAND_HDR_ACTION_SDR_WHITE,
            .value = nits,
        },
    };
    if (push_input_event(s->ctx, &event) < 0)
        LOGE("could not send HDR SDR reference white: %d nit", nits);
}

static void send_hdr_content_gain_locked(struct consumer_state *s)
{
    if (!s->ctx || !s->input_hdr_enabled)
        return;
    pthread_mutex_lock(&s->cfg_lock);
    int percent = s->cfg_hdr_content_gain_percent;
    pthread_mutex_unlock(&s->cfg_lock);
    struct InputEvent event = {
        .type = INPUT_TYPE_ACTION,
        .input_action = {
            .action = ANLAND_HDR_ACTION_CONTENT_GAIN,
            .value = percent,
        },
    };
    if (push_input_event(s->ctx, &event) < 0)
        LOGE("could not send HDR content gain: %d percent", percent);
}

static void send_hdr_controls_locked(struct consumer_state *s)
{
    send_hdr_sdr_white_locked(s);
    send_hdr_content_gain_locked(s);
}

static uint64_t monotonic_now_ns(void)
{
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0)
        return 0;
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void pacing_add(struct pacing_sample *sample, uint64_t duration_ns)
{
    sample->total_ns += duration_ns;
    if (duration_ns > sample->worst_ns)
        sample->worst_ns = duration_ns;
    sample->count++;
}

static uint64_t pacing_mean_us(const struct pacing_sample *sample)
{
    return sample->count ? sample->total_ns / sample->count / 1000ULL : 0;
}

static void pacing_reset(struct consumer_state *s)
{
    memset(&s->pacing, 0, sizeof(s->pacing));
    memset(s->buffer_queued_at_ns, 0, sizeof(s->buffer_queued_at_ns));
}

static void pacing_report_if_due(struct consumer_state *s, uint64_t now_ns)
{
    if (!s->pacing.interval_start_ns || now_ns < s->pacing.interval_start_ns ||
        now_ns - s->pacing.interval_start_ns < PACING_REPORT_INTERVAL_NS)
        return;

    const uint64_t elapsed_ns = now_ns - s->pacing.interval_start_ns;
    const uint64_t queue_fps = elapsed_ns
        ? s->pacing.surface_queued * 1000000000ULL / elapsed_ns : 0;
    LOGI("pacing queue_fps=%llu queued=%llu queue_fail=%llu producer_wait=%llu "
         "producer_wait_us(avg/max)=%llu/%llu(n=%llu) "
         "completion_to_queue_us(avg/max)=%llu/%llu(n=%llu) "
         "acquire_fence_us(avg/max)=%llu/%llu(n=%llu) "
         "buffer_reuse_us(avg/max)=%llu/%llu(n=%llu)",
         (unsigned long long)queue_fps,
         (unsigned long long)s->pacing.surface_queued,
         (unsigned long long)s->pacing.queue_failures,
         (unsigned long long)s->pacing.producer_waits,
         (unsigned long long)pacing_mean_us(&s->pacing.producer_wait),
         (unsigned long long)(s->pacing.producer_wait.worst_ns / 1000ULL),
         (unsigned long long)s->pacing.producer_wait.count,
         (unsigned long long)pacing_mean_us(&s->pacing.completion_to_queue),
         (unsigned long long)(s->pacing.completion_to_queue.worst_ns / 1000ULL),
         (unsigned long long)s->pacing.completion_to_queue.count,
         (unsigned long long)pacing_mean_us(&s->pacing.acquire_fence_wait),
         (unsigned long long)(s->pacing.acquire_fence_wait.worst_ns / 1000ULL),
         (unsigned long long)s->pacing.acquire_fence_wait.count,
         (unsigned long long)pacing_mean_us(&s->pacing.buffer_reuse),
         (unsigned long long)(s->pacing.buffer_reuse.worst_ns / 1000ULL),
         (unsigned long long)s->pacing.buffer_reuse.count);
    memset(&s->pacing, 0, sizeof(s->pacing));
    s->pacing.interval_start_ns = now_ns;
}

/* Disconnect is allowed to wake a blocked dequeue. Hold a buffer reference
 * across processing and serialize submission with that disconnect. */
static int dequeue_surface_buffer(struct consumer_state *s, ANativeWindowBuffer **buffer,
                                  int *fence)
{
    int result = s->running ? api.dequeueBuffer(s->window, buffer, fence) : -ECANCELED;
    pthread_mutex_lock(&s->window_lock);
    if (result == 0 && *buffer && s->running) {
        (*buffer)->common.incRef(&(*buffer)->common);
    } else {
        if (*fence >= 0)
            close(*fence);
        *fence = -1;
        *buffer = NULL;
        if (result == 0)
            result = -ECANCELED;
    }
    pthread_mutex_unlock(&s->window_lock);
    return result;
}

static int submit_surface_buffer(struct consumer_state *s, ANativeWindowBuffer *buffer,
                                 int fence, bool queue)
{
    pthread_mutex_lock(&s->window_lock);
    int result = -ECANCELED;
    if (s->running)
        result = queue ? api.queueBuffer(s->window, buffer, fence)
                       : api.cancelBuffer(s->window, buffer, fence);
    else if (fence >= 0)
        close(fence);
    pthread_mutex_unlock(&s->window_lock);
    buffer->common.decRef(&buffer->common);
    return result;
}

/* Return false on stop, timeout, or an invalid fence. A negative fd is a
 * cancellable delay used while reconnecting. */
static bool wait_for_render_fd(struct consumer_state *s, int fd, int timeout_ms)
{
    struct pollfd fds[] = {
        { .fd = fd, .events = POLLIN },
        { .fd = s->render_stop_fd, .events = POLLIN },
    };
    const uint64_t deadline = monotonic_now_ns() + (uint64_t)timeout_ms * 1000000;
    int result;
    do {
        uint64_t now = monotonic_now_ns();
        int remaining = now < deadline ? (int)((deadline - now + 999999) / 1000000) : 0;
        result = poll(fds, 2, remaining);
    } while (result < 0 && errno == EINTR && monotonic_now_ns() < deadline);
    return result > 0 && !fds[1].revents && (fds[0].revents & POLLIN);
}

static int queue_surface_buffer(struct consumer_state *s,
                                ANativeWindowBuffer *buffer, int fence_fd,
                                int buffer_index, uint64_t completion_ns)
{
    const int rc = submit_surface_buffer(s, buffer, fence_fd, true);
    const uint64_t queued_ns = monotonic_now_ns();
    if (buffer_index >= 0 && buffer_index < s->buf_count)
        s->buffer_queued_at_ns[buffer_index] = rc == 0 ? queued_ns : 0;
    if (rc == 0)
        s->pacing.surface_queued++;
    else
        s->pacing.queue_failures++;
    if (completion_ns && queued_ns >= completion_ns)
        pacing_add(&s->pacing.completion_to_queue, queued_ns - completion_ns);
    pacing_report_if_due(s, queued_ns);
    return rc;
}

static int collect_dmabufs(struct consumer_state *s)
{
    int target = s->buf_count;
    int found = 0;

    LOGI("collecting %d dma-bufs via dequeue/queue", target);

    for (int attempt = 0; s->running && attempt < target * 4 && found < target; attempt++) {
        ANativeWindowBuffer *anb = NULL;
        int fence = -1;
        if (dequeue_surface_buffer(s, &anb, &fence) < 0)
            break;

        if (!anb->handle || anb->handle->numFds < 1) {
            LOGE("dequeued buffer has no dma-buf handle on attempt %d", attempt);
            submit_surface_buffer(s, anb, fence, false);
            continue;
        }
        if ((uint32_t)anb->format != s->pixel_format || anb->stride <= 0) {
            LOGE("buffer format/stride mismatch: requested=%u actual=%d stride=%d",
                 s->pixel_format, anb->format, anb->stride);
            submit_surface_buffer(s, anb, fence, false);
            break;
        }

        bool seen = false;
        for (int i = 0; i < found; i++)
            seen |= s->buf_anb[i] == anb;

        // Read the handle and geometry while the dequeued buffer is still held.
        int dmabuf = seen ? -1 : fcntl(anb->handle->data[0], F_DUPFD_CLOEXEC, 0);
        struct buf_info info = {
            .stride = anb->stride * 4, .width = anb->width, .height = anb->height,
            .format = (uint32_t)anb->format,
        };
        if (submit_surface_buffer(s, anb, fence, true) != 0) {
            if (dmabuf >= 0)
                close(dmabuf);
            break;
        }
        if (dmabuf >= 0) {
            s->buf_anb[found] = anb;
            s->dmabuf_fds[found] = dmabuf;
            s->dmabuf_infos[found] = info;
            found++;
        }
    }

    if (found < target) {
        LOGE("only collected %d/%d", found, target);
        for (int i = 0; i < found; i++) {
            close(s->dmabuf_fds[i]);
            s->dmabuf_fds[i] = -1;
        }
        s->buf_count = 0;
        return -1;
    }

    s->buf_count = found;
    LOGI("collected %d dma-bufs", found);
    return 0;
}

static void cleanup_dmabufs(struct consumer_state *s)
{
    for (int i = 0; i < s->buf_count; i++) {
        if (s->dmabuf_fds[i] >= 0) {
            close(s->dmabuf_fds[i]);
            s->dmabuf_fds[i] = -1;
        }
    }
    s->buf_count = 0;
}

/* Report the current display refresh rate to the producer over the data
 * channel, reusing the InputEvent framing (see INPUT_TYPE_DISPLAY_REFRESH).
 * No-op when disconnected or rate unknown. */
static void send_refresh_rate(struct consumer_state *s)
{
    uint32_t refresh = s->refresh_mhz;
    if (refresh == 0)
        return;
    struct InputEvent ev = {
        .type = INPUT_TYPE_DISPLAY_REFRESH,
        .display = { .refresh_mhz = refresh },
    };
    send_input_event(s, &ev);
}

/*
 * Event thread: listens for output events (clipboard, etc.) from the producer
 * on the data_fd. Runs while s->event_running is true.
 */
static void *event_thread_func(void *arg)
{
    struct consumer_state *s = arg;
    LOGI("event thread started");

    JNIEnv *env = NULL;
    if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != 0) {
        LOGE("event thread: AttachCurrentThread failed");
        return NULL;
    }

    jmethodID set_clip = callback_method(env, s->clipboard_obj, "nativeSetClipboardText", "(J[B)V");
    jmethodID display_capability = callback_method(env, s->activity_obj,
                                                   "nativeExtendedDisplayAvailable", "(JZ)V");
    jmethodID display_request = callback_method(env, s->activity_obj,
                                                "nativeExtendedDisplayRequest", "(JIII)V");
    jmethodID set_var = callback_method(env, s->activity_obj, "nativeSetConsumerVar", "(II)V");
    display_ctx *ctx = s->ctx;
    jlong epoch = (jlong)s->transport_epoch;

    while (s->event_running) {
        struct OutputEvent ev;
        TracyCZoneN(zPoll, "poll_output_event", 1);
        int ret = poll_output_event(ctx, &ev, -1);
        TracyCZoneEnd(zPoll);
        if (ret < 0 || !s->event_running)
            break;
        if (ret == 0)
            continue;

        if (ev.type == OUTPUT_TYPE_RESOURCES_REQUEST) {
            /* Producer is asking for a service's fds (e.g. camera). The display lib
             * matches the type against the registered services and sends the
             * pre-created fds back over SCM_RIGHTS. */
            if (ev.resources_request.type == SERVICE_TYPE_DISPLAY) {
                if (display_request) {
                    (*env)->CallVoidMethod(env, s->activity_obj, display_request, epoch,
                                           (jint)ev.resources_request.args[0],
                                           (jint)ev.resources_request.args[1],
                                           (jint)ev.resources_request.args[2]);
                    clear_jni_exception(env);
                }
            } else {
                handle_resource_request(ctx, &ev);
            }
        } else if (ev.type == OUTPUT_TYPE_CLIPBOARD && ev.clipboard.size > 0) {
            uint32_t size = ev.clipboard.size;
            char *buf = set_clip && size <= INT32_MAX ? malloc(size) : NULL;
            if (!buf) {
                handle_unhandled_event(ctx, &ev);
                continue;
            }

            if (poll_output_event_extend_data(ctx, buf, size, 5000) == 1
                    && s->event_running) {
                jbyteArray bytes = (*env)->NewByteArray(env, (jsize)size);
                if (bytes) {
                    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)size, (jbyte *)buf);
                    if (!clear_jni_exception(env))
                        (*env)->CallVoidMethod(env, s->clipboard_obj, set_clip, epoch, bytes);
                    (*env)->DeleteLocalRef(env, bytes);
                }
            }
            clear_jni_exception(env);
            free(buf);
        } else if (ev.type == OUTPUT_TYPE_SET_CONSUMER_VAR) {
            /* Producer asserts a transient runtime override. CONSUMER_VAR_CAPTURE_MOUSE
             * forces pointer capture on for Wayland pointer lock (games); 0 releases.
             * Forwarded to MainActivity, which marshals to the UI thread. */
            if (ev.set_consumer_var.var == CONSUMER_VAR_EXTENDED_DISPLAY) {
                if (display_capability) {
                    uint32_t capabilities = ev.set_consumer_var.value;
                    (*env)->CallVoidMethod(env, s->activity_obj, display_capability,
                                           capabilities & EXTENDED_DISPLAY_AVAILABLE ? epoch : (jlong)0,
                                           capabilities & EXTENDED_DISPLAY_HDR10 ? JNI_TRUE : JNI_FALSE);
                    clear_jni_exception(env);
                }
            } else if (set_var) {
                (*env)->CallVoidMethod(env, s->activity_obj, set_var,
                                       (jint)ev.set_consumer_var.var, (jint)ev.set_consumer_var.value);
                clear_jni_exception(env);
            }
        } else if (ev.type == OUTPUT_TYPE_SCHEDULING) {
            topapp_handle_scheduling_event(s, &ev);
        } else {
            /* Unknown or zero-length event: drain any trailing data if size > 0 */
            LOGI("event thread: unknown output event type=%u size=%u", ev.type, ev.clipboard.size);
        }
    }

    (*g_jvm)->DetachCurrentThread(g_jvm);
    LOGI("event thread stopped");
    return NULL;
}

static void join_event_thread(struct consumer_state *s)
{
    /* Idempotent. MUST be called only from a non-event thread (render / JNI teardown);
     * never from on_fallback (which may run on the event thread). */
    if (s->event_thread_joinable) {
        pthread_join(s->event_thread, NULL);
        s->event_thread_joinable = false;
    }
}

static void start_event_thread(struct consumer_state *s)
{
    /* event_thread_func() snapshots s->ctx and polls it for the whole session. */
    if (!s->running || !s->ctx)
        return;
    s->event_running = true;
    if (pthread_create(&s->event_thread, NULL, event_thread_func, s) == 0)
        s->event_thread_joinable = true;
    else
        s->event_running = false;
}

static void stop_event_thread(struct consumer_state *s)
{
    s->event_running = false;
    join_event_thread(s);
}

/*
 * Appends `in` to `out` as one shell word, separated from whatever is already
 * there: single-quoted, with embedded quotes escaped as '\''. This is what makes
 * the result safe to hand to `su -c` -- without it, a socket path containing a
 * shell metacharacter is a command run as root, and the socket path comes from
 * the saved preference or from the launch Intent, neither of which is ours.
 *
 * Returns false when the result would not fit. The caller must then refuse
 * rather than run it: a truncated command line is a different command.
 */
static bool append_quoted(char *out, size_t out_size, size_t *used, const char *in)
{
    if (*used > 0) {
        if (*used + 1 >= out_size)
            return false;
        out[(*used)++] = ' ';
    }
    if (*used + 1 >= out_size)
        return false;
    out[(*used)++] = '\'';
    for (const char *p = in; *p != '\0'; p++) {
        if (*p == '\'') {
            if (*used + 4 >= out_size)
                return false;
            memcpy(out + *used, "'\\''", 4);
            *used += 4;
        } else {
            if (*used + 1 >= out_size)
                return false;
            out[(*used)++] = *p;
        }
    }
    if (*used + 2 >= out_size)
        return false;
    out[(*used)++] = '\'';
    out[*used] = '\0';
    return true;
}

struct abandoned_child {
    pid_t pid;
    struct abandoned_child *next;
};

static pthread_mutex_t child_reaper_lock = PTHREAD_MUTEX_INITIALIZER;
static struct abandoned_child *abandoned_children;
static bool child_reaper_running;

static void *reap_abandoned_children(void *unused)
{
    (void)unused;
    for (;;) {
        pthread_mutex_lock(&child_reaper_lock);
        struct abandoned_child **next = &abandoned_children;
        while (*next) {
            struct abandoned_child *child = *next;
            pid_t result = waitpid(child->pid, NULL, WNOHANG);
            if (result == child->pid || (result < 0 && errno == ECHILD)) {
                *next = child->next;
                free(child);
            } else {
                next = &child->next;
            }
        }
        bool pending = abandoned_children != NULL;
        if (!pending)
            child_reaper_running = false;
        pthread_mutex_unlock(&child_reaper_lock);
        if (!pending)
            return NULL;
        sleep(1);
    }
}

static void abandon_child(pid_t pid)
{
    if (kill(pid, SIGKILL) < 0 && errno != ESRCH)
        LOGE("root helper: cannot terminate pid %d: %s", (int)pid, strerror(errno));
    pid_t result = waitpid(pid, NULL, WNOHANG);
    if (result == pid || (result < 0 && errno == ECHILD))
        return;

    struct abandoned_child *child = malloc(sizeof(*child));
    if (!child) {
        LOGE("root helper: cannot track pid %d for reaping", (int)pid);
        return;
    }
    pthread_mutex_lock(&child_reaper_lock);
    *child = (struct abandoned_child){ .pid = pid, .next = abandoned_children };
    abandoned_children = child;
    if (!child_reaper_running) {
        pthread_t reaper;
        if (pthread_create(&reaper, NULL, reap_abandoned_children, NULL) == 0) {
            child_reaper_running = true;
            pthread_detach(reaper);
        } else {
            LOGE("root helper: cannot start child reaper");
        }
    }
    pthread_mutex_unlock(&child_reaper_lock);
}

static bool wait_for_child(pid_t pid, int *status, int stop_fd, int timeout_ms)
{
    uint64_t deadline = monotonic_now_ns() + (uint64_t)timeout_ms * 1000000;
    struct pollfd stop = { .fd = stop_fd, .events = POLLIN };
    for (;;) {
        pid_t result = waitpid(pid, status, WNOHANG);
        if (result == pid)
            return true;
        if (result < 0 && errno != EINTR)
            return false;
        if (monotonic_now_ns() >= deadline || poll(&stop, 1, 10) > 0)
            break;
    }
    // A privileged su may outlive cancellation. Reap it off the stop path.
    abandon_child(pid);
    return false;
}

/*
 * "Connect with root" handshake. The app cannot connect() to a root-owned
 * daemon socket directly, so it listens on a bridge socket, launches the bundled
 * helper through `su -c`, and the helper (as root) connects to the daemon and
 * passes the connected fd back over the bridge. Returns the received fd (caller
 * owns it) or -1 on failure.
 */
static int recv_fd_via_root_helper(struct consumer_state *s, const char *daemon_sock,
                                   const char *helper_path,
                                   const char *bridge_path)
{
    if (helper_path[0] == '\0' || bridge_path[0] == '\0') {
        LOGE("root helper: helper/bridge path not configured");
        return -1;
    }

    unlink(bridge_path);

    int lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (lfd < 0) {
        LOGE("root helper: socket() failed: %s", strerror(errno));
        return -1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, bridge_path, sizeof(addr.sun_path) - 1);

    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        LOGE("root helper: bind(%s) failed: %s", bridge_path, strerror(errno));
        close(lfd);
        return -1;
    }
    /* Root helper runs in a different SELinux/uid context; make the socket file
     * reachable. (Root bypasses DAC, but be permissive anyway.) */
    chmod(bridge_path, 0777);

    if (listen(lfd, 1) < 0) {
        LOGE("root helper: listen() failed: %s", strerror(errno));
        close(lfd);
        unlink(bridge_path);
        return -1;
    }

    /* Build the command su runs: "<helper> <daemon_sock> <bridge_path>", each
     * argument quoted so none of them can be read as shell syntax. */
    char inner[2048];
    size_t used = 0;
    inner[0] = '\0';
    if (!append_quoted(inner, sizeof(inner), &used, helper_path)
            || !append_quoted(inner, sizeof(inner), &used, daemon_sock)
            || !append_quoted(inner, sizeof(inner), &used, bridge_path)) {
        LOGE("root helper: command line too long to quote safely");
        close(lfd);
        unlink(bridge_path);
        return -1;
    }

    pid_t pid = fork();
    if (pid < 0) {
        LOGE("root helper: fork() failed: %s", strerror(errno));
        close(lfd);
        unlink(bridge_path);
        return -1;
    }
    if (pid == 0) {
        execlp("su", "su", "-c", inner, (char *)NULL);
        _exit(127);   /* su not found / exec failed */
    }

    /* A root prompt can take a while. Stop can interrupt either bridge wait. */
    int fd = -1;
    if (wait_for_render_fd(s, lfd, 30000)) {
        int cfd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
        if (cfd >= 0) {
            if (wait_for_render_fd(s, cfd, 1000)) {
                char marker;
                int got;
                recv_fds(cfd, &marker, 1, &fd, 1, &got);
            }
            close(cfd);
        }
    }

    int status = 0;
    wait_for_child(pid, &status, s->render_stop_fd, fd < 0 ? 0 : 500);

    close(lfd);
    unlink(bridge_path);

    if (fd < 0)
        LOGE("root helper: did not receive daemon fd (su status=%d)", status);
    return fd;
}

/*
 * Foreground scheduling ("启用前台调度 (root)"). No resident helper: each
 * transition is one `su -c libsettopapp.so ...` invocation.
 *
 * Mode 1 (focused app): at exit-fallback the consumer asks the helper for the
 * HOST pid of the session anchor (UNIX_DIAG lookup, "noset"); that anchor
 * both pins the producer's PID namespace and its /proc/<pid>/root/proc.
 * Every SCHEDULING report from the producer (producer subtree at init, then
 * the focused client subtree on each activation change) becomes an O(1) "set"
 * call that setns()es into the anchor's PID namespace and writes the
 * container pid straight into the cgroup files. The producer orders the
 * reports self-contained (off before on), so no consumer-side tracking is
 * needed.
 *
 * Mode 2 (whole session): unchanged legacy behaviour -- promote the whole
 * producer tree at exit-fallback.
 *
 * Both modes restore identically on fallback/stop: one "restore" sweep over
 * the whole tree rooted at the scanned session root, which covers every pid
 * either mode boosted.
 */

static bool safe_helper_path(const char *path)
{
    if (!path || path[0] != '/')
        return false;
    for (const unsigned char *p = (const unsigned char *)path; *p; p++) {
        if (!(isalnum(*p) || *p == '/' || *p == '.' || *p == '_'
              || *p == '-' || *p == '+' || *p == '=' || *p == ':'
              || *p == '~')) {
            return false;
        }
    }
    return true;
}

/* Run `su -c "<cmd>"`, capture its first stdout line. Returns the parsed pid
 * (>0), or -1 on any failure (no su, helper missing, no output). Blocks for
 * the duration of the helper; called from the render/event threads where a
 * short stall at a session boundary is acceptable. */
static pid_t run_su_capture_pid(const char *cmd, int stop_fd)
{
    int link[2];
    if (pipe2(link, O_CLOEXEC) < 0) {
        LOGE("settopapp: pipe failed: %s", strerror(errno));
        return -1;
    }

    pid_t pid = fork();
    if (pid < 0) {
        LOGE("settopapp: fork failed: %s", strerror(errno));
        close(link[0]);
        close(link[1]);
        return -1;
    }
    if (pid == 0) {
        /* su prompt/progress output must not pollute the pid line. */
        close(link[0]);
        dup2(link[1], STDOUT_FILENO);
        close(link[1]);
        int devnull = open("/dev/null", O_WRONLY | O_CLOEXEC);
        if (devnull >= 0) {
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        execlp("su", "su", "-c", cmd, (char *)NULL);
        _exit(127);
    }
    close(link[1]);

    struct pollfd fds[] = {
        { .fd = link[0], .events = POLLIN },
        { .fd = stop_fd, .events = POLLIN },
    };
    char line[32];
    ssize_t n = -1;
    /* A signal must not turn a slow root helper into a failed session: retry
     * both calls on EINTR, recomputing the remaining poll timeout. */
    const uint64_t deadline = monotonic_now_ns() + (uint64_t)1000 * 1000000;
    int result;
    do {
        uint64_t now = monotonic_now_ns();
        int remaining = now < deadline ? (int)((deadline - now + 999999) / 1000000) : 0;
        result = poll(fds, 2, remaining);
    } while (result < 0 && errno == EINTR && monotonic_now_ns() < deadline);
    if (result > 0 && !fds[1].revents && (fds[0].revents & POLLIN)) {
        do {
            n = read(link[0], line, sizeof(line) - 1);
        } while (n < 0 && errno == EINTR);
    }
    close(link[0]);
    int status = 0;
    bool exited = wait_for_child(pid, &status, stop_fd, n > 0 ? 500 : 0);
    if (!exited || n <= 0 || !WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        LOGE("settopapp: helper failed (status=%d, read=%zd)", status, n);
        return -1;
    }
    line[n] = '\0';
    int got = atoi(line);
    return got > 0 ? (pid_t)got : -1;
}

/* Run `su -c "<cmd>"` ignoring its output; returns the su exit status, or -1
 * on fork/exec failure. Used for the mode-1 "set" switches, which report
 * success through logcat rather than stdout. */
static int run_su_status(const char *cmd, int stop_fd)
{
    pid_t pid = fork();
    if (pid < 0) {
        LOGE("settopapp: fork failed: %s", strerror(errno));
        return -1;
    }
    if (pid == 0) {
        int devnull = open("/dev/null", O_WRONLY | O_CLOEXEC);
        if (devnull >= 0) {
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        execlp("su", "su", "-c", cmd, (char *)NULL);
        _exit(127);
    }
    int status = 0;
    return wait_for_child(pid, &status, stop_fd, 1000) && WIFEXITED(status)
        ? WEXITSTATUS(status) : -1;
}

/* Record the anchor before changing cgroups so stop can restore it even
 * when promotion gets interrupted. */
static pid_t topapp_discover_root(struct consumer_state *s, int data_fd)
{
    struct stat st;
    if (data_fd < 0 || fstat(data_fd, &st) < 0 || st.st_ino == 0
        || !safe_helper_path(s->topapp_run_path)) {
        LOGE("settopapp: data fd not resolvable");
        return -1;
    }

    char cmd[sizeof(s->topapp_run_path) + sizeof(s->topapp_run_stops) + 48];
    if (s->topapp_run_stops[0] != '\0')
        snprintf(cmd, sizeof(cmd), "%s %llu stops=%s noset", s->topapp_run_path,
                 (unsigned long long)st.st_ino, s->topapp_run_stops);
    else
        snprintf(cmd, sizeof(cmd), "%s %llu noset", s->topapp_run_path,
                 (unsigned long long)st.st_ino);
    return run_su_capture_pid(cmd, s->render_stop_fd);
}

static void topapp_change_tree(struct consumer_state *s, bool promote)
{
    if (s->topapp_root_pid <= 0)
        return;
    char cmd[sizeof(s->topapp_run_path) + 32];
    const char *action = promote ? "promote" : "restore";
    snprintf(cmd, sizeof(cmd), "%s %d %s", s->topapp_run_path,
             (int)s->topapp_root_pid, action);
    if (run_su_status(cmd, promote ? s->render_stop_fd : -1) != 0)
        LOGE("settopapp: %s tree %d failed", action, (int)s->topapp_root_pid);
    if (!promote)
        s->topapp_root_pid = 0;
}

/* Mode 1: O(1) switch of one container pid (or its subtree) between top-app
 * and the root groups, via the anchor's PID namespace. */
static int topapp_set(struct consumer_state *s, pid_t container_pid,
                      bool on, bool settree)
{
    const pid_t anchor = s->topapp_root_pid;

    char cmd[sizeof(s->topapp_run_path) + 96];
    const int length = snprintf(cmd, sizeof(cmd), "%s set %d %d opt=%s settree=%s",
                                s->topapp_run_path, (int)anchor, (int)container_pid,
                                on ? "on" : "off", settree ? "true" : "false");
    if (length <= 0 || (size_t)length >= sizeof(cmd))
        return -1;
    return run_su_status(cmd, s->render_stop_fd);
}

static void topapp_handle_scheduling_event(struct consumer_state *s,
                                           const struct OutputEvent *event)
{
    /* Only mode 1 consumes per-pid reports (mode 2 promoted the whole tree
     * once at exit-fallback), and only when the feature is enabled for this
     * connection -- with foreground scheduling off the producer may still
     * send events (it cannot know the Android-side setting), and they must
     * not spawn su invocations. */
    if (s->topapp_run_mode != 1 || !s->topapp_run_enable)
        return;

    if (s->topapp_root_pid <= 0)
        return;

    /* Self-contained switch: the producer already ordered the events so an
     * "off" for the previous client arrives before the "on" for the next.
     * Every event maps 1:1 onto one O(1) helper "set" invocation. */
    const bool on = event->scheduling.flags & SCHEDULING_FLAG_ON;
    const bool settree = event->scheduling.flags & SCHEDULING_FLAG_SETTREE;

    if (event->scheduling.pid == 0 && !on)
        return;   /* nothing to restore; no focused client reported */

    if (topapp_set(s, event->scheduling.pid, on, settree) != 0)
        LOGE("settopapp: set pid=%d on=%d tree=%d failed",
             (int)event->scheduling.pid, on, settree);
    else
        LOGI("settopapp: pid %d %s (%s)", (int)event->scheduling.pid,
             on ? "promoted" : "restored",
             settree ? "tree" : "process");
}

static void interrupt_connection(struct consumer_state *s)
{
    pthread_mutex_lock(&s->ctx_lock);
    if (s->ctx)
        interrupt_display(s->ctx);
    pthread_mutex_unlock(&s->ctx_lock);
}

static jlong set_transport_active(struct consumer_state *s, bool active)
{
    pthread_mutex_lock(&s->input_lock);
    pthread_mutex_lock(&s->ctx_lock);
    s->transport_active = active;
    jlong epoch = active ? (jlong)++s->transport_epoch : 0;
    pthread_mutex_unlock(&s->ctx_lock);
    pthread_mutex_unlock(&s->input_lock);
    return epoch;
}

static void close_connection(struct consumer_state *s)
{
    interrupt_connection(s);
    stop_event_thread(s);
    audio_set_ctx(s->audio, NULL);
    topapp_change_tree(s, false);

    pthread_mutex_lock(&s->input_lock);
    pthread_mutex_lock(&s->ctx_lock);
    display_ctx *ctx = s->ctx;
    s->ctx = NULL;
    s->transport_active = false;
    pthread_mutex_unlock(&s->ctx_lock);
    s->input_hdr_enabled = false;
    s->motion_has_last = false;
    pthread_mutex_unlock(&s->input_lock);
    disconnect(ctx);
    cleanup_dmabufs(s);
}

static bool send_secondary_resources(struct consumer_state *parent, jlong epoch,
                                     uint32_t id, uint32_t serial, const int *fds)
{
    if (!parent)
        return false;
    /* parent->ctx is rewritten under this lock by the main session, so it must be
     * re-read inside the critical section: a snapshot taken outside would be a
     * TOCTOU race with close_connection(). */
    pthread_mutex_lock(&parent->input_lock);
    bool sent = parent->ctx && parent->transport_active
        && (jlong)parent->transport_epoch == epoch
        && get_data_fd(parent->ctx) >= 0
        && send_display_resources(parent->ctx, id, serial, fds) == 0;
    pthread_mutex_unlock(&parent->input_lock);
    if (!sent)
        LOGE("secondary display: parent session not connected");
    return sent;
}

static int connect_secondary(struct consumer_state *s)
{
    pacing_reset(s);
    int peers[DISPLAY_DIRECT_FDS];
    display_ctx *ctx;
    if (create_display_ctx_direct(&ctx, peers) < 0)
        return -1;

    bool sent = push_dmabufs(ctx, s->dmabuf_fds, s->dmabuf_infos, s->buf_count) == 0 &&
        s->running && send_secondary_resources(s->direct_parent, s->direct_epoch,
                                              s->direct_id, s->direct_serial, peers);
    for (int i = 0; i < DISPLAY_DIRECT_FDS; ++i)
        close(peers[i]);

    pthread_mutex_lock(&s->input_lock);
    pthread_mutex_lock(&s->ctx_lock);
    s->direct_sent = sent;
    if (sent && s->running) {
        s->ctx = ctx;
    } else {
        disconnect(ctx);
    }
    pthread_mutex_unlock(&s->ctx_lock);
    if (s->ctx) {
        s->input_hdr_enabled = s->active_hdr_enabled;
        send_hdr_controls_locked(s);
    }
    pthread_mutex_unlock(&s->input_lock);
    return sent && s->running ? 0 : -1;
}

static int do_connect(struct consumer_state *s)
{
    close_connection(s);
    pacing_reset(s);
    /* Snapshot the connection config for this attempt. */
    pthread_mutex_lock(&s->cfg_lock);
    bool use_root = s->cfg_use_root;
    bool hdr_enabled = s->cfg_hdr_enabled;
    bool hdr10_supported = s->cfg_hdr10_supported;
    s->active_hdr_enabled = hdr_enabled;
    char sock_path[sizeof(s->cfg_socket_path)];
    char helper_path[sizeof(s->cfg_helper_path)];
    char bridge_path[sizeof(s->cfg_bridge_path)];
    memcpy(sock_path, s->cfg_socket_path, sizeof(sock_path));
    memcpy(helper_path, s->cfg_helper_path, sizeof(helper_path));
    memcpy(bridge_path, s->cfg_bridge_path, sizeof(bridge_path));
    s->topapp_run_enable = s->cfg_topapp_enable;
    memcpy(s->topapp_run_path, s->cfg_topapp_path, sizeof(s->topapp_run_path));
    s->topapp_run_mode = s->cfg_topapp_mode == 2 ? 2 : 1;
    memcpy(s->topapp_run_stops, s->cfg_topapp_stops,
           sizeof(s->topapp_run_stops));
    pthread_mutex_unlock(&s->cfg_lock);

    const char *sock = sock_path;

    if (hdr_enabled && !hdr10_supported)
        return reject_display(s, 1);

    ANativeWindow *win = s->window;
    pthread_mutex_lock(&s->cfg_lock);
    int cw = s->cfg_custom_width;
    int ch = s->cfg_custom_height;
    int sw = s->cfg_screen_width;
    int sh = s->cfg_screen_height;
    pthread_mutex_unlock(&s->cfg_lock);

    if (cw > 0 && ch > 0) {
        s->screen_w = cw;
        s->screen_h = ch;
    } else if (sw > 0 && sh > 0) {
        s->screen_w = sw;
        s->screen_h = sh;
    } else {
       s->screen_w = ANativeWindow_getWidth(win);
       s->screen_h = ANativeWindow_getHeight(win);
    }

    /* Connect and configure with the same exclusion used by stop's disconnect. */
    pthread_mutex_lock(&s->window_lock);
    if (!s->running) {
        pthread_mutex_unlock(&s->window_lock);
        return -1;
    }
    anw_api_disconnect(win, ANW_API_CPU);
    if (anw_api_connect(win, ANW_API_CPU) != 0) {
        pthread_mutex_unlock(&s->window_lock);
        LOGE("api_connect(CPU) failed");
        return hdr_enabled ? reject_display(s, 2) : -1;
    }

    s->pixel_format = hdr_enabled ? AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM
                                  : AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    int geometry_rc = ANativeWindow_setBuffersGeometry(win, s->screen_w, s->screen_h,
                                                       s->pixel_format);
    // Dataspace describes already encoded pixels. KDE follows this consumer
    // buffer format unless HDR is explicitly disabled in its environment.
    int dataspace_rc = ANativeWindow_setBuffersDataSpace(win,
            hdr_enabled ? ADATASPACE_BT2020_PQ : ADATASPACE_SRGB);
    if (geometry_rc != 0 || dataspace_rc != 0) {
        pthread_mutex_unlock(&s->window_lock);
        LOGE("surface configuration failed: HDR=%d geometry=%d dataspace=%d",
             hdr_enabled, geometry_rc, dataspace_rc);
        return hdr_enabled ? reject_display(s, 2) : -1;
    }

    if (s->buffer_turns >= 0) {
        static const int transforms[] = {
            ANATIVEWINDOW_TRANSFORM_IDENTITY, ANATIVEWINDOW_TRANSFORM_ROTATE_90,
            ANATIVEWINDOW_TRANSFORM_ROTATE_180, ANATIVEWINDOW_TRANSFORM_ROTATE_270,
        };
        if (ANativeWindow_setBuffersTransform(win, transforms[s->buffer_turns % 4]) != 0) {
            pthread_mutex_unlock(&s->window_lock);
            return reject_display(s, 3);
        }
    }

    int min_undequeued = 0;
    api.query(win, ANATIVEWINDOW_QUERY_MIN_UNDEQUEUED_BUFFERS, &min_undequeued);
    int total = min_undequeued + 2;
    if (total > MAX_COLLECT_BUFS)
        total = MAX_COLLECT_BUFS;

    int count_rc = api.setBufferCount(win, total);
    if (count_rc == 0 && s->retained_surface) {
        /* Without a visible TextureView, the asynchronous queue can keep
         * cycling the first two allocated slots. Allocate the pool up front. */
        ANativeWindow_tryAllocateBuffers(win);
    }
    pthread_mutex_unlock(&s->window_lock);
    if (count_rc != 0) {
        LOGE("setBufferCount failed");
        return hdr_enabled ? reject_display(s, 2) : -1;
    }

    s->buf_count = total;
    if (collect_dmabufs(s) < 0)
        return hdr_enabled ? reject_display(s, 2) : -1;

    if (s->direct_parent)
        return connect_secondary(s);

    LOGI("connecting to %s (%dx%d, %d bufs, root=%d format=%u HDR=%d)", sock,
         s->screen_w, s->screen_h, s->buf_count, use_root,
         s->pixel_format, hdr_enabled);

    int ctrl_fd = use_root ? recv_fd_via_root_helper(s, sock, helper_path, bridge_path)
                          : try_connect_unix(sock);
    if (ctrl_fd < 0)
        return -1;
    if (!s->running) {
        close(ctrl_fd);
        return -1;
    }

    display_ctx *ctx;
    if (connect_to_deamon_with_fd(&ctx, ctrl_fd) < 0) {
        LOGE("could not open display channel: %s", strerror(errno));
        return -1;
    }
    if (set_screen_info(ctx, s->screen_w, s->screen_h,
                        s->dmabuf_infos[0].format, s->refresh_mhz) < 0 ||
        push_dmabufs(ctx, s->dmabuf_fds, s->dmabuf_infos, s->buf_count) < 0) {
        LOGE("could not send display configuration: %s", strerror(errno));
        disconnect(ctx);
        return -1;
    }

    /* Register the camera service only when it was initialised (i.e. the user
     * enabled it in settings and granted CAMERA). The service_info lives in this
     * per-instance state (outlives the ctx) and carries userdata=s so the camera
     * layer knows which instance's client to serve. The producer drives it via
     * RESOURCES_REQUEST (handled on the event thread). */
    if (!s->remote && camera_service_is_ready()) {
        s->camera_svc.type = SERVICE_TYPE_CAMERA;
        s->camera_svc.allocate_resource = camera_allocate_resource;
        s->camera_svc.free_resource = camera_free_resource;
        s->camera_svc.userdata = s;
        allocate_services(ctx, &s->camera_svc, 1);
    }

    set_fallback_callback(ctx, on_fallback, s);
    set_exit_fallback_callback(ctx, on_exit_fallback, s);

    pthread_mutex_lock(&s->input_lock);
    pthread_mutex_lock(&s->ctx_lock);
    if (s->running)
        s->ctx = ctx;
    else
        disconnect(ctx);
    s->input_hdr_enabled = hdr_enabled;
    pthread_mutex_unlock(&s->ctx_lock);
    pthread_mutex_unlock(&s->input_lock);
    s->pacing.interval_start_ns = monotonic_now_ns();
    return s->running ? 0 : -1;
}

static void on_fallback(void *userdata)
{
    struct consumer_state *s = userdata;
    LOGI("fallback triggered");

    set_transport_active(s, false);
    stop_event_thread(s);
    audio_set_ctx(s->audio, NULL);
    topapp_change_tree(s, false);
    if (!s->running)
        return;

    JNIEnv *env = NULL;
    if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK)
        return;
    set_clip_transport(env, s->clipboard_obj, 0);
    jmethodID method = callback_method(env, s->activity_obj, "onFallback", "()V");
    if (method) {
        (*env)->CallVoidMethod(env, s->activity_obj, method);
        clear_jni_exception(env);
    }
    (*g_jvm)->DetachCurrentThread(g_jvm);
}

static void on_exit_fallback(void *userdata)
{
    struct consumer_state *s = userdata;
    if (!s->running)
        return;

    jlong epoch = set_transport_active(s, true);
    LOGI("producer connected");
    audio_set_ctx(s->audio, s->ctx);
    if (s->topapp_run_enable && s->topapp_run_path[0] != '\0') {
        int data_fd = s->ctx ? dup_display_data_fd(s->ctx) : -1;
        s->topapp_root_pid = topapp_discover_root(s, data_fd);
        if (data_fd >= 0)
            close(data_fd);
        if (s->running && s->topapp_run_mode == 2)
            topapp_change_tree(s, true);
    }
    if (!s->running)
        return;

    send_refresh_rate(s);
    pthread_mutex_lock(&s->input_lock);
    send_hdr_controls_locked(s);
    pthread_mutex_unlock(&s->input_lock);

    JNIEnv *env = NULL;
    if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK) {
        set_clip_transport(env, s->clipboard_obj, epoch);
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
    start_event_thread(s);
}

static void *render_thread_func(void *arg)
{
    struct consumer_state *s = arg;
    LOGI("render thread started");

    bool reconnect = true;
    while (s->running) {
        if (reconnect) {
            LOGI("reconnecting...");
            TracyCZoneN(zConnect, "do_connect", 1);
            int rc = do_connect(s);
            TracyCZoneEnd(zConnect);
            if (rc == CONNECT_DISPLAY_REJECTED)
                break;
            if (rc < 0) {
                if (s->direct_parent)
                    break;
                wait_for_render_fd(s, -1, 500);
                continue;
            }
            reconnect = false;
        }
        if (!s->running)
            break;

        ANativeWindowBuffer *anb = NULL;
        int acqfence = -1;
        TracyCZoneN(zDequeue, "dequeueBuffer", 1);
        int dq = dequeue_surface_buffer(s, &anb, &acqfence);
        TracyCZoneEnd(zDequeue);
        const uint64_t dequeued_ns = monotonic_now_ns();
        if (dq != 0 || !anb) {
            if (!s->running)
                break;
            if (s->active_hdr_enabled) {
                reject_display(s, 2);
                break;
            }
            if (s->direct_parent)
                break;
            wait_for_render_fd(s, -1, 16);
            continue;
        }
        if (s->active_hdr_enabled && (uint32_t)anb->format != s->pixel_format) {
            submit_surface_buffer(s, anb, acqfence, false);
            reject_display(s, 2);
            break;
        }
        /* Emulate ANativeWindow_lock: CPU-wait the acquire fence so the buffer is
         * already safe to write (SurfaceFlinger done reading the previous frame)
         * before we hand it to the producer. A sync_file fd signals POLLIN. */
        if (acqfence >= 0) {
            TracyCZoneN(zAcqFence, "acquire fence wait", 1);
            const uint64_t wait_start_ns = monotonic_now_ns();
            bool acquired = wait_for_render_fd(s, acqfence, 1000);
            const uint64_t wait_end_ns = monotonic_now_ns();
            if (wait_end_ns >= wait_start_ns)
                pacing_add(&s->pacing.acquire_fence_wait, wait_end_ns - wait_start_ns);
            TracyCZoneEnd(zAcqFence);
            if (!acquired) {
                submit_surface_buffer(s, anb, acqfence, false);
                continue;
            }
            close(acqfence);
        }

        int idx = -1;
        for (int i = 0; i < s->buf_count; i++) {
            if (s->buf_anb[i] == anb) {
                idx = i;
                break;
            }
        }

        if (idx < 0) {
            if (s->active_hdr_enabled) {
                submit_surface_buffer(s, anb, -1, false);
                reject_display(s, 2);
                break;
            }
            if (s->direct_parent) {
                submit_surface_buffer(s, anb, -1, false);
                break;
            }
            queue_surface_buffer(s, anb, -1, -1, 0);
            wait_for_render_fd(s, -1, 16);
            continue;
        }

        if (s->buffer_queued_at_ns[idx] && dequeued_ns >= s->buffer_queued_at_ns[idx])
            pacing_add(&s->pacing.buffer_reuse,
                       dequeued_ns - s->buffer_queued_at_ns[idx]);
        s->buffer_queued_at_ns[idx] = 0;

        TracyCZoneN(zSelect, "select_dmabuf", 1);
        int sel = select_dmabuf(s->ctx, idx);
        TracyCZoneEnd(zSelect);
        if (sel < 0) {
            reconnect = true;
            submit_surface_buffer(s, anb, -1, false);
            if (s->direct_parent)
                break;
            wait_for_render_fd(s, -1, 16);
            continue;
        }

        /* The producer renders into the buffer and hands back a render-done fence
         * over the fence channel. SurfaceFlinger waits on the fence before scanout. */
        TracyCZoneN(zRefresh, "wait_render_done", 1);
        const uint64_t wait_start_ns = monotonic_now_ns();
        int rfence;
        int rendered = wait_render_done(s->ctx, s->render_stop_fd, &rfence);
        const uint64_t completion_ns = monotonic_now_ns();
        TracyCZoneEnd(zRefresh);
        if (rendered == 1 && completion_ns >= wait_start_ns) {
            s->pacing.producer_waits++;
            pacing_add(&s->pacing.producer_wait, completion_ns - wait_start_ns);
        }
        if (rendered < 0 || !s->running) {
            submit_surface_buffer(s, anb, rfence, false);
            if (s->direct_parent)
                break;
            continue;
        }
        int queue_rc = queue_surface_buffer(s, anb, rfence, idx, completion_ns);
        if (rendered == 0)
            wait_for_render_fd(s, -1, 16);
        if (queue_rc != 0) {
            if (s->active_hdr_enabled) {
                reject_display(s, 2);
                break;
            }
            if (s->direct_parent)
                break;
        }
        TracyCFrameMark;
    }

    if (s->direct_parent) {
        // Close the secondary sockets while the Java host still owns its Surface.
        close_connection(s);
        if (s->running) {
            if (!s->direct_sent)
                send_secondary_resources(s->direct_parent, s->direct_epoch,
                                         s->direct_id, s->direct_serial, NULL);
            JNIEnv *env = NULL;
            if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK) {
                jmethodID method = callback_method(env, s->activity_obj, "onFallback", "()V");
                if (method) {
                    (*env)->CallVoidMethod(env, s->activity_obj, method);
                    clear_jni_exception(env);
                }
                (*g_jvm)->DetachCurrentThread(g_jvm);
            }
        }
    }
    LOGI("render thread stopped");
    return NULL;
}

/* ---------- JNI ---------- */

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)reserved;
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

static void stop_pipeline(JNIEnv *env, struct consumer_state *s)
{
    s->running = false;
    s->event_running = false;
    if (s->render_joinable) {
        while (eventfd_write(s->render_stop_fd, 1) < 0 && errno == EINTR) {}
        interrupt_connection(s);
        pthread_mutex_lock(&s->window_lock);
        anw_api_disconnect(s->window, ANW_API_CPU);
        pthread_mutex_unlock(&s->window_lock);
        pthread_join(s->render_thread, NULL);
        s->render_joinable = false;
    }

    audio_stop(s->audio);
    close_connection(s);
    if (s->clipboard_obj) {
        set_clip_transport(env, s->clipboard_obj, 0);
        (*env)->DeleteGlobalRef(env, s->clipboard_obj);
        s->clipboard_obj = NULL;
    }
    if (s->activity_obj) {
        (*env)->DeleteGlobalRef(env, s->activity_obj);
        s->activity_obj = NULL;
    }
    if (s->window) {
        ANativeWindow_release(s->window);
        s->window = NULL;
    }
}


static void copy_jstring(JNIEnv *env, jstring js, char *dst, size_t dstsz)
{
    if (!js) {
        dst[0] = '\0';
        return;
    }
    const char *s = (*env)->GetStringUTFChars(env, js, NULL);
    if (s) {
        strncpy(dst, s, dstsz - 1);
        dst[dstsz - 1] = '\0';
        (*env)->ReleaseStringUTFChars(env, js, s);
    } else {
        clear_jni_exception(env);
        dst[0] = '\0';
    }
}

/* Every JNI entry point below takes a jlong handle -- the consumer_state* returned
 * by nativeCreate -- so multiple instances (windows) coexist in one process. */
#define STATE(h) ((struct consumer_state *)(uintptr_t)(h))

JNIEXPORT jlong JNICALL
Java_com_anland_consumer_Native_nativeCreate(JNIEnv *env, jclass clazz, jboolean primary, jboolean remote)
{
    (void)env; (void)clazz;
    struct consumer_state *s = calloc(1, sizeof(*s));
    if (!s)
        return 0;
    s->render_stop_fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (s->render_stop_fd < 0) {
        free(s);
        return 0;
    }
    atomic_init(&s->running, false);
    atomic_init(&s->event_running, false);
    atomic_init(&s->refresh_mhz, 0);
    pthread_mutex_init(&s->window_lock, NULL);
    pthread_mutex_init(&s->ctx_lock, NULL);
    pthread_mutex_init(&s->input_lock, NULL);
    pthread_mutex_init(&s->cfg_lock, NULL);
    s->cfg_topapp_mode = 1;
    s->cfg_hdr_sdr_white_nits = (int)ANLAND_HDR_SDR_WHITE_NITS;
    s->cfg_hdr_content_gain_percent = (int)ANLAND_HDR_CONTENT_GAIN_DEFAULT_PERCENT;
    for (int i = 0; i < MAX_COLLECT_BUFS; i++)
        s->dmabuf_fds[i] = -1;
    strncpy(s->cfg_socket_path, "/data/local/tmp/display_daemon.sock",
            sizeof(s->cfg_socket_path) - 1);
    s->is_primary = (primary == JNI_TRUE);
    s->remote = (remote == JNI_TRUE);
    if (s->is_primary)
        s->audio = audio_create(s->remote);
    LOGI("instance %p created", (void *)s);
    return (jlong)(uintptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;

    stop_pipeline(env, s);
    audio_destroy(s->audio);
    if (s->is_primary)
        camera_release_client(s);
    close(s->render_stop_fd);
    pthread_mutex_destroy(&s->cfg_lock);
    pthread_mutex_destroy(&s->input_lock);
    pthread_mutex_destroy(&s->ctx_lock);
    pthread_mutex_destroy(&s->window_lock);
    LOGI("instance %p destroyed", (void *)s);
    free(s);
}

JNIEXPORT jint JNICALL
Java_com_anland_consumer_Native_nativeReadDesktopAudio(
    JNIEnv *env, jclass clazz, jlong handle, jobject pcm)
{
    struct consumer_state *s = STATE(handle);
    if (!s || !s->remote || !pcm)
        return 0;
    jlong capacity = (*env)->GetDirectBufferCapacity(env, pcm);
    void *dst = (*env)->GetDirectBufferAddress(env, pcm);
    return dst && capacity > 0 && capacity <= 65536
            ? (jint)audio_read_remote(s->audio, dst, (size_t)capacity) : 0;
}

/* Mark this instance focused (real camera frames go to the focused instance; others
 * get blank frames). Called from Java on window focus gain. */
JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetFocused(
    JNIEnv *env, jclass clazz, jlong handle, jboolean focused)
{
    (void)env; (void)clazz;
    struct consumer_state *s = STATE(handle);
    if (s && s->is_primary && focused)
        camera_set_focus(s);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeConfigure(
    JNIEnv *env, jclass clazz, jlong handle, jstring socketPath, jboolean useRoot,
    jstring helperPath, jstring bridgePath, jboolean topappEnable, jstring topappPath,
    jint topappMode, jstring topappStops, jboolean hdrEnabled, jboolean hdr10Supported)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    pthread_mutex_lock(&s->cfg_lock);
    char tmp[sizeof(s->cfg_socket_path)];
    copy_jstring(env, socketPath, tmp, sizeof(tmp));
    if (tmp[0] != '\0')
        memcpy(s->cfg_socket_path, tmp, sizeof(s->cfg_socket_path));
    s->cfg_use_root = (useRoot == JNI_TRUE);
    s->cfg_hdr_enabled = (hdrEnabled == JNI_TRUE);
    s->cfg_hdr10_supported = (hdr10Supported == JNI_TRUE);
    copy_jstring(env, helperPath, s->cfg_helper_path, sizeof(s->cfg_helper_path));
    copy_jstring(env, bridgePath, s->cfg_bridge_path, sizeof(s->cfg_bridge_path));
    s->cfg_topapp_enable = (topappEnable == JNI_TRUE);
    copy_jstring(env, topappPath, s->cfg_topapp_path, sizeof(s->cfg_topapp_path));
    s->cfg_topapp_mode = topappMode == 2 ? 2 : 1;
    copy_jstring(env, topappStops, s->cfg_topapp_stops,
                 sizeof(s->cfg_topapp_stops));
    for (char *p = s->cfg_topapp_stops; *p; p++) {
        if ((unsigned char)*p < 0x20 || *p == 0x7f) {
            s->cfg_topapp_stops[0] = '\0';
            break;
        }
    }
    pthread_mutex_unlock(&s->cfg_lock);
    LOGI("configured: socket=%s root=%d helper=%s bridge=%s topapp=%d mode=%d stops=%s",
         s->cfg_socket_path, s->cfg_use_root, s->cfg_helper_path, s->cfg_bridge_path,
         s->cfg_topapp_enable, s->cfg_topapp_mode, s->cfg_topapp_stops);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetHdrSdrWhiteNits(
    JNIEnv *env, jclass clazz, jlong handle, jint nits)
{
    (void)env; (void)clazz;
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    if (nits < (int)ANLAND_HDR_SDR_WHITE_MIN_NITS)
        nits = (int)ANLAND_HDR_SDR_WHITE_MIN_NITS;
    if (nits > (int)ANLAND_HDR_SDR_WHITE_MAX_NITS)
        nits = (int)ANLAND_HDR_SDR_WHITE_MAX_NITS;
    pthread_mutex_lock(&s->cfg_lock);
    s->cfg_hdr_sdr_white_nits = nits;
    pthread_mutex_unlock(&s->cfg_lock);
    pthread_mutex_lock(&s->input_lock);
    send_hdr_sdr_white_locked(s);
    pthread_mutex_unlock(&s->input_lock);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetHdrContentGainPercent(
    JNIEnv *env, jclass clazz, jlong handle, jint percent)
{
    (void)env; (void)clazz;
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    if (percent < (int)ANLAND_HDR_CONTENT_GAIN_MIN_PERCENT)
        percent = (int)ANLAND_HDR_CONTENT_GAIN_MIN_PERCENT;
    if (percent > (int)ANLAND_HDR_CONTENT_GAIN_MAX_PERCENT)
        percent = (int)ANLAND_HDR_CONTENT_GAIN_MAX_PERCENT;
    pthread_mutex_lock(&s->cfg_lock);
    s->cfg_hdr_content_gain_percent = percent;
    pthread_mutex_unlock(&s->cfg_lock);
    pthread_mutex_lock(&s->input_lock);
    send_hdr_content_gain_locked(s);
    pthread_mutex_unlock(&s->input_lock);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetCustomResolution(
    JNIEnv* env, jclass clazz, jlong handle, jint width, jint height)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    pthread_mutex_lock(&s->cfg_lock);
    s->cfg_custom_width = width;
    s->cfg_custom_height = height;
    pthread_mutex_unlock(&s->cfg_lock);
    LOGI("custom resolution: %dx%d", width, height);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetScreenSize(
    JNIEnv *env, jclass clazz, jlong handle, jint width, jint height)
{
    (void)env; (void)clazz;
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    pthread_mutex_lock(&s->cfg_lock);
    s->cfg_screen_width = width;
    s->cfg_screen_height = height;
    pthread_mutex_unlock(&s->cfg_lock);
}

static bool start_pipeline(JNIEnv *env, struct consumer_state *s, jobject surface,
                           jobject clipboardTarget, jobject activityTarget, jint bufferTurns,
                           bool retainedSurface)
{
    if (!s)
        return false;

    pthread_mutex_lock(&s->cfg_lock);
    bool hdr_enabled = s->cfg_hdr_enabled;
    pthread_mutex_unlock(&s->cfg_lock);

    stop_pipeline(env, s);
    s->buffer_turns = bufferTurns;
    s->retained_surface = retainedSurface;
    pthread_once(&api_once, load_window_api);
    if (api_status < 0) {
        LOGE("failed to load ANativeWindow hidden API");
        if (hdr_enabled && !s->direct_parent)
            call_display_error(env, activityTarget, 2);
        return false;
    }

    if (surface)
        s->window = ANativeWindow_fromSurface(env, surface);
    bool window_exception = clear_jni_exception(env);
    if (window_exception || !s->window)
        goto fail;

    if (clipboardTarget) {
        s->clipboard_obj = (*env)->NewGlobalRef(env, clipboardTarget);
        if (clear_jni_exception(env) || !s->clipboard_obj)
            goto fail;
    }
    if (activityTarget) {
        s->activity_obj = (*env)->NewGlobalRef(env, activityTarget);
        if (clear_jni_exception(env) || !s->activity_obj)
            goto fail;
    }

    eventfd_t signal;
    while (eventfd_read(s->render_stop_fd, &signal) < 0 && errno == EINTR) {}
    s->running = true;
    if (pthread_create(&s->render_thread, NULL, render_thread_func, s) != 0)
        goto fail;
    s->render_joinable = true;
    audio_start(s->audio);
    return true;

fail:
    LOGE("failed to start native display pipeline");
    stop_pipeline(env, s);
    if (hdr_enabled && !s->direct_parent)
        call_display_error(env, activityTarget, 2);
    return false;
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeStart(
    JNIEnv *env, jclass clazz, jlong handle, jobject surface, jobject clipboardTarget,
    jobject activityTarget, jint bufferTurns, jboolean retainedSurface)
{
    start_pipeline(env, STATE(handle), surface, clipboardTarget, activityTarget, bufferTurns,
                   retainedSurface == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_com_anland_consumer_Native_nativeStartSecondary(
    JNIEnv *env, jclass clazz, jlong handle, jlong parent, jlong epoch,
    jint id, jint serial, jobject surface, jboolean hdr, jobject callback)
{
    struct consumer_state *s = STATE(handle);
    if (!s || !parent)
        return JNI_FALSE;
    stop_pipeline(env, s);
    s->direct_parent = STATE(parent);
    s->direct_epoch = epoch;
    s->direct_id = (uint32_t)id;
    s->direct_serial = (uint32_t)serial;
    s->direct_sent = false;
    pthread_mutex_lock(&s->cfg_lock);
    s->cfg_hdr_enabled = hdr == JNI_TRUE;
    s->cfg_hdr10_supported = s->cfg_hdr_enabled; /* Checked on the target display in Java. */
    pthread_mutex_unlock(&s->cfg_lock);
    return start_pipeline(env, s, surface, NULL, callback, -1, false) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeDisplayResourcesUnavailable(
    JNIEnv *env, jclass clazz, jlong parent, jlong epoch, jint id, jint serial)
{
    if (parent)
        send_secondary_resources(STATE(parent), epoch, (uint32_t)id, (uint32_t)serial, NULL);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeDisplayEvent(
    JNIEnv *env, jclass clazz, jlong handle, jlong epoch, jint action, jint id,
    jint width, jint height, jint refresh, jint announcement, jboolean hdr)
{
    struct consumer_state *s = STATE(handle);
    if (!s || width < 0 || height < 0 || width > UINT16_MAX || height > UINT16_MAX || refresh < 0)
        return;
    const struct InputEvent event = {
        .type = INPUT_TYPE_DISPLAY_EVENT,
        .display_event = {
            .id = (uint32_t)id, .refresh_mhz = (uint32_t)refresh,
            .width = (uint16_t)width, .height = (uint16_t)height,
            .action = (uint8_t)action,
            .format = hdr == JNI_TRUE ? AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM
                                      : AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
            .announcement = (uint16_t)announcement,
        },
    };
    pthread_mutex_lock(&s->input_lock);
    if (s->transport_active && (jlong)s->transport_epoch == epoch && s->ctx)
        push_input_event(s->ctx, &event);
    pthread_mutex_unlock(&s->input_lock);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeStop(
    JNIEnv *env, jclass clazz, jlong handle)
{
    struct consumer_state *s = STATE(handle);
    if (s)
        stop_pipeline(env, s);
}

JNIEXPORT jlong JNICALL
Java_com_anland_consumer_Native_nativeActiveTransportEpoch(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    struct consumer_state *s = STATE(handle);
    if (!s)
        return 0;
    pthread_mutex_lock(&s->ctx_lock);
    jlong epoch = s->running && s->transport_active && s->ctx && get_data_fd(s->ctx) >= 0
                  ? (jlong)s->transport_epoch : 0;
    pthread_mutex_unlock(&s->ctx_lock);
    return epoch;
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetRefreshRate(
    JNIEnv *env, jclass clazz, jlong handle, jfloat hz)
{
    struct consumer_state *s = STATE(handle);
    if (!s || hz <= 0.0f)
        return;
    s->refresh_mhz = (uint32_t)(hz * 1000.0f + 0.5f);
    // Apply live if already connected; otherwise do_connect() seeds it.
    send_refresh_rate(s);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendTouch(
    JNIEnv *env, jclass clazz, jlong handle, jint action, jfloat x, jfloat y, jint pointer_id)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    struct InputEvent ev = {
        .type = INPUT_TYPE_TOUCH,
        .touch = { .action = action, .x = x, .y = y, .pointer_id = pointer_id },
    };
    send_input_event(s, &ev);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendTouchFrame(
    JNIEnv *env, jclass clazz, jlong handle)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    struct InputEvent ev = {
        .type = INPUT_TYPE_TOUCH_FRAME,
    };
    send_input_event(s, &ev);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendKey(
    JNIEnv *env, jclass clazz, jlong handle, jint action, jint keycode)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    struct InputEvent ev = {
        .type = INPUT_TYPE_KEY,
        .key = { .action = action, .keycode = keycode },
    };
    send_input_event(s, &ev);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendMouseMotion(
    JNIEnv *env, jclass clazz, jlong handle, jfloat x, jfloat y, jfloat dx, jfloat dy,
    jboolean relative)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;

    pthread_mutex_lock(&s->input_lock);
    if (!s->ctx) {
        pthread_mutex_unlock(&s->input_lock);
        return;
    }

    // The direct-display host already resolves deltas and resets them on entry.
    if (!s->direct_parent && !relative && dx == 0.0f && dy == 0.0f && s->motion_has_last) {
        dx = x - s->motion_last_x;
        dy = y - s->motion_last_y;
    }

    s->motion_last_x = x;
    s->motion_last_y = y;
    s->motion_has_last = !relative;

    struct InputEvent ev = {
        .type = relative ? INPUT_TYPE_POINTER_RELATIVE : INPUT_TYPE_POINTER_MOTION,
        .pointer_motion = { .x = x, .y = y, .dx = dx, .dy = dy },
    };
    push_input_event(s->ctx, &ev);
    pthread_mutex_unlock(&s->input_lock);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendMouseButton(
    JNIEnv *env, jclass clazz, jlong handle, jint button, jboolean pressed)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    struct InputEvent ev = {
        .type = INPUT_TYPE_POINTER_BUTTON,
        .pointer_button = { .button = button, .pressed = pressed ? 1 : 0 },
    };
    send_input_event(s, &ev);
}



JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendMouseScroll(
    JNIEnv *env, jclass clazz, jlong handle, jint axis, jfloat value)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    struct InputEvent ev = {
        .type = INPUT_TYPE_POINTER_AXIS,
        .pointer_axis = { .axis = axis, .value = value, .discrete = 0 },
    };
    send_input_event(s, &ev);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendTabletSample(
    JNIEnv *env, jclass clazz, jlong handle, jint tool_id, jint tool_type,
    jint capabilities, jint device_id, jfloat x, jfloat y, jfloat pressure,
    jfloat tilt_x, jfloat tilt_y, jfloat distance, jint flags, jint buttons,
    jlong time_msec)
{
    (void)env; (void)clazz;
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;

    uint32_t frame_flags = (uint32_t)flags;
    uint32_t frame_buttons = (uint32_t)buttons;
    if (frame_flags & TABLET_FLAG_CANCELED) {
        frame_flags = TABLET_FLAG_CANCELED;
        frame_buttons = 0;
        pressure = 0.0f;
    } else if (!(frame_flags & TABLET_FLAG_PROXIMITY)) {
        frame_flags = 0;
        frame_buttons = 0;
        pressure = 0.0f;
    }

    struct InputEvent tool = {
        .type = INPUT_TYPE_TABLET_TOOL,
        .tablet_tool = {
            .tool_id = (uint32_t)tool_id,
            .tool_type = (uint32_t)tool_type,
            .capabilities = (uint32_t)capabilities,
            .device_id = (uint32_t)device_id,
        },
    };
    struct InputEvent position = {
        .type = INPUT_TYPE_TABLET_POSITION,
        .tablet_position = {
            .tool_id = (uint32_t)tool_id,
            .x = x,
            .y = y,
            .pressure = pressure,
        },
    };
    struct InputEvent tilt = {
        .type = INPUT_TYPE_TABLET_TILT,
        .tablet_tilt = {
            .tool_id = (uint32_t)tool_id,
            .tilt_x = tilt_x,
            .tilt_y = tilt_y,
            .distance = distance,
        },
    };
    struct InputEvent frame = {
        .type = INPUT_TYPE_TABLET_FRAME,
        .tablet_frame = {
            .tool_id = (uint32_t)tool_id,
            .flags = frame_flags,
            .buttons = frame_buttons,
            .time_msec = (uint32_t)time_msec,
        },
    };

    pthread_mutex_lock(&s->input_lock);
    if (s->ctx) {
        /* Repeat TOOL metadata so a new connection always sees it before axes. */
        if (push_input_event(s->ctx, &tool) == 0
                && push_input_event(s->ctx, &position) == 0
                && push_input_event(s->ctx, &tilt) == 0)
            push_input_event(s->ctx, &frame); /* FRAME commits this sample. */
    }
    pthread_mutex_unlock(&s->input_lock);
}

JNIEXPORT jboolean JNICALL
Java_com_anland_consumer_Native_nativeSendClipboard(
    JNIEnv *env, jclass clazz, jlong handle, jlong epoch, jbyteArray data)
{
    (void)clazz;
    struct consumer_state *s = STATE(handle);
    if (!s || !epoch || !data)
        return JNI_FALSE;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0)
        return JNI_FALSE;

    char *buf = malloc(len);
    if (!buf)
        return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, data, 0, len, (jbyte *)buf);
    if (clear_jni_exception(env)) {
        free(buf);
        return JNI_FALSE;
    }

    struct InputEvent ev = {
        .type = INPUT_TYPE_CLIPBOARD,
        .clipboard = { .size = (uint32_t)len },
    };
    pthread_mutex_lock(&s->input_lock);
    bool sent = s->running && s->transport_active && s->transport_epoch == (uint64_t)epoch
                && s->ctx && get_data_fd(s->ctx) >= 0
                && push_input_event_with_length(s->ctx, &ev, buf, len) == 0;
    pthread_mutex_unlock(&s->input_lock);
    free(buf);
    return sent ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSendTextInput(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray data)
{
    struct consumer_state *s = STATE(handle);
    if (!s || !data)
        return;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0)
        return;

    char *buf = malloc(len);
    if (!buf)
        return;
    (*env)->GetByteArrayRegion(env, data, 0, len, (jbyte *)buf);
    if (clear_jni_exception(env)) {
        free(buf);
        return;
    }

    struct InputEvent ev = {
        .type = INPUT_TYPE_TEXT_INPUT,
        .text_input = { .size = (uint32_t)len },
    };
    send_input_payload(s, &ev, buf, len);
    free(buf);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetMicEnabled(
    JNIEnv *env, jclass clazz, jlong handle, jboolean enabled)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    audio_set_mic_enabled(s->audio, enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetAudioLatency(
    JNIEnv *env, jclass clazz, jlong handle, jint speakerMs, jint micMs)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    audio_set_latency(s->audio, speakerMs, micMs);
}

JNIEXPORT void JNICALL
Java_com_anland_consumer_Native_nativeSetAudioKeepalive(
    JNIEnv *env, jclass clazz, jlong handle, jboolean enabled)
{
    struct consumer_state *s = STATE(handle);
    if (!s)
        return;
    audio_set_keepalive(s->audio, enabled == JNI_TRUE);
}
