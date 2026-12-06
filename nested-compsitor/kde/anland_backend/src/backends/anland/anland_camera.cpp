// anland_camera.cpp — PipeWire camera engine for awl_camera_protcol_v1.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "anland_camera.h"

#include <pipewire/pipewire.h>
#include <spa/param/buffers.h>
#include <spa/param/video/format-utils.h>
#include <spa/pod/builder.h>
#include <spa/utils/hook.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

namespace anland {
namespace {

constexpr uint32_t kDefaultW = 1280;
constexpr uint32_t kDefaultH = 720;
constexpr uint32_t kDefaultFps = 30;
constexpr uint32_t kMaxDim = 16384u;
constexpr int kReconnectSecs = 1;
constexpr size_t kMaxCameras = 16;

bool validEvenSize(uint32_t w, uint32_t h) {
    return w >= 2 && h >= 2 && w <= kMaxDim && h <= kMaxDim && !(w & 1u) && !(h & 1u);
}

bool supportedFourCC(uint32_t fmt) {
    return fmt == kCameraFormatI420 || fmt == kCameraFormatNV12;
}

uint32_t spaVideoFormat(uint32_t fourcc) {
    return fourcc == kCameraFormatNV12 ? SPA_VIDEO_FORMAT_NV12 : SPA_VIDEO_FORMAT_I420;
}

uint32_t fourccFromSpa(uint32_t spaFmt) {
    if (spaFmt == SPA_VIDEO_FORMAT_NV12) return kCameraFormatNV12;
    if (spaFmt == SPA_VIDEO_FORMAT_I420) return kCameraFormatI420;
    return 0;
}

size_t yuv420Bytes(uint32_t w, uint32_t h) {
    return static_cast<size_t>(w) * static_cast<size_t>(h) * 3 / 2;
}

const char *facingLabel(uint32_t facing) {
    switch (facing) {
    case 0: return "Front";
    case 1: return "Back";
    case 2: return "External";
    default: return "";
    }
}

const struct spa_pod *buildVideoFormat(struct spa_pod_builder *b,
                                       uint32_t fourcc,
                                       uint32_t w,
                                       uint32_t h,
                                       uint32_t fps) {
    struct spa_video_info_raw info{};
    info.format = static_cast<enum spa_video_format>(spaVideoFormat(fourcc));
    info.size = SPA_RECTANGLE(w, h);
    info.framerate = SPA_FRACTION(fps ? fps : kDefaultFps, 1);
    // Per docs/awl_camera_protcol_v1.md: leave colorimetry/range unknown.
    return spa_format_video_raw_build(b, SPA_PARAM_EnumFormat, &info);
}

} // namespace

bool selectCameraSpec(const CameraInfo &info,
                      uint32_t preferredFormat,
                      uint32_t preferredWidth,
                      uint32_t preferredHeight,
                      CameraSpec *outSpec) {
    if (!outSpec || info.specs.empty()) return false;
    const uint32_t targetW = preferredWidth ? preferredWidth : kDefaultW;
    const uint32_t targetH = preferredHeight ? preferredHeight : kDefaultH;

    int64_t bestScore = INT64_MIN;
    CameraSpec best{};
    bool found = false;

    for (const auto &s : info.specs) {
        if (!supportedFourCC(s.format) || !validEvenSize(s.width, s.height)) continue;
        int64_t score = 0;

        if (preferredFormat && s.format == preferredFormat) score += 200000;
        else if (!preferredFormat && s.format == kCameraFormatNV12) score += 50000;
        else if (!preferredFormat && s.format == kCameraFormatI420) score += 40000;

        if (s.width == targetW && s.height == targetH) {
            score += 500000;
        } else {
            int64_t dw = static_cast<int64_t>(s.width) - static_cast<int64_t>(targetW);
            int64_t dh = static_cast<int64_t>(s.height) - static_cast<int64_t>(targetH);
            int64_t dist = std::llabs(dw) + std::llabs(dh);
            score += std::max<int64_t>(0, 300000 - dist * 100);
            // Slightly prefer resolutions <= 1920x1080 to keep SHM CPU copy fast.
            if (s.width <= 1920 && s.height <= 1080) score += 20000;
        }

        if (s.fpsMax >= 30 && s.fpsMin <= 30) score += 30000;
        else if (s.fpsMax >= 24) score += 20000;
        else score += static_cast<int64_t>(s.fpsMax) * 500;

        if (!found || score > bestScore) {
            found = true;
            bestScore = score;
            best = s;
        }
    }
    if (!found) return false;
    *outSpec = best;
    return true;
}

CameraShmBuffer::~CameraShmBuffer() {
    reset();
}

bool CameraShmBuffer::allocate(size_t bytes) {
    reset();
    if (bytes == 0) return false;
    int fd = memfd_create("anland-cam-shm", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd < 0) return false;
    if (ftruncate(fd, static_cast<off_t>(bytes)) != 0) {
        close(fd);
        return false;
    }
    if (fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK) != 0) {
        close(fd);
        return false;
    }
    void *p = mmap(nullptr, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        close(fd);
        return false;
    }
    m_fd = fd;
    m_map = static_cast<uint8_t *>(p);
    m_size = bytes;
    return true;
}

