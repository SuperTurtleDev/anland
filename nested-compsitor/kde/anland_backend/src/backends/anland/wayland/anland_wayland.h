// anland_wayland.h — Wayland client transport for the anland KWin backend.
//
// Owns the daemon connection, the root xdg_toplevel, the Activity lifecycle,
// the root-scoped awl_dmabuf table and the awl_anw swapchain.  No Qt types:
// the KWin backend drives it from its event loop and owns the EGL/damage side.
#pragma once

#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

namespace anland {

// One dmabuf record from the root table.  fd is a dup owned by the caller.
struct BufferInfo {
    uint32_t handle = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t format = 0;   // DRM FourCC
    uint64_t modifier = 0;
    uint32_t planeCount = 0;
    uint32_t known = 0;        // created.known bits
    uint32_t planeKnown = 0;   // plane.known bits
    uint32_t offset = 0;
    uint32_t stride = 0;
    int fd = -1;               // dup'ed; caller closes
};

// Audio protocol types (awl_audio_protocol_v1).
enum class AudioDirection : uint32_t {
    Output = 0,
    Input = 1,
};

enum class AudioFormat : uint32_t {
    S16LE = 1,
    S24_3LE = 2,
    S32LE = 3,
    F32LE = 4,
};

struct AudioSpec {
    uint32_t format = 0;       // AudioFormat value (1..4)
    uint32_t sampleRate = 0;   // Hz
    uint32_t channelMask = 0;  // awl_audio_protocol_v1 channel bitmask
};

struct AudioDevice {
    uint32_t id = 0;           // 0-based index within direction snapshot
    AudioDirection direction = AudioDirection::Output;
    std::string name;
    uint32_t androidType = 0;  // AudioDeviceInfo.TYPE_*
    std::vector<AudioSpec> specs;
};

// Camera protocol types (awl_camera_protcol_v1).
constexpr uint32_t kCameraFormatI420 = 0x32315559u;
constexpr uint32_t kCameraFormatNV12 = 0x3231564eu;

struct CameraSpec {
    uint32_t format = 0;       // DRM FourCC (I420 or NV12)
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t fpsMin = 0;
    uint32_t fpsMax = 0;
};

struct CameraInfo {
    uint32_t id = 0;           // 0-based snapshot index
    std::string androidId;
    uint32_t facing = 0xffffffffu;
    uint32_t orientation = 0xffffffffu;
    uint32_t hardwareLevel = 0xffffffffu;
    uint32_t flashAvailable = 0xffffffffu;
    uint32_t maxWidth = 0xffffffffu;
    uint32_t maxHeight = 0xffffffffu;
    std::vector<CameraSpec> specs;
};

struct CameraLayout {
    uint32_t format = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t size = 0;
    uint32_t strideY = 0;
    uint32_t strideU = 0;
    uint32_t strideV = 0;
    uint32_t offsetU = 0;
    uint32_t offsetV = 0;
};

class WaylandClient {
public:
    WaylandClient();
    ~WaylandClient();
    WaylandClient(const WaylandClient &) = delete;
    WaylandClient &operator=(const WaylandClient &) = delete;

    // displayName may be nullptr (WAYLAND_DISPLAY) or an absolute socket path.
    bool connect(const char *displayName = nullptr);
    void disconnect();
    bool connected() const;
    int fd() const;
    // Flush queued requests to the daemon (EAGAIN is not an error).
    bool flush();
    // Dispatch pending events; timeout < 0 blocks, 0 polls. Returns -1 on loss.
    int dispatch(int timeoutMs);

    // Activity lifecycle.
    bool activityReady() const;
    bool eglEnabled() const;
    int width() const;
    int height() const;
    int refreshMhz() const;

    // ANW swapchain.  The caller creates it after activity ready and destroys
    // it after ended/left once every lease has been returned.
    bool anwReady() const;
    bool hasAnw() const;
    bool hasLease() const;
    uint32_t currentHandle() const;
    int currentIndex() const;
    bool resizePending() const;
    uint32_t anwInstance() const;
    bool createAnw();
    bool destroyAnw();
    // Destroy + recreate the ANW after a root-size change. Requires no lease;
    // the new ANW's ready event restarts the frame loop.
    bool recreateAnw();
    bool pop(uint32_t serial);
    bool queue(uint32_t serial, uint32_t handle, int fenceFd = -1);
    bool cancel(uint32_t serial, uint32_t handle, int fenceFd = -1);

    // Disable the daemon-side AWL EGL renderer; ANW keeps presenting.
    bool setEgl(bool enabled);

    // Send wl_pointer.set_cursor(null) on enter: the nested compositor draws
    // its own cursor, so the daemon must not show the Android/fallback pointer.
    void setHideSystemCursor(bool hide);

    // Current ANW instance's contiguous handle indices.  The worker assigns
    // 0,1,2,... on first sight, so index == handle & 0xff.
    int bufferCount() const;
    bool bufferInfo(int index, BufferInfo *out);

