#define _GNU_SOURCE
#include "display_consumer.h"
#include "../common/socket_utils.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

enum channel_state { WAITING, ACTIVE, LOST, STOPPED };

struct display_ctx {
    int ctrl_fd;
    int data_fd;
    int fence_fd;
    int audio_fd;
    int buf_ready_efd;
    int shm_fd;
    volatile uint32_t *shm_ptr;
    int send_timeout_ms;

    /* The render caller replaces channels. Other threads can mark a channel
     * lost and shut it down, while only the render caller closes its fds.
     * Take state_lock before data_lock when changing the data fd. Writers
     * take data_lock alone across a complete protocol message. */
    pthread_mutex_t state_lock;
    pthread_mutex_t data_lock;
    atomic_int state;
    uint64_t generation;
    bool buffer_pending;
    /* Render caller only: a rebuild already told the caller its channel died,
     * so a second report of the same loss must not reach fallback_cb. Reset
     * once a channel is active again. */
    bool fallback_notified;

    uint8_t ready[sizeof(struct ctrl_msg)];
    size_t ready_bytes;
    int stored_fds[MAX_BUFS];
    struct buf_info stored_infos[MAX_BUFS];
    int stored_count;

    uint64_t output_generation; /* single output reader: header and payload */
    pthread_mutex_t resources_lock;
    struct service_info *services;
    int num_services;
    struct resources *resources;

    void (*fallback_cb)(void *);
    void (*exit_fallback_cb)(void *);
    void *fallback_userdata;
    void *exit_fallback_userdata;
};

static void shutdown_channel(display_ctx *ctx)
{
    if (ctx->data_fd >= 0)
        shutdown(ctx->data_fd, SHUT_RDWR);
    if (ctx->fence_fd >= 0)
        shutdown(ctx->fence_fd, SHUT_RDWR);
    if (ctx->audio_fd >= 0)
        shutdown(ctx->audio_fd, SHUT_RDWR);
}

static void mark_lost(display_ctx *ctx, uint64_t generation)
{
    pthread_mutex_lock(&ctx->state_lock);
    if (ctx->generation == generation && ctx->state != STOPPED && ctx->state != LOST) {
        ctx->state = LOST;
        shutdown_channel(ctx);
    }
    pthread_mutex_unlock(&ctx->state_lock);
}

static void close_channel(display_ctx *ctx)
{
    int *fds[] = { &ctx->data_fd, &ctx->fence_fd, &ctx->audio_fd,
                   &ctx->buf_ready_efd, &ctx->shm_fd };
    for (size_t i = 0; i < sizeof(fds) / sizeof(fds[0]); i++) {
        if (*fds[i] >= 0)
            close(*fds[i]);
        *fds[i] = -1;
    }
    if (ctx->shm_ptr) {
        munmap((void *)ctx->shm_ptr, sizeof(uint32_t));
        ctx->shm_ptr = NULL;
    }
}

static int create_shm(display_ctx *ctx)
{
    ctx->shm_fd = memfd_create("buf_select", MFD_CLOEXEC);
    if (ctx->shm_fd < 0 || ftruncate(ctx->shm_fd, sizeof(uint32_t)) < 0)
        return -1;
    void *ptr = mmap(NULL, sizeof(uint32_t), PROT_READ | PROT_WRITE,
                     MAP_SHARED, ctx->shm_fd, 0);
    if (ptr == MAP_FAILED)
        return -1;
    ctx->shm_ptr = ptr;
    return 0;
}

static int socket_pair(int type, int *local, int *peer)
{
    int pair[2];
    if (socketpair(AF_UNIX, type | SOCK_CLOEXEC, 0, pair) < 0)
        return -1;
    *local = pair[0];
    *peer = pair[1];
    return 0;
}

static int64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int poll_until(struct pollfd *fds, nfds_t count, int64_t deadline)
{
    int result;
    do {
        int64_t remaining = deadline - now_ms();
        int timeout = deadline < 0 ? -1 : remaining > 0 ? (int)remaining : 0;
        result = poll(fds, count, timeout);
    } while (result < 0 && errno == EINTR && (deadline < 0 || now_ms() < deadline));
    if (result < 0 && errno == EINTR)
        return 0;
    return result;
}

