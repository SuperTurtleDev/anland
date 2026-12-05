#include <aquamarine/backend/AnlandBackend.hpp>
#include "AnlandOutput.hpp"
#include "AnlandInput.hpp"
#include "anland_camera.h"
#include "anland_hdr.h"
#include <algorithm>
#include <cmath>
#include <time.h>
#include <unistd.h>

using namespace Aquamarine;
using namespace Hyprutils::Math;
static uint32_t inputTime() { timespec now{}; clock_gettime(CLOCK_MONOTONIC, &now); return uint32_t(now.tv_sec * 1000 + now.tv_nsec / 1000000); }
void CAnlandBackend::tabletFrame(CAnlandOutput& output, const anland_tablet_sample& previous, const anland_tablet_sample& sample) {
    if (!output.m_tablet || !output.m_width || !output.m_height) return;
    auto& tool = output.m_tablet->tools[sample.tool_id];
    if (!tool) {
        tool = Hyprutils::Memory::makeShared<CAnlandTabletTool>();
        tool->type = sample.tool_type == TABLET_TOOL_ERASER ? ITabletTool::AQ_TABLET_TOOL_TYPE_ERASER : ITabletTool::AQ_TABLET_TOOL_TYPE_PEN;
        tool->serial = (uint64_t(sample.device_id) << 32) | sample.tool_id;
        if (sample.capabilities & TABLET_CAP_PRESSURE) tool->capabilities |= ITabletTool::AQ_TABLET_TOOL_CAPABILITY_PRESSURE;
        if (sample.capabilities & TABLET_CAP_TILT) tool->capabilities |= ITabletTool::AQ_TABLET_TOOL_CAPABILITY_TILT;
        if (sample.capabilities & TABLET_CAP_DISTANCE) tool->capabilities |= ITabletTool::AQ_TABLET_TOOL_CAPABILITY_DISTANCE;
    }
    const Vector2D absolute{std::clamp(double(sample.x) / output.m_width, 0.0, 1.0), std::clamp(double(sample.y) / output.m_height, 0.0, 1.0)};
    const bool in = sample.flags & TABLET_FLAG_PROXIMITY, wasIn = previous.flags & TABLET_FLAG_PROXIMITY;
    const bool down = sample.flags & TABLET_FLAG_TIP_DOWN, wasDown = previous.flags & TABLET_FLAG_TIP_DOWN;
    const auto time = sample.time_msec;
    if (in && !wasIn)
        output.m_tablet->events.proximity.emit(ITablet::SProximityEvent{.tool=tool,.timeMs=time,.absolute=absolute,.in=true});
    if (wasDown && !down)
        output.m_tablet->events.tip.emit(ITablet::STipEvent{.tool=tool,.timeMs=time,.absolute=absolute,.down=false});
    if (in) {
        uint32_t axes = AQ_TABLET_TOOL_AXIS_X | AQ_TABLET_TOOL_AXIS_Y;
        if (sample.capabilities & TABLET_CAP_PRESSURE) axes |= AQ_TABLET_TOOL_AXIS_PRESSURE;
        if (sample.capabilities & TABLET_CAP_TILT) axes |= AQ_TABLET_TOOL_AXIS_TILT_X | AQ_TABLET_TOOL_AXIS_TILT_Y;
        if (sample.capabilities & TABLET_CAP_DISTANCE) axes |= AQ_TABLET_TOOL_AXIS_DISTANCE;
        output.m_tablet->events.axis.emit(ITablet::SAxisEvent{.tool=tool,.timeMs=time,.updatedAxes=axes,.absolute=absolute,
            .delta=wasIn ? Vector2D{(sample.x-previous.x)/output.m_width,(sample.y-previous.y)/output.m_height} : Vector2D{},
            .tilt={sample.tilt_x,sample.tilt_y},.pressure=sample.pressure,.distance=sample.distance});
    }
    if (down && !wasDown)
        output.m_tablet->events.tip.emit(ITablet::STipEvent{.tool=tool,.timeMs=time,.absolute=absolute,.down=true});
    for (unsigned i = 0; i < 2; ++i) if ((sample.buttons ^ previous.buttons) & (1u << i))
        output.m_tablet->events.button.emit(ITablet::SButtonEvent{.tool=tool,.timeMs=time,.button=0x14bu+i,.down=bool(sample.buttons & (1u<<i))});
    if (!in && wasIn)
        output.m_tablet->events.proximity.emit(ITablet::SProximityEvent{.tool=tool,.timeMs=time,.absolute=absolute,.in=false});
}
std::string CAnlandBackend::inputOutput(const ITouch* device) {
    const auto* touch = dynamic_cast<const CAnlandTouch*>(device);
    return touch ? touch->outputName : "";
}

