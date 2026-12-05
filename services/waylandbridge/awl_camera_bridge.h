#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
enum { CAMERA_SNAPSHOT=1, CAMERA_COUNT, CAMERA_INFO, CAMERA_SPECS, CAMERA_OPEN,
       CAMERA_NEXT=8, CAMERA_CLOSE=9, CAMERA_RELEASE=11, CAMERA_TORCH=12 };
struct awl_camera_reply { int32_t status, count, values[4000]; char name[512]; };
/* fd is borrowed: OPEN passes a result socket, NEXT passes destination SHM. */
void awl_camera_call(void *host, int op, int endpoint, int stream,
                     const int32_t args[6], int fd, struct awl_camera_reply *reply);
#ifdef __cplusplus
}
#endif