void CameraShmBuffer::reset() {
    if (m_map) {
        munmap(m_map, m_size);
        m_map = nullptr;
    }
    if (m_fd >= 0) {
        close(m_fd);
        m_fd = -1;
    }
    m_size = 0;
}

struct CameraEngine::Impl {
    struct CamNode {
        Impl *owner = nullptr;
        uint32_t id = 0;
        CameraInfo info;
        CameraSpec activeSpec;

        struct pw_stream *stream = nullptr;
        struct spa_hook listener{};
        bool streaming = false;

        uint32_t fmtFourcc = kCameraFormatNV12;
        uint32_t fmtW = kDefaultW;
        uint32_t fmtH = kDefaultH;
        uint32_t fmtFps = kDefaultFps;

        std::mutex frameMutex;
        std::vector<uint8_t> frame;
        size_t frameSize = 0;
        bool haveFrame = false;
    };

    CameraEngine *owner = nullptr;
    struct pw_thread_loop *loop = nullptr;
    struct pw_context *context = nullptr;
    struct pw_core *core = nullptr;
    struct spa_hook coreListener{};
    struct spa_source *reconnectTimer = nullptr;
    bool pwConnected = false;

    std::vector<std::unique_ptr<CamNode>> nodes;

    CamNode *findNodeLocked(uint32_t cameraId) {
        for (auto &n : nodes) {
            if (n && n->id == cameraId) return n.get();
        }
        return nullptr;
    }

    void destroyNodeStreamLocked(CamNode *cam) {
        if (!cam) return;
        if (cam->stream) {
            spa_hook_remove(&cam->listener);
            pw_stream_destroy(cam->stream);
            cam->stream = nullptr;
        }
        cam->streaming = false;
    }

    void destroyAllStreamsLocked() {
        for (auto &n : nodes) {
            destroyNodeStreamLocked(n.get());
        }
    }

    int connectNodeLocked(CamNode *cam);
    void createMissingNodesLocked();

    void armReconnectLocked() {
        if (!loop || !reconnectTimer) return;
        struct timespec val = {.tv_sec = kReconnectSecs, .tv_nsec = 0};
        pw_loop_update_timer(pw_thread_loop_get_loop(loop), reconnectTimer, &val, nullptr, false);
    }

    void teardownPwLocked() {
        destroyAllStreamsLocked();
        if (core) {
            spa_hook_remove(&coreListener);
            pw_core_disconnect(core);
            core = nullptr;
        }
        pwConnected = false;
    }

    int buildPwLocked();
};

namespace {

void onCamStateChanged(void *data, enum pw_stream_state, enum pw_stream_state state, const char *) {
    auto *cam = static_cast<CameraEngine::Impl::CamNode *>(data);
    const bool streaming = (state == PW_STREAM_STATE_STREAMING);
    if (streaming == cam->streaming) return;
    cam->streaming = streaming;
    if (streaming) {
        CameraSpec chosen = cam->activeSpec;
        selectCameraSpec(cam->info, cam->fmtFourcc, cam->fmtW, cam->fmtH, &chosen);
        cam->activeSpec = chosen;
        if (cam->owner->owner->onCameraStartRequested) {
            cam->owner->owner->onCameraStartRequested(cam->id, chosen);
        }
    } else {
        {
            std::lock_guard<std::mutex> lock(cam->frameMutex);
            cam->haveFrame = false;
        }
        if (cam->owner->owner->onCameraStopRequested) {
            cam->owner->owner->onCameraStopRequested(cam->id);
        }
    }
}

void onCamParamChanged(void *data, uint32_t id, const struct spa_pod *param) {
    auto *cam = static_cast<CameraEngine::Impl::CamNode *>(data);
    if (!param || id != SPA_PARAM_Format) return;
    uint32_t mtype = 0, msubtype = 0;
    if (spa_format_parse(param, &mtype, &msubtype) < 0 ||
        mtype != SPA_MEDIA_TYPE_video || msubtype != SPA_MEDIA_SUBTYPE_raw) {
        return;
    }
    struct spa_video_info_raw raw{};
    if (spa_format_video_raw_parse(param, &raw) < 0) return;
    if (!validEvenSize(raw.size.width, raw.size.height)) return;

    uint32_t fourcc = fourccFromSpa(raw.format);
    if (fourcc) cam->fmtFourcc = fourcc;
    cam->fmtW = raw.size.width;
    cam->fmtH = raw.size.height;
    if (raw.framerate.num > 0 && raw.framerate.denom > 0) {
        cam->fmtFps = raw.framerate.num / raw.framerate.denom;
    }

    const uint32_t frameBytes = static_cast<uint32_t>(yuv420Bytes(cam->fmtW, cam->fmtH));
    uint8_t buf[512];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, sizeof(buf));
    const struct spa_pod *params[1];
    params[0] = static_cast<const struct spa_pod *>(spa_pod_builder_add_object(
        &b,
        SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(4, 2, 8),
        SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
        SPA_PARAM_BUFFERS_size, SPA_POD_Int(static_cast<int>(frameBytes)),
        SPA_PARAM_BUFFERS_stride, SPA_POD_Int(static_cast<int>(cam->fmtW)),
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemPtr) | (1 << SPA_DATA_MemFd))));
    pw_stream_update_params(cam->stream, params, 1);
}

