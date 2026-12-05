#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
enum {ANW_OPEN=1, ANW_GEOMETRY=2, ANW_CLOSE=4, ANW_POP, ANW_QUEUE, ANW_CANCEL, ANW_EVENT, ANW_CAPS};
struct awl_anw_result {
    int op, status, fence;
    uint32_t handle;
    int32_t geometry[4];
    void *buffer; /* acquired AHB only for first registration */
};
/* Worker owns its Binder/ANW. Completion fd is readable when take() is ready. */
void *awl_anw_worker_create(void *host, uint32_t instance, int *completion_fd);
int awl_anw_submit(void *worker, int op, uint32_t handle, int fence, const int32_t geometry[4]);
int awl_anw_take(void *worker, struct awl_anw_result *result);
void awl_anw_worker_end(void *worker);
void awl_anw_worker_destroy(void *worker);
void awl_anw_buffer_release(void *buffer);
/* Private Binder transaction 16. Called on worker only. */
int awl_anw_host_call(void *host, int op, uint32_t instance, const int32_t geometry[4],
                      int32_t actual[4], void **window, void *events);
#ifdef __cplusplus
}
#endif