std::string CAnlandBackend::inputOutput(const ITablet* device) {
    const auto* tablet = dynamic_cast<const CAnlandTablet*>(device);
    return tablet ? tablet->outputName : "";
}

bool CAnlandBackend::heldByOtherOutput(const CAnlandOutput& output, uint32_t code,
                                      std::set<uint32_t> CAnlandOutput::*held) const {
    if (m_output.get() != &output && (m_output.get()->*held).contains(code))
        return true;
    return std::any_of(m_secondary.begin(), m_secondary.end(), [&](const auto& item) {
        return item.second.get() != &output && (item.second.get()->*held).contains(code);
    });
}

void CAnlandBackend::cancelTextQueuedKeys() {
    if (m_output) resetInput(*m_output);
}

void CAnlandBackend::deliverTextQueuedKey(uint32_t key, bool pressed, uint32_t time) {
    if (m_output) deliverKey(*m_output, key, pressed, time);
}

void CAnlandBackend::deliverKey(CAnlandOutput& output, uint32_t key, bool pressed, uint32_t time) {
    if (pressed) {
        if (heldByOtherOutput(output, key, &CAnlandOutput::m_keys)) return;
        output.m_keys.insert(key);
    } else {
        m_output->m_keys.erase(key);
        for (auto& [id, other] : m_secondary) other->m_keys.erase(key);
    }
    m_keyboard->events.key.emit(IKeyboard::SKeyEvent{.timeMs=time, .key=key, .pressed=pressed});
}

void CAnlandBackend::resetInput(CAnlandOutput& output) {
    if (m_output.get() == &output && onInputReset) onInputReset();
    const auto time = inputTime();
    unsigned cursor = 0;
    anland_tablet_sample previous{}, sample{};
    while (output.m_tablet && anland_tablet_release_next(&output.m_tablet->state, &cursor, &previous, &sample)) {
        sample.time_msec = time;
        tabletFrame(output, previous, sample);
    }
    if (output.m_tablet) output.m_tablet->tools.clear();
    if (m_keyboard) {
        for (auto key : output.m_keys)
            if (!heldByOtherOutput(output, key, &CAnlandOutput::m_keys))
                m_keyboard->events.key.emit(IKeyboard::SKeyEvent{.timeMs=time, .key=key, .pressed=false});
    }
    if (m_pointer) {
        for (auto button : output.m_buttons)
            if (!heldByOtherOutput(output, button, &CAnlandOutput::m_buttons))
                m_pointer->events.button.emit(IPointer::SButtonEvent{.timeMs=time, .button=button, .pressed=false});
        if (!output.m_buttons.empty()) m_pointer->events.frame.emit();
    }
    if (output.m_touch) {
        for (auto id : output.m_touches) output.m_touch->events.up.emit(ITouch::SUpEvent{.timeMs=time, .touchID=id});
        if (!output.m_touches.empty()) output.m_touch->events.frame.emit();
    }
    output.m_keys.clear();
    output.m_buttons.clear();
    output.m_touches.clear();
    output.m_payload.clear();
    output.m_pendingInput = {};
}

