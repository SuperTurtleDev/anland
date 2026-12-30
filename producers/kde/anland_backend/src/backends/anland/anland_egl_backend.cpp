/*
    KWin - the KDE window manager
    This file is part of the KDE project.

    SPDX-License-Identifier: GPL-2.0-or-later
*/
#include "anland_egl_backend.h"
#include "anland_backend.h"
#include "anland_logging.h"
#include "anland_output.h"
#include "anland_format.h"
#include "anland_damage.h"

// kwin
#include "core/graphicsbuffer.h" // DmaBufAttributes
#include "core/output.h" // OutputTransform
#include "core/renderloop.h"
#include "opengl/eglcontext.h"
#include "opengl/egldisplay.h"
#include "opengl/eglnativefence.h"
#include "opengl/glutils.h"
#ifndef ANLAND_KWIN_66
#include "platformsupport/scenes/opengl/basiceglsurfacetexture_wayland.h"
#endif
#include "utils/filedescriptor.h"

#include <drm_fourcc.h>
#include <unistd.h>

#ifndef EGL_PLATFORM_SURFACELESS_MESA
#define EGL_PLATFORM_SURFACELESS_MESA 0x31DD
#endif

namespace KWin
{
#ifdef ANLAND_KWIN_66
#define ANLAND_FULL_REPAINT Region::infinite()
#else
#define ANLAND_FULL_REPAINT infiniteRegion()
// Leave time for recovery before the primary consumer's five-second timeout.
static constexpr std::array s_frameRetryDelaysMs{0, 50, 200, 500};
#endif

AnlandEglLayer::AnlandEglLayer(AnlandOutput *output, AnlandEglBackend *backend)
#ifdef ANLAND_KWIN_66
    : OutputLayer(output, OutputLayerType::Primary)
#else
    : OutputLayer(output)
#endif
    , m_backend(backend)
    , m_output(output)
    , m_device(backend->backend()->device(output))
{
    connect(m_output, &AnlandOutput::hdrContentGainChanged, this, &AnlandEglLayer::onOutputColorDescriptionChanged);
    // React to runtime orientation changes through the output's transformChanged
    // signal instead of polling the transform in the per-frame render path.
#ifdef ANLAND_KWIN_66
    connect(m_output, &BackendOutput::transformChanged, this, &AnlandEglLayer::onOutputTransformChanged);
    connect(m_output, &BackendOutput::colorDescriptionChanged, this, &AnlandEglLayer::onOutputColorDescriptionChanged);
#else
    connect(m_output, &Output::transformChanged, this, &AnlandEglLayer::onOutputTransformChanged);
    connect(m_output, &Output::colorDescriptionChanged, this, &AnlandEglLayer::onOutputColorDescriptionChanged);
    m_frameRetryTimer.setSingleShot(true);
    connect(&m_frameRetryTimer, &QTimer::timeout, this, [this]() {
        if (targetBufferIndex() != m_currentIndex) {
            return;
        }
        if (m_frameRetries == s_frameRetryDelaysMs.size()) {
            // Retire the session outside the paint stack: this can release our FBOs.
            qCWarning(KWIN_ANLAND) << "frame retries exhausted on" << m_output->name();
            m_backend->backend()->dropOutputSession(m_output);
            return;
        }
        ++m_frameRetries;
        addRepaint(ANLAND_FULL_REPAINT);
    });
#endif
}

AnlandEglLayer::~AnlandEglLayer()
{
    // Avoid leaving a dangling pointer in the output when we're destroyed without a
    // removeOutput() call (e.g. ~AnlandEglBackend clearing m_outputs).
#ifndef ANLAND_KWIN_66
    if (m_output && m_output->eglLayer() == this) {
        m_output->setEglLayer(nullptr);
    }
#endif
    // A fence created for a frame that was never committed is ours to close.
    setPendingFence(-1);
    releaseBuffers();
}

void AnlandEglLayer::releaseBuffers()
{
#ifndef ANLAND_KWIN_66
    m_framePrepared = false;
    m_retryOnTargetReady = false;
    resetFrameRetries();
    setPendingFence(-1);
#endif
    // Destroying the GL textures/framebuffers needs the context current. Callers
    // (backend state machine on fallback, ~AnlandEglLayer) may run outside a frame.
#ifdef ANLAND_KWIN_66
    m_backend->openglContext()->makeCurrent();
#else
    m_backend->makeCurrent();
#endif

    for (int i = 0; i < ANLAND_DEVICE_MAX_BUFS; i++) {
        m_fbos[i].reset();
        m_textures[i].reset();
        #ifdef ANLAND_KWIN_66
        m_accumDamage[i] = Region();
#else
        m_accumDamage[i] = QRegion();
#endif
    }
    m_hdrEncoder.reset();
    m_hdrFbo.reset();
    m_hdrTexture.reset();
    m_hdrSceneNeedsFullRepaint = false;
    if (m_hdrTextureId) {
        glDeleteTextures(1, &m_hdrTextureId);
        m_hdrTextureId = 0;
    }
    m_bufCount = 0;
}

bool AnlandEglLayer::createHdrRenderTarget(const QSize &size, const OutputTransform &transform)
{
    // GLTexture::allocate() on the GLES paths of supported KWin versions can
    // allocate RGBA8 even when asked for RGBA16F. Allocate explicit sized storage
    // and verify the actual attachment, rather than trusting texture metadata.
    GLint previousTexture = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &previousTexture);
    glGenTextures(1, &m_hdrTextureId);
    glBindTexture(GL_TEXTURE_2D, m_hdrTextureId);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, size.width(), size.height(), 0, GL_RGBA, GL_HALF_FLOAT, nullptr);
    const GLenum error = glGetError();
    glBindTexture(GL_TEXTURE_2D, previousTexture);
    if (!m_hdrTextureId || error != GL_NO_ERROR) {
        qCWarning(KWIN_ANLAND) << "HDR rejected: cannot allocate a real RGBA16F scene texture, GL error" << error;
        return false;
    }
    m_hdrTexture = GLTexture::createNonOwningWrapper(m_hdrTextureId, GL_RGBA16F, size);
    m_hdrTexture->setContentTransform(transform);
    m_hdrTexture->setFilter(GL_NEAREST);
    m_hdrTexture->setWrapMode(GL_CLAMP_TO_EDGE);
    m_hdrFbo = std::make_unique<GLFramebuffer>(m_hdrTexture.get());
    if (!m_hdrFbo->valid() || !anlandFramebufferHasColorPrecision(m_hdrFbo.get(), 16, true)) {
        qCWarning(KWIN_ANLAND) << "HDR rejected: RGBA16F scene framebuffer is unavailable";
        return false;
    }
    m_hdrEncoder = std::make_unique<AnlandHdrEncoder>();
    if (!m_hdrEncoder->init()) {
        qCWarning(KWIN_ANLAND) << "HDR rejected: final PQ color conversion shader is unavailable";
        return false;
    }
    m_hdrSceneNeedsFullRepaint = true;
    return true;
}

