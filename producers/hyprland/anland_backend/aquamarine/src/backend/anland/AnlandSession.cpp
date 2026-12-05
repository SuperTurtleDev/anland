#include <aquamarine/backend/AnlandBackend.hpp>
#include "AnlandOutput.hpp"
#include "anland_audio.h"
#include "anland_camera.h"
#include "anland_hdr.h"
#include "protocol.h"
#include <algorithm>
#include <cstdlib>
#include <poll.h>
#include <unistd.h>
#include <utility>

using namespace Aquamarine;
using namespace Hyprutils::Memory;

void CAnlandBackend::syncWatchers() {
    std::vector<std::pair<int, uint32_t>> wanted;
    const auto add = [&](int fd, uint32_t mask = 1) {
        if (fd >= 0) wanted.emplace_back(fd, mask);
    };
    const auto addOutput = [&](const CAnlandOutput& output) {
        if (output.m_public) {
            auto* device = anland_de_backend_device(output.m_public);
            add(anland_device_data_fd(device), 1 | (anland_device_pending_output(device) ? 2 : 0));
            add(anland_device_buffer_ready_fd(device));
            add(anland_device_direct_fence_fd(device));
            add(anland_scene_event_fd(anland_de_backend_scene(output.m_public)));
        }
        for (const int fd : output.releaseFDs()) add(fd);
    };
    add(m_timerFD);
    addOutput(*m_output);
    for (const auto& [id, output] : m_secondary) addOutput(*output);
    bool changed = m_watchersDirty || wanted.size() != m_watchers.size();
    for (size_t i = 0; !changed && i < wanted.size(); ++i)
        changed = wanted[i].first != m_watchers[i]->fd || wanted[i].second != m_watchers[i]->events;
    if (!changed) return;
    m_watchersDirty = false;
    m_watchers.clear();
    for (auto [fd, mask] : wanted) {
        auto watch = makeShared<SPollFD>();
        watch->fd = fd;
        watch->events = mask;
        watch->onSignal = [weak = self] { if (auto owner = weak.lock()) owner->service(); };
        m_watchers.push_back(watch);
    }
    if (m_ready && m_backend) m_backend->events.pollFDsChanged.emit();
}

void CAnlandBackend::loseSession() {
    auto& primary = *m_output;
    resetInput(primary);
    while (!m_secondary.empty()) removeSecondary(m_secondary.begin()->first);
    m_captureKnown = false;
    primary.m_generation = 0;
    primary.cancelFrame();
    anland_de_backend_drop_session(primary.m_public);
    primary.m_lost = false;
    m_watchersDirty = true;
}

