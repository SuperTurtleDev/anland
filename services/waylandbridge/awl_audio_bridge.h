#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* Private Activity control transaction 11. All payload fields are int32.
 * ops: snapshot, count, query, open, start, close-stream, close-endpoint. */
enum { AUDIO_SNAPSHOT = 1, AUDIO_COUNT, AUDIO_QUERY, AUDIO_OPEN,
       AUDIO_START, AUDIO_CLOSE, AUDIO_RELEASE };
struct awl_audio_reply {
    int32_t status, count, values[1024];
    char name[512];
    int fd;
};
void *awl_audio_host_acquire(uint64_t window);
void awl_audio_host_release(void *host);
void awl_audio_call(void *host, int op, int endpoint, int stream,
                    const int32_t args[5], struct awl_audio_reply *reply);
int awl_audio_token(void);
#ifdef __cplusplus
}
#endif
