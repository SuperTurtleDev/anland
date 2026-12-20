package com.anland.consumer;

import android.view.Surface;

/**
 * JNI transport surface for the display consumer. All native methods bind by name to
 * {@code Java_com_anland_consumer_Native_*} in {@code jni/native_consumer.c}.
 *
 * The shared library is loaded by {@link MainActivity}'s static initializer (a
 * single {@code .so} backs this class, MainActivity and CameraServices).
 *
 * Instance-based: each consumer window owns its own {@code Native} (a native
 * consumer_state handle behind {@link #handle}), so multiple independent pipelines
 * coexist in one process. Every native method takes the handle as its first
 * argument; the public wrappers below thread it in. Call {@link #destroy()} when the
 * window is torn down.
 */
public final class Native {
    private final Object lifecycleLock = new Object();
    private long handle;

    public Native() {
        this(true);
    }

    Native(boolean primary) {
        this(primary, false);
    }

    Native(boolean primary, boolean remote) {
        handle = nativeCreate(primary, remote);
    }

    synchronized int readDesktopAudio(java.nio.ByteBuffer pcm) {
        return nativeReadDesktopAudio(handle, pcm);
    }

    /** Release the native instance. Idempotent; the object is unusable afterwards. */
    public void destroy() {
        synchronized (lifecycleLock) {
            final long closingHandle;
            synchronized (this) {
                closingHandle = handle;
                handle = 0;
            }
            nativeDestroy(closingHandle);
        }
    }

    // ---- instance API (delegates to the handle-taking natives) ----

    public synchronized void configure(String socketPath, boolean useRoot, String helperPath, String bridgePath) {
        nativeConfigure(handle, socketPath, useRoot, helperPath, bridgePath, false, null, 1, null,
                        false, false);
    }

    /** Full configure, including the foreground-scheduling (top-app) helper. */
    public synchronized void configure(String socketPath, boolean useRoot, String helperPath, String bridgePath,
                          boolean topAppEnable, String topAppPath, int topAppMode,
                          String topAppStops, boolean hdrEnabled, boolean hdr10Supported) {
        nativeConfigure(handle, socketPath, useRoot, helperPath, bridgePath,
                        topAppEnable, topAppPath, topAppMode, topAppStops,
                        hdrEnabled, hdr10Supported);
    }
    // JNI callbacks can send input while stop waits for the worker threads.
    void start(Surface surface, Object clipboardTarget, Object activityTarget, int bufferTurns,
               boolean retainedSurface) {
        synchronized (lifecycleLock) {
            nativeStart(handle, surface, clipboardTarget, activityTarget, bufferTurns, retainedSurface);
        }
    }

    // The controller owns both instances and destroys this child before primary.
    boolean startSecondary(Native primary, long epoch, int id, int serial, Surface surface, boolean hdr, Object callback) {
        synchronized (lifecycleLock) {
            synchronized (primary) {
                return nativeStartSecondary(handle, primary.handle, epoch, id, serial, surface, hdr, callback);
            }
        }
    }

    synchronized void displayEvent(long epoch, int action, int id, int width, int height, float hz,
                                   int announcement, boolean hdr) {
        nativeDisplayEvent(handle, epoch, action, id, width, height, Math.round(hz * 1000), announcement, hdr);
    }

    synchronized void displayResourcesUnavailable(long epoch, int id, int serial) {
        nativeDisplayResourcesUnavailable(handle, epoch, id, serial);
    }