bool AnlandEglLayer::importBuffers(int count)
{
    if (!m_device || count <= 0 || count > ANLAND_DEVICE_MAX_BUFS) {
        qCWarning(KWIN_ANLAND) << "cannot import anland buffers without a valid device"
                                << "count" << count;
        releaseBuffers();
        return false;
    }

#ifdef ANLAND_KWIN_66
    m_backend->openglContext()->makeCurrent();
#else
    m_backend->makeCurrent();
#endif

    releaseBuffers();

    bool consumerHdr = false;
    for (int i = 0; i < count; i++) {
        anland_device_fb_t fb;
        if (anland_device_get_fb(m_device, i, &fb) < 0) {
            qCWarning(KWIN_ANLAND) << "failed to get dmabuf info for buffer" << i;
            releaseBuffers();
            return false;
        }
        const auto mode = anlandConsumerHdrMode(fb.format, m_output->hdrAllowed());
        if (!mode) {
            qCWarning(KWIN_ANLAND) << "consumer output rejected: unsupported HAL pixel format" << fb.format
                                   << (fb.format == 43 ? "(HDR is disabled on this output; only SDR consumer buffers are accepted)"
                                                       : "(supported consumer formats: RGBA8888, RGBX8888, BGRA8888, RGBA_1010102)");
            close(fb.fd);
            releaseBuffers();
            return false;
        }
        if (i == 0) {
            consumerHdr = *mode;
        } else if (*mode != consumerHdr) {
            qCWarning(KWIN_ANLAND) << "consumer output rejected: mixed SDR and HDR buffer formats";
            close(fb.fd);
            releaseBuffers();
            return false;
        }

        /* The per-buffer width/height come from the consumer's native resolution
         * (fb, filled by collect_dmabufs). If it differs from the current
         * OutputMode, resize the output to match. All buffers in a set share the
         * same size, so we only need to check the first buffer. */
        if (i == 0) {
            const QSize bufSize(fb.width, fb.height);
            if (bufSize != m_output->modeSize() && bufSize.isValid()) {
                qCInfo(KWIN_ANLAND) << "dmabuf size changed, resizing output to" << bufSize;
                m_output->resize(bufSize);
            }
        }
        const QSize actual(fb.width, fb.height);
        if (!actual.isValid() || actual != m_output->modeSize()) {
            qCWarning(KWIN_ANLAND) << "dmabuf size disagrees with output mode" << i
                                   << actual << m_output->modeSize();
            close(fb.fd);
            releaseBuffers();
            return false;
        }
        DmaBufAttributes attrs;
        attrs.planeCount = 1;
        attrs.width = actual.width();
        attrs.height = actual.height();
        attrs.format = anlandProtocolFormatToDrm(fb.format);
        attrs.modifier = fb.modifier;
        // anland_device_get_fb() returns a caller-owned dup of the dmabuf fd;
        // DmaBufAttributes (and the EGLImage we hand the fd to) takes it over.
        attrs.fd[0] = FileDescriptor(fb.fd);
        attrs.offset[0] = static_cast<int>(fb.offset);
        attrs.pitch[0] = static_cast<int>(fb.stride);

        // EglBackend::importDmaBufAsTexture() builds the EGLImage and wraps it in
        // a GLTexture in one step (the 5.27-era manual EGLImageKHR +
        // EGLImageTexture(...) dance is gone in 6.x).
#ifdef ANLAND_KWIN_68
        std::shared_ptr<GLTexture> texture = m_backend->openglContext()->importDmaBufAsTexture(attrs);
#else
        std::shared_ptr<GLTexture> texture = m_backend->importDmaBufAsTexture(attrs);
#endif
        if (!texture) {
            qCWarning(KWIN_ANLAND) << "failed to import dmabuf" << i << "as texture";
            releaseBuffers();
            return false;
        }

        auto fbo = std::make_unique<GLFramebuffer>(texture.get());
        if (!fbo->valid()) {
            qCWarning(KWIN_ANLAND) << "framebuffer for dmabuf" << i << "is not complete";
            releaseBuffers();
            return false;
        }
        if (consumerHdr && !anlandFramebufferHasColorPrecision(fbo.get(), 10, false)) {
            qCWarning(KWIN_ANLAND) << "HDR rejected: imported consumer framebuffer is not at least 10bit RGB";
            releaseBuffers();
            return false;
        }

        qCDebug(KWIN_ANLAND) << "imported buffer" << i << "fd" << fb.fd << actual
                             << "fmt" << Qt::hex << attrs.format << "mod" << attrs.modifier;

        m_textures[i] = std::move(texture);
        m_fbos[i] = std::move(fbo);
        // Freshly imported dmabuf has undefined contents: owe it a full repaint.
        m_accumDamage[i] = ANLAND_FULL_REPAINT;
    }

    // Resizing the output above can synchronously change its configured
    // transform. Read it after import and apply the same final transform to all
    // buffers and the scene. FlipY accounts for the top-down Android consumer.
    const OutputTransform contentTransform = m_output->transform().combine(OutputTransform::FlipY);
    for (int i = 0; i < count; i++) {
        m_textures[i]->setContentTransform(contentTransform);
    }
    if (consumerHdr && !createHdrRenderTarget(m_output->modeSize(), contentTransform)) {
        releaseBuffers();
        return false;
    }
    // Only publish the new color mode after the complete buffer set and its
    // render resources are usable. A failed reconnect keeps the last valid
    // output state while rendering remains inhibited.
    m_output->setConsumerHdrMode(consumerHdr, anland_device_hdr_sdr_white_nits(m_device),
        anland_device_hdr_content_gain_percent(m_device));
    // Color/capability notifications can synchronously reapply output layout.
    // Keep the imported slots in sync even though m_bufCount is still zero and
    // transformChanged() could not visit them during that notification.
    const OutputTransform finalTransform = m_output->transform().combine(OutputTransform::FlipY);
    for (int i = 0; i < count; i++) {
        m_textures[i]->setContentTransform(finalTransform);
    }
    if (m_hdrTexture) {
        m_hdrTexture->setContentTransform(finalTransform);
    }
    m_bufCount = count;
#ifdef ANLAND_KWIN_66
    addDeviceRepaint(ANLAND_FULL_REPAINT);
#else
    addRepaint(ANLAND_FULL_REPAINT);
#endif
    return true;
}

