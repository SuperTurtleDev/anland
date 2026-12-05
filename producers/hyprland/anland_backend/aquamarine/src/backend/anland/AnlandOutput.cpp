#include "AnlandOutput.hpp"
#include "anland_de_backend.h"
#include "anland_present.h"
#include "anland_hdr.h"
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <poll.h>
#include <unistd.h>
#include <cerrno>

using namespace Aquamarine;
using namespace Hyprutils::Memory;
using namespace Hyprutils::Math;

CAnlandOutput::CAnlandOutput(CWeakPointer<CAnlandBackend> backend, uint32_t connector) : m_backend(backend), m_connector(connector) {
    name = "ANLAND-" + std::to_string(connector);
    description = "Anland " + name;
    make = "Anland";
    model = "Consumer";
}
CAnlandOutput::~CAnlandOutput() {
    detach();
}
bool CAnlandOutput::attach(anland_de_backend* transport) {
    if (!transport)
        return false;
    m_public = transport;
    if (anland_de_backend_add_window(m_public, 1, "Hyprland desktop", &m_layer) == 0)
        return true;
    detach();
    return false;
}
void CAnlandOutput::cancelFrame() {
    const auto owner = m_backend.lock();
    if (owner && owner->m_backend && m_idle)
        owner->m_backend->removeIdleEvent(m_idle);
    m_idle.reset();
    m_rendering = false;
    needsFrame = false;
    m_repaint = true;
}
void CAnlandOutput::detach() {
    cancelFrame();
    anland_de_backend_destroy(m_public);
    m_public = nullptr;
    m_layer = 0;
    m_commitID = 0;
    for (auto& release : m_releases) {
        if (release.fd >= 0) close(release.fd);
        release.buffer->backendUnpin();
    }
    m_releases.clear();
    for (auto& [id, buffer] : m_pinned) buffer->backendUnpin();
    m_pinned.clear();
    state->resetExplicitFences();
    state->setBuffer(nullptr);
    swapchain.reset();
    if (m_allocator) m_allocator->buffers.clear();
}
bool CAnlandOutput::destroy() {
    if (m_connector == 1 || m_retired)
        return false;
    // Service removes it after the current AQ/Hyprland callback unwinds.
    m_lost = true;
    cancelFrame();
    return true;
}
CSharedPointer<IBackendImplementation> CAnlandOutput::getBackend() { return m_backend.lock(); }
std::vector<SDRMFormat> CAnlandOutput::getRenderFormats() {
    if (m_allocator && !m_allocator->buffers.empty()) {
        const auto attrs = m_allocator->buffers.front()->dmabuf();
        return {{.drmFormat = attrs.format, .modifiers = {attrs.modifier}}};
    }
    return {{.drmFormat = DRM_FORMAT_ABGR8888, .modifiers = {DRM_FORMAT_MOD_LINEAR, DRM_FORMAT_MOD_INVALID}}};
}

bool CAnlandOutput::hdrEnabled() const {
    return m_allocator && !m_allocator->buffers.empty() && m_allocator->hdr;
}