    public void stop() {
        synchronized (lifecycleLock) {
            nativeStop(handle);
        }
    }
    /** Zero when the producer cannot accept input. */
    synchronized long activeTransportEpoch() { return nativeActiveTransportEpoch(handle); }
    /** Mark this instance focused: its camera client receives real frames, others blank. */
    public synchronized void setFocused(boolean focused) { nativeSetFocused(handle, focused); }
    public synchronized void setCustomResolution(int width, int height) { nativeSetCustomResolution(handle, width, height); }
    public synchronized void setScreenSize(int width, int height) { nativeSetScreenSize(handle, width, height); }
    public synchronized void setHdrSdrWhiteNits(int nits) { nativeSetHdrSdrWhiteNits(handle, nits); }
    public synchronized void setHdrContentGainPercent(int percent) { nativeSetHdrContentGainPercent(handle, percent); }
    public synchronized void sendTouch(int action, float x, float y, int pointerId) { nativeSendTouch(handle, action, x, y, pointerId); }
    public synchronized void sendTouchFrame() { nativeSendTouchFrame(handle); }
    public synchronized void sendKey(int action, int keycode) { nativeSendKey(handle, action, keycode); }
    public synchronized void sendMouseMotion(float x, float y, float dx, float dy) { nativeSendMouseMotion(handle, x, y, dx, dy, false); }
    synchronized void sendRelativeMouseMotion(float dx, float dy) {
        nativeSendMouseMotion(handle, 0, 0, dx, dy, true);
    }
    public synchronized void sendMouseButton(int button, boolean pressed) { nativeSendMouseButton(handle, button, pressed); }
    public synchronized void sendMouseScroll(int axis, float value) { nativeSendMouseScroll(handle, axis, value); }
    public synchronized void sendTabletSample(int toolId, int toolType, int capabilities, int deviceId,
                                 float x, float y, float pressure, float tiltX, float tiltY,
                                 float distance, int flags, int buttons, long timeMsec) {
        nativeSendTabletSample(handle, toolId, toolType, capabilities, deviceId,
                x, y, pressure, tiltX, tiltY, distance, flags, buttons, timeMsec);
    }
    public synchronized void setRefreshRate(float hz) { nativeSetRefreshRate(handle, hz); }
    synchronized boolean sendClipboard(long epoch, byte[] data) {
        return nativeSendClipboard(handle, epoch, data);
    }
    public synchronized void sendTextInput(byte[] data) { nativeSendTextInput(handle, data); }
    public synchronized void setMicEnabled(boolean enabled) { nativeSetMicEnabled(handle, enabled); }
    public synchronized void setAudioLatency(int speakerMs, int micMs) { nativeSetAudioLatency(handle, speakerMs, micMs); }
    public synchronized void setAudioKeepalive(boolean enabled) { nativeSetAudioKeepalive(handle, enabled); }

    // ---- native handle lifecycle + handle-taking entry points ----

    private static native long nativeCreate(boolean primary, boolean remote);
    private static native int nativeReadDesktopAudio(long handle, java.nio.ByteBuffer pcm);
    private static native void nativeDestroy(long handle);
    private static native void nativeSetFocused(long handle, boolean focused);

    private static native void nativeConfigure(long handle, String socketPath, boolean useRoot,
                                               String helperPath, String bridgePath,
                                               boolean topAppEnable, String topAppPath,
                                               int topAppMode, String topAppStops,
                                               boolean hdrEnabled, boolean hdr10Supported);

    // With static natives there is no `thiz`, so native is handed the object it
    // calls back into (the Clipboard hosting nativeSetClipboardText /
    // nativeClipTransport). It is stored per-instance as the
    // global ref used by the event thread's clipboard callbacks.
    // activityTarget is the owning MainActivity; native calls its onFallback() when the
    // display lib drops the connection (see on_fallback in native_consumer.c).
    private static native void nativeStart(long handle, Surface surface, Object clipboardTarget,
                                          Object activityTarget, int bufferTurns, boolean retainedSurface);
    private static native boolean nativeStartSecondary(long handle, long primary, long epoch, int id,
                                                       int serial, Surface surface, boolean hdr, Object callback);
    private static native void nativeDisplayEvent(long handle, long epoch, int action, int id,
                                                  int width, int height, int refresh, int announcement, boolean hdr);
    private static native void nativeDisplayResourcesUnavailable(long primary, long epoch, int id, int serial);
    private static native void nativeStop(long handle);
    private static native long nativeActiveTransportEpoch(long handle);
    private static native void nativeSetCustomResolution(long handle, int width, int height);
    private static native void nativeSetScreenSize(long handle, int width, int height);
    private static native void nativeSetHdrSdrWhiteNits(long handle, int nits);
    private static native void nativeSetHdrContentGainPercent(long handle, int percent);
    private static native void nativeSendTouch(long handle, int action, float x, float y, int pointerId);
    private static native void nativeSendTouchFrame(long handle);
    private static native void nativeSendKey(long handle, int action, int keycode);
    private static native void nativeSendMouseMotion(long handle, float x, float y, float dx, float dy, boolean relative);
    private static native void nativeSendMouseButton(long handle, int button, boolean pressed);
    private static native void nativeSendMouseScroll(long handle, int axis, float value);
    private static native void nativeSendTabletSample(long handle, int toolId, int toolType,
                                                       int capabilities, int deviceId,
                                                       float x, float y, float pressure,
                                                       float tiltX, float tiltY, float distance,
                                                       int flags, int buttons, long timeMsec);
    private static native void nativeSetRefreshRate(long handle, float hz);
    private static native boolean nativeSendClipboard(long handle, long epoch, byte[] data);
    private static native void nativeSendTextInput(long handle, byte[] data);
    private static native void nativeSetMicEnabled(long handle, boolean enabled);
    private static native void nativeSetAudioLatency(long handle, int speakerMs, int micMs);
    private static native void nativeSetAudioKeepalive(long handle, boolean enabled);
}
