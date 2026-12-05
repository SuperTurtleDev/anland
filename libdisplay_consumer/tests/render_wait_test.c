#define _GNU_SOURCE
#include "display_consumer.h"
#include "socket_utils.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#define CHECK(expr) do { \
    if (!(expr)) { \
        fprintf(stderr, "%s:%d: %s (errno=%d)\n", __FILE__, __LINE__, #expr, errno); \
        exit(EXIT_FAILURE); \
    } \
} while (0)

struct session {
    display_ctx *ctx;
    int control;
    int peers[5];
    int dmabuf;
};

static int64_t now_ms(void)
{
    struct timespec now;
    CHECK(clock_gettime(CLOCK_MONOTONIC, &now) == 0);
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static unsigned count_fds(void)
{
    DIR *dir = opendir("/proc/self/fd");
    CHECK(dir);
    unsigned count = 0;
    while (readdir(dir))
        count++;
    closedir(dir);
    return count;
}

static void receive_hello(struct session *session)
{
    struct ctrl_msg hello;
    int count;
    CHECK(recv_fds(session->control, &hello, sizeof(hello), session->peers, 5, &count)
          == (int)sizeof(hello));
    CHECK(hello.type == CTRL_MSG_CONSUMER_HELLO && count == 5);
}

static struct session open_session(void)
{
    struct session session;
    int control[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, control) == 0);
    CHECK(connect_to_deamon_with_fd_timeout(&session.ctx, control[0], 100) == 0);
    session.control = control[1];
    receive_hello(&session);
    session.dmabuf = dup(session.peers[3]);
    CHECK(session.dmabuf >= 0);
    struct buf_info info = { .width = 640, .height = 480 };
    CHECK(push_dmabufs(session.ctx, &session.dmabuf, &info, 1) == 0);
    return session;
}

static void close_peers(struct session *session)
{
    for (int i = 0; i < 5; i++)
        close(session->peers[i]);
}

static void close_session(struct session *session)
{
    close_peers(session);
    close(session->control);
    close(session->dmabuf);
    disconnect(session->ctx);
}

static void fill_send_buffer(int fd)
{
    char data[4096] = {0};
    ssize_t n;
    do {
        n = send(fd, data, sizeof(data), MSG_DONTWAIT);
    } while (n > 0 || (n < 0 && errno == EINTR));
    CHECK(n < 0 && errno == EAGAIN);
}

static void check_control_writes(void)
{
    int control[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, control) == 0);
    struct session session = { .control = control[1] };
    CHECK(connect_to_deamon_with_fd_timeout(&session.ctx, control[0], 50) == 0);
    struct timeval timeout;
    socklen_t len = sizeof(timeout);
    CHECK(getsockopt(control[0], SOL_SOCKET, SO_SNDTIMEO, &timeout, &len) == 0);
    CHECK(timeout.tv_sec == 0 && timeout.tv_usec == 0);
    receive_hello(&session);

    CHECK(set_screen_info(session.ctx, 640, 480, 1, 60000) == 0);
    struct ctrl_msg header;
    struct screen_info screen;
    CHECK(recv_all(session.control, &header, sizeof(header)) == 0);
    CHECK(header.type == CTRL_MSG_SCREEN_INFO && header.size == sizeof(screen));
    CHECK(recv_all(session.control, &screen, sizeof(screen)) == 0);
    CHECK(screen.width == 640 && screen.height == 480 && screen.refresh == 60000);

    fill_send_buffer(control[0]);
    int64_t start = now_ms();
    CHECK(set_screen_info(session.ctx, 640, 480, 1, 60000) == -1 && errno == ETIMEDOUT);
    CHECK(now_ms() - start < 1000);
    close_peers(&session);
    close(session.control);
    disconnect(session.ctx);

    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, control) == 0);
    fill_send_buffer(control[0]);
    start = now_ms();
    CHECK(connect_to_deamon_with_fd_timeout(&session.ctx, control[0], 50) == -1 && errno == ETIMEDOUT);
    CHECK(session.ctx == NULL && now_ms() - start < 1000);
    close(control[1]);
}

static void check_buffer_registration(struct session *session, uint32_t width, uint32_t height)
{
    struct data_msg buffers;
    int dma = -1, received;
    CHECK(recv_fds(session->peers[2], &buffers, sizeof(buffers), &dma, 1, &received)
          == (int)sizeof(buffers));
    CHECK(buffers.type == DATA_MSG_BUFS_READY && received == 1);
    struct buf_info info;
    CHECK(recv_all(session->peers[2], &info, sizeof(info)) == 0);
    CHECK(info.width == width && info.height == height);
    close(dma);
}