    // awl:hdr:* values from the host plugin.  -1 = unknown / not provided.
    int hdrEnabled() const;
    int hdrWhiteNits() const;
    int hdrContentGainPercent() const;

    // Audio protocol (awl_audio_protocol_v1). Optional global.
    bool hasAudioProtocol() const;
    bool audioEndpointReady() const;
    bool openAudioEndpoint();
    void closeAudioEndpoint();
    bool openAudioStream(AudioDirection dir, uint32_t deviceId, const AudioSpec &spec);
    bool startAudioInputStream();
    void closeAudioStream(AudioDirection dir);

    // Camera protocol (awl_camera_protcol_v1). Optional global.
    bool hasCameraProtocol() const;
    bool cameraServiceReady() const;
    bool cameraStreamReady() const;
    bool cameraPollPending() const;
    bool openCameraService();
    void closeCameraService();
    bool openCameraStream(uint32_t cameraId, const CameraSpec &spec);
    bool pollCameraFrame(uint32_t serial, int shmFd);
    bool setCameraTorch(bool on);
    void closeCameraStream();

    // Text input / IME (zwp_text_input_v3). Optional global.
    bool hasTextInputProtocol() const;
    bool textInputEntered() const;
    void setTextInputEnabled(bool enabled,
                             uint32_t contentHint = 0,
                             uint32_t contentPurpose = 0,
                             int32_t cursorX = 0,
                             int32_t cursorY = 0,
                             int32_t cursorW = 0,
                             int32_t cursorH = 0);

    // wl_seat input callbacks (raw root-window content coordinates).
    struct InputEvents {
        std::function<void(uint32_t capabilities)> seatCapabilities;
        std::function<void(uint32_t serial, double x, double y)> pointerEnter;
        std::function<void()> pointerLeave;
        std::function<void(double x, double y)> pointerMotion;
        std::function<void(uint32_t button, bool pressed)> pointerButton;
        std::function<void(uint32_t axis, double value)> pointerAxis;
        std::function<void()> pointerFrame;
        // Takes ownership of fd.
        std::function<void(int fd, uint32_t size, uint32_t format)> keyboardKeymap;
        std::function<void(uint32_t key, bool pressed)> keyboardKey;
        std::function<void(uint32_t depressed, uint32_t latched, uint32_t locked, uint32_t group)> keyboardModifiers;
        std::function<void()> keyboardEnter;
        std::function<void()> keyboardLeave;
        std::function<void(uint32_t id, double x, double y)> touchDown;
        std::function<void(uint32_t id)> touchUp;
        std::function<void(uint32_t id, double x, double y)> touchMotion;
        std::function<void()> touchCancel;
        std::function<void()> touchFrame;
        // zwp_text_input_v3 events (delivered on done).
        std::function<void()> textInputEnter;
        std::function<void()> textInputLeave;
        std::function<void(const std::string &text)> textCommit;
        std::function<void(const std::string &text, int32_t cursorBegin, int32_t cursorEnd)> textPreedit;
        std::function<void(uint32_t beforeLength, uint32_t afterLength)> textDeleteSurrounding;
    };
    InputEvents input;

    // Callbacks run on the dispatch thread.
    std::function<void()> onActivityReady;
    std::function<void()> onActivityLeft;
    std::function<void()> onAnwReady;
    std::function<void(uint32_t handle, int acquireFenceFd)> onPopped;
    std::function<void(uint32_t handle)> onBufferCreated;
    std::function<void(uint32_t handle)> onBufferClosed;
    std::function<void(uint32_t serial, uint32_t status)> onDone;
    std::function<void(uint32_t reason)> onAnwEnded;
    std::function<void()> onOutputChanged;
    std::function<void(uint32_t serial, uint32_t status, bool enabled)> onEglResult;

    // Audio callbacks (dispatch thread).
    std::function<void(const std::vector<AudioDevice> &outputs, const std::vector<AudioDevice> &inputs)> onAudioDevicesReady;
    std::function<void(uint32_t status)> onAudioEndpointFailed;
    // Transfers ownership of fd (O_NONBLOCK | FD_CLOEXEC) to the callback.
    std::function<void(AudioDirection dir, int fd, const AudioSpec &spec)> onAudioStreamReady;
    std::function<void(AudioDirection dir, uint32_t status)> onAudioStreamFailed;

    // Camera callbacks (dispatch thread).
    std::function<void(const std::vector<CameraInfo> &cameras)> onCamerasReady;
    std::function<void(uint32_t status)> onCameraServiceFailed;
    std::function<void(uint32_t cameraId, const CameraLayout &layout)> onCameraStreamReady;
    std::function<void(uint32_t cameraId, uint32_t status)> onCameraStreamFailed;
    // status: 0=success, 1=end, 2=error.
    std::function<void(uint32_t serial, uint32_t status, uint32_t sequence, uint64_t timestampNs)> onCameraFrameResult;
    std::function<void(uint32_t status)> onCameraTorchResult;

    const char *lastError() const;

    struct Impl;

private:
    std::unique_ptr<Impl> m_impl;
};

} // namespace anland