static int send_control(display_ctx *ctx, const void *data, size_t size,
                        const int *fds, int count)
{
    /* A control fd received from the root helper can deny setsockopt. Bound
     * the writes without changing this socket's options or file flags. */
    const uint8_t *bytes = data;
    int64_t deadline = now_ms() + ctx->send_timeout_ms;
    struct pollfd writable = { .fd = ctx->ctrl_fd, .events = POLLOUT };
    while (size > 0) {
        ssize_t n = send_fds_once(ctx->ctrl_fd, bytes, size, fds, count, MSG_DONTWAIT);
        if (n > 0) {
            bytes += n;
            size -= n;
            count = 0; /* SCM_RIGHTS went with the first bytes. */
            if (size == 0)
                return 0;
        } else if (n == 0 || (errno != EAGAIN && errno != EINTR)) {
            if (n == 0)
                errno = EPIPE;
            return -1;
        }

        if (now_ms() >= deadline)
            break;
        if (n < 0 && errno == EAGAIN) {
            int result = poll_until(&writable, 1, deadline);
            if (result == 0)
                break;
            if (result < 0)
                return -1;
            if (!(writable.revents & POLLOUT)) {
                errno = EPIPE;
                return -1;
            }
        }
    }
    errno = ETIMEDOUT;
    return -1;
}