void AnlandEglLayer::onOutputTransformChanged()
{
    const OutputTransform contentTransform = m_output->transform().combine(OutputTransform::FlipY);
    for (int i = 0; i < m_bufCount; i++) {
        m_textures[i]->setContentTransform(contentTransform);
        m_accumDamage[i] = ANLAND_FULL_REPAINT;
    }
    if (m_hdrTexture) {
        m_hdrTexture->setContentTransform(contentTransform);
        m_hdrSceneNeedsFullRepaint = true;
    }
#ifdef ANLAND_KWIN_66
    addDeviceRepaint(ANLAND_FULL_REPAINT);
#else
    addRepaint(ANLAND_FULL_REPAINT);
#endif
}

void AnlandEglLayer::onOutputColorDescriptionChanged()
{
    // SDR reference-white changes alter the scene's content mapping even though
    // its fixed gamma22/1000-nit encoding and the final absolute PQ LUT do not
    // change. Repaint the whole FP16 scene and re-encode every rotating slot.
    for (int i = 0; i < m_bufCount; ++i) {
        m_accumDamage[i] = ANLAND_FULL_REPAINT;
    }
    if (m_hdrTexture) {
        m_hdrSceneNeedsFullRepaint = true;
    }
#ifdef ANLAND_KWIN_66
    addDeviceRepaint(ANLAND_FULL_REPAINT);
#else
    addRepaint(ANLAND_FULL_REPAINT);
#endif
}

