// anland_wayland.cpp — Wayland/ANW transport for the anland KWin backend.
#define _GNU_SOURCE
#include "anland_wayland.h"

#include <wayland-client.h>
#include "wayland-xdg-shell-client-protocol.h"
#include "awl-anw-v1-client-protocol.h"
#include "awl-dmabuf-v1-client-protocol.h"
#include "awl-activity-protocol-v1-client-protocol.h"
#include "awl-feature-protocol-v1-client-protocol.h"

#include <array>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <set>
#include <fcntl.h>
#include <poll.h>
#include <string>
#include <sys/mman.h>
#include <unistd.h>

namespace anland {
namespace {

constexpr int kMaxIndex = 256;
constexpr uint32_t kMaxInstance = 65536;
constexpr int kStartupWidth = 320;
constexpr int kStartupHeight = 240;

struct Buffer {
    bool created = false;
    bool described = false;
    bool closed = false;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t format = 0;
    uint64_t modifier = 0;
    uint32_t planeCount = 0;
    uint32_t known = 0;
    uint32_t planeKnown = 0;
    uint32_t offset = 0;
    uint32_t stride = 0;
    int fd = -1;
};

struct Instance {
    uint32_t id = 0;
    std::array<Buffer, kMaxIndex> buffers;
    int count = 0;
};

} // namespace

struct WaylandClient::Impl {
    WaylandClient *owner = nullptr;
    wl_display *display = nullptr;
    wl_registry *registry = nullptr;
    wl_compositor *compositor = nullptr;
    wl_shm *shm = nullptr;
    xdg_wm_base *wm = nullptr;
    wl_output *output = nullptr;
    wl_seat *seat = nullptr;
    wl_pointer *pointer = nullptr;
    wl_keyboard *keyboard = nullptr;
    wl_touch *touch = nullptr;
    awl_activity_protocol_v1 *activity = nullptr;
    awl_feature_protocol_v1 *feature = nullptr;
    awl_activity_features_v1 *features = nullptr;
    awl_anw_protcol_v1 *anwManager = nullptr;
    awl_dmabuf_protocol_v1 *dmabufManager = nullptr;
    awl_dmabuf_table_v1 *table = nullptr;
    awl_anw_v1 *anw = nullptr;

    wl_surface *surface = nullptr;
    xdg_surface *xdgSurface = nullptr;
    xdg_toplevel *toplevel = nullptr;
    struct RootBuffer {
        Impl *impl = nullptr;
        wl_buffer *buffer = nullptr;
        void *map = nullptr;
        size_t size = 0;
        int width = 0;
        int height = 0;
    };
    std::set<RootBuffer *> rootBuffers;
    RootBuffer *currentRoot = nullptr;
    bool hideCursor = false;

    RootBuffer *createRootBuffer(int w, int h);
    void attachRootBuffer();
    void resizeRootBuffer(int w, int h);

    bool mapped = false;
    bool ready = false;
    bool anwReady = false;
    bool eglEnabled = true;
    bool resizePending = false;
    bool outputReported = false;
    uint32_t rootHi = 0;
    uint32_t rootLo = 0;
    int width = 0;
    int height = 0;
    int refreshMhz = 60000;
    uint32_t anwInstance = 0;
    uint32_t lease = 0;
    uint32_t serial = 1;
    int hdrEnabled = -1;
    int hdrWhite = -1;
    int hdrGain = -1;
    std::string error;

    std::array<std::unique_ptr<Instance>, kMaxInstance> instances;
    struct FeatureOp {
        bool enable = false;
        std::string key;
    };
    std::deque<FeatureOp> featureOps;
    bool featurePending = false;

    Instance *instance(uint32_t id) {
        if (id == 0 || id >= kMaxInstance) return nullptr;
        if (!instances[id]) {
            instances[id] = std::make_unique<Instance>();
            instances[id]->id = id;
        }
        return instances[id].get();
    }

    Instance *currentInstance() {
        return anwInstance ? instance(anwInstance) : nullptr;
    }

    void updateCount(Instance *in) {
        if (!in) return;
        while (in->count < kMaxIndex && in->buffers[in->count].described) ++in->count;
    }

    void maybeFree(uint32_t id) {
        if (id == 0 || id >= kMaxInstance || id == anwInstance) return;
        Instance *in = instances[id].get();
        if (!in) return;
        for (int i = 0; i < kMaxIndex; ++i)
            if (in->buffers[i].created && !in->buffers[i].closed) return;
        instances[id].reset();
    }