void onCamProcess(void *data) {
    auto *cam = static_cast<CameraEngine::Impl::CamNode *>(data);
    if (!cam->stream) return;
    struct pw_buffer *pwb = pw_stream_dequeue_buffer(cam->stream);
    if (!pwb) return;
    struct spa_data *d = &pwb->buffer->datas[0];
    if (d->data) {
        const size_t expected = yuv420Bytes(cam->fmtW, cam->fmtH);
        size_t copy = std::min<size_t>(expected, d->maxsize);
        bool copied = false;
        {
            std::lock_guard<std::mutex> lock(cam->frameMutex);
            if (cam->haveFrame && cam->frameSize == expected && cam->frame.size() >= copy) {
                std::memcpy(d->data, cam->frame.data(), copy);
                copied = true;
            }
        }
        if (!copied) {
            std::memset(d->data, 128, copy);  // Neutral gray for both I420 and NV12.
        }
        d->chunk->offset = 0;
        d->chunk->stride = static_cast<int32_t>(cam->fmtW);
        d->chunk->size = static_cast<uint32_t>(copy);
    }
    pw_stream_queue_buffer(cam->stream, pwb);
}

const struct pw_stream_events kCamStreamEvents = {
    PW_VERSION_STREAM_EVENTS,
    nullptr, // destroy
    onCamStateChanged,
    nullptr, // control_info
    nullptr, // io_changed
    onCamParamChanged,
    nullptr, // add_buffer
    nullptr, // remove_buffer
    onCamProcess,
    nullptr, // drained
    nullptr, // command
    nullptr, // trigger_done
};

void onCamCoreError(void *data, uint32_t id, int, int res, const char *) {
    auto *c = static_cast<CameraEngine::Impl *>(data);
    if (id == PW_ID_CORE && res == -EPIPE) {
        c->pwConnected = false;
        c->armReconnectLocked();
    }
}

const struct pw_core_events kCamCoreEvents = {
    PW_VERSION_CORE_EVENTS,
    nullptr,
    nullptr,
    nullptr,
    onCamCoreError,
    nullptr,
    nullptr,
    nullptr,
    nullptr,
    nullptr,
};

void onCamReconnectTimer(void *data, uint64_t) {
    auto *c = static_cast<CameraEngine::Impl *>(data);
    if (c->pwConnected) return;
    c->teardownPwLocked();
    if (c->buildPwLocked() == 0) {
        c->pwConnected = true;
        c->createMissingNodesLocked();
    } else {
        c->teardownPwLocked();
        c->armReconnectLocked();
    }
}

} // namespace

int CameraEngine::Impl::buildPwLocked() {
    core = pw_context_connect(context, nullptr, 0);
    if (!core) return -1;
    pw_core_add_listener(core, &coreListener, &kCamCoreEvents, this);
    return 0;
}

