/*
    KWin - the KDE window manager
    This file is part of the KDE project.

    SPDX-License-Identifier: GPL-2.0-or-later
*/
#include "anland_backend.h"
#include "anland_egl_backend.h"
#include "anland_input.h"
#include "anland_logging.h"
#include "anland_output.h"
#include "anland_text_input.h"

#include "core/drmdevice.h"
#include "core/renderloop.h"
#include "input.h"
#include "inputmethod.h"
#include "main.h"
#include "opengl/egldisplay.h"
#ifdef ANLAND_KWIN_67
#include "core/renderdevice.h"
#endif
#include "pointer_input.h"
#include "utils/filedescriptor.h"
#include "wayland/seat.h"
#if __has_include("wayland/textinput_v1.h")
#include "wayland/textinput_v1.h"
#endif
#include "wayland/textinput_v2.h"
#include "wayland/textinput_v3.h"
#include "wayland_server.h"

#include <QMetaObject>
#include <QSocketNotifier>
#include <QThread>
#include <QTimer>

#include <xf86drm.h>

#include <cerrno>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>

namespace KWin
{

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
            for (drmDevice *device : std::as_const(devices)) {
                if (device->available_nodes & (1 << DRM_NODE_RENDER)) {
                    if (auto dev = AnlandRenderDevice::open(QString::fromUtf8(device->nodes[DRM_NODE_RENDER]))) {
                        drmFreeDevices(devices.data(), devices.size());
                        return dev;
                    }
                }
            }
            drmFreeDevices(devices.data(), devices.size());
        }
    }
    return AnlandRenderDevice::open(QStringLiteral("/dev/dri/renderD128"));
}
#endif

AnlandBackend::AnlandBackend(const QString &displayName, QObject *parent)
    : OutputBackend(parent)
    , m_displayName(displayName)
{
}

AnlandBackend::~AnlandBackend()
{
    if (m_waylandNotifier) {
        m_waylandNotifier->setEnabled(false);
        delete m_waylandNotifier;
        m_waylandNotifier = nullptr;
    }
    if (m_audioEngine) {
        m_audioEngine->stop();
        m_audioEngine.reset();
    }
    if (m_cameraEngine) {
        m_cameraEngine->stop();
        m_cameraEngine.reset();
    }
    m_cameraShm.reset();
    m_textInput.reset();
    releaseLayerBuffers();
    m_outputs.clear();
    if (m_client) {
        m_client->disconnect();
        m_client.reset();
    }
}