#ifdef ANLAND_KWIN_68
std::optional<OutputLayerBeginFrameInfo> AnlandEglLayer::beginFrame(OutputFrame *)
#else
std::optional<OutputLayerBeginFrameInfo> AnlandEglLayer::doBeginFrame()
#endif
{
#ifndef ANLAND_KWIN_66
    m_framePrepared = false;
    setPendingFence(-1);
    m_backend->makeCurrent();
#else
    m_backend->openglContext()->makeCurrent();
#endif

    // Buffer import/release is driven by the backend state machine (importBuffers()
    // on reconnect, releaseBuffers() on fallback), not here. With nothing imported
    // there is no dmabuf to render into.
    if (!m_device || m_bufCount == 0) {
        return std::nullopt;
    }

    // The shared presentation layer owns buffer selection: it validated the slot
    // and stamped it with the session it belongs to. Using it here AND in the
    // backend's commit keeps "what we rendered into" and "what we submitted" the
    // same buffer; reading the transport selection here instead would allow the
    // two to disagree after a rotation.
    const int index = targetBufferIndex();
    if (index < 0) {
#ifndef ANLAND_KWIN_66
        // KWin already consumed the scene's damage before calling beginFrame.
        // Wait for a writable target rather than spinning or losing this paint.
        m_retryOnTargetReady = true;
#endif
        // No usable target for this session yet: starting a frame would render
        // into a buffer the consumer did not ask for.
        return std::nullopt;
    }
    m_currentIndex = index;
#ifndef ANLAND_KWIN_66
    if (m_retryOnTargetReady) {
        // Real damage can wake us before the target-ready event. The missed
        // scene damage is unknown and can affect every slot and the HDR scene.
        for (int i = 0; i < m_bufCount; ++i) {
            m_accumDamage[i] = ANLAND_FULL_REPAINT;
        }
        m_hdrSceneNeedsFullRepaint = true;
    }
#endif

    auto repaint = m_accumDamage[m_currentIndex];
    if (m_hdrFbo) {
        // Reusing a consumer slot does not age the single persistent scene.
        // Old slot damage belongs to the final encode, not scene rendering.
        repaint = m_hdrSceneNeedsFullRepaint ? ANLAND_FULL_REPAINT : decltype(repaint)();
    }
    return OutputLayerBeginFrameInfo{
        .renderTarget = RenderTarget(m_hdrFbo ? m_hdrFbo.get() : m_fbos[m_currentIndex].get(), m_output->renderColorDescription()),
        .repaint = repaint,
    };
}

