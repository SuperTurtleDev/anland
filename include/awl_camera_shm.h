#pragma once
#include <stdint.h>
#include <stddef.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <string.h>

#define AWL_CAMERA_I420 0x32315559u
#define AWL_CAMERA_NV12 0x3231564eu
/* Bounds shared by the Wayland validator and the Activity writer. */
static inline size_t awl_camera_size(uint32_t format, int w, int h) {
    if ((format != AWL_CAMERA_I420 && format != AWL_CAMERA_NV12) ||
        w <= 0 || h <= 0 || w > 16384 || h > 16384 || (w & 1) || (h & 1)) return 0;
    return (size_t)w * h * 3 / 2;
}
static inline int awl_camera_shm_valid(int fd, size_t size) {
    struct stat st;
    int flags = fcntl(fd, F_GETFL), seals = fcntl(fd, F_GET_SEALS);
    return size && flags >= 0 && (flags & O_ACCMODE) == O_RDWR &&
        seals >= 0 && (seals & F_SEAL_SHRINK) && !(seals & (F_SEAL_WRITE | 0x10 /* FUTURE_WRITE */)) &&
        !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_nlink == 0 && st.st_size >= 0 && (uint64_t)st.st_size >= size;
}
struct awl_camera_plane { const uint8_t *data; size_t size; int row, pixel; };
/* Validate all source planes before touching the destination; handles planar
 * and interleaved Camera2 chroma, padded rows and a short final row. */
static inline int awl_camera_copy(uint8_t *dst, size_t size, uint32_t format,
                                  int w, int h, const struct awl_camera_plane p[3]) {
    size_t needed = awl_camera_size(format, w, h);
    if (!dst || !needed || size < needed) return 0;
    for (int i = 0; i < 3; ++i) {
        size_t cols = i ? w / 2 : w, rows = i ? h / 2 : h;
        if (!p[i].data || p[i].row <= 0 || p[i].pixel <= 0) return 0;
        uint64_t rowbytes = (cols - 1) * (uint64_t)p[i].pixel + 1;
        uint64_t end = (rows - 1) * (uint64_t)p[i].row + rowbytes;
        if (rowbytes > (uint64_t)p[i].row || end > p[i].size) return 0;
    }
    for (int i = 0; i < 3; ++i) {
        int cols = i ? w / 2 : w, rows = i ? h / 2 : h;
        int step = i && format == AWL_CAMERA_NV12 ? 2 : 1;
        size_t offset = !i ? 0 : (size_t)w * h +
            (format == AWL_CAMERA_NV12 ? (size_t)i - 1 : (size_t)(i - 1) * (w / 2) * (h / 2));
        for (int y = 0; y < rows; ++y) {
            uint8_t *to = dst + offset + (size_t)y * cols * step;
            const uint8_t *from = p[i].data + (size_t)y * p[i].row;
            if (step == 1 && p[i].pixel == 1) memcpy(to, from, cols);
            else for (int x = 0; x < cols; ++x) to[x * step] = from[(size_t)x * p[i].pixel];
        }
    }
    return 1;
}
