#ifndef _GNU_SOURCE
#define _GNU_SOURCE /* for recvmsg()/SCM_RIGHTS; DE builds already define it */
#endif
#include "socket_utils.h"

#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

ssize_t send_fds_once(int sock, const void *data, size_t data_len,
                     const int *fds, int fd_count, int flags)
{
    flags |= MSG_NOSIGNAL;
    if (fd_count == 0)
        return send(sock, data, data_len, flags);
    if (fd_count < 0) {
        errno = EINVAL;
        return -1;
    }
    struct iovec iov = {
        .iov_base = (void *)data,
        .iov_len  = data_len,
    };

    _Alignas(struct cmsghdr) char cmsg_buf[CMSG_SPACE(sizeof(int) * fd_count)];
    memset(cmsg_buf, 0, sizeof(cmsg_buf));

    struct msghdr msg = {
        .msg_iov        = &iov,
        .msg_iovlen     = 1,
        .msg_control    = cmsg_buf,
        .msg_controllen = sizeof(cmsg_buf),
    };

    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type  = SCM_RIGHTS;
    cmsg->cmsg_len   = CMSG_LEN(sizeof(int) * fd_count);
    memcpy(CMSG_DATA(cmsg), fds, sizeof(int) * fd_count);

    return sendmsg(sock, &msg, flags);
}

int send_fds(int sock, const void *data, size_t data_len,
             const int *fds, int fd_count)
{
    if (fd_count == 0)
        return send_all(sock, data, data_len);
    ssize_t n;
    do {
        n = send_fds_once(sock, data, data_len, fds, fd_count, 0);
    } while (n < 0 && errno == EINTR);
    return (n == (ssize_t)data_len) ? 0 : -1;
}

int recv_fds(int sock, void *data, size_t data_len,
             int *fds, int fd_count, int *fds_received)
{
    *fds_received = 0;
    if (fd_count < 0) {
        errno = EINVAL;
        return -1;
    }
    struct iovec iov = {
        .iov_base = data,
        .iov_len  = data_len,
    };

    _Alignas(struct cmsghdr) char cmsg_buf[CMSG_SPACE(sizeof(int) * fd_count)];
    memset(cmsg_buf, 0, sizeof(cmsg_buf));

    struct msghdr msg = {
        .msg_iov        = &iov,
        .msg_iovlen     = 1,
        .msg_control    = cmsg_buf,
        .msg_controllen = sizeof(cmsg_buf),
    };

    ssize_t n;
    do {
        n = recvmsg(sock, &msg, MSG_CMSG_CLOEXEC);
    } while (n < 0 && errno == EINTR);
    if (n < 0)
        return -1;

    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg;
         cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS ||
            cmsg->cmsg_len < CMSG_LEN(0))
            continue;
        size_t count = (cmsg->cmsg_len - CMSG_LEN(0)) / sizeof(int);
        const int *received = (const int *)CMSG_DATA(cmsg);
        for (size_t i = 0; i < count; i++) {
            if (n > 0 && *fds_received < fd_count)
                fds[(*fds_received)++] = received[i];
            else
                close(received[i]);
        }
    }

    return n > 0 ? (int)n : -1;
}

static int connect_unix_with_flags(const char *path, int flags)
{
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    size_t length = strlen(path);
    if (length >= sizeof(addr.sun_path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    memcpy(addr.sun_path, path, length + 1);

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | flags, 0);
    if (fd < 0)
        return -1;

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        int error = errno;
        close(fd);
        errno = error;
        return -1;
    }
    return fd;
}

int connect_unix(const char *path)
{
    return connect_unix_with_flags(path, 0);
}

int try_connect_unix(const char *path)
{
    int fd = connect_unix_with_flags(path, SOCK_NONBLOCK);
    if (fd < 0)
        return -1;
    int flags = fcntl(fd, F_GETFL);
    if (flags < 0 || fcntl(fd, F_SETFL, flags & ~O_NONBLOCK) < 0) {
        int error = errno;
        close(fd);
        errno = error;
        return -1;
    }
    return fd;
}

int send_all(int fd, const void *buf, size_t len)
{
    const uint8_t *p = buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (n <= 0) {
            if (n < 0 && errno == EINTR)
                continue;
            return -1;
        }
        sent += n;
    }
    return 0;
}

int recv_all(int fd, void *buf, size_t len)
{
    uint8_t *p = buf;
    size_t got = 0;
    while (got < len) {
        ssize_t n = recv(fd, p + got, len - got, 0);
        if (n <= 0) {
            if (n < 0 && errno == EINTR)
                continue;
            return -1;
        }
        got += n;
    }
    return 0;
}
