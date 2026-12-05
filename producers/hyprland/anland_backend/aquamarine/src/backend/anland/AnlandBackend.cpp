#include <aquamarine/backend/AnlandBackend.hpp>
#include "AnlandOutput.hpp"
#include "AnlandInput.hpp"
#include "anland_audio.h"
#include "anland_camera.h"
#include "anland_hdr.h"
#include <fcntl.h>
#include <sys/timerfd.h>
#include <unistd.h>
#include <cstdlib>
#include <algorithm>

using namespace Aquamarine;
using namespace Hyprutils::Memory;

CAnlandBackend::CAnlandBackend(CSharedPointer<CBackend> backend) : m_backend(backend) { ; }
CAnlandBackend::~CAnlandBackend() {
    m_ready = false;
    if (auto backend = m_backend.lock(); backend && m_readyIdle) backend->removeIdleEvent(m_readyIdle);
    m_readyIdle.reset();
    while (!m_secondary.empty()) removeSecondary(m_secondary.begin()->first);
    if (m_output) {
        resetInput(*m_output);
        m_output->detach();
        m_output.reset();
    }
    anland_audio_stop();
    anland_camera_stop();
    m_watchers.clear();
    if (m_timerFD >= 0) close(m_timerFD);
    if (m_renderFD >= 0) close(m_renderFD);
}
eBackendType CAnlandBackend::type() { return AQ_BACKEND_ANLAND; }
int CAnlandBackend::drmFD() { return m_renderFD; }
int CAnlandBackend::drmRenderNodeFD() { return m_renderFD; }
uint32_t CAnlandBackend::capabilities() { return AQ_BACKEND_CAPABILITY_POINTER; }
CWeakPointer<IBackendImplementation> CAnlandBackend::getPrimary() { return {}; }
CSharedPointer<IAllocator> CAnlandBackend::preferredAllocator() { return m_output ? m_output->m_allocator : nullptr; }
std::vector<CSharedPointer<IAllocator>> CAnlandBackend::getAllocators() {
    std::vector<CSharedPointer<IAllocator>> allocators;
    if (m_output) allocators.push_back(m_output->m_allocator);
    for (const auto& [id, output] : m_secondary)
        if (output->m_published) allocators.push_back(output->m_allocator);
    return allocators;
}
std::vector<SDRMFormat> CAnlandBackend::getCursorFormats() { return {}; } // software composited cursor
std::vector<SDRMFormat> CAnlandBackend::getRenderFormats() { return m_output ? m_output->getRenderFormats() : std::vector<SDRMFormat>{}; }
bool CAnlandBackend::inFallback() const {
    return !m_output || !anland_device_is_connected(anland_de_backend_device(m_output->m_public));
}

bool CAnlandBackend::start() {
    const char* node = std::getenv("ANLAND_DRM_DEVICE");
    m_renderFD = open(node && *node ? node : "/dev/dri/renderD128", O_RDWR | O_CLOEXEC);
    if (m_renderFD < 0) return false; // no empty GPU device substitution
    m_timerFD = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
    if (m_timerFD < 0) return false;
    const itimerspec timer = {.it_interval = {.tv_sec = 0, .tv_nsec = 200000000}, .it_value = {.tv_sec = 0, .tv_nsec = 1}};
    if (timerfd_settime(m_timerFD, 0, &timer, nullptr) < 0) return false;
    m_output = makeShared<CAnlandOutput>(self, 1);
    m_output->m_self = m_output;
    m_output->m_allocator = makeShared<CAnlandAllocator>(self, m_output);
    m_backend->primaryAllocator = m_output->m_allocator;
    m_pointer = makeShared<CAnlandPointer>();
    m_keyboard = makeShared<CAnlandKeyboard>();
    // Start engines once; borrowed resource fd detachment happens before transport release.
    const int audioResult = anland_audio_start();
    const int cameraResult = anland_camera_start();
    if (audioResult != 0) m_backend->log(AQ_LOG_WARNING, "anland: audio engine initialization failed");
    if (cameraResult != 0) m_backend->log(AQ_LOG_WARNING, "anland: camera engine initialization failed");
    service(); syncWatchers();
    return true;
}
void CAnlandBackend::onReady() {
    // CBackend::start calls onReady synchronously, before the WM has created
    // its InputManager/SeatManager. Publish only after it starts pumping AQ.
    if (m_ready || m_readyIdle) return;
    auto backend = m_backend.lock();
    if (!backend) return;
    m_readyIdle = makeShared<std::function<void()>>([weak = self] {
        auto owner = weak.lock();
        if (!owner) return;
        owner->m_readyIdle.reset();
        auto backend = owner->m_backend.lock();
        if (!backend || owner->m_ready) return;
        owner->m_ready = true;
        backend->log(AQ_LOG_DEBUG, "anland: WM event loop ready; publishing input devices before session service");
        backend->events.newPointer.emit(owner->m_pointer);
        backend->events.newKeyboard.emit(owner->m_keyboard);
        owner->service();
    });
    backend->addIdleEvent(m_readyIdle);
}
bool CAnlandBackend::createOutput(const std::string& requested) {
    if (!m_output || !m_output->m_generation || m_output->m_allocator->buffers.empty())
        return false;
    if (m_output->m_published)
        return requested.empty() || requested == m_output->name;
    if (!requested.empty()) m_output->name = requested;
    publishOutput(*m_output);
    return m_output->m_published;
}
std::vector<CSharedPointer<SPollFD>> CAnlandBackend::pollFDs() { return m_watchers; }
bool CAnlandBackend::dispatchEvents() { service(); return true; }