static void select_frame(struct session *session)
{
    struct ctrl_msg ready = { .type = CTRL_MSG_FDS_READY };
    /* A control header may arrive in multiple writes. */
    CHECK(send_all(session->control, &ready, 1) == 0);
    CHECK(select_dmabuf(session->ctx, 0) == 0);
    int fence;
    CHECK(wait_render_done(session->ctx, -1, &fence) == 0);
    CHECK(send_all(session->control, (const char *)&ready + 1, sizeof(ready) - 1) == 0);
    CHECK(select_dmabuf(session->ctx, 0) == 0);

    check_buffer_registration(session, 640, 480);
}

static void check_active_buffer_registration(void)
{
    struct session session = open_session();
    select_frame(&session);
    int fence;
    CHECK(send_all(session.peers[1], "F", 1) == 0);
    CHECK(wait_render_done(session.ctx, -1, &fence) == 1 && fence == -1);

    struct buf_info info = { .width = 1280, .height = 720 };
    CHECK(push_dmabufs(session.ctx, &session.dmabuf, &info, 1) == 0);
    check_buffer_registration(&session, 1280, 720);
    CHECK(select_dmabuf(session.ctx, 0) == 0);
    CHECK(send_all(session.peers[1], "F", 1) == 0);
    CHECK(wait_render_done(session.ctx, -1, &fence) == 1 && fence == -1);
    close_session(&session);
}

static void check_frames_and_stop(void)
{
    struct session session = open_session();
    int fence = 42;
    CHECK(wait_render_done(session.ctx, -1, &fence) == 0 && fence == -1);
    /* The fence out-parameter is mandatory. */
    CHECK(wait_render_done(session.ctx, -1, NULL) == -1 && errno == EINVAL);
    select_frame(&session);

    /* A surplus SCM_RIGHTS descriptor can fit in the alignment padding. */
    int source = eventfd(0, EFD_CLOEXEC);
    CHECK(source >= 0);
    int sent[] = { source, source };
    CHECK(send_fds(session.peers[1], "F", 1, sent, 2) == 0);
    CHECK(wait_render_done(session.ctx, -1, &fence) == 1 && fence >= 0);
    CHECK(fcntl(fence, F_GETFD) == FD_CLOEXEC);
    CHECK(eventfd_write(source, 3) == 0);
    eventfd_t value;
    CHECK(eventfd_read(fence, &value) == 0 && value == 3);
    close(fence);
    close(source);

    CHECK(select_dmabuf(session.ctx, 0) == 0);
    CHECK(send_all(session.peers[1], "F", 1) == 0);
    CHECK(wait_render_done(session.ctx, -1, &fence) == 1 && fence == -1);

    CHECK(select_dmabuf(session.ctx, 0) == 0);
    int stop = eventfd(1, EFD_CLOEXEC);
    CHECK(stop >= 0);
    /* When both fds are ready, stop wins and no fence is handed to the caller. */
    CHECK(send_all(session.peers[1], "F", 1) == 0);
    CHECK(wait_render_done(session.ctx, stop, &fence) == -1 && fence == -1);
    /* The aborted frame must be dropped, not polled again on the next call. */
    int64_t start = now_ms();
    CHECK(wait_render_done(session.ctx, -1, &fence) == 0 && fence == -1);
    CHECK(now_ms() - start < 1000);
    close(stop);
    close_session(&session);
}

/* A read timeout means "no output event yet"; it must never retire a live
 * channel (a lost session would turn the next select_dmabuf into a failure). */
static void check_output_timeout_keeps_channel(void)
{
    struct session session = open_session();
    select_frame(&session);
    struct OutputEvent event;
    for (int i = 0; i < 3; i++) {
        CHECK(poll_output_event(session.ctx, &event, 10) == 0);
        CHECK(get_data_fd(session.ctx) >= 0);
    }
    int fence;
    CHECK(send_all(session.peers[1], "F", 1) == 0);
    CHECK(wait_render_done(session.ctx, -1, &fence) == 1 && fence == -1);
    close_session(&session);
}

static void *stop_after_delay(void *arg)
{
    struct session *session = arg;
    usleep(30000);
    interrupt_display(session->ctx);
    return NULL;
}

static void *read_event(void *arg)
{
    struct session *session = arg;
    struct OutputEvent event;
    CHECK(poll_output_event(session->ctx, &event, -1) == -1);
    return NULL;
}

static void check_interrupt(void)
{
    struct session session = open_session();
    select_frame(&session);
    /* The event reader can be stuck partway through a header. */
    CHECK(send_all(session.peers[2], "X", 1) == 0);
    pthread_t stopper, reader;
    CHECK(pthread_create(&reader, NULL, read_event, &session) == 0);
    CHECK(pthread_create(&stopper, NULL, stop_after_delay, &session) == 0);
    int fence;
    int64_t start = now_ms();
    CHECK(wait_render_done(session.ctx, -1, &fence) == -1 && fence == -1);
    CHECK(pthread_join(reader, NULL) == 0);
    CHECK(pthread_join(stopper, NULL) == 0);
    CHECK(now_ms() - start < 1000);
    close_session(&session);
}

