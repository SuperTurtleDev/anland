#include "awl_surface_reader.hpp"
#include <dlfcn.h>

AwlSurfaceReader awl_native_reader() {
    // Keep the handle for the lifetime of the function pointer. Linking this
    // symbol directly makes the loader reject the whole daemon before main on T.
    static void* library = dlopen("libnativewindow.so", RTLD_NOW | RTLD_LOCAL);
    return library ? reinterpret_cast<AwlSurfaceReader>(
        dlsym(library, "ANativeWindow_readFromParcel")) : nullptr;
}