bool AnlandBackend::initialize()
{
    m_client = std::make_unique<anland::WaylandClient>();
    m_client->setHideSystemCursor(true);
    m_inputDevice = std::make_unique<AnlandInputDevice>();
    setupCallbacks();

    // The session starts the daemon before KWin; keep retrying so an early
    // start or a daemon restart still comes up.
    int attempts = 0;
    while (!m_client->connect(nullptr)) {
        if (attempts++ % 25 == 0) {
            qCWarning(KWIN_ANLAND) << "waiting for anland daemon:" << m_client->lastError();
        }
        QThread::msleep(200);
    }

    const QSize initialSize(m_client->width() > 0 ? m_client->width() : 800,
                            m_client->height() > 0 ? m_client->height() : 600);
    const int refresh = m_client->refreshMhz();

#ifndef ANLAND_KWIN_68
#ifdef ANLAND_KWIN_67
    m_renderDevice = openRenderDevice();
    if (!m_renderDevice) {
#else
    m_drmDevice = openRenderDevice();
    if (!m_drmDevice) {
#endif
        qCWarning(KWIN_ANLAND) << "no usable DRM render device";
        return false;
    }
#endif

    auto *output = new AnlandOutput(this, QStringLiteral("anland-1"));
    output->init(initialSize, refresh, 1.0);
    m_outputs.append(output);
    Q_EMIT outputAdded(output);
    output->updateEnabled(true);
    Q_EMIT outputsQueried();

    // No ANW target yet: the first activity/anw ready callback resumes rendering.
    output->stopRendering();

    m_waylandNotifier = new QSocketNotifier(m_client->fd(), QSocketNotifier::Read, this);
    connect(m_waylandNotifier, &QSocketNotifier::activated, this, [this] {
        if (m_client->dispatch(0) < 0) {
            qCWarning(KWIN_ANLAND) << "anland Wayland dispatch failed:" << m_client->lastError();
            onActivityLeft();
        }
    });

    const bool disableAudio = qEnvironmentVariableIsSet("ANLAND_DISABLE_AUDIO")
        && qEnvironmentVariableIntValue("ANLAND_DISABLE_AUDIO") != 0;
    if (!disableAudio && m_client->hasAudioProtocol()) {
        m_audioEngine = std::make_unique<anland::AudioEngine>();
        m_audioEngine->onStreamDemandChanged = [this](anland::AudioDirection dir, bool streaming) {
            QMetaObject::invokeMethod(this, [this, dir, streaming] {
                onAudioStreamDemandChanged(dir, streaming);
            }, Qt::QueuedConnection);
        };
        m_audioEngine->onStreamDisconnected = [this](anland::AudioDirection dir) {
            QMetaObject::invokeMethod(this, [this, dir] {
                onAudioStreamDisconnected(dir);
            }, Qt::QueuedConnection);
        };
        if (!m_audioEngine->start()) {
            qCWarning(KWIN_ANLAND) << "failed to start PipeWire audio engine; continuing without audio";
            m_audioEngine.reset();
        }
    } else if (disableAudio) {
        qCInfo(KWIN_ANLAND) << "anland audio engine disabled by ANLAND_DISABLE_AUDIO";
    }

    const bool disableCamera = qEnvironmentVariableIsSet("ANLAND_DISABLE_CAMERA")
        && qEnvironmentVariableIntValue("ANLAND_DISABLE_CAMERA") != 0;
    if (!disableCamera && m_client->hasCameraProtocol()) {
        m_cameraEngine = std::make_unique<anland::CameraEngine>();
        m_cameraEngine->onCameraStartRequested = [this](uint32_t cameraId, const anland::CameraSpec &spec) {
            QMetaObject::invokeMethod(this, [this, cameraId, spec] {
                onCameraStartRequested(cameraId, spec);
            }, Qt::QueuedConnection);
        };
        m_cameraEngine->onCameraStopRequested = [this](uint32_t cameraId) {
            QMetaObject::invokeMethod(this, [this, cameraId] {
                onCameraStopRequested(cameraId);
            }, Qt::QueuedConnection);
        };
        if (!m_cameraEngine->start()) {
            qCWarning(KWIN_ANLAND) << "failed to start PipeWire camera engine; continuing without camera";
            m_cameraEngine.reset();
        }
    } else if (disableCamera) {
        qCInfo(KWIN_ANLAND) << "anland camera engine disabled by ANLAND_DISABLE_CAMERA";
    }

    QTimer::singleShot(0, this, [this] {
        ensureTextInputBridge();
        syncTextInputToHost();
    });

    // If Activity ready already arrived during connect()'s initial roundtrip,
    // kick off audio/camera enumeration now that the engines are up.
    if (m_client->activityReady()) {
        if (m_audioEngine && m_client->hasAudioProtocol()) {
            m_client->openAudioEndpoint();
        }
        if (m_cameraEngine && m_client->hasCameraProtocol()) {
            m_client->openCameraService();
        }
        m_client->flush();
    }

    qCInfo(KWIN_ANLAND) << "connected to anland daemon at"
                        << qEnvironmentVariable("WAYLAND_DISPLAY", "wayland-0")
                        << "size" << initialSize << "refresh" << refresh << "mHz"
                        << "audio" << (m_audioEngine != nullptr)
                        << "camera" << (m_cameraEngine != nullptr)
                        << "ime" << m_client->hasTextInputProtocol();
    return true;
}

QPointF AnlandBackend::mapInputToLogical(const QPointF &devicePoint) const
{
    AnlandOutput *out = output();
    if (!out) return devicePoint;
    const QPointF logical = out->transform().inverted().map(devicePoint, QSizeF(out->modeSize()));
    return logical / out->scale();
}

void AnlandBackend::setupCallbacks()
{
    m_client->onActivityReady = [this] { onActivityReady(); };
    m_client->onActivityLeft = [this] { onActivityLeft(); };
    m_client->onAnwReady = [this] { onAnwReady(); };
    m_client->onPopped = [this](uint32_t handle, int acquireFd) { onPopped(handle, acquireFd); };
    m_client->onAnwEnded = [this](uint32_t reason) { onAnwEnded(reason); };
    m_client->onOutputChanged = [this] { onOutputChanged(); };
    m_client->onBufferClosed = [this](uint32_t handle) { onBufferClosed(handle); };

    m_client->onAudioDevicesReady = [this](const std::vector<anland::AudioDevice> &outputs,
                                           const std::vector<anland::AudioDevice> &inputs) {
        onAudioDevicesReady(outputs, inputs);
    };
    m_client->onAudioEndpointFailed = [](uint32_t status) {
        qCWarning(KWIN_ANLAND) << "anland audio endpoint failed status" << status;
    };
    m_client->onAudioStreamReady = [this](anland::AudioDirection dir, int fd, const anland::AudioSpec &spec) {
        onAudioStreamReady(dir, fd, spec);
    };
    m_client->onAudioStreamFailed = [this](anland::AudioDirection dir, uint32_t status) {
        onAudioStreamFailed(dir, status);
    };

    m_client->onCamerasReady = [this](const std::vector<anland::CameraInfo> &cameras) {
        onCamerasReady(cameras);
    };
    m_client->onCameraServiceFailed = [](uint32_t status) {
        qCWarning(KWIN_ANLAND) << "anland camera service failed status" << status;
    };
    m_client->onCameraStreamReady = [this](uint32_t cameraId, const anland::CameraLayout &layout) {
        onCameraStreamReady(cameraId, layout);
    };
    m_client->onCameraStreamFailed = [this](uint32_t cameraId, uint32_t status) {
        onCameraStreamFailed(cameraId, status);
    };
    m_client->onCameraFrameResult = [this](uint32_t serial, uint32_t status, uint32_t sequence, uint64_t timestampNs) {
        onCameraFrameResult(serial, status, sequence, timestampNs);
    };

    m_client->input.pointerEnter = [this](uint32_t, double x, double y) {
        if (!m_inputDevice) return;
        const QPointF p = mapInputToLogical(QPointF(x, y));
        m_lastPointer = p;
        m_inputDevice->pointerMotion(p, QPointF(), QPointF());
    };
    m_client->input.pointerLeave = [] {};
    m_client->input.pointerMotion = [this](double x, double y) {
        if (!m_inputDevice) return;
        const QPointF p = mapInputToLogical(QPointF(x, y));
        const QPointF delta = p - m_lastPointer;
        m_lastPointer = p;
        m_inputDevice->pointerMotion(p, delta, delta);
    };
    m_client->input.pointerButton = [this](uint32_t button, bool pressed) {
        if (m_inputDevice) m_inputDevice->pointerButton(button, pressed);
    };
    m_client->input.pointerAxis = [this](uint32_t axis, double value) {
        if (!m_inputDevice) return;
        const PointerAxis a = axis == 0 ? PointerAxis::Vertical : PointerAxis::Horizontal;
        m_inputDevice->pointerAxis(a, value, 0);
    };
    m_client->input.pointerFrame = [] {};
    m_client->input.keyboardKey = [this](uint32_t key, bool pressed) {
        if (m_textInput) m_textInput->key(key, pressed);
        else if (m_inputDevice) m_inputDevice->keyboardKey(key, pressed);
    };
    m_client->input.keyboardKeymap = [](int fd, uint32_t, uint32_t) {
        if (fd >= 0) close(fd);
    };
    m_client->input.keyboardEnter = [] {};
    m_client->input.keyboardLeave = [] {};
    m_client->input.keyboardModifiers = [](uint32_t, uint32_t, uint32_t, uint32_t) {};
    m_client->input.textInputEnter = [this] { syncTextInputToHost(); };
    m_client->input.textInputLeave = [this] {
        m_hostPreeditActive = false;
        if (m_textInput) m_textInput->reset();
    };
    m_client->input.textCommit = [this](const std::string &text) { onHostTextCommit(text); };
    m_client->input.textPreedit = [this](const std::string &text, int32_t begin, int32_t end) {
        onHostTextPreedit(text, begin, end);
    };
    m_client->input.textDeleteSurrounding = [this](uint32_t before, uint32_t after) {
        onHostTextDeleteSurrounding(before, after);
    };
    m_client->input.touchDown = [this](uint32_t id, double x, double y) {
        if (m_inputDevice) m_inputDevice->touchDown(id, mapInputToLogical(QPointF(x, y)));
    };
    m_client->input.touchUp = [this](uint32_t id) {
        if (m_inputDevice) m_inputDevice->touchUp(id);
    };
    m_client->input.touchMotion = [this](uint32_t id, double x, double y) {
        if (m_inputDevice) m_inputDevice->touchMotion(id, mapInputToLogical(QPointF(x, y)));
    };
    m_client->input.touchFrame = [this] {
        if (m_inputDevice) m_inputDevice->touchFrame();
    };
    m_client->input.touchCancel = [this] {
        if (m_inputDevice) m_inputDevice->touchCancel();
    };
}

AnlandOutput *AnlandBackend::output() const
{
    return m_outputs.isEmpty() ? nullptr : m_outputs[0];
}

AnlandEglLayer *AnlandBackend::outputLayer() const
{
    AnlandOutput *out = output();
    return out ? out->eglLayer() : nullptr;
}

int AnlandBackend::bufferCount() const
{
    return m_client ? m_client->bufferCount() : 0;
}

void AnlandBackend::onActivityReady()
{
    qCInfo(KWIN_ANLAND) << "activity ready" << m_client->width() << "x" << m_client->height();
    m_client->setEgl(false);
    if (m_client->hasAnw()) {
        m_client->recreateAnw();
    } else {
        m_client->createAnw();
    }

    m_hasAudioOutTarget = false;
    m_hasAudioInTarget = false;
    m_audioOutOpening = false;
    m_audioInOpening = false;
    m_audioOutActive = false;
    m_audioInActive = false;
    if (m_audioEngine && m_client->hasAudioProtocol()) {
        m_client->openAudioEndpoint();
    }

    m_cameraOpening = false;
    m_cameraActive = false;
    m_cameraShm.reset();
    if (m_cameraEngine && m_client->hasCameraProtocol()) {
        m_client->openCameraService();
    }

    ensureTextInputBridge();
    syncTextInputToHost();

    m_client->flush();
}

void AnlandBackend::onActivityLeft()
{
    qCInfo(KWIN_ANLAND) << "activity left";
    m_inFallback = true;
    m_frameAwaiting = false;
    m_currentIndex = -1;
    m_currentHandle = 0;

    m_hasAudioOutTarget = false;
    m_hasAudioInTarget = false;
    m_audioOutOpening = false;
    m_audioInOpening = false;
    m_audioOutActive = false;
    m_audioInActive = false;
    if (m_audioEngine) {
        m_audioEngine->detachFd(anland::AudioDirection::Output);
        m_audioEngine->detachFd(anland::AudioDirection::Input);
    }

    m_cameraOpening = false;
    m_cameraActive = false;
    m_cameraShm.reset();
    if (m_cameraEngine) {
        m_cameraEngine->onActivityLeft();
    }

    if (m_textInput) {
        m_textInput->reset();
    }
    m_hostPreeditActive = false;
    if (m_hostTextInputEnabled && m_client) {
        m_hostTextInputEnabled = false;
        m_client->setTextInputEnabled(false);
    }

    if (AnlandOutput *out = output()) {
        out->onFrameDropped();
        out->stopRendering();
    }
    releaseLayerBuffers();
    if (m_client && m_client->hasLease()) {
        m_client->cancel(m_serial++, m_client->currentHandle(), -1);
        m_client->flush();
    }
}

void AnlandBackend::onAnwReady()
{
    qCInfo(KWIN_ANLAND) << "anw ready instance" << m_client->anwInstance()
                        << m_client->width() << "x" << m_client->height();
    m_inFallback = false;
    m_currentIndex = -1;
    m_currentHandle = 0;
    m_frameAwaiting = false;
    if (AnlandOutput *out = output()) {
        out->onOutputGeometryChanged(QSize(m_client->width(), m_client->height()),
                                     m_client->refreshMhz());
        out->resumeRendering();
        out->onAnwReady();
    }
    importLayerBuffers();
    syncTextInputToHost();
    m_client->pop(m_serial++);
    m_client->flush();
}

void AnlandBackend::onPopped(uint32_t handle, int acquireFd)
{
    // Legacy division of labour: the Android/BQ side waits for the acquire
    // fence before handing a buffer over. The daemon's ANW producer does that
    // wait, so KWin only handles the render fence it queues back.
    if (acquireFd >= 0) {
        close(acquireFd);
    }
    m_currentIndex = static_cast<int>(handle & 0xff);
    m_currentHandle = handle;
    m_inFallback = false;
    importLayerBuffers();

    if (m_frameAwaiting) {
        m_frameAwaiting = false;
        if (AnlandOutput *out = output()) {
            out->onFramePresented();
        }
    }
    if (AnlandEglLayer *layer = outputLayer()) {
        // Legacy target-ready behaviour: wake the compositor only when this
        // buffer still owes accumulated damage.
        layer->scheduleBufferCatchUp(m_currentIndex);
    }
}

void AnlandBackend::onAnwEnded(uint32_t reason)
{
    qCInfo(KWIN_ANLAND) << "anw ended reason" << reason;
    m_inFallback = true;
    m_frameAwaiting = false;
    m_currentIndex = -1;
    m_currentHandle = 0;
    if (AnlandOutput *out = output()) {
        out->onFrameDropped();
        out->stopRendering();
    }
    releaseLayerBuffers();
}

void AnlandBackend::onOutputChanged()
{
    if (AnlandOutput *out = output()) {
        out->onOutputGeometryChanged(QSize(m_client->width(), m_client->height()),
                                     m_client->refreshMhz());
    }
    if (m_client->resizePending() && !m_client->hasLease() && m_client->hasAnw()) {
        releaseLayerBuffers();
        m_currentIndex = -1;
        m_currentHandle = 0;
        m_frameAwaiting = false;
        m_client->recreateAnw();
        m_client->flush();
    }
}

void AnlandBackend::onBufferClosed(uint32_t handle)
{
    // Old ANW generations close their handles after a resize/Activity cycle;
    // never let those indices release a slot of the new instance.
    if (!m_client || ((handle >> 8) & 0xffff) != m_client->anwInstance()) {
        return;
    }
    if (AnlandEglLayer *layer = outputLayer()) {
        layer->releaseBuffer(static_cast<int>(handle & 0xff));
    }
}

void AnlandBackend::importLayerBuffers()
{
    AnlandEglLayer *layer = outputLayer();
    if (!layer) return;
    const int count = bufferCount();
    if (count > 0) {
        layer->importBuffers(count);
    }
}

void AnlandBackend::releaseLayerBuffers()
{
    if (AnlandEglLayer *layer = outputLayer()) {
        layer->releaseBuffers();
    }
}

bool AnlandBackend::presentFrame(int fenceFd)
{
    if (m_inFallback || m_currentIndex < 0 || !m_client) {
        if (fenceFd >= 0) close(fenceFd);
        return false;
    }
    uint32_t qs = m_serial++;
    if (!m_client->queue(qs, m_currentHandle, fenceFd)) {
        if (fenceFd >= 0) close(fenceFd);
        return false;
    }
    if (fenceFd >= 0) close(fenceFd);
    uint32_t ps = m_serial++;
    if (!m_client->pop(ps)) {
        return false;
    }
    m_frameAwaiting = true;
    m_client->flush();
    return true;
}

void AnlandBackend::handleBufferImportFailure()
{
    qCWarning(KWIN_ANLAND) << "buffer import failed; dropping the current ANW";
    releaseLayerBuffers();
    m_currentIndex = -1;
    m_currentHandle = 0;
    m_frameAwaiting = false;
    if (m_client && m_client->hasAnw() && !m_client->hasLease()) {
        m_client->destroyAnw();
        m_client->flush();
    }
}

// ---------------- Audio ----------------

void AnlandBackend::onAudioDevicesReady(const std::vector<anland::AudioDevice> &outputs,
                                        const std::vector<anland::AudioDevice> &inputs)
{
    if (!m_audioEngine) return;
    m_hasAudioOutTarget = anland::selectAudioTarget(outputs, anland::AudioDirection::Output,
                                                    &m_audioOutDevId, &m_audioOutSpec);
    if (m_hasAudioOutTarget) {
        m_audioEngine->configureFormat(anland::AudioDirection::Output, m_audioOutSpec);
        qCInfo(KWIN_ANLAND) << "audio output device" << m_audioOutDevId
                            << "fmt" << m_audioOutSpec.format
                            << "rate" << m_audioOutSpec.sampleRate
                            << "mask" << Qt::hex << m_audioOutSpec.channelMask;
    }

    m_hasAudioInTarget = anland::selectAudioTarget(inputs, anland::AudioDirection::Input,
                                                   &m_audioInDevId, &m_audioInSpec);
    if (m_hasAudioInTarget) {
        m_audioEngine->configureFormat(anland::AudioDirection::Input, m_audioInSpec);
        qCInfo(KWIN_ANLAND) << "audio input device" << m_audioInDevId
                            << "fmt" << m_audioInSpec.format
                            << "rate" << m_audioInSpec.sampleRate
                            << "mask" << Qt::hex << m_audioInSpec.channelMask;
    }

    if (m_audioEngine->isStreaming(anland::AudioDirection::Output)) {
        maybeOpenAudioStream(anland::AudioDirection::Output);
    }
    if (m_audioEngine->isStreaming(anland::AudioDirection::Input)) {
        maybeOpenAudioStream(anland::AudioDirection::Input);
    }
}

void AnlandBackend::maybeOpenAudioStream(anland::AudioDirection dir)
{
    if (!m_client || !m_client->audioEndpointReady() || !m_audioEngine) return;
    const bool isOut = (dir == anland::AudioDirection::Output);
    const bool hasTarget = isOut ? m_hasAudioOutTarget : m_hasAudioInTarget;
    bool &opening = isOut ? m_audioOutOpening : m_audioInOpening;
    bool &active = isOut ? m_audioOutActive : m_audioInActive;
    if (!hasTarget || opening || active) return;

    const uint32_t devId = isOut ? m_audioOutDevId : m_audioInDevId;
    const anland::AudioSpec &spec = isOut ? m_audioOutSpec : m_audioInSpec;
    if (m_client->openAudioStream(dir, devId, spec)) {
        opening = true;
        m_client->flush();
    }
}

void AnlandBackend::onAudioStreamDemandChanged(anland::AudioDirection dir, bool streaming)
{
    if (!m_client || !m_audioEngine) return;
    const bool isOut = (dir == anland::AudioDirection::Output);
    bool &opening = isOut ? m_audioOutOpening : m_audioInOpening;
    bool &active = isOut ? m_audioOutActive : m_audioInActive;
    if (streaming) {
        maybeOpenAudioStream(dir);
    } else {
        m_audioEngine->detachFd(dir);
        if (opening || active) {
            m_client->closeAudioStream(dir);
            m_client->flush();
        }
        opening = false;
        active = false;
    }
}

void AnlandBackend::onAudioStreamReady(anland::AudioDirection dir, int fd, const anland::AudioSpec &spec)
{
    const bool isOut = (dir == anland::AudioDirection::Output);
    bool &opening = isOut ? m_audioOutOpening : m_audioInOpening;
    bool &active = isOut ? m_audioOutActive : m_audioInActive;
    opening = false;

    if (!m_audioEngine || !m_audioEngine->isStreaming(dir)) {
        if (fd >= 0) close(fd);
        if (m_client) {
            m_client->closeAudioStream(dir);
            m_client->flush();
        }
        active = false;
        return;
    }

    if (!m_audioEngine->attachFd(dir, fd, spec)) {
        qCWarning(KWIN_ANLAND) << "failed to attach audio fd for direction" << static_cast<uint32_t>(dir);
        if (m_client) {
            m_client->closeAudioStream(dir);
            m_client->flush();
        }
        active = false;
        return;
    }
    active = true;
    // Per docs/awl_audio_protocol_v1.md §5.2: input capture starts only after
    // the client has installed its fd reader (attachFd already armed SPA_IO_IN).
    if (!isOut && m_client) {
        m_client->startAudioInputStream();
        m_client->flush();
    }
}

void AnlandBackend::onAudioStreamFailed(anland::AudioDirection dir, uint32_t status)
{
    const bool isOut = (dir == anland::AudioDirection::Output);
    (isOut ? m_audioOutOpening : m_audioInOpening) = false;
    (isOut ? m_audioOutActive : m_audioInActive) = false;
    qCWarning(KWIN_ANLAND) << "anland audio stream failed dir" << static_cast<uint32_t>(dir)
                           << "status" << status;
}

void AnlandBackend::onAudioStreamDisconnected(anland::AudioDirection dir)
{
    const bool isOut = (dir == anland::AudioDirection::Output);
    (isOut ? m_audioOutOpening : m_audioInOpening) = false;
    (isOut ? m_audioOutActive : m_audioInActive) = false;
    if (m_client) {
        m_client->closeAudioStream(dir);
        m_client->flush();
    }
}

// ---------------- Camera ----------------

void AnlandBackend::onCamerasReady(const std::vector<anland::CameraInfo> &cameras)
{
    if (!m_cameraEngine) return;
    qCInfo(KWIN_ANLAND) << "enumerated" << cameras.size() << "anland camera(s)";
    m_cameraEngine->setCameras(cameras);
}

void AnlandBackend::stopActiveCameraStream()
{
    if (m_client && (m_cameraActive || m_cameraOpening)) {
        m_client->closeCameraStream();
        m_client->flush();
    }
    m_cameraOpening = false;
    m_cameraActive = false;
    m_cameraShm.reset();
}

void AnlandBackend::onCameraStartRequested(uint32_t cameraId, const anland::CameraSpec &spec)
{
    if (!m_client || !m_client->cameraServiceReady() || !m_cameraEngine) return;
    if (m_cameraActive || m_cameraOpening) {
        const uint32_t prevId = m_activeCameraId;
        stopActiveCameraStream();
        if (prevId != cameraId) {
            m_cameraEngine->onStreamEnded(prevId);
        }
    }
    m_activeCameraId = cameraId;
    m_cameraOpening = true;
    m_cameraActive = false;
    if (m_client->openCameraStream(cameraId, spec)) {
        m_client->flush();
    } else {
        m_cameraOpening = false;
    }
}

void AnlandBackend::onCameraStopRequested(uint32_t cameraId)
{
    if ((m_cameraActive || m_cameraOpening) && m_activeCameraId == cameraId) {
        stopActiveCameraStream();
    }
}

void AnlandBackend::onCameraStreamReady(uint32_t cameraId, const anland::CameraLayout &layout)
{
    m_cameraOpening = false;
    if (!m_cameraEngine || cameraId != m_activeCameraId || !m_cameraEngine->isStreaming(cameraId)) {
        stopActiveCameraStream();
        return;
    }
    if (!m_cameraShm.allocate(layout.size)) {
        qCWarning(KWIN_ANLAND) << "failed to allocate sealed SHM for camera" << cameraId << "size" << layout.size;
        stopActiveCameraStream();
        m_cameraEngine->onStreamEnded(cameraId);
        return;
    }
    m_activeCameraLayout = layout;
    m_cameraActive = true;
    if (m_client->pollCameraFrame(m_cameraPollSerial++, m_cameraShm.fd())) {
        m_client->flush();
    }
}

void AnlandBackend::onCameraStreamFailed(uint32_t cameraId, uint32_t status)
{
    qCWarning(KWIN_ANLAND) << "anland camera stream failed camera" << cameraId << "status" << status;
    m_cameraOpening = false;
    m_cameraActive = false;
    m_cameraShm.reset();
    if (m_cameraEngine) {
        m_cameraEngine->onStreamEnded(cameraId);
    }
}

void AnlandBackend::onCameraFrameResult(uint32_t, uint32_t status, uint32_t, uint64_t)
{
    if (!m_cameraActive || !m_cameraEngine) return;
    if (status == 0 && m_cameraShm.valid()) {
        m_cameraEngine->submitFrame(m_activeCameraId, m_activeCameraLayout,
                                    m_cameraShm.data(), m_activeCameraLayout.size);
        if (m_cameraEngine->isStreaming(m_activeCameraId) && m_client && m_client->cameraStreamReady()) {
            if (m_client->pollCameraFrame(m_cameraPollSerial++, m_cameraShm.fd())) {
                m_client->flush();
            }
            return;
        }
        stopActiveCameraStream();
        return;
    }
    qCInfo(KWIN_ANLAND) << "anland camera stream ended camera" << m_activeCameraId << "status" << status;
    const uint32_t camId = m_activeCameraId;
    stopActiveCameraStream();
    m_cameraEngine->onStreamEnded(camId);
}

// ---------------- Text Input / IME ----------------

void AnlandBackend::ensureTextInputBridge()
{
    if (m_textInputBridgeReady || !waylandServer() || !waylandServer()->seat()) return;
    SeatInterface *seat = waylandServer()->seat();
    connect(seat, &SeatInterface::focusedTextInputSurfaceChanged, this, [this] { syncTextInputToHost(); });
    if (auto *t3 = seat->textInputV3()) {
        connect(t3, &TextInputV3Interface::enabledChanged, this, [this] { syncTextInputToHost(); });
        connect(t3, &TextInputV3Interface::enableRequested, this, [this] { syncTextInputToHost(); });
        connect(t3, &TextInputV3Interface::cursorRectangleChanged, this, [this] { syncTextInputToHost(); });
        connect(t3, &TextInputV3Interface::contentTypeChanged, this, [this] { syncTextInputToHost(); });
    }
    if (auto *t2 = seat->textInputV2()) {
        connect(t2, &TextInputV2Interface::enabledChanged, this, [this] { syncTextInputToHost(); });
        connect(t2, &TextInputV2Interface::cursorRectangleChanged, this, [this] { syncTextInputToHost(); });
        connect(t2, &TextInputV2Interface::contentTypeChanged, this, [this] { syncTextInputToHost(); });
    }
#if __has_include("wayland/textinput_v1.h")
    if (auto *t1 = seat->textInputV1()) {
        connect(t1, &TextInputV1Interface::enabledChanged, this, [this] { syncTextInputToHost(); });
    }
#endif
    m_textInputBridgeReady = true;
}

void AnlandBackend::syncTextInputToHost()
{
    if (!m_client || !m_client->hasTextInputProtocol() || !waylandServer() || !waylandServer()->seat()) return;
    if (m_inFallback) return;

    SeatInterface *seat = waylandServer()->seat();
    bool enabled = false;
    uint32_t hint = 0;
    uint32_t purpose = 0;
    int32_t cx = 0, cy = 0, cw = 0, ch = 0;

    auto mapRect = [this, &cx, &cy, &cw, &ch](const auto &r) {
        if (r.width() <= 0 && r.height() <= 0) return;
        qreal scale = 1.0;
        if (AnlandOutput *out = output()) scale = out->scale();
        cx = static_cast<int32_t>(std::lround(r.x() * scale));
        cy = static_cast<int32_t>(std::lround(r.y() * scale));
        cw = static_cast<int32_t>(std::lround(r.width() * scale));
        ch = static_cast<int32_t>(std::lround(r.height() * scale));
    };

    if (auto *t3 = seat->textInputV3(); t3 && t3->isEnabled()) {
        enabled = true;
        hint = static_cast<uint32_t>(t3->contentHints().toInt()) & 0x3ffu;
        purpose = static_cast<uint32_t>(t3->contentPurpose());
        mapRect(t3->cursorRectangle());
    } else if (auto *t2 = seat->textInputV2(); t2 && t2->isEnabled()) {
        enabled = true;
        hint = static_cast<uint32_t>(t2->contentHints().toInt()) & 0x3ffu;
        purpose = static_cast<uint32_t>(t2->contentPurpose());
        mapRect(t2->cursorRectangle());
    }
#if __has_include("wayland/textinput_v1.h")
    else if (auto *t1 = seat->textInputV1(); t1 && t1->isEnabled()) {
        enabled = true;
    }
#endif

    if (purpose > 13u) purpose = 0u;
    if (enabled || m_hostTextInputEnabled) {
        m_hostTextInputEnabled = enabled;
        m_client->setTextInputEnabled(enabled, hint, purpose, cx, cy, cw, ch);
        m_client->flush();
    }
}

void AnlandBackend::onHostTextCommit(const std::string &text)
{
    if (m_inFallback || text.empty() || !waylandServer() || !waylandServer()->seat()) return;
    ensureTextInputBridge();
    if (!m_textInput) {
        m_textInput = std::make_unique<AnlandTextInput>(m_inputDevice.get(), waylandServer()->seat());
    }
    m_textInput->submit(QString::fromUtf8(text.data(), static_cast<qsizetype>(text.size())));
}

void AnlandBackend::onHostTextPreedit(const std::string &text, int32_t cursorBegin, int32_t cursorEnd)
{
    if (m_inFallback || !waylandServer() || !waylandServer()->seat()) return;
    if (text.empty() && !m_hostPreeditActive) return;
    m_hostPreeditActive = !text.empty();
    if (auto *t3 = waylandServer()->seat()->textInputV3(); t3 && t3->isEnabled()) {
        const QString preedit = QString::fromUtf8(text.data(), static_cast<qsizetype>(text.size()));
        t3->sendPreEditString(preedit,
                              cursorBegin > 0 ? static_cast<quint32>(cursorBegin) : 0u,
                              cursorEnd > 0 ? static_cast<quint32>(cursorEnd) : 0u);
        t3->done();
    }
}

void AnlandBackend::onHostTextDeleteSurrounding(uint32_t beforeLength, uint32_t afterLength)
{
    if (m_inFallback || !waylandServer() || !waylandServer()->seat()) return;
    if (auto *t3 = waylandServer()->seat()->textInputV3(); t3 && t3->isEnabled()) {
        t3->deleteSurroundingText(beforeLength, afterLength);
        t3->done();
    }
}

#ifdef ANLAND_KWIN_68
std::unique_ptr<EglBackend> AnlandBackend::createOpenGLBackend(RenderDevice *device)
{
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

} // namespace KWin