void CAnlandBackend::service() {
    // AQ start/onReady precedes the WM's input/seat/protocol initialization.
    if (!m_ready || m_servicing) return;
    m_servicing = true;
    uint64_t ticks;
    const bool retry = m_timerFD >= 0 && read(m_timerFD, &ticks, sizeof(ticks)) == sizeof(ticks);
    auto& primary = *m_output;
    if (primary.m_lost) loseSession();
    if (!primary.m_public && retry && !primary.m_releaseFault) {
        anland_de_backend_config_t config = {};
        config.name = "Hyprland";
        config.present.endpoint = std::getenv("ANLAND_SOCKET");
        config.present.defer_connector = true;
        if (primary.attach(anland_de_backend_create(&config))) {
            m_backend->log(AQ_LOG_DEBUG, "anland: daemon control connection established; waiting for consumer targets");
            auto* device = anland_de_backend_device(primary.m_public);
            anland_device_set_pre_release_cb(device, [](void*) { anland_audio_set_fd(-1); anland_camera_clear(); }, this);
            anland_device_set_fallback_cb(device, [](void* data) { static_cast<CAnlandOutput*>(data)->m_lost = true; }, &primary);
            m_watchersDirty = true;
        }
    }
    if (primary.m_public) {
        auto* device = anland_de_backend_device(primary.m_public);
        if (retry && !primary.m_releaseFault && !anland_device_is_connected(device)) {
            if (!anland_device_is_daemon_alive(device))
                anland_de_backend_reopen(primary.m_public, std::getenv("ANLAND_SOCKET"));
            if (anland_de_backend_reconnect(primary.m_public) == 0) {
                m_backend->log(AQ_LOG_DEBUG, "anland: consumer session connected; pumping target publication");
                anland_audio_set_fd(anland_device_audio_fd(device));
                anland_device_request_resources(device, ANLAND_DEVICE_SERVICE_CAMERA, nullptr);
                uint32_t caps = ANLAND_DEVICE_EXTENDED_DISPLAY_AVAILABLE;
                if (!anland_hdr_environment_disabled(std::getenv("ANLAND_HDR")))
                    caps |= ANLAND_DEVICE_EXTENDED_DISPLAY_HDR10;
                if (anland_device_set_consumer_var(device, ANLAND_DEVICE_VAR_EXTENDED_DISPLAY, caps) != 0)
                    primary.m_lost = true;
                m_captureKnown = false;
                m_watchersDirty = true;
            }
        }
        if (!primary.m_lost && anland_device_is_connected(device)) {
            anland_de_backend_pump(primary.m_public, 0);
            onInputReadable(primary);
            if (anland_device_pending_output(device) && anland_device_flush_output(device) < 0)
                primary.m_lost = true;
        }
        dispatchScene(primary);
        if (primary.m_lost) { loseSession(); dispatchScene(primary); }
        primary.retryReleases();
        if (primary.m_repaint) primary.scheduleFrame(IOutput::AQ_SCHEDULE_DAMAGE);
    }

    for (auto it = m_secondary.begin(); it != m_secondary.end();) {
        const auto output = (it++)->second;
        if (!output->m_published && std::chrono::steady_clock::now() >= output->m_connectDeadline)
            output->m_lost = true;
        if (!output->m_lost && output->m_public) {
            auto* device = anland_de_backend_device(output->m_public);
            if (!anland_device_is_connected(device)) {
                // The direct channel must never try to recover through the daemon.
                const int fence = anland_device_direct_fence_fd(device);
                pollfd pfd = {.fd = fence, .events = POLLRDHUP};
                if (fence < 0 || (poll(&pfd, 1, 0) > 0 && (pfd.revents & (POLLRDHUP | POLLHUP | POLLERR | POLLNVAL))))
                    output->m_lost = true;
                else
                    anland_de_backend_reconnect(output->m_public);
            }
            if (!output->m_lost && anland_device_is_connected(device)) {
                anland_de_backend_pump(output->m_public, 0);
                dispatchScene(*output);
                // An INPUT event may follow BUFS_READY before the first
                // render slot. Consume it even before publishing the output.
                onInputReadable(*output);
                output->retryReleases();
                if (output->m_repaint) output->scheduleFrame(IOutput::AQ_SCHEDULE_DAMAGE);
            }
            if (anland_device_data_fd(device) < 0) output->m_lost = true;
        }
        if (output->m_lost) removeSecondary(output->m_displayId);
    }
    if (queryMouseCapture) updateMouseCapture(queryMouseCapture());
    syncMouseCapture();
    if (primary.m_lost) { loseSession(); dispatchScene(primary); }
    syncWatchers();
    m_servicing = false;
}

void CAnlandBackend::dispatchScene(CAnlandOutput& output) {
    if (!output.m_public) return;
    anland_scene_event_t events[32];
    size_t count = 0;
    for (unsigned budget = 0; budget < 4; ++budget) {
        if (anland_de_backend_dispatch(output.m_public, events, 32, &count) != 0 || !count) break;
        for (size_t i = 0; i < count; ++i) {
            const auto& event = events[i];
            if (event.type == ANLAND_SCENE_EVENT_RENDER_TARGET_READY && !output.m_lost) {
                anland_de_target_t target = {};
                if (anland_de_backend_get_target(output.m_public, &target) != 0 || target.generation != event.u.target_ready.generation)
                    continue;
                if (output.m_generation != target.generation) {
                    anland_device_output_t mode = {};
                    if (anland_de_backend_get_output(output.m_public, &mode) != 0 ||
                        (output.m_connector != 1 && (mode.format != output.m_announcedFormat ||
                         target.width != output.m_width || target.height != output.m_height)) ||
                        !output.m_allocator->import(output.m_public, target)) {
                        m_backend->log(AQ_LOG_ERROR, "anland: target descriptors rejected for " + output.name);
                        output.m_lost = true;
                        continue;
                    }
                    output.m_generation = target.generation;
                    output.m_width = target.width;
                    output.m_height = target.height;
                    if (mode.refresh_mhz && output.m_connector == 1)
                        output.m_refresh = mode.refresh_mhz;
                    if (!output.resetForSession())
                        output.m_lost = true;
                    else if (!output.m_published)
                        publishOutput(output);
                }
            } else if (event.type == ANLAND_SCENE_EVENT_OUTPUT_CHANGED && !output.m_lost &&
                       output.m_connector == 1) {
                output.m_width = event.u.output.width;
                output.m_height = event.u.output.height;
                if (event.u.output.refresh_mhz) output.m_refresh = event.u.output.refresh_mhz;
                if (output.m_published) output.updateMode();
            }
            output.onEvent(event);
        }
    }
}

void CAnlandBackend::publishOutput(CAnlandOutput& output) {
    if (!m_ready || output.m_published) return;
    output.m_published = true;
    output.m_touch = makeShared<CAnlandTouch>(output.name, output.m_connector);
    output.m_tablet = makeShared<CAnlandTablet>(output.name, output.m_connector);
    m_backend->events.newOutput.emit(output.m_self.lock());
    m_backend->events.newTouch.emit(output.m_touch);
    m_backend->events.newTablet.emit(output.m_tablet);
}