int AnlandEglLayer::targetBufferIndex() const
{
    if (!m_backend || m_bufCount == 0) {
        return -1;
    }

    const int index = m_backend->backend()->targetBufferIndex(m_output);
    return index >= 0 && index < m_bufCount ? index : -1;
}

void AnlandEglLayer::scheduleBufferCatchUp(int index)
{
#ifdef ANLAND_KWIN_66
    if (index >= 0 && index < m_bufCount && !m_accumDamage[index].isEmpty()) {
        // Only this slot's old content needs painting. Do not add new damage
        // to the other rotation buffers when asking the compositor to run.
        scheduleRepaint(nullptr);
    }
#else
    if (index < 0 || index != targetBufferIndex()) {
        return;
    }
    resetFrameRetries();
    if (m_retryOnTargetReady) {
        addRepaint(ANLAND_FULL_REPAINT);
    } else {
        // Legacy consumers wait for a render-done message for each selected
        // buffer, even on an idle desktop. Request an actual paint so present()
        // can hand back a freshly prepared, fenced buffer. doBeginFrame()
        // already supplies the selected slot's repair region (HDR encodes its
        // debt separately). Adding that debt here as scene damage would spread
        // old damage back to every other slot. A small local region starts
        // the paint pass without manufacturing full-output damage; use 4x4
        // logical pixels so fractional scaling does not round a pixel away.
        // KWin clips this region to the output-local render layer.
        addRepaint(QRect(0, 0, 4, 4));
    }
#endif
}

bool AnlandEglLayer::encodeHdrFrame(const QRegion &deviceDamage)
{
    if (!m_hdrFbo || m_currentIndex < 0 || m_currentIndex >= m_bufCount) {
        return false;
    }
    const bool encoded = m_hdrEncoder->encode(m_hdrTexture.get(), m_fbos[m_currentIndex].get(),
                                             anlandHdrBufferDamage(deviceDamage, m_hdrFbo->size(), m_hdrTexture->contentTransform()));
    if (!encoded) {
        qCWarning(KWIN_ANLAND) << "HDR frame rejected: final BT.2020/PQ encoding failed";
    }
    return encoded;
}