void CAnlandBackend::onInputReadable(CAnlandOutput& output) {
    auto* device = anland_de_backend_device(output.m_public);
    const bool primary = m_output.get() == &output;
    // Android history arrives as consecutive relative samples. Avoid repeating
    // the WM's focus/hit-test/frame path for every sample, without adding an idle
    // or timer delay. Only merge a short same-direction run from this drain.
    // Buttons/modifiers/axes are ordering barriers; locked pointers and drag
    // paths keep their individual samples. Nothing persists across dispatches.
    Vector2D motion;
    unsigned samples = 0;
    uint32_t motionTime = 0;
    const auto flushMotion = [&] {
        if (!samples) return;
        if (!output.m_lost) {
            m_pointer->events.move.emit(IPointer::SMoveEvent{.timeMs=motionTime, .delta=motion, .unaccel=motion});
            m_pointer->events.frame.emit();
        }
        motion = {}; samples = 0;
    };
    for (unsigned budget = 0; budget < 64 && !output.m_lost; ++budget) {
        const auto pending = output.m_pendingInput;
        if (pending.type) {
            if (std::chrono::steady_clock::now() > output.m_payloadDeadline) {
                output.m_lost = true;
                break;
            }
            int result = 0;
            if (pending.type == ANLAND_DEVICE_IN_RESOURCE || pending.type == ANLAND_DEVICE_IN_RESOURCE_INVALID) {
                int fds[16], count = 0;
                result = anland_device_read_fds(device, fds, 16, &count, 0);
                if (result == 1) {
                    if (uint32_t(count) != pending.resource.fdnum) {
                        for (int i = 0; i < count; ++i) close(fds[i]);
                        output.m_lost = true;
                        break;
                    }
                    if (pending.resource.type == ANLAND_DEVICE_SERVICE_DISPLAY)
                        handleDisplayResources(pending, fds, count);
                    else if (pending.type == ANLAND_DEVICE_IN_RESOURCE &&
                             pending.resource.type == ANLAND_DEVICE_SERVICE_CAMERA && count >= 2)
                        anland_camera_set_resources(fds[0], fds + 1, count - 1);
                    else {
                        for (int i = 0; i < count; ++i) close(fds[i]);
                        if (pending.resource.type == ANLAND_DEVICE_SERVICE_CAMERA) anland_camera_clear();
                    }
                }
            } else {
                result = anland_device_read_input(device, output.m_payload.data(), output.m_payload.size(), 0);
                if (result == 1) {
                    if (pending.type == ANLAND_DEVICE_IN_CLIPBOARD && onClipboardFromConsumer)
                        onClipboardFromConsumer(output.m_payload.data(), output.m_payload.size(), m_clipboardFromConsumerUserdata);
                    else if (pending.type == ANLAND_DEVICE_IN_TEXT_INPUT && onTextFromConsumer)
                        onTextFromConsumer(output.m_payload.data(), output.m_payload.size(), m_textFromConsumerUserdata);
                }
            }
            if (result < 0) output.m_lost = true;
            if (result <= 0) break;
            output.m_pendingInput = {};
            output.m_payload.clear();
        }
        anland_device_input_t event = {};
        const uint32_t previousWhite = anland_device_hdr_sdr_white_nits(device);
        const uint32_t previousGain = anland_device_hdr_content_gain_percent(device);
        const int result = anland_device_poll_input(device, &event, 0);
        if (result < 0) output.m_lost = true;
        if (result <= 0) break;
        const uint32_t time = inputTime();
        if (event.type != ANLAND_DEVICE_IN_PTR_MOTION && event.type != ANLAND_DEVICE_IN_POINTER_RELATIVE) flushMotion();
        if (!primary && (event.type == ANLAND_DEVICE_IN_CLIPBOARD || event.type == ANLAND_DEVICE_IN_TEXT_INPUT ||
                         event.type == ANLAND_DEVICE_IN_RESOURCE || event.type == ANLAND_DEVICE_IN_RESOURCE_INVALID ||
                         event.type == ANLAND_DEVICE_IN_DISPLAY_EVENT)) {
            output.m_lost = true;
            break;
        }
        if (anland_tablet_is_event(event.type)) {
            anland_tablet_sample previous{}, sample{};
            if (!output.m_tablet || !output.enabled) continue;
            const int tablet = anland_tablet_feed(&output.m_tablet->state, &event, &previous, &sample);
            if (tablet < 0) { output.m_lost = true; break; }
            if (tablet > 0) tabletFrame(output, previous, sample);
            continue;
        }
        switch (event.type) {
            case ANLAND_DEVICE_IN_ACTION:
                if (output.hdrEnabled() && output.m_published &&
                    ((event.input_action.action == ANLAND_HDR_ACTION_SDR_WHITE && anland_device_hdr_sdr_white_nits(device) != previousWhite) ||
                     (event.input_action.action == ANLAND_HDR_ACTION_CONTENT_GAIN && anland_device_hdr_content_gain_percent(device) != previousGain))) {
                    // Notify the WM to refresh native CM without a modeset or
                    // replacing imported targets. The getter already changed.
                    output.events.state.emit(IOutput::SStateEvent{});
                    output.scheduleFrame(IOutput::AQ_SCHEDULE_DAMAGE);
                }
                break;
            case ANLAND_DEVICE_IN_PTR_MOTION:
            case ANLAND_DEVICE_IN_POINTER_RELATIVE: {
                if (!output.enabled) break;
                if (!primary && event.type == ANLAND_DEVICE_IN_PTR_MOTION && !m_capture) {
                    flushMotion();
                    if (!std::isfinite(event.pointer_motion.x) || !std::isfinite(event.pointer_motion.y)) break;
                    const auto pos = Vector2D{std::clamp(double(event.pointer_motion.x) / output.m_width, 0.0, 1.0),
                                              std::clamp(double(event.pointer_motion.y) / output.m_height, 0.0, 1.0)};
                    m_pointer->events.warp.emit(IPointer::SWarpEvent{.timeMs = time, .absolute = pos, .output = output.m_self});
                    m_pointer->events.frame.emit();
                    break;
                }
                const Vector2D delta{event.pointer_motion.dx, event.pointer_motion.dy};
                if (!std::isfinite(delta.x) || !std::isfinite(delta.y) || delta == Vector2D{}) break;
                const bool raw = m_capture || !output.m_buttons.empty();
                const bool reversal = (motion.x * delta.x < 0) || (motion.y * delta.y < 0);
                if (raw || reversal || (samples && time - motionTime >= 2)) flushMotion();
                if (!samples) motionTime = time;
                motion += delta; ++samples;
                if (raw || samples >= 8) flushMotion();
                break;
            }
            case ANLAND_DEVICE_IN_PTR_BUTTON: {
                const auto button = event.pointer_button.button;
                if (button < 0x110 || button > 0x11f) break;
                const bool pressed = event.pointer_button.pressed != 0;
                if (pressed) {
                    if (!output.enabled || output.m_buttons.contains(button) || heldByOtherOutput(output, button, &CAnlandOutput::m_buttons))
                        break;
                    output.m_buttons.insert(button);
                } else {
                    // A physical button may be released from another Android window.
                    m_output->m_buttons.erase(button);
                    for (auto& [id, other] : m_secondary) other->m_buttons.erase(button);
                }
                m_pointer->events.button.emit(IPointer::SButtonEvent{.timeMs=time, .button=button, .pressed=pressed});
                m_pointer->events.frame.emit();
                break;
            }
            case ANLAND_DEVICE_IN_PTR_AXIS: {
                const double value = event.pointer_axis.value;
                if (!output.enabled || !std::isfinite(value) || event.pointer_axis.axis > 1) break;
                m_pointer->events.axis.emit(IPointer::SAxisEvent{.timeMs=time,
                    .axis=event.pointer_axis.axis ? IPointer::AQ_POINTER_AXIS_HORIZONTAL : IPointer::AQ_POINTER_AXIS_VERTICAL,
                    // The wire has no source/finger metadata. Zero discrete
                    // means a continuous value, not a wheel event with v120=0:
                    // Hyprland's wheel emulation would quantize/drop this delta.
                    // Do not invent FINGER or swipe/pinch gestures from it.
                    .source=event.pointer_axis.discrete ? IPointer::AQ_POINTER_AXIS_SOURCE_WHEEL : IPointer::AQ_POINTER_AXIS_SOURCE_CONTINUOUS,
                    .delta=value, .discrete=double(event.pointer_axis.discrete) * 120.0});
                m_pointer->events.frame.emit(); break;
            }
            case ANLAND_DEVICE_IN_KEY: {
                if (event.key.keycode < 0 || event.key.keycode > 767 || (event.key.action != ANLAND_DEVICE_ACTION_DOWN && event.key.action != ANLAND_DEVICE_ACTION_UP)) break;
                const auto key = uint32_t(event.key.keycode); const bool pressed = event.key.action == ANLAND_DEVICE_ACTION_DOWN;
                if (!output.m_published) break;
                if (!primary || !queueTextKey || !queueTextKey(key, pressed, time))
                    deliverKey(output, key, pressed, time);
                break;
            }
            case ANLAND_DEVICE_IN_TOUCH: {
                const auto localId = event.touch.pointer_id;
                if (!output.m_touch || localId < 0 || localId > 31 || !output.m_width || !output.m_height ||
                    !std::isfinite(event.touch.x) || !std::isfinite(event.touch.y)) break;
                const auto id = int32_t((output.m_connector - 1) * 32 + localId);
                const Vector2D pos{std::clamp(double(event.touch.x)/output.m_width,0.0,1.0), std::clamp(double(event.touch.y)/output.m_height,0.0,1.0)};
                if (event.touch.action == ANLAND_DEVICE_ACTION_DOWN && output.enabled && output.m_touches.insert(id).second)
                    output.m_touch->events.down.emit(ITouch::SDownEvent{.timeMs=time,.touchID=id,.pos=pos});
                else if (event.touch.action == ANLAND_DEVICE_ACTION_UP && output.m_touches.erase(id))
                    output.m_touch->events.up.emit(ITouch::SUpEvent{.timeMs=time,.touchID=id});
                else if (event.touch.action == ANLAND_DEVICE_ACTION_MOVE && output.enabled && output.m_touches.contains(id))
                    output.m_touch->events.move.emit(ITouch::SMotionEvent{.timeMs=time,.touchID=id,.pos=pos});
                break;
            }
            case ANLAND_DEVICE_IN_TOUCH_FRAME:
                if (output.m_touch) output.m_touch->events.frame.emit();
                break;
            case ANLAND_DEVICE_IN_DISPLAY_REFRESH:
                if (event.display.refresh_mhz >= 1000 && event.display.refresh_mhz <= 1000000) {
                    output.m_refresh = event.display.refresh_mhz;
                    if (output.m_published) output.updateMode();
                } break;
            case ANLAND_DEVICE_IN_CLIPBOARD:
            case ANLAND_DEVICE_IN_TEXT_INPUT: {
                const uint32_t size = event.type == ANLAND_DEVICE_IN_CLIPBOARD ? event.clipboard.size : event.text_input.size;
                if (size > ANLAND_DEVICE_MAX_PAYLOAD_SIZE) { output.m_lost=true; break; }
                output.m_pendingInput = event;
                output.m_payload.assign(size, '\0');
                output.m_payloadDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
                break;
            }
            case ANLAND_DEVICE_IN_RESOURCE:
            case ANLAND_DEVICE_IN_RESOURCE_INVALID:
                if (!event.resource.fdnum) {
                    if (event.resource.type == ANLAND_DEVICE_SERVICE_CAMERA) anland_camera_clear();
                    if (event.resource.type == ANLAND_DEVICE_SERVICE_DISPLAY) handleDisplayResources(event, nullptr, 0);
                    break;
                }
                if (event.resource.fdnum > 16) { output.m_lost=true; break; }
                output.m_pendingInput = event;
                output.m_payloadDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
                break;
            case ANLAND_DEVICE_IN_DISPLAY_EVENT:
                handleDisplayEvent(event);
                break;
            default: break;
        }
    }
    flushMotion();
}
