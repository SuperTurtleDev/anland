#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
struct awl_feature_reply { uint32_t status; char value[3073]; };
/* op: 0 stop, 1 start, 2 getvar, 3 get fd, 4 setvar (args is the value).
 * id is the service id or the key; the Activity routes it, never the daemon.
 * Returns owned nonblocking completion socket, or -1. Worker owns all inputs.
 * For op 3 the worker attaches one SCM_RIGHTS descriptor when status is ok. */
int awl_feature_start(uint64_t root, int op, const char *id, const char *args);
#ifdef __cplusplus
}
#endif