#ifdef ANLAND_KWIN_68
bool AnlandEglLayer::endFrame(const Region &renderedDeviceRegion, const Region &damagedDeviceRegion, OutputFrame *frame)
#elif defined(ANLAND_KWIN_66)
bool AnlandEglLayer::doEndFrame(const Region &renderedDeviceRegion, const Region &damagedDeviceRegion, OutputFrame *frame)
#else
bool AnlandEglLayer::doEndFrame(const QRegion &renderedDeviceRegion, const QRegion &damagedDeviceRegion, OutputFrame *frame)
#endif
{
#ifndef ANLAND_KWIN_66
    bool wrotePixels = !renderedDeviceRegion.isEmpty();
#endif
    // Keep every consumer slot's debt, including slots not selected for several
    // frames. HDR scene damage and this slot history have different lifetimes.
    for (int i = 0; i < m_bufCount; i++) {
        m_accumDamage[i] = m_accumDamage[i] + damagedDeviceRegion;
    }
    if (m_output->hdrEnabled()) {
        // Include repairs requested for the scene itself (first use/rotation),
        // as well as everything this consumer slot missed while not selected.
        const QRegion encodeDamage = anlandDeviceDamage(m_accumDamage[m_currentIndex] + renderedDeviceRegion);
        m_hdrSceneNeedsFullRepaint = false;
        if (!encodeHdrFrame(encodeDamage)) {
#ifndef ANLAND_KWIN_66
            frameSubmissionResult(false);
#endif
            return false;
        }
#ifndef ANLAND_KWIN_66
        // The encoder clips to this device rect before rotating/flipping into
        // the slot. An empty clip succeeds but writes no consumer pixels.
        const QSize deviceSize = m_hdrTexture->contentTransform().map(m_hdrFbo->size());
        wrotePixels = encodeDamage.intersects(QRect(QPoint(), deviceSize));
#endif
    }
#ifndef ANLAND_KWIN_66
    if (!wrotePixels) {
        // No consumer pixels were updated. Preserve the slot's damage debt
        // and do not create a fence for a frame that must not be submitted.
        frameSubmissionResult(false);
        return true;
    }
#endif
    glFlush(); // flush pending rendering commands into the dmabuf.
    // Clear debt only after rendering/encoding this slot succeeded.
    if (m_currentIndex < m_bufCount) {
        #ifdef ANLAND_KWIN_66
        m_accumDamage[m_currentIndex] = Region();
#else
        m_accumDamage[m_currentIndex] = QRegion();
#endif
    }

    // Wait until the consumer publishes its next target before scheduling a
    // catch-up repaint. The current slot may be selected again, so scheduling
    // here could repaint it forever while a different slot still owes damage.
    // A target change is handled in dispatchSceneEvents().

    // Instead of CPU-blocking on glFinish, create a fence for the just-submitted
    // GPU work and hand it to the consumer. The consumer passes it to
    // ANativeWindow_queueBuffer, so SurfaceFlinger waits on it GPU-side before
    // scanout.
    //
    // The fence is stashed on the layer rather than pushed to the device: it now
    // travels as the frame's commit acquire fence, which the backend submits when
    // it presents (see AnlandBackend::presentFrame).
    EGLNativeFence fence{m_backend->eglDisplayObject()};
    // Native fence support or export can fail on this EGL stack. If no sync fd
    // was produced, finish GPU work before making the dmabuf visible to the
    // consumer instead of submitting an unsynchronized frame.
    if (!fence.isValid()) {
        glFinish();
    }
    setPendingFence(fence.takeFileDescriptor().take());
#ifndef ANLAND_KWIN_66
    m_framePrepared = true;
#endif
    return true;
}

#ifndef ANLAND_KWIN_66
bool AnlandEglLayer::takePreparedFrame()
{
    const bool prepared = m_framePrepared;
    m_framePrepared = false;
    return prepared;
}

void AnlandEglLayer::resetFrameRetries()
{
    m_frameRetryTimer.stop();
    m_frameRetries = 0;
}

void AnlandEglLayer::frameSubmissionResult(bool accepted)
{
    if (accepted || !m_bufCount) {
        resetFrameRetries();
        m_retryOnTargetReady = false;
        return;
    }

    // The consumer waits for render-done before publishing another target.
    // Allow real damage to recover sooner without postponing a pending retry.
    m_retryOnTargetReady = true;
    if (!m_frameRetryTimer.isActive() && targetBufferIndex() == m_currentIndex) {
        const int delay = m_frameRetries < s_frameRetryDelaysMs.size() ? s_frameRetryDelaysMs[m_frameRetries] : 0;
        m_frameRetryTimer.start(delay);
    }
}
#endif

