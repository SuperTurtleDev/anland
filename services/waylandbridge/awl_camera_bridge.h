#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
enum { CAMERA_SNAPSHOT=1, CAMERA_COUNT, CAMERA_INFO, CAMERA_SPECS,
       CAMERA_OPEN, CAMERA_START, CAMERA_STOP, CAMERA_NEXT, CAMERA_CLOSE,
       CAMERA_RETURN, CAMERA_RELEASE };
struct awl_camera_reply {
    int32_t status, count, values[4000];
    char name[512];
    void *buffer;
};
void awl_camera_call(void *host, int op, int endpoint, int stream,
                     const int32_t args[6], struct awl_camera_reply *reply);
void *awl_camera_lease(void *host, int endpoint, int stream, int frame, void *buffer);
void awl_camera_return(void *lease);
void awl_camera_drop(void *host, int ep, int stream, int frame, void *buffer);
uint64_t awl_camera_buffer_id(void *buffer);
void awl_camera_buffer_ref(void *buffer);
void awl_camera_buffer_unref(void *buffer);
void awl_camera_buffer_size(void *buffer, uint32_t *width, uint32_t *height);
#ifdef __cplusplus
}
#endif
