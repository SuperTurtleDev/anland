#pragma once
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
struct awl_dmabuf_desc {
    uint32_t width, height, format, count, known;
    uint64_t modifier;
    struct { uint32_t offset, stride, known; int fd; } planes[4];
};
/* All returned fds are owned by the caller; metadata failure leaves unknown bits. */
void awl_dmabuf_export(void *ahb, struct awl_dmabuf_desc *desc);
struct wl_resource;
struct awl_dmabuf_table;
struct awl_dmabuf_table *awl_dmabuf_acquire(struct wl_resource *root);
void awl_dmabuf_ref(struct awl_dmabuf_table *table);
uint32_t awl_dmabuf_instance(struct awl_dmabuf_table *table);
void awl_dmabuf_unref(struct awl_dmabuf_table *table);
void awl_dmabuf_created(struct awl_dmabuf_table *table, uint32_t handle, void *ahb);
void awl_dmabuf_closed(struct awl_dmabuf_table *table, uint32_t handle);
#ifdef __cplusplus
}
#endif