bool CAnlandOutput::resetForSession() {
    auto owner = m_backend.lock();
    if (!owner || m_releaseFault || !m_allocator || m_allocator->buffers.empty() || !m_width || !m_height)
        return false;

    // A generation change replaces images even when output geometry is identical.
    // Configure before notifying the WM: its next render must never see length=0.
    auto replacement = CSwapchain::create(m_allocator, owner);
    SSwapchainOptions options = {};
    options.size = {double(m_width), double(m_height)};
    options.format = m_allocator->buffers.front()->dmabuf().format;
    options.length = m_allocator->buffers.size();
    options.scanout = true;
    if (!replacement->reconfigure(options))
        return false;

    swapchain = replacement;
    // These capabilities describe the consumer contract, not a physical EDID.
    // Replace them on every generation, including equal-size HDR/SDR reconnects.
    parsedEDID = {};
    hdr_output_metadata metadata = {};
    if (hdrEnabled()) {
        parsedEDID.supportsBT2020 = true;
        parsedEDID.hdrMetadata = SHDRMetadata{
            .desiredContentMaxLuminance = ANLAND_HDR_PEAK_NITS,
            .desiredMaxFrameAverageLuminance = ANLAND_HDR_PEAK_NITS,
            .desiredContentMinLuminance = 0,
            .supportsPQ = true,
        };
        parsedEDID.chromaticityCoords = SChromaticityCoords{
            .red = {.x = 0.708, .y = 0.292}, .green = {.x = 0.170, .y = 0.797},
            .blue = {.x = 0.131, .y = 0.046}, .white = {.x = 0.3127, .y = 0.3290},
        };
        metadata.hdmi_metadata_type1.eotf = 2; // ST2084/PQ, full-range RGB buffer
        metadata.hdmi_metadata_type1.max_display_mastering_luminance = ANLAND_HDR_PEAK_NITS;
        metadata.hdmi_metadata_type1.max_cll = ANLAND_HDR_PEAK_NITS;
        metadata.hdmi_metadata_type1.max_fall = ANLAND_HDR_PEAK_NITS;
    }
    state->setHDRMetadata(metadata);
    state->setWideColorGamut(hdrEnabled());
    m_renderTarget = {};
    m_rendering = false;
    needsFrame = false;
    m_repaint = true;
    // A failed old-frame commit may leave a buffer/fence in native pending state.
    // Do not discard pinned resources: public drop/release outcomes retire them.
    state->resetExplicitFences();
    state->setBuffer(nullptr);
    updateMode(true);
    if (m_connector == 1) owner->resendScheduling();
    return true;
}

void CAnlandOutput::updateMode(bool forceNotification) {
    if (!m_width || !m_height || !m_public) return;
    anland_present_note_refresh(anland_de_backend_present_object(m_public),
                                m_refresh);
    const Vector2D size{double(m_width), double(m_height)};
    if (!forceNotification && !modes.empty() && modes[0]->pixelSize == size && modes[0]->refreshRate == m_refresh) return;
    modes = {makeShared<SOutputMode>()};
    modes[0]->pixelSize = size; modes[0]->refreshRate = m_refresh; modes[0]->preferred = true;
    anland_layer_desc_t desc = {};
    desc.name = "Hyprland desktop"; desc.geometry = {0, 0, m_width, m_height}; desc.scale = 1; desc.opacity = 1; desc.visible = true;
    anland_de_backend_update_window(m_public, 1, &desc);
    events.state.emit(SStateEvent{.size = size});
}

void CAnlandOutput::scheduleFrame(scheduleFrameReason reason) {
    auto owner = m_backend.lock();
    if (!owner || !owner->m_ready) return;
    // No unconditional render tail loop. Damage and animation retain repaint intent.
    m_repaint = true;
    if (!m_public || !enabled || m_lost || m_releaseFault || m_idle || m_rendering || m_commitID || !m_layer) return;
    anland_de_target_t target = {};
    if (anland_de_backend_get_writable_target(m_public, &target) != 0 || !targetAvailable(target)) return;
    m_idle = makeShared<std::function<void()>>([weak = m_self] {
        const auto output = weak.lock();
        if (!output) return;
        output->m_idle.reset();
        anland_de_target_t target = {};
        if (!output->enabled || output->m_lost || output->m_releaseFault || !output->m_repaint || output->m_commitID ||
            !output->m_public || anland_de_backend_get_writable_target(output->m_public, &target) != 0 ||
            !output->targetAvailable(target)) return;
        output->m_renderTarget = target; output->m_rendering = true; output->m_repaint = false; output->needsFrame = true;
        output->events.frame.emit();
        // Rendering may be skipped for an empty damage region. Do not reserve a slot forever.
        const bool skipped = output->m_rendering;
        if (skipped) { output->m_rendering = false; output->needsFrame = false; }
        // New damage during a skipped frame must not wait for the 200ms retry.
        // No new request means no unconditional idle render loop.
        if (skipped && output->m_repaint) output->scheduleFrame(AQ_SCHEDULE_NEEDS_FRAME);
    });
    owner->m_backend->addIdleEvent(m_idle);
}