static void *signal_stop_fd(void *arg)
{
    int stop = *(int *)arg;
    usleep(30000);
    CHECK(eventfd_write(stop, 1) == 0);
    return NULL;
}

static void check_stop_fd_wakeup(void)
{
    struct session session = open_session();
    select_frame(&session);
    int stop = eventfd(0, EFD_CLOEXEC);
    CHECK(stop >= 0);
    pthread_t signaler;
    CHECK(pthread_create(&signaler, NULL, signal_stop_fd, &stop) == 0);
    int fence;
    int64_t start = now_ms();
    CHECK(wait_render_done(session.ctx, stop, &fence) == -1 && fence == -1);
    CHECK(now_ms() - start < 1000);
    CHECK(pthread_join(signaler, NULL) == 0);
    close(stop);
    close_session(&session);
}

static void count_callback(void *counter)
{
    ++*(int *)counter;
}

static void check_timeout_and_reconnect(void)
{
    struct session session = open_session();
    int fallbacks = 0, connections = 0;
    set_fallback_callback(session.ctx, count_callback, &fallbacks);
    set_exit_fallback_callback(session.ctx, count_callback, &connections);
    select_frame(&session);
    int old_audio = dup_display_audio_fd(session.ctx);
    CHECK(old_audio >= 0);

    int fence;
    int64_t start = now_ms();
    CHECK(wait_render_done(session.ctx, -1, &fence) == -1 && fence == -1);
    CHECK(now_ms() - start >= 4900);
    CHECK(now_ms() - start < 7000);
    CHECK(recv(old_audio, &fence, sizeof(fence), MSG_DONTWAIT) == 0);

    close_peers(&session);
    CHECK(select_dmabuf(session.ctx, 0) == 0);
    CHECK(fallbacks == 1 && connections == 1);
    receive_hello(&session);
    select_frame(&session);
    CHECK(fallbacks == 1 && connections == 2);

    int new_audio = dup_display_audio_fd(session.ctx);
    CHECK(new_audio >= 0);
    CHECK(send_all(session.peers[4], "A", 1) == 0);
    char packet;
    CHECK(recv(new_audio, &packet, 1, MSG_DONTWAIT) == 1 && packet == 'A');
    CHECK(recv(old_audio, &packet, 1, MSG_DONTWAIT) == 0);
    close(old_audio);
    close(new_audio);
    close_session(&session);
}

/* A rebuild reports the loss once. If the rebuilt control channel then dies before
 * the daemon answers, that is the same loss and must not reach fallback_cb again --
 * even though the two reports happen in different prepare_channel() calls. */
static void check_single_fallback_per_rebuild(void)
{
    struct session session = open_session();
    int fallbacks = 0, connections = 0;
    set_fallback_callback(session.ctx, count_callback, &fallbacks);
    set_exit_fallback_callback(session.ctx, count_callback, &connections);
    select_frame(&session);

    /* Kill the data channel so the next registration retires it. */
    struct buf_info info = { .width = 640, .height = 480 };
    close_peers(&session);
    for (int i = 0; i < 5; i++)
        session.peers[i] = -1;
    CHECK(push_dmabufs(session.ctx, &session.dmabuf, &info, 1) == -1);

    /* The rebuild reports the loss once and leaves the channel WAITING. */
    CHECK(select_dmabuf(session.ctx, 0) == 0);
    CHECK(fallbacks == 1);

    /* The rebuilt control channel dies before the daemon answered: same loss. */
    close(session.control);
    session.control = -1;
    CHECK(select_dmabuf(session.ctx, 0) == -1);
    CHECK(fallbacks == 1);
    close_session(&session);
}

static void check_write_timeout(void)
{
    struct session session = open_session();
    select_frame(&session);
    const size_t size = 1024 * 1024;
    char *payload = calloc(1, size);
    CHECK(payload);
    struct InputEvent event = { .type = INPUT_TYPE_CLIPBOARD, .clipboard.size = size };
    int64_t start = now_ms();
    CHECK(push_input_event_with_length(session.ctx, &event, payload, size) == -1);
    CHECK(now_ms() - start < 1000);
    free(payload);
    close_session(&session);
}

int main(void)
{
    unsigned original = count_fds();
    check_control_writes();
    check_active_buffer_registration();
    check_frames_and_stop();
    check_output_timeout_keeps_channel();
    check_interrupt();
    check_stop_fd_wakeup();
    check_timeout_and_reconnect();
    check_single_fallback_per_rebuild();
    check_write_timeout();
    CHECK(count_fds() == original);
    return 0;
}
