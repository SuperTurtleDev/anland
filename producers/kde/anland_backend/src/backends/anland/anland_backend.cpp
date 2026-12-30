/*
    KWin - the KDE window manager
    This file is part of the KDE project.

    SPDX-License-Identifier: GPL-2.0-or-later
*/
#include "anland_backend.h"
#include "anland_device.h"
#include "anland_audio.h"
#include "anland_camera.h"
#include "anland_egl_backend.h"
#include "anland_format.h"
#include "anland_input.h"
#include "libdisplay_producer/anland_hdr.h"
#include "protocol.h"
#include "anland_logging.h"
#include "anland_output.h"
#include "anland_text_input.h"

#include "core/drmdevice.h"
#include "core/renderloop.h"
#include "main.h"
#include "opengl/egldisplay.h"
#ifdef ANLAND_KWIN_67
#include "core/renderdevice.h"
#endif
#include "utils/filedescriptor.h"
#include "wayland/abstract_data_source.h"
#include "wayland/display.h"
#include "wayland/seat.h"
#include "wayland_server.h"
#include "window.h"
#include "workspace.h"

#include <QElapsedTimer>
#include <QMimeData>
#include <QScopeGuard>
#include <QSocketNotifier>
#include <QThread>
#include <QThreadPool>
#include <QTimer>

#include <xf86drm.h>

#include <algorithm>
#include <cmath>
#include <limits>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <unistd.h>