void AnlandEglLayer::setPendingFence(int fd)
{
    // Closing the predecessor mirrors set_render_fence()'s ownership rule: a fence
    // that was never consumed by a commit must not leak.
    if (m_pendingFence >= 0) {
        close(m_pendingFence);
    }
    m_pendingFence = fd;
}

int AnlandEglLayer::takePendingFence()
{
    const int fd = m_pendingFence;
    m_pendingFence = -1;
    return fd;
}

#ifndef ANLAND_KWIN_68
DrmDevice *AnlandEglLayer::scanoutDevice() const
{
    return m_backend->drmDevice();
}
#endif

#ifdef ANLAND_KWIN_67
FormatModifierMap AnlandEglLayer::supportedDrmFormats() const
#else
QHash<uint32_t, QList<uint64_t>> AnlandEglLayer::supportedDrmFormats() const
#endif
{
    return {};
}

std::shared_ptr<GLTexture> AnlandEglLayer::texture() const
{
    return m_textures[m_currentIndex];
}

#ifdef ANLAND_KWIN_68
AnlandEglBackend::AnlandEglBackend(AnlandBackend *b, RenderDevice *device)
    : EglBackend(device)
#else
AnlandEglBackend::AnlandEglBackend(AnlandBackend *b)
#ifdef ANLAND_KWIN_66
    : EglBackend()
#else
    : AbstractEglBackend()
#endif
#endif
    , m_backend(b)
{
}

AnlandEglBackend::~AnlandEglBackend()
{
#ifdef ANLAND_KWIN_66
    // Outputs own their layers in 6.6. Destroy them while our GL context
    // remains valid, before cleanup() and before this backend is destroyed.
    for (BackendOutput *output : m_backend->outputs()) {
        static_cast<AnlandOutput *>(output)->setEglLayer(nullptr);
    }
#else
    m_outputs.clear();
#endif
    cleanup();
}

#ifndef ANLAND_KWIN_68
DrmDevice *AnlandEglBackend::drmDevice() const
{
    return m_backend->drmDevice();
}
#endif

bool AnlandEglBackend::initializeEgl()
{
#ifdef ANLAND_KWIN_68
    return initClientExtensions();
#elif defined(ANLAND_KWIN_67)
    if (!initClientExtensions() || !m_backend->renderDevice()) {
        return false;
    }
    setRenderDevice(m_backend->renderDevice());
    return true;
#else
    initClientExtensions();
    if (!m_backend->sceneEglDisplayObject()) {
        if (!hasClientExtension(QByteArrayLiteral("EGL_MESA_platform_surfaceless"))) {
            qCWarning(KWIN_ANLAND) << "Extension EGL_MESA_platform_surfaceless not available";
            return false;
        }
        m_backend->setEglDisplay(EglDisplay::create(eglGetPlatformDisplayEXT(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, nullptr)));
    }

    auto display = m_backend->sceneEglDisplayObject();
    if (!display) {
        return false;
    }
    setEglDisplay(display);
    return true;
#endif
}

