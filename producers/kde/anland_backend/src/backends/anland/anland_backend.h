/*
    KWin - the KDE window manager
    This file is part of the KDE project.

    SPDX-License-Identifier: GPL-2.0-or-later

    Native KWin output+input backend that talks to the Android display daemon
    (via the unified anland_device layer), instead of running nested inside the
    weston "anland" compositor. Port of weston/libweston/backend-anland/anland.c
    to KWin's OutputBackend architecture. Target: Debian 13 trixie (KWin 6.3.6).
*/
#pragma once

#include "core/outputbackend.h"

#include <QByteArray>
#include <QPointer>
#include <QPointF>
#include <QVector>
#include <cstdint>
#include <map>
#include <memory>
#include <optional>
#include <set>
#include <sys/types.h>

extern "C" {
#include "libdisplay_producer/anland_device.h"
#include "libdisplay_producer/anland_scene.h"
#include "libdisplay_producer/anland_present.h"
#include "libdisplay_producer/anland_de_backend.h"
}

#include "libdisplay_producer/anland_audio.h"
#include "libdisplay_producer/anland_camera.h"
#include "libdisplay_producer/anland_tablet.h"

#include "wayland/pointerconstraints_v1.h"
#include "wayland/surface.h"

class QSocketNotifier;
class QTimer;

namespace KWin
{

class AnlandOutput;
class AnlandInputDevice;
class AnlandTextInput;
class AbstractDataSource;
class DrmDevice;
class EglDisplay;
#ifdef ANLAND_KWIN_67
class RenderDevice;
#endif
class InputBackend;
class OpenGLBackend;
class EglBackend;
class BackendOutput;

class KWIN_EXPORT AnlandBackend : public OutputBackend
{
    Q_OBJECT

public:
    explicit AnlandBackend(const QString &socketPath = QString(), QObject *parent = nullptr);
    ~AnlandBackend() override;

    bool initialize() override;

#ifdef ANLAND_KWIN_68
    std::unique_ptr<EglBackend> createOpenGLBackend(RenderDevice *device) override;
#elif defined(ANLAND_KWIN_66)
    std::unique_ptr<EglBackend> createOpenGLBackend() override;
#else
    std::unique_ptr<OpenGLBackend> createOpenGLBackend() override;
#endif
    std::unique_ptr<InputBackend> createInputBackend() override;
    QList<CompositingType> supportedCompositors() const override;
#ifdef ANLAND_KWIN_66
    QList<BackendOutput *> outputs() const override;
#else
    Outputs outputs() const override;
#endif

#ifndef ANLAND_KWIN_68
    EglDisplay *sceneEglDisplayObject() const override;
#ifdef ANLAND_KWIN_67
    // KWin 6.7 groups the DRM node and its EGL display in RenderDevice.
    RenderDevice *renderDevice() const;
#else
    // Older KWin owns the surfaceless EGL display separately.
    void setEglDisplay(std::unique_ptr<EglDisplay> &&display);
#endif
#endif

    anland_device *device(const AnlandOutput *output) const;
    bool consumerReadyForImport(const AnlandOutput *output) const;
    int targetBufferIndex(const AnlandOutput *output) const;
    /**
     * DRM render device backing GL/EGL. KWin dereferences this during OpenGL
     * compositor setup (syncobj-timeline / dmabuf-feedback probing), so it must
     * be non-null; AnlandEglBackend::drmDevice() forwards to it.
     */
#ifndef ANLAND_KWIN_68
#ifdef ANLAND_KWIN_67
    DrmDevice *drmDevice() const;
#else
    DrmDevice *drmDevice() const
    {
        return m_drmDevice.get();
    }
#endif
#endif
    AnlandInputDevice *inputDevice() const
    {
        return m_inputDevice.get();
    }

    /**
     * Called by AnlandEglBackend::present(): submit the freshly painted frame
     * through the shared commit contract and hand it to the consumer.
     *
     * fenceFd is the layer's render fence for the frame (ownership taken, may be
     * -1); it rides along as the commit's acquire fence so SurfaceFlinger can wait
     * GPU-side. Returns true if the frame was handed over, false otherwise — the
     * caller uses this to decide how to complete the RenderLoop frame.
     *
     * The commit is FLATTENED onto the single legacy output: KWin composites every
     * window into the one output buffer, so the commit describes one layer covering
     * the output. See anland_scene_legacy.h for what that does and does not carry.
     */
    bool presentFrame(AnlandOutput *output, int fenceFd);

    void dropOutputSession(AnlandOutput *output);

    /** Re-run Workspace layout after AnlandOutput::resize changes the mode. */
    void notifyOutputsChanged()
    {
        Q_EMIT outputsQueried();
    }

private:
    struct OutputSession {
        ~OutputSession();

