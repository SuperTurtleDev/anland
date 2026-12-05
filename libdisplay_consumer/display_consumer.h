#ifndef DISPLAY_CONSUMER_H
#define DISPLAY_CONSUMER_H

#include <stdint.h>
#include "../common/protocol.h"

typedef struct display_ctx display_ctx;
/* These functions consume ctrl_fd on both success and failure. */
int connect_to_deamon_with_fd(display_ctx **out, int ctrl_fd);
int connect_to_deamon_with_fd_timeout(display_ctx **out, int ctrl_fd, int timeout_ms);
int  connect_to_deamon(display_ctx **ctx, const char *socket_path);
/* The caller owns all four returned peer fds. Send them once, then close them. */
int create_display_ctx_direct(display_ctx **out, int peer_fds[DISPLAY_DIRECT_FDS]);
/* Complete a display service request on the primary channel. The fds are borrowed. */
int send_display_resources(display_ctx *ctx, uint32_t id, uint32_t serial,
                           const int peer_fds[DISPLAY_DIRECT_FDS]);
/* Wake socket users, then join them before calling disconnect. */
void interrupt_display(display_ctx *ctx);
void disconnect(display_ctx *ctx);
int  set_screen_info(display_ctx *ctx, uint32_t width, uint32_t height, uint32_t format, uint32_t refresh);
/* Buffer registration, selection, and waiting belong to one render caller.
 * Fallback callbacks run during selection. A negative selection result means
 * the caller should re-establish the daemon connection. */
int  push_dmabufs(display_ctx *ctx, const int *fds, const struct buf_info *infos, int count);
int  select_dmabuf(display_ctx *ctx, int idx);
/* 1 = completed (optional owned fence), 0 = no frame pending, -1 = stopped
 * or failed. A negative stop_fd disables cancellation via a separate fd. */
int  wait_render_done(display_ctx *ctx, int stop_fd, int *fence_fd);
int  refresh_done(display_ctx *ctx);
int  push_input_event(display_ctx *ctx, const struct InputEvent *event);
int  push_input_event_with_length(display_ctx *ctx, const struct InputEvent *event, void* payload, size_t size);
int  set_fallback_callback(display_ctx *ctx, void (*on_fallback)(void *), void *userdata);
int  poll_output_event(display_ctx *ctx, struct OutputEvent *event, int timeout_ms);
int  poll_output_event_extend_data(display_ctx *ctx, void* payload, size_t size, int timeout_ms);
int  set_exit_fallback_callback(display_ctx *ctx, void (*on_exit_fallback)(void *), void *userdata);
int  get_data_fd(display_ctx *ctx);
int  get_audio_fd(display_ctx *ctx);
/* Returns a descriptor the caller owns, or -1 when no channel is active. */
int  dup_display_data_fd(display_ctx *ctx);
int  dup_display_audio_fd(display_ctx *ctx);
void handle_unhandled_event(display_ctx *ctx, const struct OutputEvent *event);


struct resources {
    uint32_t service_type;
    int32_t type;
    uint32_t num;
    int* fds;
};
struct service_info {
    uint32_t type;
    //资源分配函数指针
    struct resources (*allocate_resource)(uint32_t* args, void* userdata);//only support 3 args
    void (*free_resource)(struct resources res, void* userdata);
    //透传给上面两个回调的实例上下文(多实例时用于区分是哪个连接;单实例可为 NULL)
    void* userdata;
};
typedef struct service_info service_info;
typedef struct resources resources;
void allocate_services(struct display_ctx *ctx, struct service_info *services, int num_services);
void handle_resource_request(struct display_ctx *ctx, struct OutputEvent *event);
void free_resources(struct display_ctx *ctx);//释放资源，保留服务信息
#endif