    void fail(const char *what) {
        error = what ? what : "wayland error";
    }
};

void rootBufferRelease(void *data, wl_buffer *buffer) {
    auto *rb = static_cast<WaylandClient::Impl::RootBuffer *>(data);
    auto *impl = rb->impl;
    impl->rootBuffers.erase(rb);
    if (impl->currentRoot == rb) impl->currentRoot = nullptr;
    wl_buffer_destroy(buffer);
    if (rb->map) munmap(rb->map, rb->size);
    delete rb;
}
const wl_buffer_listener rootBufferListener = {rootBufferRelease};

WaylandClient::Impl::RootBuffer *WaylandClient::Impl::createRootBuffer(int w, int h) {
    if (w <= 0 || h <= 0 || !shm || !surface) return nullptr;
    const size_t size = static_cast<size_t>(w) * static_cast<size_t>(h) * 4;
    int fd = memfd_create("anland-root", MFD_CLOEXEC);
    if (fd < 0) return nullptr;
    if (ftruncate(fd, static_cast<off_t>(size)) != 0) {
        close(fd);
        return nullptr;
    }
    void *map = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (map == MAP_FAILED) {
        close(fd);
        return nullptr;
    }
    std::memset(map, 0, size);
    wl_shm_pool *pool = wl_shm_create_pool(shm, fd, static_cast<int32_t>(size));
    wl_buffer *buffer = pool ? wl_shm_pool_create_buffer(pool, 0, w, h, w * 4, WL_SHM_FORMAT_XRGB8888) : nullptr;
    if (pool) wl_shm_pool_destroy(pool);
    close(fd);
    if (!buffer) {
        munmap(map, size);
        return nullptr;
    }
    auto *rb = new RootBuffer;
    rb->impl = this;
    rb->buffer = buffer;
    rb->map = map;
    rb->size = size;
    rb->width = w;
    rb->height = h;
    wl_buffer_add_listener(buffer, &rootBufferListener, rb);
    rootBuffers.insert(rb);
    currentRoot = rb;
    return rb;
}

void WaylandClient::Impl::attachRootBuffer() {
    if (!surface || !currentRoot) return;
    wl_surface_attach(surface, currentRoot->buffer, 0, 0);
    wl_surface_damage_buffer(surface, 0, 0, currentRoot->width, currentRoot->height);
    wl_surface_commit(surface);
}

void WaylandClient::Impl::resizeRootBuffer(int w, int h) {
    if (w <= 0 || h <= 0) return;
    if (currentRoot && currentRoot->width == w && currentRoot->height == h) return;
    if (!createRootBuffer(w, h)) return;
    if (mapped) attachRootBuffer();
}

namespace {

WaylandClient::Impl *impl(void *data) { return static_cast<WaylandClient::Impl *>(data); }

extern const wl_seat_listener seatListener;

// ---------------- registry ----------------
void registryGlobal(void *data, wl_registry *registry, uint32_t name, const char *interface, uint32_t version) {
    auto *i = impl(data);
    if (std::strcmp(interface, wl_compositor_interface.name) == 0) {
        i->compositor = static_cast<wl_compositor *>(wl_registry_bind(registry, name, &wl_compositor_interface, version < 4 ? version : 4));
    } else if (std::strcmp(interface, wl_shm_interface.name) == 0) {
        i->shm = static_cast<wl_shm *>(wl_registry_bind(registry, name, &wl_shm_interface, 1));
    } else if (std::strcmp(interface, xdg_wm_base_interface.name) == 0) {
        i->wm = static_cast<xdg_wm_base *>(wl_registry_bind(registry, name, &xdg_wm_base_interface, version < 3 ? version : 3));
    } else if (std::strcmp(interface, wl_output_interface.name) == 0) {
        i->output = static_cast<wl_output *>(wl_registry_bind(registry, name, &wl_output_interface, version < 3 ? version : 3));
    } else if (std::strcmp(interface, wl_seat_interface.name) == 0) {
        i->seat = static_cast<wl_seat *>(wl_registry_bind(registry, name, &wl_seat_interface, version < 5 ? version : 5));
        wl_seat_add_listener(i->seat, &seatListener, i);
    } else if (std::strcmp(interface, awl_activity_protocol_v1_interface.name) == 0) {
        i->activity = static_cast<awl_activity_protocol_v1 *>(wl_registry_bind(registry, name, &awl_activity_protocol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_feature_protocol_v1_interface.name) == 0) {
        i->feature = static_cast<awl_feature_protocol_v1 *>(wl_registry_bind(registry, name, &awl_feature_protocol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_anw_protcol_v1_interface.name) == 0) {
        i->anwManager = static_cast<awl_anw_protcol_v1 *>(wl_registry_bind(registry, name, &awl_anw_protcol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_dmabuf_protocol_v1_interface.name) == 0) {
        i->dmabufManager = static_cast<awl_dmabuf_protocol_v1 *>(wl_registry_bind(registry, name, &awl_dmabuf_protocol_v1_interface, 1));
    }
}

void registryRemove(void *, wl_registry *, uint32_t) {}

const wl_registry_listener registryListener = {registryGlobal, registryRemove};

// ---------------- xdg ----------------
void wmPing(void *, xdg_wm_base *wm, uint32_t serial) { xdg_wm_base_pong(wm, serial); }
const xdg_wm_base_listener wmListener = {wmPing};

void surfaceConfigure(void *data, xdg_surface *surface, uint32_t serial) {
    auto *i = impl(data);
    xdg_surface_ack_configure(surface, serial);
    if (!i->mapped && i->currentRoot) {
        i->attachRootBuffer();
        i->mapped = true;
    }
}
const xdg_surface_listener surfaceListener = {surfaceConfigure};

void toplevelConfigure(void *data, xdg_toplevel *, int32_t width, int32_t height, wl_array *) {
    auto *i = impl(data);
    if (width > 0 && height > 0 && (width != i->width || height != i->height)) {
        i->width = width;
        i->height = height;
        i->resizeRootBuffer(width, height);
        if (i->owner->onOutputChanged) i->owner->onOutputChanged();
    }
}

void toplevelClose(void *data, xdg_toplevel *) {
    auto *i = impl(data);
    i->fail("toplevel closed");
}
const xdg_toplevel_listener toplevelListener = {toplevelConfigure, toplevelClose, nullptr, nullptr};

// ---------------- output ----------------
void outputGeometry(void *, wl_output *, int32_t, int32_t, int32_t, int32_t, int32_t, const char *, const char *, int32_t) {}
void outputMode(void *data, wl_output *, uint32_t flags, int32_t, int32_t, int32_t refresh) {
    auto *i = impl(data);
    if ((flags & WL_OUTPUT_MODE_CURRENT) && refresh > 0 && refresh != i->refreshMhz) {
        i->refreshMhz = refresh;
        if (i->owner->onOutputChanged) i->owner->onOutputChanged();
    }
}
void outputDone(void *, wl_output *) {}
void outputScale(void *, wl_output *, int32_t) {}
const wl_output_listener outputListener = {outputGeometry, outputMode, outputDone, outputScale, nullptr, nullptr};

// ---------------- dmabuf table ----------------
void tableCreated(void *data, awl_dmabuf_table_v1 *, uint32_t handle, uint32_t width, uint32_t height,
                  uint32_t format, uint32_t modifierHi, uint32_t modifierLo, uint32_t planeCount, uint32_t known) {
    auto *i = impl(data);
    if ((handle >> 24) != 2 || (handle & 0xff) >= kMaxIndex) {
        i->fail("invalid dmabuf handle");
        return;
    }
    Instance *in = i->instance((handle >> 8) & 0xffff);
    if (!in) {
        i->fail("invalid dmabuf instance");
        return;
    }
    Buffer &b = in->buffers[handle & 0xff];
    b.created = true;
    b.width = width;
    b.height = height;
    b.format = format;
    b.modifier = (static_cast<uint64_t>(modifierHi) << 32) | modifierLo;
    b.planeCount = planeCount;
    b.known = known;
}

void tablePlane(void *data, awl_dmabuf_table_v1 *, uint32_t handle, uint32_t index,
                uint32_t offset, uint32_t stride, uint32_t known) {
    auto *i = impl(data);
    if ((handle & 0xff) >= kMaxIndex) return;
    Instance *in = i->instances[(handle >> 8) & 0xffff].get();
    if (!in) return;
    Buffer &b = in->buffers[handle & 0xff];
    if (index == 0) {
        b.offset = offset;
        b.stride = stride;
        b.planeKnown = known;
    }
}

void tablePlaneFd(void *data, awl_dmabuf_table_v1 *, uint32_t handle, uint32_t index, int32_t fd) {
    auto *i = impl(data);
    if ((handle & 0xff) >= kMaxIndex) {
        close(fd);
        return;
    }
    Instance *in = i->instances[(handle >> 8) & 0xffff].get();
    if (!in) {
        close(fd);
        return;
    }
    Buffer &b = in->buffers[handle & 0xff];
    if (index == 0) {
        if (b.fd >= 0) close(b.fd);
        b.fd = fd;
    } else {
        close(fd);
    }
}

void tableCreatedDone(void *data, awl_dmabuf_table_v1 *, uint32_t handle) {
    auto *i = impl(data);
    if ((handle & 0xff) >= kMaxIndex) return;
    Instance *in = i->instances[(handle >> 8) & 0xffff].get();
    if (!in) return;
    in->buffers[handle & 0xff].described = true;
    i->updateCount(in);
    if (((handle >> 8) & 0xffff) == i->anwInstance && i->owner->onBufferCreated)
        i->owner->onBufferCreated(handle);
}

void tableClosed(void *data, awl_dmabuf_table_v1 *, uint32_t handle) {
    auto *i = impl(data);
    if ((handle & 0xff) >= kMaxIndex) return;
    Instance *in = i->instances[(handle >> 8) & 0xffff].get();
    if (!in) return;
    Buffer &b = in->buffers[handle & 0xff];
    b.closed = true;
    if (b.fd >= 0) {
        close(b.fd);
        b.fd = -1;
    }
    if (i->owner->onBufferClosed) i->owner->onBufferClosed(handle);
    i->maybeFree((handle >> 8) & 0xffff);
}
const awl_dmabuf_table_v1_listener tableListener = {tableCreated, tablePlane, tablePlaneFd, tableCreatedDone, tableClosed};


// ---------------- wl_seat input ----------------
void updateSeat(WaylandClient::Impl *i, uint32_t caps);

void seatCapabilities(void *data, wl_seat *, uint32_t caps) {
    updateSeat(impl(data), caps);
}
void seatName(void *, wl_seat *, const char *) {}
const wl_seat_listener seatListener = {seatCapabilities, seatName};

void pointerEnter(void *data, wl_pointer *pointer, uint32_t serial, wl_surface *, wl_fixed_t x, wl_fixed_t y) {
    auto *i = impl(data);
    if (i->hideCursor && pointer) {
        wl_pointer_set_cursor(pointer, serial, nullptr, 0, 0);
    }
    if (i->owner->input.pointerEnter) i->owner->input.pointerEnter(serial, wl_fixed_to_double(x), wl_fixed_to_double(y));
}
void pointerLeave(void *data, wl_pointer *, uint32_t, wl_surface *) {
    auto *i = impl(data);
    if (i->owner->input.pointerLeave) i->owner->input.pointerLeave();
}
void pointerMotion(void *data, wl_pointer *, uint32_t, wl_fixed_t x, wl_fixed_t y) {
    auto *i = impl(data);
    if (i->owner->input.pointerMotion) i->owner->input.pointerMotion(wl_fixed_to_double(x), wl_fixed_to_double(y));
}
void pointerButton(void *data, wl_pointer *, uint32_t, uint32_t, uint32_t button, uint32_t state) {
    auto *i = impl(data);
    if (i->owner->input.pointerButton) i->owner->input.pointerButton(button, state != 0);
}
void pointerAxis(void *data, wl_pointer *, uint32_t, uint32_t axis, wl_fixed_t value) {
    auto *i = impl(data);
    if (i->owner->input.pointerAxis) i->owner->input.pointerAxis(axis, wl_fixed_to_double(value));
}
void pointerFrame(void *data, wl_pointer *) {
    auto *i = impl(data);
    if (i->owner->input.pointerFrame) i->owner->input.pointerFrame();
}
const wl_pointer_listener pointerListener = {pointerEnter, pointerLeave, pointerMotion, pointerButton, pointerAxis, pointerFrame};

void keyboardKeymap(void *data, wl_keyboard *, uint32_t format, int32_t fd, uint32_t size) {
    auto *i = impl(data);
    if (i->owner->input.keyboardKeymap) i->owner->input.keyboardKeymap(fd, size, format);
    else close(fd);
}
void keyboardEnter(void *data, wl_keyboard *, uint32_t, wl_surface *, wl_array *) {
    auto *i = impl(data);
    if (i->owner->input.keyboardEnter) i->owner->input.keyboardEnter();
}
void keyboardLeave(void *data, wl_keyboard *, uint32_t, wl_surface *) {
    auto *i = impl(data);
    if (i->owner->input.keyboardLeave) i->owner->input.keyboardLeave();
}
void keyboardKey(void *data, wl_keyboard *, uint32_t, uint32_t, uint32_t key, uint32_t state) {
    auto *i = impl(data);
    if (i->owner->input.keyboardKey) i->owner->input.keyboardKey(key, state != 0);
}
void keyboardModifiers(void *data, wl_keyboard *, uint32_t, uint32_t depressed, uint32_t latched, uint32_t locked, uint32_t group) {
    auto *i = impl(data);
    if (i->owner->input.keyboardModifiers) i->owner->input.keyboardModifiers(depressed, latched, locked, group);
}
void keyboardRepeat(void *, wl_keyboard *, int32_t, int32_t) {}
const wl_keyboard_listener keyboardListener = {keyboardKeymap, keyboardEnter, keyboardLeave, keyboardKey, keyboardModifiers, keyboardRepeat};

void touchDown(void *data, wl_touch *, uint32_t, uint32_t, wl_surface *, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    auto *i = impl(data);
    if (i->owner->input.touchDown) i->owner->input.touchDown(static_cast<uint32_t>(id), wl_fixed_to_double(x), wl_fixed_to_double(y));
}
void touchUp(void *data, wl_touch *, uint32_t, uint32_t, int32_t id) {
    auto *i = impl(data);
    if (i->owner->input.touchUp) i->owner->input.touchUp(static_cast<uint32_t>(id));
}
void touchMotion(void *data, wl_touch *, uint32_t, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    auto *i = impl(data);
    if (i->owner->input.touchMotion) i->owner->input.touchMotion(static_cast<uint32_t>(id), wl_fixed_to_double(x), wl_fixed_to_double(y));
}
void touchFrame(void *data, wl_touch *) {
    auto *i = impl(data);
    if (i->owner->input.touchFrame) i->owner->input.touchFrame();
}
void touchCancel(void *data, wl_touch *) {
    auto *i = impl(data);
    if (i->owner->input.touchCancel) i->owner->input.touchCancel();
}
const wl_touch_listener touchListener = {touchDown, touchUp, touchMotion, touchFrame, touchCancel};

void updateSeat(WaylandClient::Impl *i, uint32_t caps) {
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !i->pointer) {
        i->pointer = wl_seat_get_pointer(i->seat);
        wl_pointer_add_listener(i->pointer, &pointerListener, i);
    } else if (!(caps & WL_SEAT_CAPABILITY_POINTER) && i->pointer) {
        wl_pointer_destroy(i->pointer);
        i->pointer = nullptr;
    }
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !i->keyboard) {
        i->keyboard = wl_seat_get_keyboard(i->seat);
        wl_keyboard_add_listener(i->keyboard, &keyboardListener, i);
    } else if (!(caps & WL_SEAT_CAPABILITY_KEYBOARD) && i->keyboard) {
        wl_keyboard_destroy(i->keyboard);
        i->keyboard = nullptr;
    }
    if ((caps & WL_SEAT_CAPABILITY_TOUCH) && !i->touch) {
        i->touch = wl_seat_get_touch(i->seat);
        wl_touch_add_listener(i->touch, &touchListener, i);
    } else if (!(caps & WL_SEAT_CAPABILITY_TOUCH) && i->touch) {
        wl_touch_destroy(i->touch);
        i->touch = nullptr;
    }
}

// ---------------- activity ----------------
void sendNextFeatureOp(WaylandClient::Impl *i) {
    if (!i->features || i->featurePending || i->featureOps.empty()) return;
    auto op = i->featureOps.front();
    i->featureOps.pop_front();
    i->featurePending = true;
    if (op.enable) {
        awl_activity_features_v1_enable(i->features, i->serial++, "awl:nested-compsitor-services", "{}");
    } else {
        awl_activity_features_v1_query(i->features, i->serial++, op.key.c_str());
    }
}

void featureValue(void *data, awl_activity_features_v1 *, uint32_t, const char *key, uint32_t status, const char *value) {
    auto *i = impl(data);
    if (status == 0 && key && value) {
        char *end = nullptr;
        long parsed = std::strtol(value, &end, 10);
        if (end != value) {
            if (std::strcmp(key, "awl:hdr:enable") == 0) i->hdrEnabled = parsed != 0 ? 1 : 0;
            else if (std::strcmp(key, "awl:hdr:hdrw") == 0) i->hdrWhite = static_cast<int>(parsed);
            else if (std::strcmp(key, "awl:hdr:hdrg") == 0) i->hdrGain = static_cast<int>(parsed);
        }
    }
    i->featurePending = false;
    sendNextFeatureOp(i);
}

void featureResult(void *data, awl_activity_features_v1 *, uint32_t, const char *, uint32_t) {
    auto *i = impl(data);
    i->featurePending = false;
    sendNextFeatureOp(i);
}
const awl_activity_features_v1_listener featureListener = {featureResult, featureValue};

void activityReady(void *data, awl_activity_protocol_v1 *, wl_surface *root, uint32_t hi, uint32_t lo, uint32_t egl) {
    auto *i = impl(data);
    if (root != i->surface) return;
    i->ready = true;
    i->rootHi = hi;
    i->rootLo = lo;
    i->eglEnabled = egl != 0;
    // Let the compositor submit set_egl/create_anw before the (possibly slow)
    // Activity feature queries: the first frame must not wait for HDR keys.
    if (i->owner->onActivityReady) i->owner->onActivityReady();
    if (i->feature) {
        if (i->features) awl_activity_features_v1_destroy(i->features);
        i->features = awl_feature_protocol_v1_get_activity(i->feature, i->surface);
        if (i->features) {
            awl_activity_features_v1_add_listener(i->features, &featureListener, i);
            i->featureOps.clear();
            i->featureOps.push_back({false, "awl:hdr:enable"});
            i->featureOps.push_back({false, "awl:hdr:hdrw"});
            i->featureOps.push_back({false, "awl:hdr:hdrg"});
            i->featureOps.push_back({true, {}});
            i->featurePending = false;
            sendNextFeatureOp(i);
        }
    }
}

void activityLeft(void *data, awl_activity_protocol_v1 *, uint32_t hi, uint32_t lo) {
    auto *i = impl(data);
    if (hi != i->rootHi || lo != i->rootLo) return;
    i->ready = false;
    if (i->features) {
        awl_activity_features_v1_destroy(i->features);
        i->features = nullptr;
    }
    i->featureOps.clear();
    i->featurePending = false;
    if (i->owner->onActivityLeft) i->owner->onActivityLeft();
}

void activityEglResult(void *data, awl_activity_protocol_v1 *, uint32_t serial, uint32_t, uint32_t,
                       uint32_t status, uint32_t enabled) {
    auto *i = impl(data);
    if (status == 0) i->eglEnabled = enabled != 0;
    if (i->owner->onEglResult) i->owner->onEglResult(serial, status, enabled != 0);
}
const awl_activity_protocol_v1_listener activityListener = {activityReady, activityLeft, activityEglResult};

// ---------------- ANW ----------------
void anwReady(void *data, awl_anw_v1 *, uint32_t instance, uint32_t width, uint32_t height) {
    auto *i = impl(data);
    i->anwInstance = instance;
    i->anwReady = true;
    i->width = static_cast<int>(width);
    i->height = static_cast<int>(height);
    i->instance(instance);
    i->resizeRootBuffer(static_cast<int>(width), static_cast<int>(height));
    if (i->owner->onAnwReady) i->owner->onAnwReady();
    if (i->owner->onOutputChanged) i->owner->onOutputChanged();
}

void anwConfigured(void *data, awl_anw_v1 *, uint32_t, int32_t, int32_t, uint32_t width, uint32_t height, uint32_t) {
    auto *i = impl(data);
    if (width && height && (static_cast<int>(width) != i->width || static_cast<int>(height) != i->height)) {
        i->width = static_cast<int>(width);
        i->height = static_cast<int>(height);
        // ANW storage is tied to the root content size: replace the swapchain
        // instead of trying to reuse old-size buffers.
        i->resizePending = true;
        if (i->owner->onOutputChanged) i->owner->onOutputChanged();
    }
}

void anwPopped(void *data, awl_anw_v1 *, uint32_t, uint32_t handle) {
    auto *i = impl(data);
    if (((handle >> 8) & 0xffff) != i->anwInstance || (handle & 0xff) >= kMaxIndex) {
        i->fail("popped handle does not belong to current ANW");
        return;
    }
    i->lease = handle;
    if (i->owner->onPopped) i->owner->onPopped(handle, -1);
    else if (i->anw) {
        awl_anw_v1_cancel(i->anw, i->serial++, handle);
        i->lease = 0;
    }
}

void anwPoppedFenced(void *data, awl_anw_v1 *, uint32_t, uint32_t handle, int32_t fd) {
    auto *i = impl(data);
    if (((handle >> 8) & 0xffff) != i->anwInstance || (handle & 0xff) >= kMaxIndex) {
        if (fd >= 0) close(fd);
        i->fail("popped handle does not belong to current ANW");
        return;
    }
    i->lease = handle;
    if (i->owner->onPopped) {
        i->owner->onPopped(handle, fd);
    } else {
        if (i->anw) awl_anw_v1_cancel_fenced(i->anw, i->serial++, handle, fd);
        else if (fd >= 0) close(fd);
        i->lease = 0;
    }
}

void anwDone(void *data, awl_anw_v1 *, uint32_t serial, uint32_t status) {
    auto *i = impl(data);
    if (i->owner->onDone) i->owner->onDone(serial, status);
}

void anwEnded(void *data, awl_anw_v1 *, uint32_t reason) {
    auto *i = impl(data);
    i->anwReady = false;
    if (i->owner->onAnwEnded) i->owner->onAnwEnded(reason);
}

void anwFormat(void *, awl_anw_v1 *, uint32_t, uint32_t, uint32_t) {}
const awl_anw_v1_listener anwListener = {anwReady, anwConfigured, anwPopped, anwPoppedFenced, anwDone, anwEnded, anwFormat};

} // namespace

WaylandClient::WaylandClient() : m_impl(std::make_unique<Impl>()) { m_impl->owner = this; }
WaylandClient::~WaylandClient() { disconnect(); }

bool WaylandClient::connect(const char *displayName) {
    if (m_impl->display) return true;
    m_impl->display = wl_display_connect(displayName);
    if (!m_impl->display) {
        m_impl->fail("wl_display_connect failed");
        return false;
    }
    m_impl->registry = wl_display_get_registry(m_impl->display);
    wl_registry_add_listener(m_impl->registry, &registryListener, m_impl.get());
    if (wl_display_roundtrip(m_impl->display) < 0) {
        m_impl->fail("registry roundtrip failed");
        disconnect();
        return false;
    }
    if (!m_impl->compositor || !m_impl->shm || !m_impl->wm || !m_impl->output ||
        !m_impl->activity || !m_impl->feature || !m_impl->anwManager || !m_impl->dmabufManager) {
        m_impl->fail("daemon is missing required globals");
        disconnect();
        return false;
    }
    wl_output_add_listener(m_impl->output, &outputListener, m_impl.get());
    awl_activity_protocol_v1_add_listener(m_impl->activity, &activityListener, m_impl.get());

    // Root xdg toplevel.  The startup buffer is only for auto-attach: the ANW
    // Surface sits above it and the daemon EGL is disabled after Activity ready.
    m_impl->surface = wl_compositor_create_surface(m_impl->compositor);
    m_impl->xdgSurface = xdg_wm_base_get_xdg_surface(m_impl->wm, m_impl->surface);
    xdg_surface_add_listener(m_impl->xdgSurface, &surfaceListener, m_impl.get());
    m_impl->toplevel = xdg_surface_get_toplevel(m_impl->xdgSurface);
    xdg_toplevel_add_listener(m_impl->toplevel, &toplevelListener, m_impl.get());
    xdg_toplevel_set_title(m_impl->toplevel, "Anland KDE Plasma");
    xdg_toplevel_set_app_id(m_impl->toplevel, "org.kde.plasmashell");

    if (!m_impl->createRootBuffer(kStartupWidth, kStartupHeight)) {
        m_impl->fail("create root buffer failed");
        disconnect();
        return false;
    }

    wl_surface_commit(m_impl->surface);

    m_impl->table = awl_dmabuf_protocol_v1_get_table(m_impl->dmabufManager, m_impl->surface);
    if (!m_impl->table) {
        m_impl->fail("get_table failed");
        disconnect();
        return false;
    }
    awl_dmabuf_table_v1_add_listener(m_impl->table, &tableListener, m_impl.get());

    if (wl_display_roundtrip(m_impl->display) < 0) {
        m_impl->fail("initial roundtrip failed");
        disconnect();
        return false;
    }
    return true;
}

void WaylandClient::disconnect() {
    if (!m_impl) return;
    if (m_impl->anw) {
        awl_anw_v1_destroy(m_impl->anw);
        m_impl->anw = nullptr;
    }
    if (m_impl->table) {
        awl_dmabuf_table_v1_destroy(m_impl->table);
        m_impl->table = nullptr;
    }
    if (m_impl->features) {
        awl_activity_features_v1_destroy(m_impl->features);
        m_impl->features = nullptr;
    }
    if (m_impl->activity) awl_activity_protocol_v1_destroy(m_impl->activity);
    if (m_impl->feature) awl_feature_protocol_v1_destroy(m_impl->feature);
    if (m_impl->anwManager) awl_anw_protcol_v1_destroy(m_impl->anwManager);
    if (m_impl->dmabufManager) awl_dmabuf_protocol_v1_destroy(m_impl->dmabufManager);
    if (m_impl->toplevel) xdg_toplevel_destroy(m_impl->toplevel);
    if (m_impl->xdgSurface) xdg_surface_destroy(m_impl->xdgSurface);
    if (m_impl->surface) wl_surface_destroy(m_impl->surface);
    for (auto *rb : m_impl->rootBuffers) {
        if (rb->buffer) wl_buffer_destroy(rb->buffer);
        if (rb->map) munmap(rb->map, rb->size);
        delete rb;
    }
    m_impl->rootBuffers.clear();
    m_impl->currentRoot = nullptr;
    if (m_impl->touch) wl_touch_destroy(m_impl->touch);
    if (m_impl->keyboard) wl_keyboard_destroy(m_impl->keyboard);
    if (m_impl->pointer) wl_pointer_destroy(m_impl->pointer);
    if (m_impl->seat) wl_seat_destroy(m_impl->seat);
    if (m_impl->output) wl_output_destroy(m_impl->output);
    if (m_impl->wm) xdg_wm_base_destroy(m_impl->wm);
    if (m_impl->shm) wl_shm_destroy(m_impl->shm);
    if (m_impl->compositor) wl_compositor_destroy(m_impl->compositor);
    if (m_impl->registry) wl_registry_destroy(m_impl->registry);
    if (m_impl->display) wl_display_disconnect(m_impl->display);
    for (auto &in : m_impl->instances) {
        if (!in) continue;
        for (auto &b : in->buffers)
            if (b.fd >= 0) close(b.fd);
    }
    for (auto &in : m_impl->instances) in.reset();
    m_impl->display = nullptr;
    m_impl->registry = nullptr;
    m_impl->compositor = nullptr;
    m_impl->shm = nullptr;
    m_impl->wm = nullptr;
    m_impl->output = nullptr;
    m_impl->seat = nullptr;
    m_impl->pointer = nullptr;
    m_impl->keyboard = nullptr;
    m_impl->touch = nullptr;
    m_impl->activity = nullptr;
    m_impl->feature = nullptr;
    m_impl->features = nullptr;
    m_impl->anwManager = nullptr;
    m_impl->dmabufManager = nullptr;
    m_impl->table = nullptr;
    m_impl->anw = nullptr;
    m_impl->surface = nullptr;
    m_impl->xdgSurface = nullptr;
    m_impl->toplevel = nullptr;

    m_impl->mapped = false;
    m_impl->ready = false;
    m_impl->anwReady = false;
    m_impl->anwInstance = 0;
    m_impl->lease = 0;
    m_impl->resizePending = false;
    m_impl->featureOps.clear();
    m_impl->featurePending = false;
}

bool WaylandClient::connected() const { return m_impl && m_impl->display; }
int WaylandClient::fd() const { return m_impl && m_impl->display ? wl_display_get_fd(m_impl->display) : -1; }

bool WaylandClient::flush() {
    if (!m_impl || !m_impl->display) return false;
    if (wl_display_flush(m_impl->display) < 0 && errno != EAGAIN) {
        m_impl->fail("display flush failed");
        return false;
    }
    return true;
}

int WaylandClient::dispatch(int timeoutMs) {
    if (!m_impl || !m_impl->display) return -1;
    if (wl_display_dispatch_pending(m_impl->display) < 0) {
        m_impl->fail("dispatch pending failed");
        return -1;
    }
    if (wl_display_flush(m_impl->display) < 0 && errno != EAGAIN) {
        m_impl->fail("display flush failed");
        return -1;
    }
    struct pollfd p = {wl_display_get_fd(m_impl->display), POLLIN, 0};
    int n = poll(&p, 1, timeoutMs);
    if (n < 0) {
        if (errno == EINTR) return 0;
        m_impl->fail("poll failed");
        return -1;
    }
    if (n == 0) return 0;
    if (p.revents & POLLIN) {
        if (wl_display_dispatch(m_impl->display) < 0) {
            m_impl->fail("display dispatch failed");
            return -1;
        }
    } else if (p.revents & (POLLERR | POLLHUP)) {
        m_impl->fail("display disconnected");
        return -1;
    }
    return 0;
}

bool WaylandClient::activityReady() const { return m_impl && m_impl->ready; }
bool WaylandClient::eglEnabled() const { return m_impl && m_impl->eglEnabled; }
int WaylandClient::width() const { return m_impl ? m_impl->width : 0; }
int WaylandClient::height() const { return m_impl ? m_impl->height : 0; }
int WaylandClient::refreshMhz() const { return m_impl ? m_impl->refreshMhz : 60000; }

bool WaylandClient::anwReady() const { return m_impl && m_impl->anwReady; }
bool WaylandClient::hasAnw() const { return m_impl && m_impl->anw; }
bool WaylandClient::hasLease() const { return m_impl && m_impl->lease != 0; }
uint32_t WaylandClient::currentHandle() const { return m_impl ? m_impl->lease : 0; }
int WaylandClient::currentIndex() const { return m_impl && m_impl->lease ? static_cast<int>(m_impl->lease & 0xff) : -1; }
bool WaylandClient::resizePending() const { return m_impl && m_impl->resizePending; }
uint32_t WaylandClient::anwInstance() const { return m_impl ? m_impl->anwInstance : 0; }

bool WaylandClient::createAnw() {
    if (!m_impl || !m_impl->anwManager || !m_impl->surface || !m_impl->table) return false;
    if (m_impl->anw) return true;
    m_impl->anw = awl_anw_protcol_v1_create_anw(m_impl->anwManager, m_impl->surface);
    if (!m_impl->anw) {
        m_impl->fail("create_anw failed");
        return false;
    }
    awl_anw_v1_add_listener(m_impl->anw, &anwListener, m_impl.get());
    m_impl->anwReady = false;
    return true;
}

bool WaylandClient::destroyAnw() {
    if (!m_impl || !m_impl->anw) return true;
    if (m_impl->lease != 0) return false;
    awl_anw_v1_destroy(m_impl->anw);
    m_impl->anw = nullptr;
    m_impl->anwReady = false;
    m_impl->anwInstance = 0;
    return true;
}

bool WaylandClient::recreateAnw() {
    if (!m_impl || !m_impl->anw || m_impl->lease != 0) return false;
    awl_anw_v1_destroy(m_impl->anw);
    m_impl->anw = nullptr;
    m_impl->anwReady = false;
    m_impl->anwInstance = 0;
    m_impl->resizePending = false;
    return createAnw();
}

bool WaylandClient::pop(uint32_t serial) {
    if (!m_impl || !m_impl->anw || m_impl->lease != 0 || serial == 0) return false;
    awl_anw_v1_pop(m_impl->anw, serial);
    return true;
}

bool WaylandClient::queue(uint32_t serial, uint32_t handle, int fenceFd) {
    if (!m_impl || !m_impl->anw || m_impl->lease != handle || serial == 0) return false;
    if (fenceFd >= 0) awl_anw_v1_queue_fenced(m_impl->anw, serial, handle, fenceFd);
    else awl_anw_v1_queue(m_impl->anw, serial, handle);
    m_impl->lease = 0;
    return true;
}

bool WaylandClient::cancel(uint32_t serial, uint32_t handle, int fenceFd) {
    if (!m_impl || !m_impl->anw || m_impl->lease != handle || serial == 0) return false;
    if (fenceFd >= 0) awl_anw_v1_cancel_fenced(m_impl->anw, serial, handle, fenceFd);
    else awl_anw_v1_cancel(m_impl->anw, serial, handle);
    m_impl->lease = 0;
    return true;
}

bool WaylandClient::setEgl(bool enabled) {
    if (!m_impl || !m_impl->activity || !m_impl->ready) return false;
    awl_activity_protocol_v1_set_egl(m_impl->activity, m_impl->serial++, m_impl->rootHi, m_impl->rootLo, enabled ? 1 : 0);
    return true;
}

int WaylandClient::bufferCount() const {
    if (!m_impl) return 0;
    Instance *in = m_impl->anwInstance ? m_impl->instances[m_impl->anwInstance].get() : nullptr;
    return in ? in->count : 0;
}

bool WaylandClient::bufferInfo(int index, BufferInfo *out) {
    if (!m_impl || !out || index < 0 || index >= kMaxIndex) return false;
    Instance *in = m_impl->anwInstance ? m_impl->instances[m_impl->anwInstance].get() : nullptr;
    if (!in || index >= in->count) return false;
    Buffer &b = in->buffers[index];
    if (!b.described || b.closed) return false;
    out->handle = (2u << 24) | (m_impl->anwInstance << 8) | static_cast<uint32_t>(index);
    out->width = b.width;
    out->height = b.height;
    out->format = b.format;
    out->modifier = b.modifier;
    out->planeCount = b.planeCount;
    out->known = b.known;
    out->planeKnown = b.planeKnown;
    out->offset = b.offset;
    out->stride = b.stride;
    out->fd = -1;
    if (b.fd >= 0) out->fd = fcntl(b.fd, F_DUPFD_CLOEXEC, 0);
    return true;
}

void WaylandClient::setHideSystemCursor(bool hide) {
    if (m_impl) m_impl->hideCursor = hide;
}

int WaylandClient::hdrEnabled() const { return m_impl ? m_impl->hdrEnabled : -1; }
int WaylandClient::hdrWhiteNits() const { return m_impl ? m_impl->hdrWhite : -1; }
int WaylandClient::hdrContentGainPercent() const { return m_impl ? m_impl->hdrGain : -1; }
const char *WaylandClient::lastError() const { return m_impl ? m_impl->error.c_str() : "no client"; }

} // namespace anland
