// anland_wayland.h — Wayland client transport for the anland KWin backend.
//
// Owns the daemon connection, the root xdg_toplevel, the Activity lifecycle,
// the root-scoped awl_dmabuf table and the awl_anw swapchain.  No Qt types:
// the KWin backend drives it from its event loop and owns the EGL/damage side.
#pragma once

#include <cstdint>
#include <functional>
#include <memory>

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

    const char *lastError() const;

    struct Impl;

private:
    std::unique_ptr<Impl> m_impl;
};

} // namespace anland