        AnlandBackend *backend = nullptr;
        anland_de_backend *present = nullptr;
        anland_device *device = nullptr;
        anland_scene *scene = nullptr;
        AnlandOutput *output = nullptr;
        anland_layer_id layer = 0;
        uint64_t generation = 0;
        QSocketNotifier *inputNotifier = nullptr;
        QSocketNotifier *bufferNotifier = nullptr;
        QSocketNotifier *fenceNotifier = nullptr;
        QSocketNotifier *sceneNotifier = nullptr;
        anland_tablet tablet{};
        std::map<int, int> touches;
        std::set<uint32_t> keys, buttons;
        uint32_t serial = 0;
        uint32_t id = 0;
        uint32_t connector = 1;
        uint32_t width = 0, height = 0, format = 0, refresh = 0;
        bool closing = false;
    };
    const OutputSession *sessionFor(const AnlandOutput *output) const;
    bool bindPresentation(OutputSession &session);
    void setupNotifiers(OutputSession &session);
    void teardownNotifiers(OutputSession &session);
    void onInputReadable(OutputSession &session);
    void onBufferReady(OutputSession &session);
    void dispatchSceneEvents(OutputSession &session);
    void processInputEvent(OutputSession &session, const anland_device_input_t &ev);
    void releaseInput(OutputSession &session);
    bool isKeyHeldElsewhere(const OutputSession &except, uint32_t key) const;
    bool isButtonHeldElsewhere(const OutputSession &except, uint32_t button) const;
    void clearKeyAcrossSessions(uint32_t key);
    void clearButtonAcrossSessions(uint32_t button);
    void emitKey(uint32_t keycode, bool pressed);
    void handleDisplayEvent(const anland_device_input_t &ev);
    bool readDisplayResources();
    void activateSecondary(OutputSession &session);
    void retireSecondary(OutputSession &session);
    void removeSecondary(uint32_t id);
    QPointF mapInputToLogical(const AnlandOutput *output, const QPointF &devicePoint) const;
    QPointF mapInputDeltaToLogical(const AnlandOutput *output, const QPointF &deviceDelta) const;
    void onReconnectTimer();
    void enterFallback();

    void cancelClipboardRead();
    void onClipboardChanged();
    void sendClipboardToConsumer(const QByteArray &text);
    void sendClipboardToKWin(const QByteArray &text);
    void sendTextInputToKWin(const QByteArray &text);

    // Consumer-var bridge: force the Android app into pointer-capture (relative
    // mouse) mode while a Wayland client holds an active pointer constraint --
    // either a zwp_locked_pointer_v1 (native game pointer lock, and Xwayland's
    // hidden-cursor+confine emulation of it) or a zwp_confined_pointer_v1
    // (Xwayland visible-cursor confine, and native confinement). This overrides
    // the user's pointer_capture setting. The var is resent on every reconnect
    // because the consumer resets it to 0 on fallback.
    void setupMouseCaptureTracking();
    void updateMouseCaptureVar();
    void sendConsumerVar(uint32_t var, uint32_t value);

    // Foreground scheduling: the compositor subtree is boosted once per
    // connection; focus changes restore the previous client before boosting
    // the next one with a self-contained event.
    void setupSchedulingTracking();
    void updateActiveScheduling(bool force = false);
    void sendSchedulingEvent(pid_t pid, uint8_t flags);

    static void preReleaseTrampoline(void *data);
    void onPreRelease(OutputSession &session);
    static void fallbackTrampoline(void *data);

    QString m_socketPath;
    /* Declaration order matters for destruction: members are destroyed in reverse
     * order, and AnlandTextInput only holds a raw AnlandInputDevice pointer. Declaring
     * the input device first therefore tears the text input down first, so it can never
     * touch an already-freed AnlandInputDevice. Keep m_inputDevice above m_textInput. */
    std::unique_ptr<AnlandInputDevice> m_inputDevice;
    std::unique_ptr<AnlandTextInput> m_textInput;
    OutputSession m_primary;
    std::map<uint32_t, std::unique_ptr<OutputSession>> m_secondary;
    std::optional<anland_device_input_t> m_displayResponse;
    uint32_t m_displaySerial = 0;
    int m_nextTouchId = 0;

#ifndef ANLAND_KWIN_68
#ifdef ANLAND_KWIN_67
    std::unique_ptr<RenderDevice> m_renderDevice;
#else
    std::unique_ptr<DrmDevice> m_drmDevice;
    std::unique_ptr<EglDisplay> m_eglDisplay;
#endif
#endif
    QVector<AnlandOutput *> m_outputs;
    QTimer *m_reconnectTimer = nullptr;

    bool m_inFallback = false;
    QPointer<QSocketNotifier> m_clipboardRead;
    QByteArray m_clipboardText;
    std::unique_ptr<AbstractDataSource> m_clipboardSource;

    // Active pointer-constraint tracking for CONSUMER_VAR_CAPTURE_MOUSE. We mirror
    // KWin's own updatePointerConstraints() triggers (window activation + the
    // focused surface's pointerConstraintsChanged + each constraint's own
    // lockedChanged/confinedChanged) to observe zwp_locked_pointer_v1 and
    // zwp_confined_pointer_v1 enable/disable without touching core input code.
    // The lock covers native pointer lock plus Xwayland's hidden-cursor+confine
    // emulation; the confine covers Xwayland visible-cursor confine and native
    // confinement. The QPointers auto-null when the KWin objects are destroyed,
    // and Qt auto-clears the connections to a destroyed QObject, so re-derivation
    // stays safe.
    QPointer<SurfaceInterface> m_captureMouseSurface;
    QPointer<LockedPointerV1Interface> m_captureMouseLock;
    QPointer<ConfinedPointerV1Interface> m_captureMouseConfined;
    QMetaObject::Connection m_captureMouseSurfaceConn;
#ifdef ANLAND_KWIN_68
    QMetaObject::Connection m_captureMouseSurfaceConfinedConn;
#endif
    QMetaObject::Connection m_captureMouseLockConn;
    QMetaObject::Connection m_captureMouseConfinedConn;
    bool m_captureMouseActive = false; // last CONSUMER_VAR_CAPTURE_MOUSE value sent

    pid_t m_activeSchedulingPid = -1;
};

} // namespace KWin