#ifdef ANLAND_KWIN_67
bool AnlandEglBackend::init()
#else
void AnlandEglBackend::init()
#endif
{
    if (!initializeEgl()) {
#ifdef ANLAND_KWIN_67
        qCWarning(KWIN_ANLAND) << "Could not initialize egl";
        return false;
#else
        setFailed("Could not initialize egl");
        return;
#endif
    }
    if (!initRenderingContext()) {
#ifdef ANLAND_KWIN_67
        qCWarning(KWIN_ANLAND) << "Could not initialize rendering context";
        return false;
#else
        setFailed("Could not initialize rendering context");
        return;
#endif
    }

    if (checkGLError("Init")) {
#ifdef ANLAND_KWIN_67
        qCWarning(KWIN_ANLAND) << "Error during init of AnlandEglBackend";
        return false;
#else
        setFailed("Error during init of AnlandEglBackend");
        return;
#endif
    }

#ifndef ANLAND_KWIN_66
    setSupportsBufferAge(false);
#endif
    initWayland();

    const auto outputs = m_backend->outputs();
    for (auto *output : outputs) {
        addOutput(output);
    }

    connect(m_backend, &AnlandBackend::outputAdded, this, &AnlandEglBackend::addOutput);
#ifndef ANLAND_KWIN_66
    connect(m_backend, &AnlandBackend::outputRemoved, this, &AnlandEglBackend::removeOutput);
#endif
#ifdef ANLAND_KWIN_67
    return true;
#endif
}

bool AnlandEglBackend::initRenderingContext()
{
#ifdef ANLAND_KWIN_67
    return createContext() && openglContext()->makeCurrent();
#elif defined(ANLAND_KWIN_66)
    return createContext(EGL_NO_CONFIG_KHR) && openglContext()->makeCurrent();
#else
    return createContext(EGL_NO_CONFIG_KHR) && makeCurrent();
#endif
}

#ifdef ANLAND_KWIN_66
void AnlandEglBackend::addOutput(BackendOutput *output)
#else
void AnlandEglBackend::addOutput(Output *output)
#endif
{
#ifdef ANLAND_KWIN_66
    openglContext()->makeCurrent();
#else
    makeCurrent();
#endif
    auto *anlandOutput = static_cast<AnlandOutput *>(output);
    auto layer = std::make_unique<AnlandEglLayer>(anlandOutput, this);
    // Let AnlandBackend reach this layer through its output (output->eglLayer()).
#ifdef ANLAND_KWIN_66
    anlandOutput->setEglLayer(std::move(layer));
#else
    anlandOutput->setEglLayer(layer.get());
    m_outputs[output] = std::move(layer);
#endif
    if (m_backend->consumerReadyForImport(anlandOutput)) {
        if (!anlandOutput->eglLayer()->importBuffers(anland_device_fb_count(m_backend->device(anlandOutput)))) {
            m_backend->dropOutputSession(anlandOutput);
        }
    }
}

#ifndef ANLAND_KWIN_66
void AnlandEglBackend::removeOutput(Output *output)
{
    makeCurrent();
    static_cast<AnlandOutput *>(output)->setEglLayer(nullptr);
    m_outputs.erase(output);
}
#endif

#ifndef ANLAND_KWIN_66
std::unique_ptr<SurfaceTexture> AnlandEglBackend::createSurfaceTextureWayland(SurfacePixmap *pixmap)
{
    return std::make_unique<BasicEGLSurfaceTextureWayland>(this, pixmap);
}

OutputLayer *AnlandEglBackend::primaryLayer(Output *output)
{
    auto it = m_outputs.find(output);
    if (it == m_outputs.end()) {
        return nullptr;
    }
    return it->second.get();
}

bool AnlandEglBackend::present(Output *output, const std::shared_ptr<OutputFrame> &frame)
{
    static_cast<AnlandOutput *>(output)->present(frame);
    return true;
}

std::pair<std::shared_ptr<KWin::GLTexture>, ColorDescription> AnlandEglBackend::textureForOutput(Output *output) const
{
    auto it = m_outputs.find(output);
    if (it == m_outputs.end()) {
        return {nullptr, ColorDescription::sRGB};
    }
    return {it->second->texture(), static_cast<AnlandOutput *>(output)->wireColorDescription()};
}

#endif
#ifdef ANLAND_KWIN_66
QList<OutputLayer *> AnlandEglBackend::compatibleOutputLayers(BackendOutput *output)
{
    auto *layer = static_cast<AnlandOutput *>(output)->eglLayer();
    return layer ? QList<OutputLayer *>{layer} : QList<OutputLayer *>{};
}
#endif
} // namespace KWin

#include "moc_anland_egl_backend.cpp"