static int open_data_channel(display_ctx *ctx, int *fence_peer, int *data_peer)
{
    struct timeval timeout = { ctx->send_timeout_ms / 1000,
                               (ctx->send_timeout_ms % 1000) * 1000 };
    ctx->buf_ready_efd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (ctx->buf_ready_efd < 0 || create_shm(ctx) < 0 ||
        socket_pair(SOCK_STREAM, &ctx->data_fd, data_peer) < 0 ||
        socket_pair(SOCK_STREAM, &ctx->fence_fd, fence_peer) < 0)
        return -1;
    return setsockopt(ctx->data_fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
}

static int open_channel(display_ctx *ctx)
{
    int data_peer = -1, fence_peer = -1, audio_peer = -1;
    int result = -1, error;
    if (open_data_channel(ctx, &fence_peer, &data_peer) < 0 ||
        socket_pair(SOCK_SEQPACKET, &ctx->audio_fd, &audio_peer) < 0)
        goto out;

    struct ctrl_msg hdr = { .type = CTRL_MSG_CONSUMER_HELLO };
    int fds[] = { ctx->buf_ready_efd, fence_peer, data_peer, ctx->shm_fd, audio_peer };
    result = send_control(ctx, &hdr, sizeof(hdr), fds, 5);
out:
    error = errno;
    if (data_peer >= 0)
        close(data_peer);
    if (fence_peer >= 0)
        close(fence_peer);
    if (audio_peer >= 0)
        close(audio_peer);
    if (result < 0)
        close_channel(ctx);
    errno = error;
    return result;
}

static display_ctx *allocate_ctx(int ctrl_fd, int timeout_ms)
{
    display_ctx *ctx = calloc(1, sizeof(*ctx));
    if (!ctx) {
        if (ctrl_fd >= 0)
            close(ctrl_fd);
        return NULL;
    }

    pthread_mutex_init(&ctx->state_lock, NULL);
    pthread_mutex_init(&ctx->data_lock, NULL);
    pthread_mutex_init(&ctx->resources_lock, NULL);
    atomic_init(&ctx->state, WAITING);
    ctx->generation = 1;
    ctx->ctrl_fd = ctrl_fd;
    ctx->data_fd = ctx->fence_fd = ctx->audio_fd = ctx->buf_ready_efd = ctx->shm_fd = -1;
    ctx->send_timeout_ms = timeout_ms > 0 ? timeout_ms : 250;
    return ctx;
}

int create_display_ctx_direct(display_ctx **out, int peer_fds[DISPLAY_DIRECT_FDS])
{
    if (out)
        *out = NULL;
    if (peer_fds) {
        for (int i = 0; i < DISPLAY_DIRECT_FDS; ++i)
            peer_fds[i] = -1;
    }
    if (!out || !peer_fds) {
        errno = EINVAL;
        return -1;
    }
    display_ctx *ctx = allocate_ctx(-1, 0);
    if (!ctx)
        return -1;
    if (open_data_channel(ctx, &peer_fds[1], &peer_fds[2]) == 0 &&
        (peer_fds[0] = fcntl(ctx->buf_ready_efd, F_DUPFD_CLOEXEC, 0)) >= 0 &&
        (peer_fds[3] = fcntl(ctx->shm_fd, F_DUPFD_CLOEXEC, 0)) >= 0) {
        ctx->state = ACTIVE;
        *out = ctx;
        return 0;
    }
    int error = errno;
    for (int i = 0; i < DISPLAY_DIRECT_FDS; ++i) {
        if (peer_fds[i] >= 0)
            close(peer_fds[i]);
        peer_fds[i] = -1;
    }
    disconnect(ctx);
    errno = error;
    return -1;
}

int connect_to_deamon_with_fd_timeout(display_ctx **out, int ctrl_fd, int timeout_ms)
{
    *out = NULL;
    if (ctrl_fd < 0)
        return -1;
    display_ctx *ctx = allocate_ctx(ctrl_fd, timeout_ms);
    if (!ctx)
        return -1;
    if (open_channel(ctx) < 0) {
        int error = errno;
        disconnect(ctx);
        errno = error;
        return -1;
    }

    *out = ctx;
    return 0;
}

int connect_to_deamon_with_fd(display_ctx **out, int ctrl_fd)
{
    return connect_to_deamon_with_fd_timeout(out, ctrl_fd, 0);
}

int connect_to_deamon(display_ctx **out, const char *socket_path)
{
    return connect_to_deamon_with_fd(out, try_connect_unix(socket_path));
}

void interrupt_display(display_ctx *ctx)
{
    /* The control fd stays open until disconnect, and shutdown can wake a
     * hello send even while the render caller holds state_lock. */
    if (ctx->ctrl_fd >= 0)
        shutdown(ctx->ctrl_fd, SHUT_RDWR);
    pthread_mutex_lock(&ctx->state_lock);
    ctx->state = STOPPED;
    shutdown_channel(ctx);
    pthread_mutex_unlock(&ctx->state_lock);
}

void disconnect(display_ctx *ctx)
{
    if (!ctx)
        return;
    if (ctx->ctrl_fd >= 0)
        close(ctx->ctrl_fd);
    close_channel(ctx);
    free_resources(ctx);
    free(ctx->resources);
    pthread_mutex_destroy(&ctx->resources_lock);
    pthread_mutex_destroy(&ctx->data_lock);
    pthread_mutex_destroy(&ctx->state_lock);
    free(ctx);
}

int set_screen_info(display_ctx *ctx, uint32_t width, uint32_t height,
                    uint32_t format, uint32_t refresh)
{
    if (!ctx || ctx->ctrl_fd < 0) {
        errno = ctx ? ENOTSUP : EINVAL;
        return -1;
    }
    struct screen_info info = { .width = width, .height = height, .format = format,
                                .refresh = refresh };
    struct ctrl_msg header = { .type = CTRL_MSG_SCREEN_INFO, .size = sizeof(info) };
    uint8_t msg[sizeof(header) + sizeof(info)];
    memcpy(msg, &header, sizeof(header));
    memcpy(msg + sizeof(header), &info, sizeof(info));
    return send_control(ctx, msg, sizeof(msg), NULL, 0);
}

static int send_buffers(display_ctx *ctx)
{
    if (ctx->stored_count == 0)
        return 0;
    size_t size = ctx->stored_count * sizeof(struct buf_info);
    struct data_msg hdr = { .type = DATA_MSG_BUFS_READY, .size = size };
    if (send_fds(ctx->data_fd, &hdr, sizeof(hdr), ctx->stored_fds, ctx->stored_count) < 0)
        return -1;
    return send_all(ctx->data_fd, ctx->stored_infos, size);
}

int push_dmabufs(display_ctx *ctx, const int *fds, const struct buf_info *infos, int count)
{
    if (!ctx || count < 0 || ctx->state == STOPPED) {
        errno = ctx ? (ctx->state == STOPPED ? ENOTCONN : EINVAL) : EINVAL;
        return -1;
    }
    if (count > MAX_BUFS)
        count = MAX_BUFS;
    if (count > 0) {
        memcpy(ctx->stored_fds, fds, count * sizeof(*fds));
        memcpy(ctx->stored_infos, infos, count * sizeof(*infos));
    }
    ctx->stored_count = count;
    if (ctx->state != ACTIVE) {
        if (ctx->ctrl_fd < 0) {
            errno = ENOTCONN;
            return -1;
        }
        return 0;
    }

    pthread_mutex_lock(&ctx->data_lock);
    int result;
    if (ctx->state == ACTIVE) {
        result = send_buffers(ctx);
    } else {
        /* The channel was retired between the ACTIVE snapshot above and the
         * write below; report it as a lost connection, not a generic error. */
        result = -1;
        errno = ENOTCONN;
    }
    pthread_mutex_unlock(&ctx->data_lock);
    if (result < 0) {
        /* mark_lost() closes fds, so keep the caller's errno intact. */
        int error = errno;
        mark_lost(ctx, ctx->generation);
        errno = error;
    }
    return result;
}

/* Runs on the render caller, so fallback/ready notifications are ordered and
 * cannot re-enter each other from a failing input or output operation. */
static int prepare_channel(display_ctx *ctx)
{
    if (ctx->ctrl_fd < 0) {
        if (ctx->state != ACTIVE) {
            /* Direct contexts have no control channel to recover through. */
            errno = ENOTCONN;
            return -1;
        }
        return 1;
    }
    if (ctx->state == LOST) {
        if (ctx->fallback_cb && !ctx->fallback_notified) {
            ctx->fallback_notified = true;
            ctx->fallback_cb(ctx->fallback_userdata);
        }
        free_resources(ctx);
        pthread_mutex_lock(&ctx->state_lock);
        if (ctx->state == STOPPED) {
            pthread_mutex_unlock(&ctx->state_lock);
            return -1;
        }
        pthread_mutex_lock(&ctx->data_lock);
        close_channel(ctx);
        ctx->generation++;
        ctx->ready_bytes = 0;
        ctx->buffer_pending = false;
        pthread_mutex_unlock(&ctx->data_lock);
        int result = open_channel(ctx);
        ctx->state = result == 0 ? WAITING : STOPPED;
        pthread_mutex_unlock(&ctx->state_lock);
        if (result < 0)
            return -1;
    }

    if (ctx->state != WAITING)
        return ctx->state == ACTIVE ? 1 : -1;

    ssize_t n = recv(ctx->ctrl_fd, ctx->ready + ctx->ready_bytes,
                     sizeof(ctx->ready) - ctx->ready_bytes, MSG_DONTWAIT);
    if (n < 0 && (errno == EAGAIN || errno == EINTR))
        return 0;
    if (n <= 0) {
        /* A rebuild already notified fallback_cb, and the flag survives the call, so
         * an EAGAIN in between cannot turn one loss into two notifications. */
        if (!ctx->fallback_notified && ctx->state != STOPPED && ctx->fallback_cb) {
            ctx->fallback_notified = true;
            ctx->fallback_cb(ctx->fallback_userdata);
        }
        return -1;
    }
    ctx->ready_bytes += (size_t)n;
    if (ctx->ready_bytes < sizeof(ctx->ready))
        return 0;
    struct ctrl_msg ready;
    memcpy(&ready, ctx->ready, sizeof(ready));
    if (ready.type != CTRL_MSG_FDS_READY || ready.size != 0)
        return -1;

    pthread_mutex_lock(&ctx->data_lock);
    int result = ctx->state == WAITING ? send_buffers(ctx) : -1;
    pthread_mutex_unlock(&ctx->data_lock);
    if (result < 0) {
        mark_lost(ctx, ctx->generation);
        return 0;
    }

    pthread_mutex_lock(&ctx->state_lock);
    bool activated = ctx->state == WAITING;
    if (activated) {
        ctx->state = ACTIVE;
        /* A live channel means the next loss is a new event worth reporting. */
        ctx->fallback_notified = false;
    }
    pthread_mutex_unlock(&ctx->state_lock);
    if (activated && ctx->exit_fallback_cb)
        ctx->exit_fallback_cb(ctx->exit_fallback_userdata);
    return activated ? 1 : -1;
}

int select_dmabuf(display_ctx *ctx, int idx)
{
    int ready = prepare_channel(ctx);
    if (ready <= 0)
        return ready;
    if (idx < 0 || idx >= ctx->stored_count)
        return -1;

    pthread_mutex_lock(&ctx->state_lock);
    int result = 0;
    int saved_errno = 0;
    if (ctx->state == ACTIVE) {
        *ctx->shm_ptr = (uint32_t)idx;
        do {
            result = eventfd_write(ctx->buf_ready_efd, 1);
        } while (result < 0 && errno == EINTR);
        if (result < 0)
            saved_errno = errno;
        ctx->buffer_pending = result == 0;
    } else if (ctx->ctrl_fd < 0) {
        result = -1;
        saved_errno = ENOTCONN;
    }
    pthread_mutex_unlock(&ctx->state_lock);
    if (result < 0)
        errno = saved_errno;
    return result;
}

/* select_dmabuf() publishes buffer_pending under state_lock; clear it the same
 * way so a retiring channel cannot leave a stale pending frame behind. */
static void clear_buffer_pending(display_ctx *ctx)
{
    pthread_mutex_lock(&ctx->state_lock);
    ctx->buffer_pending = false;
    pthread_mutex_unlock(&ctx->state_lock);
}

int wait_render_done(display_ctx *ctx, int stop_fd, int *fence_fd)
{
    if (!fence_fd) {
        errno = EINVAL;
        return -1;
    }
    *fence_fd = -1;
    if (ctx->state == STOPPED) {
        clear_buffer_pending(ctx);
        return -1;
    }
    if (!ctx->buffer_pending)
        return 0;

    /* select/wait share one render caller, which keeps these fds open even
     * when other threads shut the channel down. */
    struct pollfd fds[] = {
        { .fd = ctx->fence_fd, .events = POLLIN },
        { .fd = stop_fd, .events = POLLIN },
        { .fd = ctx->ctrl_fd },
        { .fd = ctx->ctrl_fd < 0 ? ctx->data_fd : -1, .events = POLLRDHUP },
    };
    /* An idle extended output can hold a target until the next repaint.
     * Its data/fence sockets and the stop fd report teardown explicitly. */
    int64_t deadline = ctx->ctrl_fd < 0 ? -1 : now_ms() + 5000;
    int result = poll_until(fds, sizeof(fds) / sizeof(fds[0]), deadline);
    if (ctx->state == STOPPED || fds[1].revents) {
        /* The frame will never complete; drop it so the next call does not
         * poll a dead channel again. */
        clear_buffer_pending(ctx);
        return -1;
    }

    clear_buffer_pending(ctx);
    int received;
    char byte;
    if (result <= 0 || fds[2].revents || fds[3].revents || !(fds[0].revents & POLLIN) ||
        recv_fds(ctx->fence_fd, &byte, sizeof(byte), fence_fd, 1, &received) < 0) {
        mark_lost(ctx, ctx->generation);
        return -1;
    }
    if (ctx->state != ACTIVE) {
        if (*fence_fd >= 0)
            close(*fence_fd);
        *fence_fd = -1;
        return -1;
    }
    return 1;
}

int refresh_done(display_ctx *ctx)
{
    int fd;
    wait_render_done(ctx, -1, &fd);
    return fd;
}

static int send_input(display_ctx *ctx, const struct InputEvent *event,
                      const void *payload, size_t size, const int *fds, int count,
                      uint64_t output_generation, bool require_active)
{
    if (!ctx) {
        errno = EINVAL;
        return -1;
    }
    struct data_msg hdr = { .type = DATA_MSG_INPUT_EVENT, .size = sizeof(*event) };
    struct iovec iov[] = {
        { &hdr, sizeof(hdr) },
        { (void *)event, sizeof(*event) },
        { (void *)payload, size },
    };
    struct msghdr msg = { .msg_iov = iov, .msg_iovlen = size ? 3 : 2 };

    pthread_mutex_lock(&ctx->data_lock);
    uint64_t generation = ctx->generation;
    if (ctx->state != ACTIVE || (output_generation && output_generation != generation)) {
        pthread_mutex_unlock(&ctx->data_lock);
        if (require_active) {
            errno = ENOTCONN;
            return -1;
        }
        return 0;
    }
    ssize_t n;
    do {
        n = sendmsg(ctx->data_fd, &msg, MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR && ctx->state == ACTIVE);
    /* A short timed write leaves a partial frame. Retire this stream. */
    int result = n == (ssize_t)(sizeof(hdr) + sizeof(*event) + size) ? 0 : -1;
    int saved_errno = result < 0 ? (n < 0 ? errno : EIO) : 0;
    if (result == 0 && count > 0) {
        struct data_msg ext = { .type = DATA_MSG_INPUT_EXTEND_FDS };
        result = send_fds(ctx->data_fd, &ext, sizeof(ext), fds, count);
        if (result < 0)
            saved_errno = errno;
    }
    if (result < 0)
        shutdown(ctx->data_fd, SHUT_RDWR);
    pthread_mutex_unlock(&ctx->data_lock);
    if (result < 0) {
        mark_lost(ctx, generation);
        errno = saved_errno;
    }
    return result;
}

int push_input_event(display_ctx *ctx, const struct InputEvent *event)
{
    return send_input(ctx, event, NULL, 0, NULL, 0, 0, false);
}

int send_display_resources(display_ctx *ctx, uint32_t id, uint32_t serial,
                           const int peer_fds[DISPLAY_DIRECT_FDS])
{
    if (!ctx) {
        errno = EINVAL;
        return -1;
    }
    if (peer_fds) {
        for (int i = 0; i < DISPLAY_DIRECT_FDS; ++i) {
            if (peer_fds[i] < 0) {
                errno = EBADF;
                return -1;
            }
        }
    }
    const struct InputEvent event = {
        .type = peer_fds ? INPUT_TYPE_RESOURCE : INPUT_TYPE_RESOURCE_INVALID,
        .resource = { SERVICE_TYPE_DISPLAY, peer_fds ? DISPLAY_DIRECT_FDS : 0, id, serial },
    };
    return send_input(ctx, &event, NULL, 0, peer_fds, event.resource.fdnum, 0, true);
}

int push_input_event_with_length(display_ctx *ctx, const struct InputEvent *event,
                                 void *payload, size_t size)
{
    return send_input(ctx, event, payload, size, NULL, 0, 0, false);
}

static int read_output(display_ctx *ctx, void *destination, size_t size,
                       int timeout_ms, bool payload)
{
    pthread_mutex_lock(&ctx->state_lock);
    uint64_t generation = ctx->generation;
    enum channel_state state = ctx->state;
    bool active = state == ACTIVE && (!payload || ctx->output_generation == generation);
    int fd = active ? fcntl(ctx->data_fd, F_DUPFD_CLOEXEC, 0) : -1;
    pthread_mutex_unlock(&ctx->state_lock);
    if (!active)
        return state == LOST || state == STOPPED ? -1 : 0;
    if (fd < 0) {
        mark_lost(ctx, generation);
        return -1;
    }

    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    int64_t deadline = timeout_ms >= 0 ? now_ms() + timeout_ms : -1;
    size_t offset = 0;
    int result = 1;
    uint8_t discard[4096];
    while (offset < size) {
        int ready = poll_until(&pfd, 1, deadline);
        if (ready <= 0) {
            result = ready == 0 && !payload && offset == 0 ? 0 : -1;
            break;
        }
        uint8_t *buf = destination ? (uint8_t *)destination + offset : discard;
        size_t chunk = size - offset;
        if (!destination && chunk > sizeof(discard))
            chunk = sizeof(discard);
        ssize_t n = recv(fd, buf, chunk, MSG_DONTWAIT);
        if (n > 0) {
            offset += (size_t)n;
            if (offset == size)
                break;
        } else if (n == 0 || (errno != EINTR && errno != EAGAIN)) {
            result = -1;
            break;
        }
        if (deadline >= 0 && now_ms() >= deadline) {
            /* An interrupted or spurious wakeup with no byte received is the
             * same "no data yet" condition as a poll timeout; only a partial
             * header (or an unfinished payload) is fatal. */
            result = !payload && offset == 0 ? 0 : -1;
            break;
        }
    }
    close(fd);
    if (result < 0) {
        mark_lost(ctx, generation);
        return -1;
    }

    pthread_mutex_lock(&ctx->state_lock);
    if (ctx->state != ACTIVE || ctx->generation != generation)
        result = -1;
    else if (result == 1 && !payload)
        ctx->output_generation = generation;
    pthread_mutex_unlock(&ctx->state_lock);
    return result;
}

int poll_output_event(display_ctx *ctx, struct OutputEvent *event, int timeout_ms)
{
    uint8_t buf[sizeof(struct data_msg) + sizeof(*event)];
    int result = read_output(ctx, buf, sizeof(buf), timeout_ms, false);
    if (result != 1)
        return result;
    struct data_msg hdr;
    memcpy(&hdr, buf, sizeof(hdr));
    if (hdr.type != DATA_MSG_OUTPUT_EVENT || hdr.size != sizeof(*event)) {
        mark_lost(ctx, ctx->output_generation);
        return -1;
    }
    memcpy(event, buf + sizeof(hdr), sizeof(*event));
    return 1;
}

int poll_output_event_extend_data(display_ctx *ctx, void *payload, size_t size, int timeout_ms)
{
    return read_output(ctx, payload, size, timeout_ms, true);
}

void handle_unhandled_event(display_ctx *ctx, const struct OutputEvent *event)
{
    if (event->type == OUTPUT_TYPE_CLIPBOARD && event->clipboard.size > 0)
        poll_output_event_extend_data(ctx, NULL, event->clipboard.size, 1000);
}

void allocate_services(display_ctx *ctx, struct service_info *services, int num_services)
{
    if (num_services <= 0)
        return;
    ctx->resources = calloc(num_services, sizeof(*ctx->resources));
    if (!ctx->resources)
        return;
    ctx->services = services;
    ctx->num_services = num_services;
    for (int i = 0; i < num_services; i++)
        ctx->resources[i].type = -1;
}

void handle_resource_request(display_ctx *ctx, struct OutputEvent *event)
{
    /* Snapshot the generation once: a request that raced with a channel
     * rebuild must not allocate a resource for the retired output. */
    pthread_mutex_lock(&ctx->state_lock);
    uint64_t generation = ctx->generation;
    bool current = ctx->state == ACTIVE && ctx->output_generation == generation;
    pthread_mutex_unlock(&ctx->state_lock);
    if (!current)
        return;

    for (int i = 0; i < ctx->num_services; i++) {
        struct service_info *service = &ctx->services[i];
        if (service->type != event->resources_request.type)
            continue;

        pthread_mutex_lock(&ctx->resources_lock);
        if (ctx->state == ACTIVE && ctx->generation == generation &&
            ctx->output_generation == generation) {
            struct resources *res = &ctx->resources[i];
            if (res->type != -1)
                service->free_resource(*res, service->userdata);
            uint32_t args[3];
            memcpy(args, event->resources_request.args, sizeof(args));
            *res = service->allocate_resource(args, service->userdata);
            struct InputEvent input = {
                .type = INPUT_TYPE_RESOURCE,
                .resource = { .type = service->type, .fdnum = res->num },
            };
            send_input(ctx, &input, NULL, 0, res->fds, res->num, ctx->output_generation, false);
        }
        pthread_mutex_unlock(&ctx->resources_lock);
        break;
    }
}

void free_resources(display_ctx *ctx)
{
    pthread_mutex_lock(&ctx->resources_lock);
    for (int i = 0; i < ctx->num_services; i++) {
        if (ctx->resources[i].type != -1) {
            ctx->services[i].free_resource(ctx->resources[i], ctx->services[i].userdata);
            ctx->resources[i] = (struct resources){ .type = -1 };
        }
    }
    pthread_mutex_unlock(&ctx->resources_lock);
}

int set_fallback_callback(display_ctx *ctx, void (*callback)(void *), void *userdata)
{
    ctx->fallback_cb = callback;
    ctx->fallback_userdata = userdata;
    return 0;
}

int set_exit_fallback_callback(display_ctx *ctx, void (*callback)(void *), void *userdata)
{
    ctx->exit_fallback_cb = callback;
    ctx->exit_fallback_userdata = userdata;
    return 0;
}

static int get_channel_fd(display_ctx *ctx, bool audio, bool duplicate)
{
    pthread_mutex_lock(&ctx->state_lock);
    int fd = ctx->state == ACTIVE ? (audio ? ctx->audio_fd : ctx->data_fd) : -1;
    if (fd >= 0 && duplicate)
        fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    pthread_mutex_unlock(&ctx->state_lock);
    return fd;
}

int get_data_fd(display_ctx *ctx) { return get_channel_fd(ctx, false, false); }
int get_audio_fd(display_ctx *ctx) { return get_channel_fd(ctx, true, false); }
int dup_display_data_fd(display_ctx *ctx) { return get_channel_fd(ctx, false, true); }
int dup_display_audio_fd(display_ctx *ctx) { return get_channel_fd(ctx, true, true); }