int CameraEngine::Impl::connectNodeLocked(CamNode *cam) {
    if (!pwConnected || !core || !cam) return -1;
    if (cam->stream) return 0;

    char name[48], desc[96];
    std::snprintf(name, sizeof(name), "anland-camera-%u", cam->id);
    const char *label = facingLabel(cam->info.facing);
    if (label[0]) {
        std::snprintf(desc, sizeof(desc), "Anland %s Camera (%u)", label, cam->id);
    } else {
        std::snprintf(desc, sizeof(desc), "Anland Camera %u", cam->id);
    }

    cam->stream = pw_stream_new(
        core, name,
        pw_properties_new(
            PW_KEY_MEDIA_TYPE, "Video",
            PW_KEY_MEDIA_CATEGORY, "Capture",
            PW_KEY_MEDIA_CLASS, "Video/Source",
            PW_KEY_MEDIA_ROLE, "Camera",
            PW_KEY_NODE_NAME, name,
            PW_KEY_NODE_DESCRIPTION, desc,
            nullptr));
    if (!cam->stream) return -1;
    pw_stream_add_listener(cam->stream, &cam->listener, &kCamStreamEvents, cam);

    uint8_t buf[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, sizeof(buf));
    const struct spa_pod *params[1] = {
        buildVideoFormat(&b, cam->fmtFourcc, cam->fmtW, cam->fmtH, cam->fmtFps),
    };
    return pw_stream_connect(cam->stream, PW_DIRECTION_OUTPUT, PW_ID_ANY,
                             PW_STREAM_FLAG_MAP_BUFFERS, params, 1);
}

void CameraEngine::Impl::createMissingNodesLocked() {
    if (!pwConnected || !core) return;
    for (auto &n : nodes) {
        if (n && !n->stream) connectNodeLocked(n.get());
    }
}

CameraEngine::CameraEngine() : m_impl(std::make_unique<Impl>()) {
    m_impl->owner = this;
}

CameraEngine::~CameraEngine() {
    stop();
}

bool CameraEngine::start() {
    if (m_impl->loop) return true;
    pw_init(nullptr, nullptr);
    m_impl->loop = pw_thread_loop_new("anland-camera", nullptr);
    if (!m_impl->loop) {
        pw_deinit();
        return false;
    }
    m_impl->context = pw_context_new(pw_thread_loop_get_loop(m_impl->loop), nullptr, 0);
    if (!m_impl->context) {
        pw_thread_loop_destroy(m_impl->loop);
        m_impl->loop = nullptr;
        pw_deinit();
        return false;
    }
    m_impl->reconnectTimer = pw_loop_add_timer(pw_thread_loop_get_loop(m_impl->loop), onCamReconnectTimer, m_impl.get());
    if (!m_impl->reconnectTimer || pw_thread_loop_start(m_impl->loop) < 0) {
        if (m_impl->reconnectTimer) {
            pw_loop_destroy_source(pw_thread_loop_get_loop(m_impl->loop), m_impl->reconnectTimer);
            m_impl->reconnectTimer = nullptr;
        }
        pw_context_destroy(m_impl->context);
        m_impl->context = nullptr;
        pw_thread_loop_destroy(m_impl->loop);
        m_impl->loop = nullptr;
        pw_deinit();
        return false;
    }

    pw_thread_loop_lock(m_impl->loop);
    if (m_impl->buildPwLocked() == 0) {
        m_impl->pwConnected = true;
    } else {
        m_impl->teardownPwLocked();
        m_impl->armReconnectLocked();
    }
    pw_thread_loop_unlock(m_impl->loop);
    return true;
}

void CameraEngine::stop() {
    if (!m_impl || !m_impl->loop) return;
    pw_thread_loop_stop(m_impl->loop);
    m_impl->teardownPwLocked();
    m_impl->nodes.clear();
    if (m_impl->reconnectTimer) {
        pw_loop_destroy_source(pw_thread_loop_get_loop(m_impl->loop), m_impl->reconnectTimer);
        m_impl->reconnectTimer = nullptr;
    }
    if (m_impl->context) {
        pw_context_destroy(m_impl->context);
        m_impl->context = nullptr;
    }
    pw_thread_loop_destroy(m_impl->loop);
    m_impl->loop = nullptr;
    pw_deinit();
}

bool CameraEngine::started() const {
    return m_impl && m_impl->loop != nullptr;
}

