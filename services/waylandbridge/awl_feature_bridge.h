#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
struct awl_feature_reply { uint32_t status; char value[3073]; };
/* op: 0 disable, 1 enable, 2 query.
 * Returns owned nonblocking completion socket, or -1. Worker owns all inputs. */
int awl_feature_start(uint64_t root, int enabled, const char *id, const char *args);
#ifdef __cplusplus
}
#endif
