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

#include "core/drmdevice.h"
#include "core/renderloop.h"
#include "main.h"
#include "opengl/egldisplay.h"
#ifdef ANLAND_KWIN_67
#include "core/renderdevice.h"
#endif
#include "utils/filedescriptor.h"
#include "input.h"
#include "pointer_input.h"

#include <QSocketNotifier>
#include <QThread>

#include <xf86drm.h>

#include <cerrno>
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

    qCInfo(KWIN_ANLAND) << "connected to anland daemon at"
                        << qEnvironmentVariable("WAYLAND_DISPLAY", "wayland-0")
                        << "size" << initialSize << "refresh" << refresh << "mHz";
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
        if (m_inputDevice) m_inputDevice->keyboardKey(key, pressed);
    };
    m_client->input.keyboardKeymap = [](int fd, uint32_t, uint32_t) {
        if (fd >= 0) close(fd);
    };
    m_client->input.keyboardEnter = [] {};
    m_client->input.keyboardLeave = [] {};
    m_client->input.keyboardModifiers = [](uint32_t, uint32_t, uint32_t, uint32_t) {};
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
    m_client->flush();
}

void AnlandBackend::onActivityLeft()
{
    qCInfo(KWIN_ANLAND) << "activity left";
    m_inFallback = true;
    m_frameAwaiting = false;
    m_currentIndex = -1;
    m_currentHandle = 0;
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