void CameraEngine::setCameras(const std::vector<CameraInfo> &cameras) {
    if (!m_impl || !m_impl->loop) return;
    std::vector<std::pair<uint32_t, CameraSpec>> resumeRequests;

    pw_thread_loop_lock(m_impl->loop);
    std::vector<CameraInfo> valid;
    for (const auto &c : cameras) {
        CameraSpec spec{};
        if (valid.size() < kMaxCameras && selectCameraSpec(c, 0, 0, 0, &spec)) {
            valid.push_back(c);
        }
    }

    // Remove nodes whose camera ID is no longer present.
    m_impl->nodes.erase(
        std::remove_if(m_impl->nodes.begin(), m_impl->nodes.end(), [&](const std::unique_ptr<Impl::CamNode> &n) {
            bool keep = std::any_of(valid.begin(), valid.end(), [&](const CameraInfo &ci) { return ci.id == n->id; });
            if (!keep) m_impl->destroyNodeStreamLocked(n.get());
            return !keep;
        }),
        m_impl->nodes.end());

    for (const auto &ci : valid) {
        Impl::CamNode *existing = m_impl->findNodeLocked(ci.id);
        if (existing) {
            existing->info = ci;
            if (!existing->stream) m_impl->connectNodeLocked(existing);
            if (existing->streaming) {
                CameraSpec chosen = existing->activeSpec;
                if (selectCameraSpec(ci, existing->fmtFourcc, existing->fmtW, existing->fmtH, &chosen)) {
                    existing->activeSpec = chosen;
                    resumeRequests.emplace_back(existing->id, chosen);
                }
            }
            continue;
        }
        auto node = std::make_unique<Impl::CamNode>();
        node->owner = m_impl.get();
        node->id = ci.id;
        node->info = ci;
        CameraSpec initial{};
        selectCameraSpec(ci, 0, 0, 0, &initial);
        node->activeSpec = initial;
        node->fmtFourcc = initial.format;
        node->fmtW = initial.width;
        node->fmtH = initial.height;
        node->fmtFps = initial.fpsMax ? initial.fpsMax : kDefaultFps;
        Impl::CamNode *raw = node.get();
        m_impl->nodes.push_back(std::move(node));
        m_impl->connectNodeLocked(raw);
    }
    pw_thread_loop_unlock(m_impl->loop);

    for (const auto &[id, spec] : resumeRequests) {
        if (onCameraStartRequested) onCameraStartRequested(id, spec);
    }
}

void CameraEngine::onActivityLeft() {
    if (!m_impl || !m_impl->loop) return;
    pw_thread_loop_lock(m_impl->loop);
    for (auto &n : m_impl->nodes) {
        std::lock_guard<std::mutex> lock(n->frameMutex);
        n->haveFrame = false;
    }
    pw_thread_loop_unlock(m_impl->loop);
}

void CameraEngine::submitFrame(uint32_t cameraId, const CameraLayout &layout, const uint8_t *data, size_t size) {
    if (!m_impl || !m_impl->loop || !data || size == 0) return;
    if (!supportedFourCC(layout.format) || !validEvenSize(layout.width, layout.height)) return;
    const size_t expected = yuv420Bytes(layout.width, layout.height);
    if (size < expected) return;

    pw_thread_loop_lock(m_impl->loop);
    Impl::CamNode *cam = m_impl->findNodeLocked(cameraId);
    if (cam) {
        {
            std::lock_guard<std::mutex> lock(cam->frameMutex);
            if (cam->frame.size() < expected) cam->frame.resize(expected);
            std::memcpy(cam->frame.data(), data, expected);
            cam->frameSize = expected;
            cam->haveFrame = true;
        }
        if (cam->stream && (cam->fmtFourcc != layout.format || cam->fmtW != layout.width || cam->fmtH != layout.height)) {
            cam->fmtFourcc = layout.format;
            cam->fmtW = layout.width;
            cam->fmtH = layout.height;
            uint8_t buf[1024];
            struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, sizeof(buf));
            const struct spa_pod *params[1] = {
                buildVideoFormat(&b, cam->fmtFourcc, cam->fmtW, cam->fmtH, cam->fmtFps),
            };
            pw_stream_update_params(cam->stream, params, 1);
        }
    }
    pw_thread_loop_unlock(m_impl->loop);
}

void CameraEngine::onStreamEnded(uint32_t cameraId) {
    if (!m_impl || !m_impl->loop) return;
    pw_thread_loop_lock(m_impl->loop);
    Impl::CamNode *cam = m_impl->findNodeLocked(cameraId);
    if (cam) {
        std::lock_guard<std::mutex> lock(cam->frameMutex);
        cam->haveFrame = false;
    }
    pw_thread_loop_unlock(m_impl->loop);
}

bool CameraEngine::isStreaming(uint32_t cameraId) const {
    if (!m_impl || !m_impl->loop) return false;
    pw_thread_loop_lock(m_impl->loop);
    Impl::CamNode *cam = m_impl->findNodeLocked(cameraId);
    bool s = cam ? cam->streaming : false;
    pw_thread_loop_unlock(m_impl->loop);
    return s;
}

} // namespace anland
