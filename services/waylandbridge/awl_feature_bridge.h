#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* Returns owned nonblocking completion socket, or -1. Worker owns all inputs. */
int awl_feature_start(uint64_t root, int enabled, const char *id, const char *args);
#ifdef __cplusplus
}
#endif