void CAnlandBackend::handleDisplayEvent(const anland_device_input_t& event) {
    const auto& mode = event.display_event;
    if (!mode.id) return;
    const auto old = m_secondary.find(mode.id);
    const bool matches = old != m_secondary.end() && old->second->m_announcement == mode.announcement;
    if (mode.action == ANLAND_DEVICE_DISPLAY_EVENT_REMOVE) {
        if (matches) removeSecondary(mode.id);
        return;
    }
    if (mode.action == ANLAND_DEVICE_DISPLAY_EVENT_UPDATE) {
        if (matches && mode.refresh_mhz >= 1000 && mode.refresh_mhz <= 1000000) {
            old->second->m_refresh = mode.refresh_mhz;
            if (old->second->m_published) old->second->updateMode();
        }
        return;
    }
    if (mode.action != ANLAND_DEVICE_DISPLAY_EVENT_ADD || matches || !mode.width || !mode.height ||
        mode.width > 16384 || mode.height > 16384 || mode.refresh_mhz > 1000000 ||
        anland_hdr_mode_for_hal(mode.format, !anland_hdr_environment_disabled(std::getenv("ANLAND_HDR"))) == ANLAND_HDR_REJECTED)
        return;

    removeSecondary(mode.id);
    uint32_t connector = 2;
    while (std::any_of(m_secondary.begin(), m_secondary.end(), [&](const auto& item) { return item.second->m_connector == connector; }))
        ++connector;
    auto output = makeShared<CAnlandOutput>(self, connector);
    output->m_self = output;
    output->m_allocator = makeShared<CAnlandAllocator>(self, output);
    output->m_displayId = mode.id;
    output->m_announcement = mode.announcement;
    if (++m_displaySerial == 0) ++m_displaySerial;
    output->m_serial = m_displaySerial;
    output->m_width = mode.width;
    output->m_height = mode.height;
    output->m_announcedFormat = mode.format;
    if (mode.refresh_mhz >= 1000) output->m_refresh = mode.refresh_mhz;
    output->m_connectDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    m_secondary.emplace(mode.id, output);
    const uint32_t args[] = {mode.id, output->m_serial, mode.announcement};
    auto* device = anland_de_backend_device(m_output->m_public);
    if (anland_device_request_resources(device, ANLAND_DEVICE_SERVICE_DISPLAY, args) != 0)
        m_output->m_lost = true;
}

void CAnlandBackend::handleDisplayResources(const anland_device_input_t& event, const int* fds, int count) {
    const auto it = m_secondary.find(event.resource.id);
    if (it == m_secondary.end() || it->second->m_serial != event.resource.serial || it->second->m_public ||
        it->second->m_lost) {
        for (int i = 0; i < count; ++i) close(fds[i]);
        return;
    }
    auto& output = *it->second;
    if (event.type != ANLAND_DEVICE_IN_RESOURCE || count != ANLAND_DEVICE_DISPLAY_DIRECT_FDS) {
        for (int i = 0; i < count; ++i) close(fds[i]);
        removeSecondary(output.m_displayId);
        return;
    }
    const screen_info mode{output.m_width, output.m_height, output.m_announcedFormat, output.m_refresh};
    const auto name = "anland-" + std::to_string(output.m_connector);
    if (!output.attach(anland_de_backend_create_from_fds(fds, &mode, name.c_str()))) {
        removeSecondary(output.m_displayId);
        return;
    }
    anland_device_set_fallback_cb(anland_de_backend_device(output.m_public),
                                  [](void* data) { static_cast<CAnlandOutput*>(data)->m_lost = true; }, &output);
    m_watchersDirty = true;
}

void CAnlandBackend::removeSecondary(uint32_t id) {
    const auto it = m_secondary.find(id);
    if (it == m_secondary.end()) return;
    const auto output = it->second;
    m_secondary.erase(it);
    output->m_lost = true;
    output->m_retired = true;
    m_watchersDirty = true;
    resetInput(*output);

    // Notify at unplug even if a listener still holds the device. Its base
    // destructor also emits destroy, so take the listeners for this emission.
    const auto removeDevice = [](auto& device) {
        if (!device) return;
        auto destroy = std::exchange(device->events.destroy, {});
        destroy.emit();
        device.reset();
    };
    removeDevice(output->m_touch);
    removeDevice(output->m_tablet);
    output->cancelFrame();
    output->enabled = false;
    if (output->m_public) {
        anland_de_backend_drop_session(output->m_public);
        dispatchScene(*output);
    }
    if (output->m_published) output->events.destroy.emit();
    output->detach();
}
