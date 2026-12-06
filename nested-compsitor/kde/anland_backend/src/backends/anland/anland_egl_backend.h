/*
    KWin - the KDE window manager
    This file is part of the KDE project.

    SPDX-License-Identifier: GPL-2.0-or-later

    OpenGL/EGL render backend for the anland-next backend. KWin renders the
    desktop directly into the ANW buffer popped from the daemon; per-handle
    accumulated damage handles the Android BQ rotation.
*/
#pragma once

#include "core/outputlayer.h"
#ifdef ANLAND_KWIN_66
#include "opengl/eglbackend.h"
#else
#include "platformsupport/scenes/opengl/abstract_egl_backend.h"
#endif

#include <QRegion>
#include <array>
#include <map>
#include <memory>

namespace anland
{
class WaylandClient;
}

namespace KWin
{
class GLFramebuffer;
class GLTexture;
class DrmDevice;
class OutputFrame;
class Output;
class SurfacePixmap;
class SurfaceTexture;
class AnlandBackend;
class AnlandEglBackend;
class AnlandOutput;
class AnlandHdrEncoder;

inline constexpr int kMaxAnwBuffers = 256;

class AnlandEglLayer : public OutputLayer
{
public:
    AnlandEglLayer(AnlandOutput *output, AnlandEglBackend *backend);
    ~AnlandEglLayer() override;

#ifdef ANLAND_KWIN_68
    std::optional<OutputLayerBeginFrameInfo> beginFrame(OutputFrame *frame = nullptr) override;
    bool endFrame(const Region &renderedDeviceRegion, const Region &damagedDeviceRegion, OutputFrame *frame) override;
#else
    std::optional<OutputLayerBeginFrameInfo> doBeginFrame() override;
#ifdef ANLAND_KWIN_66
    bool doEndFrame(const Region &renderedDeviceRegion, const Region &damagedDeviceRegion, OutputFrame *frame) override;
#else
    bool doEndFrame(const QRegion &renderedDeviceRegion, const QRegion &damagedDeviceRegion, OutputFrame *frame) override;
#endif
#endif

#ifndef ANLAND_KWIN_68
    DrmDevice *scanoutDevice() const override;
#endif
#ifdef ANLAND_KWIN_67
    FormatModifierMap supportedDrmFormats() const override;
#else
    QHash<uint32_t, QList<uint64_t>> supportedDrmFormats() const override;
#endif

    // Import newly described ANW handles; keeps already imported textures.
    bool importBuffers(int count);
#ifdef ANLAND_KWIN_66
    void releaseBuffers() override;
#else
    void releaseBuffers();
#endif
    void releaseBuffer(int index);
    int bufferCount() const { return m_bufCount; }
    std::shared_ptr<GLTexture> texture() const;

    void setPendingFence(int fd);
    int takePendingFence();

    int currentBufferIndex() const { return m_currentIndex; }
    int targetBufferIndex() const;

    void scheduleBufferCatchUp(int index);

private:
    void onOutputTransformChanged();
    void onOutputColorDescriptionChanged();
    bool createHdrRenderTarget(const QSize &size, const OutputTransform &transform);
    bool encodeHdrFrame(const QRegion &deviceDamage);

    AnlandEglBackend *const m_backend;
    AnlandOutput *m_output;
    anland::WaylandClient *m_client;

    int m_bufCount = 0;
    int m_currentIndex = 0;
    uint32_t m_instance = 0;
    bool m_consumerHdr = false;
    int m_pendingFence = -1;
    std::array<std::shared_ptr<GLTexture>, kMaxAnwBuffers> m_textures;
    std::array<std::unique_ptr<GLFramebuffer>, kMaxAnwBuffers> m_fbos;
    std::unique_ptr<GLTexture> m_hdrTexture;
    std::unique_ptr<GLFramebuffer> m_hdrFbo;
    std::unique_ptr<AnlandHdrEncoder> m_hdrEncoder;
    uint32_t m_hdrTextureId = 0;
    bool m_hdrSceneNeedsFullRepaint = false;
#ifdef ANLAND_KWIN_66
    std::array<Region, kMaxAnwBuffers> m_accumDamage;
#else
    std::array<QRegion, kMaxAnwBuffers> m_accumDamage;
#endif
};

#ifdef ANLAND_KWIN_66
class AnlandEglBackend : public EglBackend
#else
class AnlandEglBackend : public AbstractEglBackend
#endif
{
    Q_OBJECT

public:
#ifdef ANLAND_KWIN_68
    AnlandEglBackend(AnlandBackend *b, RenderDevice *device);
#else
    AnlandEglBackend(AnlandBackend *b);
#endif
    ~AnlandEglBackend() override;

#ifdef ANLAND_KWIN_67
    bool init() override;
#else
    void init() override;
#endif
#ifdef ANLAND_KWIN_66
    QList<OutputLayer *> compatibleOutputLayers(BackendOutput *output) override;
#endif
#ifndef ANLAND_KWIN_66
    std::unique_ptr<SurfaceTexture> createSurfaceTextureWayland(SurfacePixmap *pixmap) override;
    std::pair<std::shared_ptr<KWin::GLTexture>, ColorDescription> textureForOutput(Output *output) const override;
    OutputLayer *primaryLayer(Output *output) override;
    bool present(Output *output, const std::shared_ptr<OutputFrame> &frame) override;
#endif
#ifndef ANLAND_KWIN_68
    DrmDevice *drmDevice() const override;
#endif

    AnlandBackend *backend() const { return m_backend; }

private:
    bool initializeEgl();
    bool initRenderingContext();

#ifdef ANLAND_KWIN_66
    void addOutput(BackendOutput *output);
    void removeOutput(BackendOutput *output);
#else
    void addOutput(Output *output);
    void removeOutput(Output *output);
#endif

    AnlandBackend *m_backend;
#ifndef ANLAND_KWIN_66
    std::map<Output *, std::unique_ptr<AnlandEglLayer>> m_outputs;
#endif
};

} // namespace KWin