bool CAnlandBackend::sendClipboardToConsumer(const std::string& text) {
    if (inFallback()) return false;
    auto device = anland_de_backend_device(m_output->m_public);
    if (anland_device_queue_clipboard(device, text.data(), text.size()) != 0) return false;
    const int result = anland_device_flush_output(device);
    if (result < 0) m_output->m_lost = true;
    syncWatchers(); return result >= 0;
}
void CAnlandBackend::updateMouseCapture(bool active) {
    m_capture = active;
    syncMouseCapture();
}
const CAnlandOutput* CAnlandBackend::findOutput(const IOutput* output) const {
    if (!output) return nullptr;
    if (m_output.get() == output) return m_output.get();
    for (const auto& [id, candidate] : m_secondary)
        if (candidate.get() == output) return candidate.get();
    return nullptr;
}

bool CAnlandBackend::notifyRenderImportFailure(IOutput* output, CSharedPointer<IBuffer> buffer) {
    auto* target = const_cast<CAnlandOutput*>(findOutput(output));
    const auto imported = dynamicPointerCast<CAnlandBuffer>(buffer);
    if (!target || !imported || !target->m_rendering || !target->targetAvailable(target->m_renderTarget) ||
        target->m_allocator->buffers[target->m_renderTarget.index] != imported)
        return false;

    if (m_backend) m_backend->log(AQ_LOG_ERROR, "anland: render-target GPU import failed on " + target->name);
    target->cancelFrame();
    target->m_lost = true;
    return true;
}

size_t CAnlandBackend::renderBufferCount(const IOutput* output) const {
    const auto* target = findOutput(output);
    return target ? target->m_allocator->buffers.size() : 0;
}

bool CAnlandBackend::hdrEnabled(const IOutput* output) const {
    const auto* target = findOutput(output);
    return target && target->hdrEnabled();
}

float CAnlandBackend::hdrSdrWhiteNits(const IOutput* output) const {
    const auto* target = findOutput(output);
    return target && target->hdrEnabled() ? anland_device_hdr_sdr_white_nits(anland_de_backend_device(target->m_public)) : ANLAND_HDR_SDR_WHITE_NITS;
}
float CAnlandBackend::hdrContentGain(const IOutput* output) const {
    const auto* target = findOutput(output);
    return target && target->hdrEnabled() ? anland_device_hdr_content_gain_percent(anland_de_backend_device(target->m_public)) / 100.0f : 1.0f;
}
float CAnlandBackend::hdrPeakNits() { return ANLAND_HDR_PEAK_NITS; }

bool CAnlandBackend::effectiveMouseCapture() const {
    return m_capture && m_output && m_output->enabled && !m_output->m_lost && !m_output->m_releaseFault;
}
void CAnlandBackend::syncMouseCapture() {
    if (inFallback() || m_output->m_lost) { m_captureKnown = false; return; }
    const bool active = effectiveMouseCapture();
    if (m_captureKnown && m_captureSent == active) return;
    if (anland_device_set_consumer_var(anland_de_backend_device(m_output->m_public), ANLAND_DEVICE_VAR_CAPTURE_MOUSE, active) != 0) {
        m_captureKnown = false;
        m_output->m_lost = true;
        return;
    }
    m_captureSent = active;
    m_captureKnown = true;
}

void CAnlandBackend::updateActiveScheduling(pid_t pid) {
    const pid_t wanted = pid > 0 ? pid : getpid();
    if (wanted == m_activeSchedPid)
        return;

    const pid_t previous = m_activeSchedPid;
    m_activeSchedPid = wanted;
    auto* device = m_output ? anland_de_backend_device(m_output->m_public) : nullptr;
    const bool connected = device && !inFallback() && !m_output->m_lost;
    if (connected && previous > 0 &&
        anland_device_scheduling(device, previous,
                                 ANLAND_DEVICE_SCHED_FLAG_SETTREE) != 0) {
        m_output->m_lost = true;
        return;
    }

    if (!connected)
        return;
    if (anland_device_scheduling(device, wanted,
                                 ANLAND_DEVICE_SCHED_FLAG_SETTREE |
                                 ANLAND_DEVICE_SCHED_FLAG_ON) != 0)
        m_output->m_lost = true;
}

void CAnlandBackend::resendScheduling() {
    if (inFallback() || m_output->m_lost)
        return;
    const pid_t wanted = m_activeSchedPid > 0 ? m_activeSchedPid : getpid();
    if (anland_device_scheduling(anland_de_backend_device(m_output->m_public), wanted,
                                 ANLAND_DEVICE_SCHED_FLAG_SETTREE |
                                 ANLAND_DEVICE_SCHED_FLAG_ON) != 0) {
        m_output->m_lost = true;
        return;
    }
    m_activeSchedPid = wanted;
}