static int exportFence() {
    auto display = eglGetCurrentDisplay();
    auto create = reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(eglGetProcAddress("eglCreateSyncKHR"));
    auto destroy = reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(eglGetProcAddress("eglDestroySyncKHR"));
    auto duplicate = reinterpret_cast<PFNEGLDUPNATIVEFENCEFDANDROIDPROC>(eglGetProcAddress("eglDupNativeFenceFDANDROID"));
    if (display != EGL_NO_DISPLAY && create && destroy && duplicate) {
        const auto sync = create(display, EGL_SYNC_NATIVE_FENCE_ANDROID, nullptr);
        if (sync != EGL_NO_SYNC_KHR) {
            glFlush(); const int fd = duplicate(display, sync); destroy(display, sync);
            if (fd >= 0) return fd;
        }
    }
    glFinish(); // Explicit synchronous fallback; -1 is now safe.
    return -1;
}

bool CAnlandOutput::test() {
    auto owner = m_backend.lock();
    const auto& pending = state->state();
    if (!owner || m_retired) return false;
    if (pending.buffer) {
        const auto buffer = dynamicPointerCast<CAnlandBuffer>(pending.buffer);
        if (!buffer || buffer->m_slot >= m_allocator->buffers.size() || m_allocator->buffers[buffer->m_slot] != buffer)
            return false;
    } // no client direct scanout
    if (pending.buffer && (pending.hdrMetadata.hdmi_metadata_type1.eotf != (hdrEnabled() ? 2 : 0) ||
                           pending.wideColorGamut != hdrEnabled())) {
        owner->m_backend->log(AQ_LOG_ERROR, "anland: frame color mode does not match consumer; refusing mislabeled PQ/SDR pixels");
        m_lost = true;
        return false;
    }
    const auto fmt = pending.drmFormat;
    return fmt == DRM_FORMAT_INVALID || (!m_allocator->buffers.empty() && fmt == m_allocator->buffers[0]->dmabuf().format);
}
bool CAnlandOutput::commit() {
    auto owner = m_backend.lock();
    if (!owner || m_retired) return false;
    const auto snapshot = state->snapshot();
    if (snapshot.error()) return false;
    const auto& pending = snapshot.state();
    // Local enable/disable/modeset does not submit a desktop frame. It must work
    // even while disconnected or waiting for an older frame's ACK/release.
    if (!pending.enabled || !(pending.committed & COutputState::AQ_OUTPUT_STATE_BUFFER) || !pending.buffer) {
        if (pending.enabled && !test()) return false;
        applyEnabled(pending.enabled);
        events.commit.emit();
        state->consume(snapshot);
        if (enabled && m_repaint) scheduleFrame(AQ_SCHEDULE_NEEDS_FRAME);
        return true;
    }
    if (!m_public || m_lost || m_releaseFault || !test()) return false;
    auto buffer = dynamicPointerCast<CAnlandBuffer>(pending.buffer);
    anland_de_target_t current = {};
    if (!buffer || !m_rendering || m_commitID || buffer->m_generation != m_renderTarget.generation || buffer->m_slot != m_renderTarget.index ||
        anland_de_backend_get_writable_target(m_public, &current) != 0 || current.generation != m_renderTarget.generation || current.index != m_renderTarget.index) {
        m_rendering = false; m_repaint = true; return false;
    }
    int fence = pending.explicitInFence;
    const bool ownFence = fence < 0;
    if (ownFence) fence = exportFence();
    anland_layer_state_t layer = {};
    layer.layer_id = m_layer; layer.buffer_id = uint64_t(buffer->m_slot) + 1;
    layer.destination = {0, 0, current.width, current.height}; layer.visible = true; layer.opacity = 1; layer.acquire_fence_fd = fence;
    uint64_t id = 0;
    const int accepted = anland_de_backend_commit(m_public, &layer, 1, &id);
    if (ownFence && fence >= 0) close(fence);
    if (accepted != 0) { m_rendering = false; m_repaint = true; return false; }
    m_commitID = id; buffer->backendPin(); m_pinned[layer.buffer_id] = buffer;
    m_rendering = false; needsFrame = false;
    applyEnabled(pending.enabled);
    events.commit.emit(); state->consume(snapshot);
    // A failed handoff still has a commit ID: dispatch its dropped/released outcome.
    if (anland_de_backend_present(m_public) != 0) m_lost = true;
    return true;
}

