// anland_camera.h — PipeWire camera engine bridged to awl_camera_protcol_v1.
//
// Creates one persistent PipeWire Video/Source node per enumerated Android camera.
// Capturing is strictly on-demand: only when a Linux app starts consuming a node
// does the engine ask the Wayland thread to open an awl_camera_stream_v1 and
// begin poll_frame() into a sealed SHM memfd.
#pragma once

#include "wayland/anland_wayland.h"

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <vector>

namespace anland {

// Choose the best published CameraSpec matching preferredFormat / preferredW x preferredH.
// Never invents a spec not published by get_output_specs().
bool selectCameraSpec(const CameraInfo &info,
                      uint32_t preferredFormat,
                      uint32_t preferredWidth,
                      uint32_t preferredHeight,
                      CameraSpec *outSpec);

// RAII sealed memfd (MFD_ALLOW_SEALING + F_SEAL_SHRINK) for awl_camera_stream_v1.poll_frame.
class CameraShmBuffer {
public:
    CameraShmBuffer() = default;
    ~CameraShmBuffer();
    CameraShmBuffer(const CameraShmBuffer &) = delete;
    CameraShmBuffer &operator=(const CameraShmBuffer &) = delete;

    bool allocate(size_t bytes);
    void reset();
    bool valid() const { return m_fd >= 0 && m_map != nullptr && m_size > 0; }
    int fd() const { return m_fd; }
    const uint8_t *data() const { return m_map; }
    size_t size() const { return m_size; }

private:
    int m_fd = -1;
    uint8_t *m_map = nullptr;
    size_t m_size = 0;
};

class CameraEngine {
public:
    CameraEngine();
    ~CameraEngine();
    CameraEngine(const CameraEngine &) = delete;
    CameraEngine &operator=(const CameraEngine &) = delete;

    bool start();
    void stop();
    bool started() const;

    // Update the PipeWire Video/Source nodes from the latest camera snapshot.
    // Existing nodes stay alive across Activity pause/resume; any node that is
    // already streaming re-emits onCameraStartRequested so capture resumes.
    void setCameras(const std::vector<CameraInfo> &cameras);

    // Activity paused/left: detach live frames (nodes emit neutral gray).
    void onActivityLeft();

    // Deliver one completed SHM frame (after poll_frame result == success).
    void submitFrame(uint32_t cameraId, const CameraLayout &layout, const uint8_t *data, size_t size);

    // Notify that the Wayland stream for cameraId ended or failed.
    void onStreamEnded(uint32_t cameraId);

    bool isStreaming(uint32_t cameraId) const;

    // Invoked on the PipeWire loop thread. Callers must marshal to the Wayland thread.
    std::function<void(uint32_t cameraId, const CameraSpec &spec)> onCameraStartRequested;
    std::function<void(uint32_t cameraId)> onCameraStopRequested;

    struct Impl;

private:
    std::unique_ptr<Impl> m_impl;
};

} // namespace anland
