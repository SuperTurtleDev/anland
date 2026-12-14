// anland_wayland.cpp — Wayland/ANW transport for the anland KWin backend.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "anland_wayland.h"

#include <wayland-client.h>
#include "wayland-xdg-shell-client-protocol.h"
#include "awl-anw-v1-client-protocol.h"
#include "awl-dmabuf-v1-client-protocol.h"
#include "awl-activity-protocol-v1-client-protocol.h"
#include "awl-feature-protocol-v1-client-protocol.h"
#include "awl-audio-v1-client-protocol.h"
#include "awl-camera-v1-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"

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
    struct Output {
        uint32_t name;
        wl_output *proxy;
        int refresh = 0;
    };
    std::vector<Output> outputs;
    wl_output *entered = nullptr;
    bool sawEnter = false;

    void updateRefresh() {
        if (outputs.empty()) return;
        // Older daemons announce a single output and never send enter.
        auto *selected = sawEnter ? entered : outputs.front().proxy;
        for (const auto &o : outputs) {
            if (o.proxy == selected && o.refresh > 0 && o.refresh != refreshMhz) {
                refreshMhz = o.refresh;
                if (owner->onOutputChanged) owner->onOutputChanged();
                return;
            }
        }
    }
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

    // Audio protocol state (awl_audio_protocol_v1).
    awl_audio_protocol_v1 *audioManager = nullptr;
    awl_audio_window_v1 *audioWindow = nullptr;
    bool audioReady = false;
    std::deque<AudioDirection> audioCountQueue;
    std::deque<std::pair<AudioDirection, uint32_t>> audioDeviceQueue;
    AudioDevice audioPendingDev;
    bool audioHasPendingDev = false;
    std::vector<AudioDevice> audioOutputs;
    std::vector<AudioDevice> audioInputs;
    struct AudioStreamState {
        Impl *impl = nullptr;
        AudioDirection dir = AudioDirection::Output;
        awl_audio_stream_v1 *proxy = nullptr;
        bool ready = false;
        AudioSpec spec;
    };
    AudioStreamState audioStreams[2];

    // Camera protocol state (awl_camera_protcol_v1).
    awl_camera_protcol_v1 *cameraManager = nullptr;
    awl_camera_service_v1 *cameraService = nullptr;
    bool cameraServiceReady = false;
    std::vector<CameraInfo> cameras;
    std::deque<uint32_t> camInfoQueue;
    std::deque<uint32_t> camSpecsQueue;
    CameraInfo pendingCamInfo;
    bool hasPendingCamInfo = false;
    std::vector<CameraSpec> pendingCamSpecs;
    awl_camera_stream_v1 *cameraStream = nullptr;
    uint32_t cameraStreamId = 0;
    bool cameraStreamReady = false;
    bool cameraPollPending = false;
    CameraLayout cameraLayout;

    // Text input / IME state (zwp_text_input_v3).
    zwp_text_input_manager_v3 *textInputManager = nullptr;
    zwp_text_input_v3 *textInput = nullptr;
    bool textInputEntered = false;
    bool textInputDesiredEnabled = false;
    uint32_t textInputHint = 0;
    uint32_t textInputPurpose = 0;
    int32_t textInputCursorX = 0;
    int32_t textInputCursorY = 0;
    int32_t textInputCursorW = 0;
    int32_t textInputCursorH = 0;
    bool pendingPreeditValid = false;
    std::string pendingPreedit;
    int32_t pendingPreeditBegin = 0;
    int32_t pendingPreeditEnd = 0;
    bool pendingCommitValid = false;
    std::string pendingCommit;
    bool pendingDeleteValid = false;
    uint32_t pendingDeleteBefore = 0;
    uint32_t pendingDeleteAfter = 0;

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
        bool start = false;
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

    void resetTextPending() {
        pendingPreeditValid = false;
        pendingPreedit.clear();
        pendingPreeditBegin = 0;
        pendingPreeditEnd = 0;
        pendingCommitValid = false;
        pendingCommit.clear();
        pendingDeleteValid = false;
        pendingDeleteBefore = 0;
        pendingDeleteAfter = 0;
    }

    void closeAudioStreamLocked(AudioDirection dir) {
        int idx = dir == AudioDirection::Output ? 0 : 1;
        auto &st = audioStreams[idx];
        if (st.proxy) {
            awl_audio_stream_v1_destroy(st.proxy);
            st.proxy = nullptr;
        }
        st.ready = false;
        st.spec = {};
    }

    void closeAudioEndpointLocked() {
        closeAudioStreamLocked(AudioDirection::Output);
        closeAudioStreamLocked(AudioDirection::Input);
        if (audioWindow) {
            awl_audio_window_v1_destroy(audioWindow);
            audioWindow = nullptr;
        }
        audioReady = false;
        audioCountQueue.clear();
        audioDeviceQueue.clear();
        audioOutputs.clear();
        audioInputs.clear();
        audioPendingDev = {};
        audioHasPendingDev = false;
    }

    void closeCameraStreamLocked() {
        if (cameraStream) {
            awl_camera_stream_v1_destroy_stream(cameraStream);
            cameraStream = nullptr;
        }
        cameraStreamReady = false;
        cameraPollPending = false;
        cameraStreamId = 0;
        cameraLayout = {};
    }

    void closeCameraServiceLocked() {
        closeCameraStreamLocked();
        if (cameraService) {
            awl_camera_service_v1_destroy(cameraService);
            cameraService = nullptr;
        }
        cameraServiceReady = false;
        cameras.clear();
        camInfoQueue.clear();
        camSpecsQueue.clear();
        pendingCamInfo = {};
        hasPendingCamInfo = false;
        pendingCamSpecs.clear();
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
extern const wl_output_listener outputListener;
void ensureTextInput(WaylandClient::Impl *i);
void applyTextInputState(WaylandClient::Impl *i);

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
        auto *output = static_cast<wl_output *>(wl_registry_bind(registry, name, &wl_output_interface, version < 3 ? version : 3));
        if (!output) return;
        i->outputs.push_back({name, output});
        wl_output_add_listener(output, &outputListener, i);
    } else if (std::strcmp(interface, wl_seat_interface.name) == 0) {
        i->seat = static_cast<wl_seat *>(wl_registry_bind(registry, name, &wl_seat_interface, version < 5 ? version : 5));
        wl_seat_add_listener(i->seat, &seatListener, i);
        ensureTextInput(i);
    } else if (std::strcmp(interface, awl_activity_protocol_v1_interface.name) == 0) {
        i->activity = static_cast<awl_activity_protocol_v1 *>(wl_registry_bind(registry, name, &awl_activity_protocol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_feature_protocol_v1_interface.name) == 0) {
        i->feature = static_cast<awl_feature_protocol_v1 *>(wl_registry_bind(registry, name, &awl_feature_protocol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_anw_protcol_v1_interface.name) == 0) {
        i->anwManager = static_cast<awl_anw_protcol_v1 *>(wl_registry_bind(registry, name, &awl_anw_protcol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_dmabuf_protocol_v1_interface.name) == 0) {
        i->dmabufManager = static_cast<awl_dmabuf_protocol_v1 *>(wl_registry_bind(registry, name, &awl_dmabuf_protocol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_audio_protocol_v1_interface.name) == 0) {
        i->audioManager = static_cast<awl_audio_protocol_v1 *>(wl_registry_bind(registry, name, &awl_audio_protocol_v1_interface, 1));
    } else if (std::strcmp(interface, awl_camera_protcol_v1_interface.name) == 0) {
        i->cameraManager = static_cast<awl_camera_protcol_v1 *>(wl_registry_bind(registry, name, &awl_camera_protcol_v1_interface, 1));
    } else if (std::strcmp(interface, zwp_text_input_manager_v3_interface.name) == 0) {
        i->textInputManager = static_cast<zwp_text_input_manager_v3 *>(wl_registry_bind(registry, name, &zwp_text_input_manager_v3_interface, 1));
        ensureTextInput(i);
    }
}

void releaseOutput(wl_output *output) {
    if (wl_output_get_version(output) >= WL_OUTPUT_RELEASE_SINCE_VERSION) wl_output_release(output);
    else wl_output_destroy(output);
}

void registryRemove(void *data, wl_registry *, uint32_t name) {
    auto *i = impl(data);
    for (auto it = i->outputs.begin(); it != i->outputs.end(); ++it) {
        if (it->name != name) continue;
        if (i->entered == it->proxy) i->entered = nullptr;
        releaseOutput(it->proxy);
        i->outputs.erase(it);
        i->updateRefresh();
        return;
    }
}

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
void outputMode(void *data, wl_output *output, uint32_t flags, int32_t, int32_t, int32_t refresh) {
    if (!(flags & WL_OUTPUT_MODE_CURRENT)) return;
    auto *i = impl(data);
    for (auto &o : i->outputs) {
        if (o.proxy != output) continue;
        o.refresh = refresh;
        i->updateRefresh();
        return;
    }
}
void outputEnter(void *data, wl_surface *, wl_output *output) {
    auto *i = impl(data);
    i->sawEnter = true;
    i->entered = output;
    i->updateRefresh();
}
void outputLeave(void *data, wl_surface *, wl_output *output) {
    auto *i = impl(data);
    if (i->entered == output) i->entered = nullptr;
}
const wl_surface_listener rootListener = {outputEnter, outputLeave};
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
    if (op.start) {
        awl_activity_features_v1_start(i->features, i->serial++, "awl:nested-compsitor-services");
    } else {
        awl_activity_features_v1_getvar(i->features, i->serial++, op.key.c_str());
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
void featureFd(void *data, awl_activity_features_v1 *, uint32_t, const char *, int32_t fd) {
    if (fd >= 0) close(fd);
    auto *i = impl(data);
    i->featurePending = false;
    sendNextFeatureOp(i);
}
const awl_activity_features_v1_listener featureListener = {featureResult, featureValue, featureFd};

// ---------------- text input v3 ----------------
void textInputEnter(void *data, zwp_text_input_v3 *, wl_surface *surface) {
    auto *i = impl(data);
    if (surface && i->surface && surface != i->surface) return;
    i->textInputEntered = true;
    i->resetTextPending();
    if (i->textInputDesiredEnabled) {
        applyTextInputState(i);
    }
    if (i->owner->input.textInputEnter) i->owner->input.textInputEnter();
}

void textInputLeave(void *data, zwp_text_input_v3 *, wl_surface *) {
    auto *i = impl(data);
    i->textInputEntered = false;
    i->resetTextPending();
    if (i->owner->input.textInputLeave) i->owner->input.textInputLeave();
}

void textInputPreedit(void *data, zwp_text_input_v3 *, const char *text, int32_t cursorBegin, int32_t cursorEnd) {
    auto *i = impl(data);
    i->pendingPreeditValid = true;
    i->pendingPreedit = text ? text : "";
    i->pendingPreeditBegin = cursorBegin;
    i->pendingPreeditEnd = cursorEnd;
}

void textInputCommitString(void *data, zwp_text_input_v3 *, const char *text) {
    auto *i = impl(data);
    i->pendingCommitValid = true;
    i->pendingCommit = text ? text : "";
}

void textInputDeleteSurrounding(void *data, zwp_text_input_v3 *, uint32_t beforeLength, uint32_t afterLength) {
    auto *i = impl(data);
    i->pendingDeleteValid = true;
    i->pendingDeleteBefore = beforeLength;
    i->pendingDeleteAfter = afterLength;
}

void textInputDone(void *data, zwp_text_input_v3 *, uint32_t) {
    auto *i = impl(data);
    const bool hasDelete = i->pendingDeleteValid;
    const uint32_t delBefore = i->pendingDeleteBefore;
    const uint32_t delAfter = i->pendingDeleteAfter;
    const bool hasCommit = i->pendingCommitValid;
    std::string commit = std::move(i->pendingCommit);
    const bool hasPreedit = i->pendingPreeditValid;
    std::string preedit = std::move(i->pendingPreedit);
    const int32_t preBegin = i->pendingPreeditBegin;
    const int32_t preEnd = i->pendingPreeditEnd;
    i->resetTextPending();

    if (hasDelete && i->owner->input.textDeleteSurrounding) {
        i->owner->input.textDeleteSurrounding(delBefore, delAfter);
    }
    if (hasCommit && i->owner->input.textCommit) {
        i->owner->input.textCommit(commit);
    }
    if (i->owner->input.textPreedit) {
        if (hasPreedit) i->owner->input.textPreedit(preedit, preBegin, preEnd);
        else i->owner->input.textPreedit(std::string(), 0, 0);
    }
}

const zwp_text_input_v3_listener textInputListener = {
    textInputEnter,
    textInputLeave,
    textInputPreedit,
    textInputCommitString,
    textInputDeleteSurrounding,
    textInputDone,
};

void ensureTextInput(WaylandClient::Impl *i) {
    if (!i || !i->textInputManager || !i->seat || i->textInput) return;
    i->textInput = zwp_text_input_manager_v3_get_text_input(i->textInputManager, i->seat);
    if (i->textInput) {
        zwp_text_input_v3_add_listener(i->textInput, &textInputListener, i);
    }
}

void applyTextInputState(WaylandClient::Impl *i) {
    if (!i || !i->textInput) return;
    if (i->textInputDesiredEnabled) {
        zwp_text_input_v3_enable(i->textInput);
        zwp_text_input_v3_set_content_type(i->textInput, i->textInputHint, i->textInputPurpose);
        if (i->textInputCursorW > 0 || i->textInputCursorH > 0) {
            zwp_text_input_v3_set_cursor_rectangle(i->textInput,
                                                   i->textInputCursorX,
                                                   i->textInputCursorY,
                                                   i->textInputCursorW,
                                                   i->textInputCursorH);
        }
    } else {
        zwp_text_input_v3_disable(i->textInput);
    }
    zwp_text_input_v3_commit(i->textInput);
}

// ---------------- audio ----------------
void maybeFinishAudioEnumeration(WaylandClient::Impl *i) {
    if (!i->audioReady || !i->audioCountQueue.empty() || !i->audioDeviceQueue.empty()) return;
    if (i->owner->onAudioDevicesReady) {
        auto outputs = i->audioOutputs;
        auto inputs = i->audioInputs;
        i->owner->onAudioDevicesReady(outputs, inputs);
    }
}

void audioWindowReady(void *data, awl_audio_window_v1 *win) {
    auto *i = impl(data);
    if (win != i->audioWindow) return;
    i->audioReady = true;
    i->audioOutputs.clear();
    i->audioInputs.clear();
    i->audioCountQueue.clear();
    i->audioDeviceQueue.clear();
    i->audioPendingDev = {};
    i->audioHasPendingDev = false;

    i->audioCountQueue.push_back(AudioDirection::Output);
    awl_audio_window_v1_get_device_count(win, static_cast<uint32_t>(AudioDirection::Output));
    i->audioCountQueue.push_back(AudioDirection::Input);
    awl_audio_window_v1_get_device_count(win, static_cast<uint32_t>(AudioDirection::Input));
}

void audioWindowFailed(void *data, awl_audio_window_v1 *win, uint32_t status) {
    auto *i = impl(data);
    if (win != i->audioWindow) return;
    i->closeAudioEndpointLocked();
    if (i->owner->onAudioEndpointFailed) i->owner->onAudioEndpointFailed(status);
}

void audioDeviceCount(void *data, awl_audio_window_v1 *win, uint32_t count) {
    auto *i = impl(data);
    if (win != i->audioWindow || i->audioCountQueue.empty()) return;
    AudioDirection dir = i->audioCountQueue.front();
    i->audioCountQueue.pop_front();
    for (uint32_t id = 0; id < count; ++id) {
        i->audioDeviceQueue.emplace_back(dir, id);
        awl_audio_window_v1_get_device(win, static_cast<uint32_t>(dir), id);
    }
    maybeFinishAudioEnumeration(i);
}

void audioDeviceInfo(void *data, awl_audio_window_v1 *win, const char *name, uint32_t androidType) {
    auto *i = impl(data);
    if (win != i->audioWindow) return;
    i->audioPendingDev = {};
    i->audioPendingDev.name = name ? name : "";
    i->audioPendingDev.androidType = androidType;
    i->audioHasPendingDev = true;
}

void audioDeviceSpec(void *data, awl_audio_window_v1 *win, uint32_t format, uint32_t rate, uint32_t mask) {
    auto *i = impl(data);
    if (win != i->audioWindow || !i->audioHasPendingDev) return;
    i->audioPendingDev.specs.push_back({format, rate, mask});
}

void audioDeviceDone(void *data, awl_audio_window_v1 *win, uint32_t status) {
    auto *i = impl(data);
    if (win != i->audioWindow || i->audioDeviceQueue.empty()) return;
    auto [dir, id] = i->audioDeviceQueue.front();
    i->audioDeviceQueue.pop_front();
    if (status == 0 && i->audioHasPendingDev) {
        i->audioPendingDev.id = id;
        i->audioPendingDev.direction = dir;
        if (dir == AudioDirection::Output) i->audioOutputs.push_back(std::move(i->audioPendingDev));
        else i->audioInputs.push_back(std::move(i->audioPendingDev));
    }
    i->audioPendingDev = {};
    i->audioHasPendingDev = false;
    maybeFinishAudioEnumeration(i);
}

const awl_audio_window_v1_listener audioWindowListener = {
    audioWindowReady,
    audioWindowFailed,
    audioDeviceCount,
    audioDeviceInfo,
    audioDeviceSpec,
    audioDeviceDone,
};

void audioStreamReady(void *data, awl_audio_stream_v1 *stream, int32_t fd) {
    auto *st = static_cast<WaylandClient::Impl::AudioStreamState *>(data);
    if (!st || !st->impl || st->proxy != stream) {
        if (fd >= 0) close(fd);
        return;
    }
    if (fd >= 0) {
        int fl = fcntl(fd, F_GETFL, 0);
        if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
        fcntl(fd, F_SETFD, FD_CLOEXEC);
    }
    st->ready = true;
    const AudioDirection dir = st->dir;
    const AudioSpec spec = st->spec;
    auto *owner = st->impl->owner;
    if (owner->onAudioStreamReady) {
        owner->onAudioStreamReady(dir, fd, spec);
    } else if (fd >= 0) {
        close(fd);
    }
}

void audioStreamFailed(void *data, awl_audio_stream_v1 *stream, uint32_t status) {
    auto *st = static_cast<WaylandClient::Impl::AudioStreamState *>(data);
    if (!st || !st->impl || st->proxy != stream) return;
    auto *i = st->impl;
    const AudioDirection dir = st->dir;
    i->closeAudioStreamLocked(dir);
    if (i->owner->onAudioStreamFailed) i->owner->onAudioStreamFailed(dir, status);
}

const awl_audio_stream_v1_listener audioStreamListener = {
    audioStreamReady,
    audioStreamFailed,
};

// ---------------- camera ----------------
void maybeFinishCameraEnumeration(WaylandClient::Impl *i) {
    if (!i->cameraServiceReady || !i->camInfoQueue.empty() || !i->camSpecsQueue.empty()) return;
    if (i->owner->onCamerasReady) {
        auto snapshot = i->cameras;
        i->owner->onCamerasReady(snapshot);
    }
}

void cameraServiceReady(void *data, awl_camera_service_v1 *svc) {
    auto *i = impl(data);
    if (svc != i->cameraService) return;
    i->cameraServiceReady = true;
    i->cameras.clear();
    i->camInfoQueue.clear();
    i->camSpecsQueue.clear();
    i->pendingCamInfo = {};
    i->hasPendingCamInfo = false;
    i->pendingCamSpecs.clear();
    awl_camera_service_v1_get_camera_count(svc);
}

void cameraServiceFailed(void *data, awl_camera_service_v1 *svc, uint32_t status) {
    auto *i = impl(data);
    if (svc != i->cameraService) return;
    i->closeCameraServiceLocked();
    if (i->owner->onCameraServiceFailed) i->owner->onCameraServiceFailed(status);
}

void cameraCount(void *data, awl_camera_service_v1 *svc, uint32_t count) {
    auto *i = impl(data);
    if (svc != i->cameraService) return;
    i->cameras.clear();
    i->cameras.resize(count);
    for (uint32_t id = 0; id < count; ++id) {
        i->cameras[id].id = id;
        i->camInfoQueue.push_back(id);
        awl_camera_service_v1_get_camera(svc, id);
        i->camSpecsQueue.push_back(id);
        awl_camera_service_v1_get_output_specs(svc, id);
    }
    maybeFinishCameraEnumeration(i);
}

void cameraInfoEvent(void *data, awl_camera_service_v1 *svc, const char *androidId, uint32_t facing,
                     uint32_t orientation, uint32_t hwLevel, uint32_t flash, uint32_t maxW, uint32_t maxH) {
    auto *i = impl(data);
    if (svc != i->cameraService) return;
    i->pendingCamInfo = {};
    i->pendingCamInfo.androidId = androidId ? androidId : "";
    i->pendingCamInfo.facing = facing;
    i->pendingCamInfo.orientation = orientation;
    i->pendingCamInfo.hardwareLevel = hwLevel;
    i->pendingCamInfo.flashAvailable = flash;
    i->pendingCamInfo.maxWidth = maxW;
    i->pendingCamInfo.maxHeight = maxH;
    i->hasPendingCamInfo = true;
}

void cameraDoneEvent(void *data, awl_camera_service_v1 *svc, uint32_t status) {
    auto *i = impl(data);
    if (svc != i->cameraService || i->camInfoQueue.empty()) return;
    uint32_t id = i->camInfoQueue.front();
    i->camInfoQueue.pop_front();
    if (status == 0 && i->hasPendingCamInfo && id < i->cameras.size()) {
        auto &dst = i->cameras[id];
        dst.androidId = std::move(i->pendingCamInfo.androidId);
        dst.facing = i->pendingCamInfo.facing;
        dst.orientation = i->pendingCamInfo.orientation;
        dst.hardwareLevel = i->pendingCamInfo.hardwareLevel;
        dst.flashAvailable = i->pendingCamInfo.flashAvailable;
        dst.maxWidth = i->pendingCamInfo.maxWidth;
        dst.maxHeight = i->pendingCamInfo.maxHeight;
    }
    i->pendingCamInfo = {};
    i->hasPendingCamInfo = false;
    maybeFinishCameraEnumeration(i);
}

void cameraOutputSpecEvent(void *data, awl_camera_service_v1 *svc, uint32_t format,
                           uint32_t width, uint32_t height, uint32_t fpsMin, uint32_t fpsMax) {
    auto *i = impl(data);
    if (svc != i->cameraService) return;
    i->pendingCamSpecs.push_back({format, width, height, fpsMin, fpsMax});
}

void cameraSpecsDoneEvent(void *data, awl_camera_service_v1 *svc, uint32_t status) {
    auto *i = impl(data);
    if (svc != i->cameraService || i->camSpecsQueue.empty()) return;
    uint32_t id = i->camSpecsQueue.front();
    i->camSpecsQueue.pop_front();
    if (status == 0 && id < i->cameras.size()) {
        i->cameras[id].specs = std::move(i->pendingCamSpecs);
    }
    i->pendingCamSpecs.clear();
    maybeFinishCameraEnumeration(i);
}

const awl_camera_service_v1_listener cameraServiceListener = {
    cameraServiceReady,
    cameraServiceFailed,
    cameraCount,
    cameraInfoEvent,
    cameraDoneEvent,
    cameraOutputSpecEvent,
    cameraSpecsDoneEvent,
};

void cameraStreamTorchResult(void *data, awl_camera_stream_v1 *stream, uint32_t status) {
    auto *i = impl(data);
    if (stream != i->cameraStream) return;
    if (i->owner->onCameraTorchResult) i->owner->onCameraTorchResult(status);
}

void cameraStreamReady(void *data, awl_camera_stream_v1 *stream) {
    auto *i = impl(data);
    if (stream != i->cameraStream) return;
    i->cameraStreamReady = true;
    const uint32_t id = i->cameraStreamId;
    const CameraLayout layout = i->cameraLayout;
    if (i->owner->onCameraStreamReady) i->owner->onCameraStreamReady(id, layout);
}

void cameraStreamFailed(void *data, awl_camera_stream_v1 *stream, uint32_t status) {
    auto *i = impl(data);
    if (stream != i->cameraStream) return;
    const uint32_t id = i->cameraStreamId;
    i->closeCameraStreamLocked();
    if (i->owner->onCameraStreamFailed) i->owner->onCameraStreamFailed(id, status);
}

void cameraStreamLayout(void *data, awl_camera_stream_v1 *stream, uint32_t format, uint32_t width, uint32_t height,
                        uint32_t size, uint32_t strideY, uint32_t strideU, uint32_t strideV,
                        uint32_t offsetU, uint32_t offsetV) {
    auto *i = impl(data);
    if (stream != i->cameraStream) return;
    i->cameraLayout = {format, width, height, size, strideY, strideU, strideV, offsetU, offsetV};
}

void cameraStreamResult(void *data, awl_camera_stream_v1 *stream, uint32_t serial, uint32_t status,
                        uint32_t sequence, uint32_t tsHi, uint32_t tsLo) {
    auto *i = impl(data);
    if (stream != i->cameraStream) return;
    i->cameraPollPending = false;
    const uint64_t ts = (static_cast<uint64_t>(tsHi) << 32) | tsLo;
    if (i->owner->onCameraFrameResult) i->owner->onCameraFrameResult(serial, status, sequence, ts);
}

// Event order matches awl-camera-v1.xml: torch_result, ready, failed, layout, result.
const awl_camera_stream_v1_listener cameraStreamListener = {
    cameraStreamTorchResult,
    cameraStreamReady,
    cameraStreamFailed,
    cameraStreamLayout,
    cameraStreamResult,
};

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
    i->closeAudioEndpointLocked();
    i->closeCameraServiceLocked();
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

WaylandClient::WaylandClient() : m_impl(std::make_unique<Impl>()) {
    m_impl->owner = this;
    m_impl->audioStreams[0].impl = m_impl.get();
    m_impl->audioStreams[0].dir = AudioDirection::Output;
    m_impl->audioStreams[1].impl = m_impl.get();
    m_impl->audioStreams[1].dir = AudioDirection::Input;
}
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
    if (!m_impl->compositor || !m_impl->shm || !m_impl->wm || m_impl->outputs.empty() ||
        !m_impl->activity || !m_impl->feature || !m_impl->anwManager || !m_impl->dmabufManager) {
        m_impl->fail("daemon is missing required globals");
        disconnect();
        return false;
    }
    awl_activity_protocol_v1_add_listener(m_impl->activity, &activityListener, m_impl.get());

    // Root xdg toplevel.  The startup buffer is only for auto-attach: the ANW
    // Surface sits above it and the daemon EGL is disabled after Activity ready.
    m_impl->surface = wl_compositor_create_surface(m_impl->compositor);
    wl_surface_add_listener(m_impl->surface, &rootListener, m_impl.get());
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
    m_impl->closeAudioEndpointLocked();
    m_impl->closeCameraServiceLocked();
    if (m_impl->textInput) {
        zwp_text_input_v3_destroy(m_impl->textInput);
        m_impl->textInput = nullptr;
    }
    if (m_impl->textInputManager) {
        zwp_text_input_manager_v3_destroy(m_impl->textInputManager);
        m_impl->textInputManager = nullptr;
    }
    if (m_impl->audioManager) {
        awl_audio_protocol_v1_destroy(m_impl->audioManager);
        m_impl->audioManager = nullptr;
    }
    if (m_impl->cameraManager) {
        awl_camera_protcol_v1_destroy(m_impl->cameraManager);
        m_impl->cameraManager = nullptr;
    }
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
    for (const auto &o : m_impl->outputs) releaseOutput(o.proxy);
    m_impl->outputs.clear();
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
    m_impl->entered = nullptr;
    m_impl->sawEnter = false;
    m_impl->refreshMhz = 60000;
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
    m_impl->textInputEntered = false;
    m_impl->textInputDesiredEnabled = false;
    m_impl->resetTextPending();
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

// ---------------- audio public API ----------------
bool WaylandClient::hasAudioProtocol() const { return m_impl && m_impl->audioManager; }
bool WaylandClient::audioEndpointReady() const { return m_impl && m_impl->audioWindow && m_impl->audioReady; }

bool WaylandClient::openAudioEndpoint() {
    if (!m_impl || !m_impl->audioManager || !m_impl->surface) return false;
    m_impl->closeAudioEndpointLocked();
    m_impl->audioWindow = awl_audio_protocol_v1_get_audio(m_impl->audioManager, m_impl->surface);
    if (!m_impl->audioWindow) {
        m_impl->fail("get_audio failed");
        return false;
    }
    awl_audio_window_v1_add_listener(m_impl->audioWindow, &audioWindowListener, m_impl.get());
    return true;
}

void WaylandClient::closeAudioEndpoint() {
    if (!m_impl) return;
    m_impl->closeAudioEndpointLocked();
}

bool WaylandClient::openAudioStream(AudioDirection dir, uint32_t deviceId, const AudioSpec &spec) {
    if (!m_impl || !m_impl->audioWindow || !m_impl->audioReady) return false;
    int idx = dir == AudioDirection::Output ? 0 : 1;
    m_impl->closeAudioStreamLocked(dir);
    auto &st = m_impl->audioStreams[idx];
    st.dir = dir;
    st.spec = spec;
    st.ready = false;
    st.proxy = awl_audio_window_v1_create_stream(
        m_impl->audioWindow,
        static_cast<uint32_t>(dir),
        deviceId,
        spec.format,
        spec.sampleRate,
        spec.channelMask);
    if (!st.proxy) {
        m_impl->fail("audio create_stream failed");
        return false;
    }
    awl_audio_stream_v1_add_listener(st.proxy, &audioStreamListener, &st);
    return true;
}

bool WaylandClient::startAudioInputStream() {
    if (!m_impl) return false;
    auto &st = m_impl->audioStreams[1];
    if (!st.proxy || !st.ready) return false;
    awl_audio_stream_v1_start_stream(st.proxy);
    return true;
}

void WaylandClient::closeAudioStream(AudioDirection dir) {
    if (!m_impl) return;
    m_impl->closeAudioStreamLocked(dir);
}

// ---------------- camera public API ----------------
bool WaylandClient::hasCameraProtocol() const { return m_impl && m_impl->cameraManager; }
bool WaylandClient::cameraServiceReady() const { return m_impl && m_impl->cameraService && m_impl->cameraServiceReady; }
bool WaylandClient::cameraStreamReady() const { return m_impl && m_impl->cameraStream && m_impl->cameraStreamReady; }
bool WaylandClient::cameraPollPending() const { return m_impl && m_impl->cameraPollPending; }

bool WaylandClient::openCameraService() {
    if (!m_impl || !m_impl->cameraManager || !m_impl->surface) return false;
    m_impl->closeCameraServiceLocked();
    m_impl->cameraService = awl_camera_protcol_v1_start_service(m_impl->cameraManager, m_impl->surface);
    if (!m_impl->cameraService) {
        m_impl->fail("camera start_service failed");
        return false;
    }
    awl_camera_service_v1_add_listener(m_impl->cameraService, &cameraServiceListener, m_impl.get());
    return true;
}

void WaylandClient::closeCameraService() {
    if (!m_impl) return;
    m_impl->closeCameraServiceLocked();
}

bool WaylandClient::openCameraStream(uint32_t cameraId, const CameraSpec &spec) {
    if (!m_impl || !m_impl->cameraService || !m_impl->cameraServiceReady) return false;
    m_impl->closeCameraStreamLocked();
    m_impl->cameraStreamId = cameraId;
    m_impl->cameraStream = awl_camera_service_v1_create_stream(
        m_impl->cameraService,
        cameraId,
        spec.format,
        spec.width,
        spec.height,
        spec.fpsMin,
        spec.fpsMax);
    if (!m_impl->cameraStream) {
        m_impl->fail("camera create_stream failed");
        return false;
    }
    awl_camera_stream_v1_add_listener(m_impl->cameraStream, &cameraStreamListener, m_impl.get());
    return true;
}

bool WaylandClient::pollCameraFrame(uint32_t serial, int shmFd) {
    if (!m_impl || !m_impl->cameraStream || !m_impl->cameraStreamReady || m_impl->cameraPollPending || shmFd < 0) {
        return false;
    }
    m_impl->cameraPollPending = true;
    awl_camera_stream_v1_poll_frame(m_impl->cameraStream, serial, shmFd);
    return true;
}

bool WaylandClient::setCameraTorch(bool on) {
    if (!m_impl || !m_impl->cameraStream || !m_impl->cameraStreamReady) return false;
    if (on) awl_camera_stream_v1_torch_on(m_impl->cameraStream);
    else awl_camera_stream_v1_torch_off(m_impl->cameraStream);
    return true;
}

void WaylandClient::closeCameraStream() {
    if (!m_impl) return;
    m_impl->closeCameraStreamLocked();
}

// ---------------- text input public API ----------------
bool WaylandClient::hasTextInputProtocol() const { return m_impl && m_impl->textInput; }
bool WaylandClient::textInputEntered() const { return m_impl && m_impl->textInputEntered; }

void WaylandClient::setTextInputEnabled(bool enabled,
                                        uint32_t contentHint,
                                        uint32_t contentPurpose,
                                        int32_t cursorX,
                                        int32_t cursorY,
                                        int32_t cursorW,
                                        int32_t cursorH) {
    if (!m_impl) return;
    m_impl->textInputDesiredEnabled = enabled;
    m_impl->textInputHint = contentHint;
    m_impl->textInputPurpose = contentPurpose;
    m_impl->textInputCursorX = cursorX;
    m_impl->textInputCursorY = cursorY;
    m_impl->textInputCursorW = cursorW;
    m_impl->textInputCursorH = cursorH;
    applyTextInputState(m_impl.get());
}

} // namespace anland