void CAnlandOutput::applyEnabled(bool value) {
    const bool changed = enabled != value;
    enabled = value;
    auto owner = m_backend.lock();
    if (!enabled) {
        cancelFrame();
    } else if (changed) {
        m_repaint = true;
    }
    if (owner) owner->syncMouseCapture();
}

bool CAnlandOutput::targetAvailable(const anland_de_target_t& target) const {
    if (!m_allocator || m_releaseFault || target.generation != m_generation ||
        target.index >= m_allocator->buffers.size()) return false;
    const auto& buffer = m_allocator->buffers[target.index];
    return buffer->m_generation == target.generation && buffer->backendPinCount() == 0;
}

std::vector<int> CAnlandOutput::releaseFDs() const {
    std::vector<int> fds;
    for (const auto& release : m_releases)
        if (!release.failed && release.fd >= 0) fds.push_back(release.fd);
    return fds;
}

void CAnlandOutput::retryReleases() {
    std::erase_if(m_releases, [this](SRelease& release) {
        if (release.failed) return false;
        pollfd pfd = {.fd = release.fd, .events = POLLIN};
        const int result = poll(&pfd, 1, 0);
        if (result < 0 && errno == EINTR) return false;
        const bool error = result < 0 || (pfd.revents & (POLLERR | POLLHUP | POLLNVAL));
        if (!error && (pfd.revents & POLLIN)) {
            close(release.fd);
            release.buffer->backendUnpin();
            return true;
        }
        if (!error && std::chrono::steady_clock::now() < release.deadline) return false;
        // No unpin on error/timeout: this image is NOT known to be reusable.
        if (release.fd >= 0 && !(pfd.revents & POLLNVAL)) close(release.fd);
        release.fd = -1;
        release.failed = true;
        m_releaseFault = true;
        m_rendering = false;
        needsFrame = false;
        m_repaint = true;
        m_lost = true;
        if (auto owner = m_backend.lock()) {
            if (owner->m_backend) owner->m_backend->log(AQ_LOG_ERROR,
                "anland: release fence failed/timed out; output stopped, buffer quarantined until teardown");
        }
        return false;
    });
}
void CAnlandOutput::onEvent(const anland_scene_event_t& event) {
    // A writable target is a consumer frame request, not merely an opportunity
    // to paint damage. The existing consumer waits for every selected slot and
    // times out after 5s; leaving an idle request unanswered reconnects the
    // session and can queue stale slot contents. Service schedules only after
    // dispatching the batch's releases, with the usual ACK/pin/fence gates.
    if (event.type == ANLAND_SCENE_EVENT_RENDER_TARGET_READY) {
        if (m_allocator && event.u.target_ready.generation == m_generation &&
            event.u.target_ready.count == m_allocator->buffers.size() &&
            event.u.target_ready.index < event.u.target_ready.count)
            m_repaint = true;
        return;
    }
    if ((event.type == ANLAND_SCENE_EVENT_PRESENTED || event.type == ANLAND_SCENE_EVENT_COMMIT_DROPPED) && event.commit_id == m_commitID && m_commitID) {
        const auto id = m_commitID; m_commitID = 0;
        const bool success = event.type == ANLAND_SCENE_EVENT_PRESENTED;
        if (!success) m_repaint = true;
        const uint64_t ns = success ? event.u.presented.presentation_ns : 0;
        timespec when{.tv_sec = time_t(ns / 1000000000), .tv_nsec = long(ns % 1000000000)};
        events.present.emit(SPresentEvent{.presented = success, .when = success && event.u.presented.presentation_ns ? &when : nullptr,
            .seq = ++m_sequence, .refresh = 0, .flags = 0, .commitID = id}); // consumer ACK, never physical VSync
    } else if (event.type == ANLAND_SCENE_EVENT_BUFFER_RELEASED) {
        auto it = m_pinned.find(event.u.released.buffer_id);
        if (it == m_pinned.end()) { if (event.u.released.release_fence_fd >= 0) close(event.u.released.release_fence_fd); return; }
        if (event.u.released.release_fence_fd >= 0) m_releases.push_back({event.u.released.release_fence_fd, it->second});
        else it->second->backendUnpin();
        m_pinned.erase(it);
    }
}
