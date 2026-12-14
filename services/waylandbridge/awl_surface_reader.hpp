#pragma once
#include <android/binder_parcel.h>
#include <android/native_window.h>

// Success transfers one acquired reference and advances over the Surface only.
using AwlSurfaceReader = binder_status_t (*)(const AParcel*, ANativeWindow**);
int awl_run_bridge(AwlSurfaceReader reader);
AwlSurfaceReader awl_native_reader();