namespace KWin
{

/* Socket resolution: an explicit path (constructor argument, i.e. --anland or the
 * value main_wayland.cpp read from $ANLAND_SOCKET) wins; otherwise $ANLAND_SOCKET is
 * consulted here, and an empty result is handed to anland_device_open(), which probes
 * its well-known locations. A container that mounts the daemon at /run/display.sock
 * therefore needs no environment setup at all. */
static QString resolveSocketPath(const QString &explicitPath)
{
    if (!explicitPath.isEmpty()) {
        return explicitPath;
    }
    return qEnvironmentVariable("ANLAND_SOCKET");
}
static const int s_reconnectIntervalMs = 200;

/*
 * KWin needs a DRM render device for the GL/EGL path (syncobj timelines, dmabuf
 * feedback). The anland backend renders surfaceless and imports the daemon's
 * dmabufs, so any usable render node works. Prefer an explicit override
 * ($ANLAND_DRM_DEVICE), then the first enumerated render node (as the virtual
 * backend does), then the standard render node — which on the kgsl/turnip stack
 * is the msm node exposed at /dev/dri/renderD128.
 */
#ifndef ANLAND_KWIN_68
#ifdef ANLAND_KWIN_67
using AnlandRenderDevice = RenderDevice;
#else
using AnlandRenderDevice = DrmDevice;
#endif
static std::unique_ptr<AnlandRenderDevice> openRenderDevice()
{
    const QString override = qEnvironmentVariable("ANLAND_DRM_DEVICE");
    if (!override.isEmpty()) {
        if (auto dev = AnlandRenderDevice::open(override)) {
            return dev;
        }
        qCWarning(KWIN_ANLAND) << "ANLAND_DRM_DEVICE" << override << "could not be opened";
    }

    const int count = drmGetDevices2(0, nullptr, 0);
    if (count > 0) {
        QList<drmDevice *> devices(count);
        if (drmGetDevices2(0, devices.data(), devices.size()) >= 0) {
            auto guard = qScopeGuard([&] {
                drmFreeDevices(devices.data(), devices.size());
            });
            for (drmDevice *device : std::as_const(devices)) {
                if (device->available_nodes & (1 << DRM_NODE_RENDER)) {
                    if (auto dev = AnlandRenderDevice::open(QString::fromUtf8(device->nodes[DRM_NODE_RENDER]))) {
                        return dev;
                    }
                }
            }
        }
    }

    return AnlandRenderDevice::open(QStringLiteral("/dev/dri/renderD128"));
}
#endif

AnlandBackend::AnlandBackend(const QString &socketPath, QObject *parent)
    : OutputBackend(parent)
    , m_socketPath(resolveSocketPath(socketPath))
{
}

AnlandBackend::OutputSession::~OutputSession()
{
    anland_de_backend_destroy(present);
}

AnlandBackend::~AnlandBackend()
{
    if (m_reconnectTimer) {
        m_reconnectTimer->stop();
    }
    while (!m_secondary.empty()) {
        // Workspace and the OpenGL backend may already have been destroyed.
        auto &session = *m_secondary.begin()->second;
        teardownNotifiers(session);
        // Same contract as the primary output below: never leave keys, buttons,
        // touches or tablet tips pressed on an input device we are tearing down.
        releaseInput(session);
        if (session.output) {
            m_outputs.removeOne(session.output);
            session.output->unref();
            session.output = nullptr;
        }
        m_secondary.erase(m_secondary.begin());
    }
    teardownNotifiers(m_primary);
    anland_audio_stop();
    anland_camera_stop();
    releaseInput(m_primary);
    if (m_primary.output) {
        m_outputs.removeOne(m_primary.output);
        m_primary.output->unref();
        m_primary.output = nullptr;
    }
}

bool AnlandBackend::bindPresentation(OutputSession &session)
{
    if (!session.present) {
        return false;
    }
    session.backend = this;
    session.scene = anland_de_backend_scene(session.present);
    session.device = anland_de_backend_device(session.present);
    anland_device_set_pre_release_cb(session.device, &AnlandBackend::preReleaseTrampoline, &session);
    const anland_layer_desc_t desc{
        .parent_id = 0,
        .kind = ANLAND_LAYER_NORMAL,
        .name = "kwin-output",
        .opacity = 1.0f,
        .visible = true,
    };
    return anland_de_backend_add_window_desc(session.present, 1, &desc, &session.layer) == 0;
}

bool AnlandBackend::initialize()
{
    anland_de_backend_config_t backendConfig{};
    // Presentation uses the shared scene/device lifecycle and existing transport.
    /* The endpoint must outlive the create() call: toLocal8Bit() returns a
     * temporary QByteArray, so binding .constData() directly would leave a
     * dangling pointer here. Keep the storage in this scope. */
    const QByteArray presentEndpoint = m_socketPath.toLocal8Bit();
    backendConfig.present.endpoint = presentEndpoint.constData();
    // No separate runtime presentation endpoint.
    backendConfig.name = "kwin";
    QElapsedTimer retryLogTimer;
    bool waitingForDaemon = false;
    while (!m_primary.present) {
        m_primary.present = anland_de_backend_create(&backendConfig);
        if (m_primary.present) {
            break;
        }

        if (!waitingForDaemon) {
            qCWarning(KWIN_ANLAND) << "display daemon is not available at"
                                   << (m_socketPath.isEmpty() ? QStringLiteral("(auto discovery)")
                                                              : m_socketPath)
                                   << "; waiting for it to start";
            waitingForDaemon = true;
            retryLogTimer.start();
        } else if (retryLogTimer.elapsed() >= 5000) {
            qCWarning(KWIN_ANLAND) << "still waiting for display daemon at"
                                   << (m_socketPath.isEmpty() ? QStringLiteral("(auto discovery)")
                                                              : m_socketPath);
            retryLogTimer.restart();
        }
        QThread::msleep(s_reconnectIntervalMs);
    }
    if (!bindPresentation(m_primary)) {
        qCWarning(KWIN_ANLAND) << "failed to create the output layer";
        return false;
    }

    anland_device_set_fallback_cb(m_primary.device, &AnlandBackend::fallbackTrampoline, this);

    anland_device_output_t out{};
    const int nout = anland_device_get_outputs(m_primary.device, &out, 1);
    qCInfo(KWIN_ANLAND) << "connected to daemon at"
                        << QString::fromLocal8Bit(anland_device_socket_path(m_primary.device))
                        << "outputs" << nout << "screen" << out.width << "x" << out.height
                        << "refresh" << out.refresh_mhz << "mHz";

    if (nout < 1 || out.width == 0 || out.height == 0) {
        qCWarning(KWIN_ANLAND) << "daemon reported invalid screen size";
        return false;
    }

#ifndef ANLAND_KWIN_68
    // KWin dereferences renderBackend->drmDevice() during OpenGL compositor
    // setup; without a real device it segfaults. Open one up front.
#ifdef ANLAND_KWIN_67
    m_renderDevice = openRenderDevice();
    if (!m_renderDevice) {
#else
    m_drmDevice = openRenderDevice();
    if (!m_drmDevice) {
#endif
        qCWarning(KWIN_ANLAND) << "no usable DRM render device; cannot bring up OpenGL compositing";
        return false;
    }
#endif

    m_inputDevice = std::make_unique<AnlandInputDevice>();

    auto *output = new AnlandOutput(this, QStringLiteral("anland-1"));
    output->init(QSize(out.width, out.height), static_cast<int>(out.refresh_mhz), 1.0);
    m_primary.output = output;
    m_outputs.append(output);
    Q_EMIT outputAdded(output);
    output->updateEnabled(true);
    Q_EMIT outputsQueried();

    m_reconnectTimer = new QTimer(this);
    m_reconnectTimer->setInterval(s_reconnectIntervalMs);
    connect(m_reconnectTimer, &QTimer::timeout, this, &AnlandBackend::onReconnectTimer);

    // Bring up the audio engine up front: its PipeWire sink-monitor capture and
    // virtual mic Source live for the whole session, independent of the consumer,
    // so Linux apps never see the devices appear/disappear as the consumer comes and
    // goes. The socket fd is attached later (onReconnectTimer) and detached in
    // enterFallback(). Audio is non-critical, so a failure here is not fatal.
    //
    // ANLAND_DISABLE_AUDIO=1 skips the audio engine entirely: the anland-audio
    // PipeWire thread-loop (and the anland-speaker/anland-mic virtual devices) is
    // never created. Used to sidestep a busy-loop on this platform until the
    // underlying cause is fixed upstream. The backend simply reports no audio.
    const bool disableAudio = qEnvironmentVariableIsSet("ANLAND_DISABLE_AUDIO")
        && qEnvironmentVariableIntValue("ANLAND_DISABLE_AUDIO") != 0;
    if (!disableAudio && anland_audio_start() < 0) {
        qCWarning(KWIN_ANLAND) << "failed to start audio engine; continuing without audio";
    } else if (disableAudio) {
        qCInfo(KWIN_ANLAND) << "anland audio engine disabled by ANLAND_DISABLE_AUDIO";
    }

    // The camera engine is NOT started here: its PipeWire thread-loop is brought up
    // lazily on the first resource delivery (anland_camera_set_resources), i.e. only
    // once a consumer with the camera enabled actually hands over its fds. The backend
    // requests ANLAND_DEVICE_SERVICE_CAMERA on every reconnect (onReconnectTimer); a consumer
    // that has the camera disabled never replies, so the engine never starts.

    // connect_to_deamon() only fetched screen info; the context is still in
    // fallback with no consumer fds or dmabufs. Enter fallback explicitly so the
    // reconnect timer starts and discovers the consumer via try_exit_fallback().
    enterFallback();

    if (SeatInterface *seat = waylandServer()->seat()) {
        connect(seat, &SeatInterface::selectionChanged, this, [this](AbstractDataSource *) {
            onClipboardChanged();
        });
    }

    // Pointer-lock tracking for ANLAND_DEVICE_VAR_CAPTURE_MOUSE. The Workspace is created
    // after the backend initializes (see ApplicationWayland::performStartup), so wire
    // the window-activation trigger when workspaceCreated fires; if the workspace is
    // already up (defensive), start immediately.
    if (workspace()) {
        setupMouseCaptureTracking();
        setupSchedulingTracking();
    } else {
        connect(kwinApp(), &Application::workspaceCreated, this, [this]() {
            setupMouseCaptureTracking();
            setupSchedulingTracking();
        });
    }

    return true;
}

#ifdef ANLAND_KWIN_68
std::unique_ptr<EglBackend> AnlandBackend::createOpenGLBackend(RenderDevice *device)
{
    // KWin's GPU manager owns and selects the render device starting with 6.8.
    return std::make_unique<AnlandEglBackend>(this, device);
}
#else
#ifdef ANLAND_KWIN_66
std::unique_ptr<EglBackend> AnlandBackend::createOpenGLBackend()
#else
std::unique_ptr<OpenGLBackend> AnlandBackend::createOpenGLBackend()
#endif
{
    return std::make_unique<AnlandEglBackend>(this);
}
#endif

std::unique_ptr<InputBackend> AnlandBackend::createInputBackend()
{
    return std::make_unique<AnlandInputBackend>(this);
}

QList<CompositingType> AnlandBackend::supportedCompositors() const
{
    return QList<CompositingType>{OpenGLCompositing};
}

#ifdef ANLAND_KWIN_66
QList<BackendOutput *> AnlandBackend::outputs() const
{
    QList<BackendOutput *> ret;
#else
Outputs AnlandBackend::outputs() const
{
    Outputs ret;
#endif
    ret.reserve(m_outputs.size());
    for (AnlandOutput *output : m_outputs) {
        ret.append(output);
    }
    return ret;
}

#ifndef ANLAND_KWIN_68
EglDisplay *AnlandBackend::sceneEglDisplayObject() const
{
#ifdef ANLAND_KWIN_67
    return m_renderDevice ? m_renderDevice->eglDisplay() : nullptr;
#else
    return m_eglDisplay.get();
#endif
}
#ifdef ANLAND_KWIN_67
DrmDevice *AnlandBackend::drmDevice() const
{
    return m_renderDevice ? m_renderDevice->drmDevice() : nullptr;
}
RenderDevice *AnlandBackend::renderDevice() const
{
    return m_renderDevice.get();
}
#else
void AnlandBackend::setEglDisplay(std::unique_ptr<EglDisplay> &&display)
{
    m_eglDisplay = std::move(display);
}
#endif
#endif

const AnlandBackend::OutputSession *AnlandBackend::sessionFor(const AnlandOutput *output) const
{
    if (!output) {
        return nullptr;
    }
    if (output == m_primary.output) {
        return &m_primary;
    }
    for (const auto &[id, session] : m_secondary) {
        if (session->output == output) {
            return session.get();
        }
    }
    return nullptr;
}

anland_device *AnlandBackend::device(const AnlandOutput *output) const
{
    const auto *session = sessionFor(output);
    return session ? session->device : nullptr;
}

bool AnlandBackend::consumerReadyForImport(const AnlandOutput *output) const
{
    const auto *session = sessionFor(output);
    return session && !session->closing && anland_device_is_connected(session->device);
}

int AnlandBackend::targetBufferIndex(const AnlandOutput *output) const
{
    const auto *session = sessionFor(output);
    anland_de_target_t target{};
    if (!session || session->closing ||
        anland_de_backend_get_writable_target(session->present, &target) != 0 ||
        target.generation != session->generation) {
        return -1;
    }
    return int(target.index);
}

bool AnlandBackend::presentFrame(AnlandOutput *output, int fenceFd)
{
    const auto *session = sessionFor(output);
    if (!session || session->closing || !anland_device_is_connected(session->device)) {
        if (fenceFd >= 0) {
            close(fenceFd);
        }
        return false;
    }

    // The output layer covers the whole output: the legacy transport flattens the
    // scene, so the commit describes one full-output layer regardless of how many
    // windows KWin composited into it.
    anland_device_output_t out{};
    if (anland_device_get_outputs(session->device, &out, 1) != 1 ||
        out.width == 0 || out.height == 0) {
        if (fenceFd >= 0) {
            close(fenceFd);
        }
        return false;
    }

    anland_layer_state_t state;
    memset(&state, 0, sizeof(state));
    state.layer_id = session->layer;
    // The render target comes from the shared layer, which validated the slot and
    // stamped it with the session it belongs to. Reading the legacy consumer slot
    // here would let a stale selection from a dead session be presented.
    anland_de_target_t target{};
#ifdef ANLAND_KWIN_66
    if (anland_de_backend_get_target(session->present, &target) != 0 ||
#else
    // Submit only the writable slot for which endFrame prepared pixels and
    // an acquire fence. A changed target must be repainted, not substituted.
    const AnlandEglLayer *layer = output->eglLayer();
    if (!layer || anland_de_backend_get_writable_target(session->present, &target) != 0 ||
        int(target.index) != layer->currentBufferIndex() ||
#endif
        target.generation != session->generation ||
        target.index >= target.count) {
        qCWarning(KWIN_ANLAND) << "no usable render target for this session";
        if (fenceFd >= 0) {
            close(fenceFd);
        }
        return false;
    }
    state.buffer_id = static_cast<uint64_t>(target.index) + 1;
    state.destination.width = out.width;
    state.destination.height = out.height;
    state.opacity = 1.0f;
    state.visible = true;
    state.acquire_fence_fd = fenceFd;
    // The whole committed buffer is treated as damaged: KWin's own damage tracking
    // lives in the layer's per-buffer accumDamage, and the legacy transport does
    // not carry damage to the consumer.
    state.damage = nullptr;
    state.damage_count = 0;

    // SUBMITTED is not PRESENTED: this only accepts the transaction. Completion
    // arrives later through the scene's event queue (see dispatchSceneEvents),
    // which is what AnlandOutput::onConsumerReady() reacts to.
    if (anland_de_backend_commit(session->present, &state, 1, nullptr) != 0) {
        if (fenceFd >= 0) {
            close(fenceFd); // rejected: the commit did not take the fence
        }
        return false;
    }

    // The contract treats acquire_fence_fd as BORROWED and the adapter dups what it
    // needs for the flip, so this frame's fd is still ours. Release it here or every
    // presented frame leaks one descriptor.
    if (fenceFd >= 0) {
        close(fenceFd);
    }

    const bool presented = anland_de_backend_present(session->present) == 0;
    if (!presented && !anland_device_is_connected(session->device)) {
        dropOutputSession(output);
    }
    return presented;
}

void AnlandBackend::dropOutputSession(AnlandOutput *output)
{
    if (output == m_primary.output) {
        anland_de_backend_drop_session(m_primary.present);
        enterFallback();
        return;
    }
    for (const auto &[id, session] : m_secondary) {
        if (session->output == output) {
            retireSecondary(*session);
            return;
        }
    }
}

void AnlandBackend::dispatchSceneEvents(OutputSession &session)
{
    anland_scene_event_t events[ANLAND_SCENE_EVENT_QUEUE];
    size_t count = 0;
    if (anland_de_backend_dispatch(session.present, events, ANLAND_SCENE_EVENT_QUEUE, &count) != 0) {
        return;
    }

    AnlandOutput *output = session.output;
    for (size_t i = 0; i < count; i++) {
        switch (events[i].type) {
        case ANLAND_SCENE_EVENT_PRESENTED:
            output->onFramePresented();
            break;
        case ANLAND_SCENE_EVENT_COMMIT_DROPPED:
            qCWarning(KWIN_ANLAND) << "frame commit dropped, reason" << int(events[i].u.dropped.reason);
            output->onFrameDropped();
            break;
        case ANLAND_SCENE_EVENT_BUFFER_RELEASED:
            if (events[i].u.released.release_fence_fd >= 0) {
                close(events[i].u.released.release_fence_fd);
            }
            break;
        case ANLAND_SCENE_EVENT_OUTPUT_CHANGED:
            output->onOutputGeometryChanged(QSize(events[i].u.output.width, events[i].u.output.height),
                                            int(session.id ? session.refresh : events[i].u.output.refresh_mhz));
            break;
        case ANLAND_SCENE_EVENT_RENDER_TARGET_READY:
            if (events[i].u.target_ready.generation == session.generation) {
                if (AnlandEglLayer *layer = output->eglLayer()) {
                    layer->scheduleBufferCatchUp(int(events[i].u.target_ready.index));
                }
            }
            break;
        }
    }
}

void AnlandBackend::setupNotifiers(OutputSession &session)
{
    teardownNotifiers(session);
    auto watch = [this](int fd, auto callback) -> QSocketNotifier * {
        if (fd < 0) {
            return nullptr;
        }
        auto *notifier = new QSocketNotifier(fd, QSocketNotifier::Read, this);
        connect(notifier, &QSocketNotifier::activated, this, callback);
        return notifier;
    };
    session.inputNotifier = watch(anland_device_data_fd(session.device), [this, &session]() {
        if (session.output) {
            onInputReadable(session);
        } else {
            activateSecondary(session);
        }
    });
    if (session.output) {
        session.bufferNotifier = watch(anland_device_buffer_ready_fd(session.device), [this, &session]() {
            onBufferReady(session);
        });
        session.sceneNotifier = watch(anland_scene_event_fd(session.scene), [this, &session]() {
            dispatchSceneEvents(session);
        });
    }
    session.fenceNotifier = watch(anland_device_direct_fence_fd(session.device), [this, &session]() {
        // The consumer never writes fence messages. Read readiness means EOF.
        retireSecondary(session);
    });
}

void AnlandBackend::teardownNotifiers(OutputSession &session)
{
    for (QSocketNotifier **notifier : {&session.inputNotifier, &session.bufferNotifier,
                                      &session.fenceNotifier, &session.sceneNotifier}) {
        if (*notifier) {
            (*notifier)->setEnabled(false);
            (*notifier)->disconnect(this);
            (*notifier)->deleteLater();
            *notifier = nullptr;
        }
    }
}

void AnlandBackend::onInputReadable(OutputSession &session)
{
    const bool primary = &session == &m_primary;
    if (session.closing || (primary && m_inFallback)) {
        return;
    }

    if (primary && m_displayResponse && !readDisplayResources()) {
        return;
    }
    for (int count = 0; count < 64; ++count) {
        anland_device_input_t ev;
        const int result = anland_device_poll_input(session.device, &ev, 0);
        if (result <= 0) {
            if (result < 0 && !primary) {
                retireSecondary(session);
            }
            return;
        }
        processInputEvent(session, ev);
        if (session.closing || (primary && m_inFallback)) {
            return;
        }
        if (primary && m_displayResponse && !readDisplayResources()) {
            return;
        }
    }
}

static QPoint outputOrigin(const AnlandOutput *output)
{
#ifdef ANLAND_KWIN_66
    return output->position();
#else
    return output->geometry().topLeft();
#endif
}

QPointF AnlandBackend::mapInputToLogical(const AnlandOutput *output, const QPointF &devicePoint) const
{
    const QPointF logical = output->transform().inverted().map(devicePoint, QSizeF(output->modeSize()));
    return QPointF(outputOrigin(output)) + logical / output->scale();
}

QPointF AnlandBackend::mapInputDeltaToLogical(const AnlandOutput *output, const QPointF &deviceDelta) const
{
    const OutputTransform transform = output->transform().inverted();
    const QSizeF bounds = QSizeF(output->modeSize());
    return (transform.map(deviceDelta, bounds) - transform.map(QPointF(), bounds)) / output->scale();
}

void AnlandBackend::processInputEvent(OutputSession &session, const anland_device_input_t &ev)
{
    if (!m_inputDevice) {
        return;
    }

    AnlandOutput *output = session.output;
    const bool primary = &session == &m_primary;
    if (!primary && (ev.type == ANLAND_DEVICE_IN_CLIPBOARD || ev.type == ANLAND_DEVICE_IN_TEXT_INPUT ||
                     ev.type == ANLAND_DEVICE_IN_RESOURCE || ev.type == ANLAND_DEVICE_IN_RESOURCE_INVALID ||
                     ev.type == INPUT_TYPE_DISPLAY_EVENT)) {
        retireSecondary(session);
        return;
    }

    if (anland_tablet_is_event(ev.type)) {
        anland_tablet_sample previous{};
        anland_tablet_sample sample{};
        const int result = anland_tablet_feed(&session.tablet, &ev, &previous, &sample);
        if (result < 0) {
            releaseInput(session);
            qCWarning(KWIN_ANLAND) << "invalid native tablet event, dropping consumer session";
            dropOutputSession(output);
        } else if (result == 1 && (output->isEnabled() || (previous.flags & TABLET_FLAG_PROXIMITY))) {
            const QPointF position = mapInputToLogical(output, QPointF(sample.x, sample.y));
            m_inputDevice->tabletFrame(previous, sample, position, session.connector);
        }
        return;
    }

    if (ev.type == ANLAND_DEVICE_IN_CLIPBOARD || ev.type == ANLAND_DEVICE_IN_TEXT_INPUT) {
        const uint32_t size = ev.type == ANLAND_DEVICE_IN_CLIPBOARD ? ev.clipboard.size : ev.text_input.size;
        if (size > ANLAND_DEVICE_MAX_PAYLOAD_SIZE) {
            // Reject before allocating or narrowing to QByteArray's length type.
            // The unread payload belongs to this session; never parse it as input.
            qCWarning(KWIN_ANLAND) << "oversized input payload, dropping session:" << size;
            anland_de_backend_drop_session(m_primary.present);
            enterFallback();
            return;
        }
    }

    switch (ev.type) {
    case ANLAND_DEVICE_IN_PTR_MOTION: {
        if (!output->isEnabled()
            || !std::isfinite(ev.pointer_motion.x) || !std::isfinite(ev.pointer_motion.y)
            || !std::isfinite(ev.pointer_motion.dx) || !std::isfinite(ev.pointer_motion.dy)) {
            break;
        }
        const QPointF pos = mapInputToLogical(output, QPointF(ev.pointer_motion.x, ev.pointer_motion.y));
        const QPointF delta = mapInputDeltaToLogical(output, QPointF(ev.pointer_motion.dx, ev.pointer_motion.dy));
        m_inputDevice->pointerMotion(pos, delta, delta);
        break;
    }
    case INPUT_TYPE_POINTER_RELATIVE:
        if (output->isEnabled()
            && std::isfinite(ev.pointer_motion.dx) && std::isfinite(ev.pointer_motion.dy)) {
            m_inputDevice->pointerMotionRelative(mapInputDeltaToLogical(output,
                QPointF(ev.pointer_motion.dx, ev.pointer_motion.dy)));
        }
        break;
    case ANLAND_DEVICE_IN_PTR_BUTTON: {
        const bool pressed = ev.pointer_button.pressed != 0;
        if (pressed) {
            if (!output->isEnabled()) {
                break;
            }
            session.buttons.insert(ev.pointer_button.button);
        } else {
            clearButtonAcrossSessions(ev.pointer_button.button);
        }
        m_inputDevice->pointerButton(ev.pointer_button.button, pressed);
        break;
    }
    case ANLAND_DEVICE_IN_PTR_AXIS: {
        if (!output->isEnabled()) {
            break;
        }
        // protocol axis: 0 = vertical scroll, 1 = horizontal scroll (wayland order)
        const PointerAxis axis =
            ev.pointer_axis.axis == 0 ? PointerAxis::Vertical : PointerAxis::Horizontal;
        m_inputDevice->pointerAxis(axis, ev.pointer_axis.value, ev.pointer_axis.discrete * 120);
        break;
    }
    case ANLAND_DEVICE_IN_KEY: {
        const bool pressed = ev.key.action == ANLAND_DEVICE_ACTION_DOWN;
        if (pressed) {
            session.keys.insert(ev.key.keycode);
        } else {
            clearKeyAcrossSessions(ev.key.keycode);
        }
        emitKey(ev.key.keycode, pressed);
        break;
    }
    case ANLAND_DEVICE_IN_TOUCH: {
        if (!std::isfinite(ev.touch.x) || !std::isfinite(ev.touch.y)) {
            break;
        }
        const QPointF pos = mapInputToLogical(output, QPointF(ev.touch.x, ev.touch.y));
        auto touch = session.touches.find(ev.touch.pointer_id);
        if (ev.touch.action == ANLAND_DEVICE_ACTION_DOWN && touch == session.touches.end() &&
            output->isEnabled() && m_nextTouchId < std::numeric_limits<int>::max()) {
            session.touches.emplace(ev.touch.pointer_id, ++m_nextTouchId);
            m_inputDevice->touchDown(m_nextTouchId, pos);
        } else if (touch != session.touches.end()) {
            if (ev.touch.action == ANLAND_DEVICE_ACTION_UP) {
                m_inputDevice->touchUp(touch->second);
                session.touches.erase(touch);
            } else if (ev.touch.action == ANLAND_DEVICE_ACTION_MOVE && output->isEnabled()) {
                m_inputDevice->touchMotion(touch->second, pos);
            }
        }
        break;
    }
    case ANLAND_DEVICE_IN_TOUCH_FRAME:
        m_inputDevice->touchFrame();
        break;
    case ANLAND_DEVICE_IN_ACTION:
        if (ev.input_action.action == ANLAND_HDR_ACTION_SDR_WHITE) {
            // libdisplay_producer validates and stores the current session's
            // value before returning this existing ACTION event.
            output->setHdrSdrWhiteNits(anland_device_hdr_sdr_white_nits(session.device));
        } else if (ev.input_action.action == ANLAND_HDR_ACTION_CONTENT_GAIN) {
            output->setHdrContentGainPercent(anland_device_hdr_content_gain_percent(session.device));
        }
        break;
    case ANLAND_DEVICE_IN_DISPLAY_REFRESH:
        // Not an input event: the consumer reports its live display refresh rate
        // (mHz) so we can repace the RenderLoop.
        if (ev.display.refresh_mhz > 0 && ev.display.refresh_mhz <= INT32_MAX) {
            session.refresh = ev.display.refresh_mhz;
            output->setRefreshRate(int(session.refresh));
        }
        break;
    case ANLAND_DEVICE_IN_CLIPBOARD: {
        const uint32_t size = ev.clipboard.size;
        QByteArray text(static_cast<int>(size), Qt::Uninitialized);
        if (size == 0 || anland_device_read_input(m_primary.device, text.data(), size, 5000) == 1) {
            sendClipboardToKWin(text);
        }
        break;
    }
    case ANLAND_DEVICE_IN_TEXT_INPUT: {
        const uint32_t size = ev.text_input.size;
        if (size == 0) {
            break;
        }
        QByteArray text(static_cast<int>(size), Qt::Uninitialized);
        if (anland_device_read_input(m_primary.device, text.data(), size, 5000) == 1) {
            sendTextInputToKWin(text);
        }
        break;
    }
    case INPUT_TYPE_DISPLAY_EVENT:
        handleDisplayEvent(ev);
        break;
    case ANLAND_DEVICE_IN_RESOURCE:
    case ANLAND_DEVICE_IN_RESOURCE_INVALID: {
        // The consumer is handing back the fds for a service we requested. The fdnum
        // fds follow as a separate DATA_MSG_INPUT_EXTEND_FDS message; receive them now
        // before the next poll_input_event() and route them to the owning engine.
        const uint32_t service = ev.resource.type;
        const uint32_t fdnum = ev.resource.fdnum;
        if (service == SERVICE_TYPE_DISPLAY) {
            m_displayResponse = ev;
            if (fdnum) {
                // SCM_RIGHTS can arrive separately from the header.
                QTimer::singleShot(5000, this, [this, generation = m_primary.generation, serial = ev.resource.serial]() {
                    if (generation == m_primary.generation && m_displayResponse &&
                        m_displayResponse->resource.serial == serial) {
                        dropOutputSession(m_primary.output);
                    }
                });
            }
            break;
        }
        constexpr int kMaxFds = 1 + 8; // ctrl + up to MAX_CAMERAS streams
        if (fdnum == 0) {
            if (service == ANLAND_DEVICE_SERVICE_CAMERA) {
                anland_camera_clear();
            }
            break;
        }
        if (fdnum > kMaxFds) {
            qCWarning(KWIN_ANLAND) << "oversized resource response, dropping session:" << fdnum;
            anland_de_backend_drop_session(m_primary.present);
            enterFallback();
            break;
        }
        int fds[kMaxFds];
        int got = 0;
        if (anland_device_read_fds(m_primary.device, fds, static_cast<int>(fdnum), &got, 5000) != 1
            || got != static_cast<int>(fdnum)) {
            for (int i = 0; i < got; i++) {
                ::close(fds[i]);
            }
            if (service == ANLAND_DEVICE_SERVICE_CAMERA) {
                anland_camera_clear();
            }
            qCWarning(KWIN_ANLAND) << "resource fd count mismatch, dropping session";
            anland_de_backend_drop_session(m_primary.present);
            enterFallback();
            break;
        }
        if (ev.type == ANLAND_DEVICE_IN_RESOURCE && service == ANLAND_DEVICE_SERVICE_CAMERA && got >= 2) {
            // fds[0] = shared control socket, fds[1..] = per-camera stream sockets.
            anland_camera_set_resources(fds[0], &fds[1], got - 1);
        } else if (service == ANLAND_DEVICE_SERVICE_CAMERA) {
            for (int i = 0; i < got; i++) {
                ::close(fds[i]);
            }
            anland_camera_clear();
        } else {
            for (int i = 0; i < got; i++) {
                ::close(fds[i]);
            }
        }
        break;
    }
    default:
        break;
    }
}

void AnlandBackend::onBufferReady(OutputSession &session)
{
    if (session.closing || (&session == &m_primary && m_inFallback)) {
        return;
    }

    if (anland_de_backend_pump(session.present, 0) != 0 ||
        !anland_device_is_connected(session.device)) {
        dropOutputSession(session.output);
        return;
    }
    dispatchSceneEvents(session);
}

void AnlandBackend::preReleaseTrampoline(void *data)
{
    auto *session = static_cast<OutputSession *>(data);
    if (session && session->backend) {
        session->backend->onPreRelease(*session);
    }
}

void AnlandBackend::onPreRelease(OutputSession &session)
{
    teardownNotifiers(session);
    if (&session == &m_primary) {
        anland_audio_set_fd(-1);
    }
}

void AnlandBackend::fallbackTrampoline(void *data)
{
    static_cast<AnlandBackend *>(data)->enterFallback();
}

void AnlandBackend::enterFallback()
{
    if (m_inFallback) {
        return;
    }
    m_inFallback = true;
    cancelClipboardRead();
    qCWarning(KWIN_ANLAND) << "consumer disconnected, entering fallback";

    if (m_textInput) {
        m_textInput->reset();
    }
    releaseInput(m_primary);
    m_displayResponse.reset();
    for (auto &[id, session] : m_secondary) {
        retireSecondary(*session);
    }

    m_primary.output->stopRendering();
    teardownNotifiers(m_primary);
    if (AnlandEglLayer *layer = m_primary.output->eglLayer()) {
        layer->releaseBuffers();
    }
    dispatchSceneEvents(m_primary);
    anland_camera_clear();

    if (m_reconnectTimer) {
        m_reconnectTimer->start();
    }
}

bool AnlandBackend::isKeyHeldElsewhere(const OutputSession &except, uint32_t key) const
{
    if (&m_primary != &except && m_primary.keys.count(key)) {
        return true;
    }
    for (const auto &[id, other] : m_secondary) {
        if (other.get() != &except && other->keys.count(key)) {
            return true;
        }
    }
    return false;
}

bool AnlandBackend::isButtonHeldElsewhere(const OutputSession &except, uint32_t button) const
{
    if (&m_primary != &except && m_primary.buttons.count(button)) {
        return true;
    }
    for (const auto &[id, other] : m_secondary) {
        if (other.get() != &except && other->buttons.count(button)) {
            return true;
        }
    }
    return false;
}

void AnlandBackend::clearKeyAcrossSessions(uint32_t key)
{
    m_primary.keys.erase(key);
    for (auto &[id, other] : m_secondary) {
        other->keys.erase(key);
    }
}

void AnlandBackend::clearButtonAcrossSessions(uint32_t button)
{
    m_primary.buttons.erase(button);
    for (auto &[id, other] : m_secondary) {
        other->buttons.erase(button);
    }
}

void AnlandBackend::emitKey(uint32_t keycode, bool pressed)
{
    if (m_textInput) {
        m_textInput->key(keycode, pressed);
    } else if (m_inputDevice) {
        m_inputDevice->keyboardKey(keycode, pressed);
    }
}

void AnlandBackend::releaseInput(OutputSession &session)
{
    if (!m_inputDevice || !session.output) {
        return;
    }
    const auto keys = std::move(session.keys);
    session.keys.clear();
    for (uint32_t key : keys) {
        if (!isKeyHeldElsewhere(session, key)) {
            emitKey(key, false);
        }
    }
    const auto buttons = std::move(session.buttons);
    session.buttons.clear();
    for (uint32_t button : buttons) {
        if (!isButtonHeldElsewhere(session, button)) {
            m_inputDevice->pointerButton(button, false);
        }
    }
    for (const auto &[unused, id] : session.touches) {
        m_inputDevice->touchUp(id);
    }
    if (!session.touches.empty()) {
        m_inputDevice->touchFrame();
        session.touches.clear();
    }

    unsigned cursor = 0;
    anland_tablet_sample previous{};
    anland_tablet_sample sample{};
    while (anland_tablet_release_next(&session.tablet, &cursor, &previous, &sample)) {
        const QPointF position = mapInputToLogical(session.output, QPointF(sample.x, sample.y));
        m_inputDevice->tabletFrame(previous, sample, position, session.connector);
    }
}

void AnlandBackend::handleDisplayEvent(const anland_device_input_t &ev)
{
    const auto &display = ev.display_event;
    if (!display.id) {
        return;
    }
    if (display.action == DISPLAY_EVENT_REMOVE) {
        removeSecondary(display.id);
        return;
    }
    if (display.action == DISPLAY_EVENT_UPDATE) {
        const auto it = m_secondary.find(display.id);
        // Skip outputs that are already retiring: their notifiers and fds are gone.
        if (it != m_secondary.end() && !it->second->closing && display.refresh_mhz > 0
            && display.refresh_mhz <= INT32_MAX) {
            it->second->refresh = display.refresh_mhz;
            if (it->second->output) {
                it->second->output->setRefreshRate(int(display.refresh_mhz));
            }
        }
        return;
    }
    if (display.action != DISPLAY_EVENT_ADD || !display.width || !display.height ||
        !anlandConsumerHdrMode(display.format, m_primary.output->hdrAllowed()).has_value() ||
        display.refresh_mhz > INT32_MAX) {
        return;
    }
    removeSecondary(display.id);
    // Each announcement costs one output plus a direct transport, so cap the number of
    // concurrently live secondary outputs; ignore anything beyond it instead of letting
    // a misbehaving consumer allocate without bound.
    static constexpr size_t kMaxSecondaryOutputs = 8;
    if (m_secondary.size() >= kMaxSecondaryOutputs) {
        qCWarning(KWIN_ANLAND) << "too many secondary outputs, ignoring display" << display.id;
        return;
    }
    auto session = std::make_unique<OutputSession>();
    session->id = display.id;
    session->serial = ++m_displaySerial;
    session->width = display.width;
    session->height = display.height;
    session->format = display.format;
    session->refresh = display.refresh_mhz;
    session->connector = 2;
    while (std::any_of(m_secondary.begin(), m_secondary.end(), [&](const auto &entry) {
        return entry.second->connector == session->connector;
    })) {
        ++session->connector;
    }
    const uint32_t args[] = {session->id, session->serial, display.announcement};
    m_secondary.emplace(display.id, std::move(session));
    QTimer::singleShot(5000, this, [this, id = args[0], serial = args[1]]() {
        const auto it = m_secondary.find(id);
        if (it != m_secondary.end() && it->second->serial == serial && !it->second->output) {
            removeSecondary(id);
        }
    });
    if (anland_device_request_resources(m_primary.device, SERVICE_TYPE_DISPLAY, args) < 0) {
        enterFallback();
    }
}

bool AnlandBackend::readDisplayResources()
{
    const auto response = *m_displayResponse;
    const uint32_t count = response.resource.fdnum;
    int fds[DISPLAY_DIRECT_FDS];
    if (count > DISPLAY_DIRECT_FDS) {
        dropOutputSession(m_primary.output);
        return false;
    }
    if (count) {
        int received = 0;
        const int result = anland_device_read_fds(m_primary.device, fds, DISPLAY_DIRECT_FDS, &received, 0);
        if (result == 0) {
            return false;
        }
        if (result < 0 || received != int(count)) {
            for (int i = 0; i < received; ++i) {
                close(fds[i]);
            }
            dropOutputSession(m_primary.output);
            return false;
        }
    }
    m_displayResponse.reset();

    const auto it = m_secondary.find(response.resource.id);
    if (it == m_secondary.end() || it->second->serial != response.resource.serial ||
        it->second->closing || it->second->present) {
        for (uint32_t i = 0; i < count; ++i) {
            close(fds[i]);
        }
        return true;
    }
    auto &session = *it->second;
    if (count != DISPLAY_DIRECT_FDS || response.type != ANLAND_DEVICE_IN_RESOURCE) {
        for (uint32_t i = 0; i < count; ++i) {
            close(fds[i]);
        }
        removeSecondary(session.id);
        return true;
    }

    const screen_info mode{session.width, session.height, session.format, session.refresh};
    const QByteArray name = QByteArrayLiteral("anland-") + QByteArray::number(session.connector);
    session.present = anland_de_backend_create_from_fds(fds, &mode, name.constData());
    if (!bindPresentation(session)) {
        removeSecondary(session.id);
        return true;
    }
    setupNotifiers(session);
    activateSecondary(session);
    return true;
}

void AnlandBackend::activateSecondary(OutputSession &session)
{
    if (anland_de_backend_reconnect(session.present) != 0) {
        if (anland_device_data_fd(session.device) < 0) {
            retireSecondary(session);
        }
        return;
    }
    anland_device_output_t mode{};
    if (anland_device_get_outputs(session.device, &mode, 1) != 1 || !mode.connected ||
        mode.width != session.width || mode.height != session.height) {
        retireSecondary(session);
        return;
    }

    session.generation = anland_scene_generation(session.scene);
    QPoint position = outputOrigin(m_primary.output);
    for (const auto *other : m_outputs) {
        if (other->isEnabled()) {
            const int right = outputOrigin(other).x() + qRound(other->pixelSize().width() / other->scale());
            position.setX(std::max(position.x(), right));
        }
    }
    auto *output = new AnlandOutput(this, QString::fromLatin1(mode.name), false);
    session.output = output;
    output->init(QSize(mode.width, mode.height), int(session.refresh), 1.0, position);
    output->stopRendering();
    m_outputs.append(output);
    Q_EMIT outputAdded(output);
    if (session.closing) {
        return;
    }
    output->updateEnabled(true);
    Q_EMIT outputsQueried();
    setupNotifiers(session);
    output->resumeRendering();
    onBufferReady(session);
    if (!session.closing) {
        qCInfo(KWIN_ANLAND) << "external output connected" << output->name();
    }
}

void AnlandBackend::retireSecondary(OutputSession &session)
{
    if (session.closing) {
        return;
    }
    session.closing = true;
    teardownNotifiers(session);
    // A fence send can fail from inside presentFrame(). Destroy the output once
    // the current render or input stack has unwound.
    QTimer::singleShot(0, this, [this, id = session.id, serial = session.serial]() {
        const auto it = m_secondary.find(id);
        if (it != m_secondary.end() && it->second->serial == serial) {
            removeSecondary(id);
        }
    });
}

void AnlandBackend::removeSecondary(uint32_t id)
{
    const auto it = m_secondary.find(id);
    if (it == m_secondary.end()) {
        return;
    }
    auto session = std::move(it->second);
    m_secondary.erase(it);
    teardownNotifiers(*session);
    if (auto *output = session->output) {
        releaseInput(*session);
        output->stopRendering();
        output->updateEnabled(false);
        m_outputs.removeOne(output);
        Q_EMIT outputRemoved(output);
        Q_EMIT outputsQueried();
#ifdef ANLAND_KWIN_66
        output->setEglLayer(nullptr);
#endif
        output->unref();
    }
}

void AnlandBackend::onReconnectTimer()
{
    if (!m_inFallback) {
        m_reconnectTimer->stop();
        return;
    }

    // A dead daemon invalidates the transport context, but not the public
    // device/scene/layer objects. Reopen the device in place so every owner keeps
    // the same stable identity and callbacks remain registered.
    if (m_primary.scene && !anland_device_is_daemon_alive(m_primary.device)) {
        qCWarning(KWIN_ANLAND) << "display daemon lost; reopening transport";

        teardownNotifiers(m_primary);
        if (AnlandEglLayer *layer = m_primary.output->eglLayer()) {
            layer->releaseBuffers();
        }
        anland_audio_set_fd(-1);
        anland_camera_clear();
        anland_de_backend_drop_session(m_primary.present);

        if (anland_de_backend_reopen(m_primary.present,
                                      m_socketPath.toLocal8Bit().constData()) != 0) {
            qCWarning(KWIN_ANLAND) << "failed to reopen anland transport; will retry";
            return;
        }
        qCInfo(KWIN_ANLAND) << "transport reopened at"
                            << QString::fromLocal8Bit(anland_device_socket_path(m_primary.device));
    }

    if (!m_primary.present || !m_primary.scene || !m_primary.device || m_primary.layer == 0) {
        qCWarning(KWIN_ANLAND) << "presentation backend is unavailable; will retry";
        return;
    }

    // Old-session retirement can exceed one dispatch batch or need a retry.
    // Keep delivering those events while rendering is inhibited; reconnect
    // deliberately refuses to reuse buffer identities before they are drained.
    dispatchSceneEvents(m_primary);
    if (anland_de_backend_reconnect(m_primary.present) != 0) {
        return; // still down; the next tick drains any remaining retirement debt
    }

    // try_exit_fallback() received a fresh dmabuf set. Do not leave fallback
    // until that set is usable: otherwise KWin resumes without a render target
    // and has no later path that retries the import.
    AnlandEglLayer *layer = m_primary.output->eglLayer();
    if (layer && !layer->importBuffers(anland_device_fb_count(m_primary.device))) {
        qCWarning(KWIN_ANLAND) << "failed to import consumer buffers; retrying session";
        anland_de_backend_drop_session(m_primary.present);
        return;
    }

    qCInfo(KWIN_ANLAND) << "consumer reconnected";
    m_inFallback = false;
    m_reconnectTimer->stop();

    // This backend now serves a NEW consumer session. Capture its generation so
    // targets published for it are accepted and stale ones are refused.
    m_primary.generation = anland_scene_generation(m_primary.scene);

    // The adapter dropped any commit that belonged to the previous consumer and
    // reported the new output geometry; surface those events now.
    dispatchSceneEvents(m_primary);

    setupNotifiers(m_primary);
    // Attach the fresh audio socket (a new socketpair was installed by pickup_fds).
    anland_audio_set_fd(anland_device_audio_fd(m_primary.device));
    // Render loop is resuming and the data channel is live: immediately request the
    // camera service. The consumer replies asynchronously with an ANLAND_DEVICE_IN_RESOURCE
    // event whose fds onInputReadable() hands to the camera engine. If the consumer
    // has the camera disabled it simply never registers the service and never replies,
    // so this is a harmless no-op in that case.
    anland_device_request_resources(m_primary.device, ANLAND_DEVICE_SERVICE_CAMERA, nullptr);
    if (m_inFallback) {
        return;
    }
    m_primary.output->resumeRendering();
    if (layer) {
        #ifdef ANLAND_KWIN_66
                    layer->addDeviceRepaint(Region::infinite());
#else
                    layer->addRepaint(infiniteRegion());
#endif
    }

    // The consumer regresses every var to 0 on its own fallback, so the data
    // channel coming back up means we must re-assert the current pointer-capture
    // override (a game may still hold its pointer lock across the reconnect).
    sendConsumerVar(ANLAND_DEVICE_VAR_CAPTURE_MOUSE, m_captureMouseActive ? 1 : 0);

    // Re-assert the compositor's permanent subtree boost, then the focused
    // client's (the consumer regresses every boost on its own fallback).
    sendSchedulingEvent(getpid(), ANLAND_DEVICE_SCHED_FLAG_SETTREE | ANLAND_DEVICE_SCHED_FLAG_ON);
    updateActiveScheduling(true);
    uint32_t capabilities = ANLAND_DEVICE_EXTENDED_DISPLAY_AVAILABLE;
    if (m_primary.output->hdrAllowed()) {
        capabilities |= ANLAND_DEVICE_EXTENDED_DISPLAY_HDR10;
    }
    sendConsumerVar(ANLAND_DEVICE_VAR_EXTENDED_DISPLAY, capabilities);
}

void AnlandBackend::setupMouseCaptureTracking()
{
    // Window activation is the cross-window trigger: a newly focused window may
    // carry (or release) its own pointer lock. Per-surface and per-lock signals
    // are wired lazily inside updateMouseCaptureVar() as the focused surface and
    // its lock identity change.
    if (auto *ws = workspace()) {
        connect(ws, &Workspace::windowActivated, this, &AnlandBackend::updateMouseCaptureVar);
        updateMouseCaptureVar();
    }
}

void AnlandBackend::updateMouseCaptureVar()
{
    // Re-derive the active pointer constraint from the focused window, rewiring
    // signals only when the surface / constraint identity changes. This mirrors
    // the triggers KWin itself uses in PointerInputRedirection::updatePointerConstraints()
    // (window activation + SurfaceInterface::pointerConstraintsChanged + each
    // constraint's own lockedChanged/confinedChanged), so we observe
    // zwp_locked_pointer_v1 and zwp_confined_pointer_v1 enable/disable without
    // touching core input code. The lock covers native pointer lock plus Xwayland's
    // hidden-cursor+confine emulation; the confine covers Xwayland visible-cursor
    // confine and native confinement. The QPointers auto-null on destruction and Qt
    // auto-clears connections to a destroyed QObject, so re-derivation stays safe.
    SurfaceInterface *surface = nullptr;
    if (auto *window = workspace()->activeWindow()) {
        surface = window->surface();
    }

    if (surface != m_captureMouseSurface.data()) {
        QObject::disconnect(m_captureMouseSurfaceConn);
        m_captureMouseSurfaceConn = QMetaObject::Connection();
#ifdef ANLAND_KWIN_68
        QObject::disconnect(m_captureMouseSurfaceConfinedConn);
        m_captureMouseSurfaceConfinedConn = QMetaObject::Connection();
#endif
        m_captureMouseSurface = surface;
        if (surface) {
            // Fires when a lock is installed on / removed from this surface, so we
            // pick up a freshly created zwp_locked_pointer_v1 (and its later removal).
#ifdef ANLAND_KWIN_68
            m_captureMouseSurfaceConn = connect(surface, &SurfaceInterface::lockedPointerRegionChanged,
                                                this, &AnlandBackend::updateMouseCaptureVar);
            m_captureMouseSurfaceConfinedConn = connect(surface, &SurfaceInterface::confinedPointerRegionChanged,
                                                        this, &AnlandBackend::updateMouseCaptureVar);
#else
            m_captureMouseSurfaceConn = connect(surface, &SurfaceInterface::pointerConstraintsChanged,
                                                this, &AnlandBackend::updateMouseCaptureVar);
#endif
        }
    }

    LockedPointerV1Interface *lock = surface ? surface->lockedPointer() : nullptr;
    if (lock != m_captureMouseLock.data()) {
        QObject::disconnect(m_captureMouseLockConn);
        m_captureMouseLockConn = QMetaObject::Connection();
        m_captureMouseLock = lock;
        if (lock) {
            // Fires when KWin activates/deactivates the lock (setLocked(true/false)).
            m_captureMouseLockConn = connect(lock, &LockedPointerV1Interface::lockedChanged,
                                             this, &AnlandBackend::updateMouseCaptureVar);
        }
    }

    // Xwayland exposes an X11 confine_to grab as a confined pointer (visible
    // cursor) or, when the cursor is hidden, upgrades it to a lock above; native
    // clients may also confine. Either an active lock or an active confinement
    // means the focused client has trapped the pointer, so both force capture.
    ConfinedPointerV1Interface *confined = surface ? surface->confinedPointer() : nullptr;
    if (confined != m_captureMouseConfined.data()) {
        QObject::disconnect(m_captureMouseConfinedConn);
        m_captureMouseConfinedConn = QMetaObject::Connection();
        m_captureMouseConfined = confined;
        if (confined) {
            // Fires when KWin activates/deactivates the confinement
            // (setConfined(true/false)).
            m_captureMouseConfinedConn = connect(confined, &ConfinedPointerV1Interface::confinedChanged,
                                                 this, &AnlandBackend::updateMouseCaptureVar);
        }
    }

    const bool captureActive = (lock && lock->isLocked())
                            || (confined && confined->isConfined());
    if (captureActive != m_captureMouseActive) {
        m_captureMouseActive = captureActive;
        sendConsumerVar(ANLAND_DEVICE_VAR_CAPTURE_MOUSE, captureActive ? 1 : 0);
    }
}

void AnlandBackend::sendConsumerVar(uint32_t var, uint32_t value)
{
    if (m_inFallback) {
        // No consumer connected. m_captureMouseActive still tracks the desired
        // state; the value is force-resent from onReconnectTimer() once the data
        // channel comes back up.
        return;
    }

    anland_device_set_consumer_var(m_primary.device, var, value);
}

// ---------------------------------------------------------------------------
// Foreground scheduling: compositor + focused client
// ---------------------------------------------------------------------------

void AnlandBackend::setupSchedulingTracking()
{
    if (auto *ws = workspace()) {
        connect(ws, &Workspace::windowActivated, this, [this]() {
            updateActiveScheduling();
        });
        if (!m_inFallback) {
            sendSchedulingEvent(getpid(), ANLAND_DEVICE_SCHED_FLAG_SETTREE | ANLAND_DEVICE_SCHED_FLAG_ON);
        }
        updateActiveScheduling(true);
    }
}

void AnlandBackend::updateActiveScheduling(bool force)
{
    pid_t pid = 0;
    if (auto *ws = workspace()) {
        if (Window *window = ws->activeWindow()) {
            pid = window->pid();
        }
    }

    if (!force && pid == m_activeSchedulingPid) {
        return;
    }
    // The off carries SETTREE too: promotion moved the whole subtree in, so
    // restoration must move the whole subtree back out, including children
    // forked while the client was focused.
    if (m_activeSchedulingPid > 0) {
        sendSchedulingEvent(m_activeSchedulingPid, ANLAND_DEVICE_SCHED_FLAG_SETTREE);
    }
    m_activeSchedulingPid = pid;
    if (pid > 0) {
        sendSchedulingEvent(pid, ANLAND_DEVICE_SCHED_FLAG_SETTREE | ANLAND_DEVICE_SCHED_FLAG_ON);
    }
}

void AnlandBackend::sendSchedulingEvent(pid_t pid, uint8_t flags)
{
    if (m_inFallback) {
        return;
    }

    anland_device_scheduling(m_primary.device, pid, flags);
}

static void writeDataToFd(qint32 rawFd, const QByteArray &buffer)
{
    FileDescriptor fd(rawFd);
    size_t remaining = buffer.size();
    pollfd pfd{};
    pfd.fd = fd.get();
    pfd.events = POLLOUT;

    while (remaining > 0) {
        const int ready = poll(&pfd, 1, 5000);
        if (ready < 0) {
            if (errno == EINTR) {
                continue;
            }
            return;
        }
        if (ready == 0 || !(pfd.revents & POLLOUT)) {
            return;
        }

        const char *chunk = buffer.constData() + (buffer.size() - remaining);
        const ssize_t n = write(fd.get(), chunk, remaining);
        if (n <= 0) {
            return;
        }
        remaining -= n;
    }
}

void AnlandBackend::cancelClipboardRead()
{
    if (m_clipboardRead) {
        m_clipboardRead->setEnabled(false);
        m_clipboardRead->deleteLater();
        m_clipboardRead = nullptr;
    }
}

void AnlandBackend::onClipboardChanged()
{
    cancelClipboardRead();
    if (m_inFallback) {
        return;
    }

    QPointer<AbstractDataSource> source = waylandServer()->seat()->selection();
    if (!source || source == m_clipboardSource.get()) {
        return;
    }
    const QStringList mimeTypes = source->mimeTypes();
    QString mimeType;
    if (mimeTypes.contains(QStringLiteral("text/plain;charset=utf-8"))) {
        mimeType = QStringLiteral("text/plain;charset=utf-8");
    } else if (mimeTypes.contains(QStringLiteral("text/plain"))) {
        mimeType = QStringLiteral("text/plain");
    } else {
        return;
    }

    // KWin must dispatch X11 SelectionNotify before an Xwayland source can
    // write to this pipe. Never poll or perform a blocking read on this thread.
    int pipeFds[2];
    if (pipe2(pipeFds, O_CLOEXEC) != 0) {
        return;
    }
    FileDescriptor input(pipeFds[0]);
    FileDescriptor output(pipeFds[1]);
    if (fcntl(input.get(), F_SETFL, O_NONBLOCK) == -1) {
        return;
    }
    auto *reader = new QSocketNotifier(input.get(), QSocketNotifier::Read, this);
    m_clipboardRead = reader;
    auto *timeout = new QTimer(reader);
    timeout->setSingleShot(true);
    connect(timeout, &QTimer::timeout, reader, [this, reader]() {
        if (m_clipboardRead == reader) {
            cancelClipboardRead();
        }
    });
    connect(reader, &QSocketNotifier::activated, reader,
            [this, reader, timeout, source, fd = std::move(input), text = QByteArray()]() mutable {
        if (m_clipboardRead != reader) {
            return;
        }
        if (!source || m_inFallback || source != waylandServer()->seat()->selection()) {
            cancelClipboardRead();
            return;
        }
        // Bound work per activation. Level triggering will deliver the next chunk.
        char chunk[16384];
        const ssize_t n = read(fd.get(), chunk, sizeof(chunk));
        if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) {
            return;
        }
        if (n > 0) {
            if (size_t(text.size()) + size_t(n) > ANLAND_DEVICE_MAX_PAYLOAD_SIZE) {
                cancelClipboardRead();
                return;
            }
            text.append(chunk, n);
            timeout->start();
            return;
        }
        cancelClipboardRead();
        if (n == 0 && text != m_clipboardText) {
            m_clipboardText = text;
            sendClipboardToConsumer(text);
        }
    });

    timeout->start(1000);
#ifdef ANLAND_KWIN_66
    source->requestData(mimeType, std::move(output));
#else
    source->requestData(mimeType, output.get());
#endif
    waylandServer()->display()->flush();
}

void AnlandBackend::sendClipboardToConsumer(const QByteArray &text)
{
    if (m_inFallback) {
        return;
    }

    anland_device_set_clipboard(m_primary.device, text.constData(),
                                static_cast<size_t>(text.size()));
}

void AnlandBackend::sendClipboardToKWin(const QByteArray &text)
{
    cancelClipboardRead();
    if (text == m_clipboardText) {
        return;
    }

    m_clipboardText = text;

    if (!waylandServer()) {
        return;
    }

    SeatInterface *seat = waylandServer()->seat();
    if (!seat) {
        return;
    }

    if (text.isEmpty()) {
        seat->setSelection(nullptr, waylandServer()->display()->nextSerial());
        m_clipboardSource.reset();
        return;
    }

    class AnlandClipboardSource : public AbstractDataSource
    {
    public:
        explicit AnlandClipboardSource(std::unique_ptr<QMimeData> data, QObject *parent = nullptr)
            : AbstractDataSource(parent)
            , m_data(std::move(data))
        {
        }

#ifdef ANLAND_KWIN_66
        void requestData(const QString &mimeType, FileDescriptor fd) override
        {
            const QByteArray data = m_data->data(mimeType);
            QThreadPool::globalInstance()->start([data, fd = std::move(fd)]() mutable {
                writeDataToFd(fd.take(), data);
            });
        }
#else
        void requestData(const QString &mimeType, qint32 fd) override
        {
            const QByteArray data = m_data->data(mimeType);
            QThreadPool::globalInstance()->start([data, fd]() {
                writeDataToFd(fd, data);
            });
        }
#endif

        void cancel() override
        {
        }

        QStringList mimeTypes() const override
        {
            return m_data->formats();
        }

    private:
        std::unique_ptr<QMimeData> m_data;
    };

    auto mimeData = std::make_unique<QMimeData>();
    mimeData->setData(QStringLiteral("text/plain;charset=utf-8"), text);
    mimeData->setData(QStringLiteral("text/plain"), text);

    auto oldSource = std::move(m_clipboardSource);
    m_clipboardSource = std::make_unique<AnlandClipboardSource>(std::move(mimeData));
    seat->setSelection(m_clipboardSource.get(), waylandServer()->display()->nextSerial());
    oldSource.reset();
}

void AnlandBackend::sendTextInputToKWin(const QByteArray &text)
{
    if (m_inFallback || !waylandServer() || !waylandServer()->seat()) {
        return;
    }
    if (!m_textInput) {
        m_textInput = std::make_unique<AnlandTextInput>(m_inputDevice.get(), waylandServer()->seat());
    }
    m_textInput->submit(QString::fromUtf8(text));
}

} // namespace KWin

#include "moc_anland_backend.cpp"
