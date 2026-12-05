#pragma once
struct native_handle { int version, numFds, numInts; int data[0]; };
typedef struct native_handle native_handle_t;
typedef const native_handle_t *buffer_handle_t;
