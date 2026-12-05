/* Storage metadata only. Never lock, copy, convert or submit GPU work. */
#include "awl_dmabuf.h"
#include <cstddef>
#include "mapper/IMapper.h"
#include <android/hardware_buffer.h>
#include <dlfcn.h>
#include <glob.h>
#include <fcntl.h>
#include <cstring>
#include <mutex>
#include <unistd.h>
extern "C" const native_handle_t *AHardwareBuffer_getNativeHandle(const AHardwareBuffer *);
namespace {
AIMapper *mapper;
std::once_flag once;
void load_mapper() {
    void *support = dlopen("libvndksupport.so", RTLD_NOW | RTLD_LOCAL);
    auto load = support ? reinterpret_cast<void *(*)(const char *, int)>(dlsym(support, "android_load_sphal_library")) : nullptr;
    glob_t paths{};
    if (glob("/vendor/lib64/hw/mapper.*.so", 0, nullptr, &paths) == 0) {
        for (size_t i = 0; i < paths.gl_pathc; ++i) {
            void *lib = load ? load(paths.gl_pathv[i], RTLD_NOW | RTLD_LOCAL) : dlopen(paths.gl_pathv[i], RTLD_NOW | RTLD_LOCAL);
            auto get = lib ? reinterpret_cast<AIMapper_Error (*)(AIMapper **)>(dlsym(lib, "AIMapper_loadIMapper")) : nullptr;
            AIMapper *candidate = nullptr;
            if (get && get(&candidate) == 0 && candidate && candidate->version >= 5) { mapper = candidate; break; }
            if (lib) dlclose(lib);
        }
    }
    globfree(&paths);
    // The loaded mapper and supporting namespace stay alive for daemon lifetime.
}
struct Reader {
    unsigned char bytes[16384]; size_t pos = 0, size = 0;
    template<class T> bool read(T &v) {
        if (sizeof(v) > size - pos) return false;
        memcpy(&v, bytes + pos, sizeof(v)); pos += sizeof(v); return true;
    }
    bool string(const char *expected = nullptr) {
        int64_t n;
        if (!read(n) || n < 0 || uint64_t(n) > size - pos) return false;
        bool ok = !expected || (strlen(expected) == size_t(n) && !memcmp(bytes + pos, expected, n));
        pos += n; return ok;
    }
    bool metadata(buffer_handle_t b, int type) {
        int32_t n = mapper->v5.getStandardMetadata(b, type, bytes, sizeof(bytes));
        if (n <= 0 || size_t(n) > sizeof(bytes)) return false;
        size = n; pos = 0; int64_t id;
        return string("android.hardware.graphics.common.StandardMetadataType") && read(id) && id == type;
    }
};
}
extern "C" void awl_dmabuf_export(void *ahb, awl_dmabuf_desc *d) {
    memset(d, 0, sizeof(*d));
    for (auto &p : d->planes) p.fd = -1;
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(static_cast<AHardwareBuffer *>(ahb), &desc);
    d->width = desc.width; d->height = desc.height;
    if (desc.width) d->known |= 1;
    if (desc.height) d->known |= 2;
    std::call_once(once, load_mapper);
    if (!mapper) return;
    buffer_handle_t imported = nullptr;
    if (mapper->v5.importBuffer(AHardwareBuffer_getNativeHandle(static_cast<AHardwareBuffer *>(ahb)), &imported) || !imported) return;
    Reader r;
    if (r.metadata(imported, 7) && r.read(d->format)) d->known |= 4;
    if (r.metadata(imported, 8) && r.read(d->modifier)) d->known |= 8;
    int64_t count;
    if (r.metadata(imported, 15) && r.read(count) && count > 0 && count <= 4) {
        d->count = count; d->known |= 16;
        for (auto &p : d->planes) {
            if (&p == d->planes + count) break;
            int64_t components, value;
            bool ok = r.read(components) && components >= 0 && components <= 64;
            for (int64_t j = 0; ok && j < components; ++j)
                ok = r.string() && r.read(value) && r.read(value) && r.read(value);
            int64_t offset, increment, stride;
            if (!ok || !r.read(offset)) break;
            if (offset >= 0 && uint64_t(offset) <= UINT32_MAX) { p.offset = offset; p.known |= 1; }
            if (!r.read(increment) || !r.read(stride)) break;
            if (stride > 0 && uint64_t(stride) <= UINT32_MAX) { p.stride = stride; p.known |= 2; }
            for (int j = 0; ok && j < 5; ++j) ok = r.read(value);
            if (!ok) break;
        }
    }
    // QTI explicitly exposes the allocation fd. Never guess native_handle fd[0].
    int32_t fd = -1;
    const AIMapper_MetadataType type{"QTI", 10012};
    if (mapper->v5.getMetadata(imported, type, &fd, sizeof(fd)) == sizeof(fd) && fd >= 0)
        for (uint32_t i = 0; i < d->count; ++i) d->planes[i].fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    mapper->v5.freeBuffer(imported);
}
