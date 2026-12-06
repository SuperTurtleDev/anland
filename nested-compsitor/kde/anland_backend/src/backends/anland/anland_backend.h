/*
    KWin - the KDE window manager
    This file is part of the KDE project.

    SPDX-License-Identifier: GPL-2.0-or-later

    Native KWin output backend for the anland-next Wayland host.  KWin is a
    single-output nested compositor: it creates one root xdg_toplevel, presents
    the desktop through awl-anw, and listens to the daemon's Activity lifecycle.
*/
#pragma once

#include "core/outputbackend.h"
#include "wayland/anland_wayland.h"

#include <QByteArray>
#include <QPointF>
#include <QVector>
#include <cstdint>
#include <memory>

class QSocketNotifier;

namespace KWin
{

class AnlandOutput;
class AnlandEglLayer;
class AnlandInputDevice;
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
    explicit AnlandBackend(const QString &displayName = QString(), QObject *parent = nullptr);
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
    RenderDevice *renderDevice() const;
#else
    void setEglDisplay(std::unique_ptr<EglDisplay> &&display);
#endif
#endif

    anland::WaylandClient *client() const { return m_client.get(); }
    AnlandOutput *output() const;
    AnlandEglLayer *outputLayer() const;

    AnlandInputDevice *inputDevice() const { return m_inputDevice.get(); }

    int currentIndex() const { return m_currentIndex; }
    uint32_t currentHandle() const { return m_currentHandle; }
    int bufferCount() const;
    bool frameAwaiting() const { return m_frameAwaiting; }

    // Queue the freshly rendered ANW buffer and request the next one.
    bool presentFrame(int fenceFd);
    void handleBufferImportFailure();
    void notifyOutputsChanged() { Q_EMIT outputsQueried(); }

#ifndef ANLAND_KWIN_68
#ifdef ANLAND_KWIN_67
    DrmDevice *drmDevice() const;
#else
    DrmDevice *drmDevice() const { return m_drmDevice.get(); }
#endif
#endif

private:
    void setupCallbacks();
    QPointF mapInputToLogical(const QPointF &devicePoint) const;
    void onActivityReady();
    void onActivityLeft();
    void onAnwReady();
    void onPopped(uint32_t handle, int acquireFd);
    void onAnwEnded(uint32_t reason);
    void onOutputChanged();
    void onBufferClosed(uint32_t handle);
    void releaseLayerBuffers();
    void importLayerBuffers();

    std::unique_ptr<anland::WaylandClient> m_client;
    QString m_displayName;
    uint32_t m_serial = 1;
    int m_currentIndex = -1;
    uint32_t m_currentHandle = 0;
    bool m_frameAwaiting = false;
    bool m_inFallback = true;

#ifndef ANLAND_KWIN_68
#ifdef ANLAND_KWIN_67
    std::unique_ptr<RenderDevice> m_renderDevice;
#else
    std::unique_ptr<DrmDevice> m_drmDevice;
    std::unique_ptr<EglDisplay> m_eglDisplay;
#endif
#endif

    QVector<AnlandOutput *> m_outputs;
    std::unique_ptr<AnlandInputDevice> m_inputDevice;
    QPointF m_lastPointer;
    QSocketNotifier *m_waylandNotifier = nullptr;
};

} // namespace KWin
