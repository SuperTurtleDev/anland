package com.anland.consumer;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.widget.Toast;

import java.util.List;

/** Owns external Android windows and their direct transports on the UI thread. */
final class ExtendedDisplayController implements DisplayManager.DisplayListener {
    static final String KEY_EXTENDED_MODE = "projection_extended_mode";
    static final String KEY_AUTO_EXTEND = "projection_auto_extend";
    private static final int ADD = 1;
    private static final int UPDATE = 2;
    private static final int REMOVE = 3;
    private static final int SURFACE_TIMEOUT_MS = 2000;
    private static final int CONNECT_TIMEOUT_MS = 12000;
    private static ExtendedDisplayController current;
    // Once requested, leave this display alone until reconnect or explicit re-enabling.
    private static int lastRequestedDisplay = Display.INVALID_DISPLAY;

    private final MainActivity owner;
    private final Native primary;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final DisplayManager displays;
    private final Runnable connectionTimeout = () -> fail(R.string.projection_extend_failed);
    private Display target;
    private ExternalDisplayRefreshRate refreshRate;
    private Output output;
    private long epoch;
    private boolean producerHdr10;
    private long session;
    private int nextAnnouncement;
    private boolean foreground;

    ExtendedDisplayController(MainActivity owner, Native primary) {
        this.owner = owner;
        this.primary = primary;
        displays = owner.getSystemService(DisplayManager.class);
    }

    static ExtendedDisplayController current() { return current; }

    static int claimAutomaticDisplay(Activity foreground, Display local, SharedPreferences prefs) {
        if (!foreground.hasWindowFocus() || current != null || ProjectionController.current() != null
                || SecondaryActivity.Projection.isOpening() || !prefs.getBoolean(KEY_EXTENDED_MODE, false)
                || !prefs.getBoolean(KEY_AUTO_EXTEND, false))
            return Display.INVALID_DISPLAY;
        List<Display> choices = ProjectionController.choices(foreground, local);
        if (choices.size() != 1)
            return Display.INVALID_DISPLAY;
        int id = choices.get(0).getDisplayId();
        if (id == lastRequestedDisplay)
            return Display.INVALID_DISPLAY;
        lastRequestedDisplay = id;
        return id;
    }

    static void resetAutomaticRequest() { lastRequestedDisplay = Display.INVALID_DISPLAY; }

    static void forgetDisconnectedDisplay(int id) {
        if (lastRequestedDisplay == id)
            resetAutomaticRequest();
    }

    MainActivity owner() { return owner; }
    long session() { return session; }
    Display display() { return target; }
    boolean isExtending() { return output != null && output.pipeline != null; }
    boolean canExtend() { return epoch != 0; }
    // refreshRate only exists between start() and stop(); idle callers must not NPE.
    int hardwareRefreshRate() { return refreshRate == null ? 0 : refreshRate.hardwareRate(); }

    void setPreferredRefreshRate(int rate) {
        if (refreshRate != null)
            refreshRate.setPreferredRate(rate);
    }

    void applyHdrBrightness(SharedPreferences prefs) {
        if (output != null && output.pipeline != null && output.hdr)
            MainActivity.applyHdrBrightness(output.pipeline, prefs);
    }

    boolean start(Context visibleContext, int displayId, int preferredRate) {
        if (ShareService.reserved(owner.resolveSocketPath())) {
            Toast.makeText(visibleContext, R.string.share_busy, Toast.LENGTH_SHORT).show();
            return false;
        }
        if (current != null)
            return current == this && target.getDisplayId() == displayId;
        for (Display display : ProjectionController.choices(owner, owner.getDisplay())) {
            if (display.getDisplayId() == displayId) {
                target = display;
                break;
            }
        }
        if (target == null) {
            Toast.makeText(visibleContext, R.string.projection_no_display, Toast.LENGTH_SHORT).show();
            return false;
        }
        lastRequestedDisplay = displayId;
        ProjectionController projection = ProjectionController.current();
        if (projection != null)
            projection.stop();
        refreshRate = new ExternalDisplayRefreshRate(owner, target, mode -> true, preferredRate,
                this::refreshChanged);
        current = this;
        session = SystemClock.elapsedRealtimeNanos();
        displays.registerDisplayListener(this, handler);
        try {
            ProjectionService.launch(visibleContext, session);
            owner.setExtendedDesktop(true);
        } catch (RuntimeException error) {
            android.util.Log.w("AnlandExternal", "Could not start desktop extension", error);
            fail(R.string.projection_extend_failed);
            return false;
        }
        armConnectionTimeout();
        ProjectionController.changed();
        return true;
    }

    private void armConnectionTimeout() {
        handler.removeCallbacks(connectionTimeout);
        handler.postDelayed(connectionTimeout, CONNECT_TIMEOUT_MS);
    }

    void showOutput(long requestedSession) {
        if (current == this && session == requestedSession) {
            foreground = true;
            reconcile();
        }
    }

    void transportChanged(long epoch, boolean hdr10) {
        if (epoch != 0 && epoch != primary.activeTransportEpoch())
            return;
        if (this.epoch != epoch || producerHdr10 != hdr10) {
            if (output != null) {
                output.resetTransport();
                output.hdrFailed = false;
            }
            this.epoch = epoch;
            producerHdr10 = hdr10;
        }
        reconcile();
    }

    void request(long epoch, int displayId, int serial, int announcement) {
        if (epoch != this.epoch || output == null || output.id() != displayId) {
            primary.displayResourcesUnavailable(epoch, displayId, serial);
            return;
        }
        output.handleRequest(epoch, serial, announcement);
    }

    boolean usesRelativePointer() {
        return isExtending();
    }

    void fail(int message) {
        if (current != this)
            return;
        Toast.makeText(owner.getApplicationContext(), message, Toast.LENGTH_SHORT).show();
        stop();
    }

    void stop() {
        if (current != this)
            return;
        current = null;
        if (target.isValid())
            lastRequestedDisplay = target.getDisplayId();
        else
            forgetDisconnectedDisplay(target.getDisplayId());
        foreground = false;
        handler.removeCallbacks(connectionTimeout);
        displays.unregisterDisplayListener(this);
        refreshRate.close();
        Output closing = output;
        output = null;
        if (closing != null)
            closing.close();
        refreshRate = null;
        target = null;
        ProjectionService.sessionEnded(session);
        session = 0;
        owner.setExtendedDesktop(false);
        ProjectionController.changed();
    }

    private void reconcile() {
        if (current != this || !foreground || epoch == 0)
            return;
        if (!target.isValid()) {
            fail(R.string.projection_disconnected);
        } else if (output == null) {
            output = new Output(target);
            output.show();
        } else {
            output.announce();
        }
    }

    @Override public void onDisplayAdded(int id) {}

    @Override public void onDisplayRemoved(int id) {
        if (target != null && target.getDisplayId() == id)
            fail(R.string.projection_disconnected);
        forgetDisconnectedDisplay(id);
    }

    @Override public void onDisplayChanged(int id) {
        if (target != null && refreshRate != null && target.getDisplayId() == id)
            refreshRate.displayChanged();
    }

    private void refreshChanged() {
        if (output != null)
            output.updateRefresh();
        ProjectionController.changed();
    }

    final class Output implements SecondaryDisplayHost.Listener {
        private final Display display;
        private long announcedEpoch;
        private final Runnable activityTimeout = this::fallbackToPresentation;
        private SecondaryDisplayHost host;
        private boolean tryingActivity;
        private boolean closed;
        private boolean retried;
        private boolean hdr;
        private boolean hdrFailed;
        private Surface surface;
        private int width;
        private int height;
        private float refresh;
        private int announcement;
        private Native pipeline;

        Output(Display display) {
            this.display = display;
        }

        int id() { return display.getDisplayId(); }

        Native pipeline() { return pipeline; }

        int preferredMode() { return refreshRate == null ? 0 : refreshRate.preferredMode(); }

        void show() {
            tryingActivity = true;
            host = SecondaryDisplayHost.launchActivity(owner, display, this);
            if (host == null)
                fallbackToPresentation();
            else {
                refreshRate.setWindow(host::setPreferredMode);
                handler.postDelayed(activityTimeout, SURFACE_TIMEOUT_MS);
            }
        }

        private void fallbackToPresentation() {
            if (closed)
                return;
            if (!display.isValid()) {
                // The output vanished before the Activity attached: report it now so
                // teardown is not deferred to the 12s connection timeout.
                fail(R.string.projection_disconnected);
                return;
            }
            if (!tryingActivity)
                return;
            tryingActivity = false;
            handler.removeCallbacks(activityTimeout);
            surfaceDestroyed();
            refreshRate.setWindow(null);
            if (host != null) {
                host.close();
                host = null;
            }
            host = SecondaryDisplayHost.showPresentation(owner, display, this, preferredMode());
            if (host == null)
                fail(R.string.projection_extend_failed);
            else
                refreshRate.setWindow(host::setPreferredMode);
        }

        boolean acceptsActivity() { return tryingActivity && !closed; }

        void activityLost() {
            if (tryingActivity)
                fallbackToPresentation();
        }

        @Override public void surfaceChanged(Surface surface, int width, int height) {
            if (closed || !surface.isValid() || width <= 0 || height <= 0)
                return;
            handler.removeCallbacks(activityTimeout);
            if (this.surface == surface && this.width == width && this.height == height) {
                updateRefresh();
                return;
            }
            surfaceDestroyed();
            this.surface = surface;
            this.width = width;
            this.height = height;
            retried = false;
            hdrFailed = false;
            announce();
        }

        private boolean wantsHdr() {
            return !hdrFailed && producerHdr10 && owner.isProjectionHdrEnabled()
                    && MainActivity.supportsHdr10(display);
        }

        private void announce() {
            if (closed || epoch == 0 || announcedEpoch != 0 || surface == null || !surface.isValid())
                return;
            armConnectionTimeout();
            refresh = refreshRate.actualRate();
            hdr = wantsHdr();
            announcedEpoch = epoch;
            announcement = ++nextAnnouncement & 0xffff;
            primary.displayEvent(announcedEpoch, ADD, id(), width, height, refresh, announcement, hdr);
        }

        void updateRefresh() {
            if (announcedEpoch != 0 && hdr != wantsHdr()) {
                resetTransport();
                retried = false;
                announce();
                return;
            }
            float current = refreshRate.actualRate();
            if (announcedEpoch != 0 && current > 0 && current != refresh) {
                refresh = current;
                if (pipeline != null)
                    pipeline.setRefreshRate(refresh);
                primary.displayEvent(announcedEpoch, UPDATE, id(), width, height, refresh, announcement, hdr);
            }
        }

        private void handleRequest(long epoch, int serial, int announcement) {
            if (closed || announcedEpoch == 0 || this.announcement != announcement
                    || surface == null || !surface.isValid() || pipeline != null) {
                primary.displayResourcesUnavailable(epoch, id(), serial);
                return;
            }
            Native child = new Native(false);
            child.setScreenSize(width, height);
            child.setRefreshRate(refresh);
            if (hdr)
                owner.applyHdrBrightness(child);
            if (!child.startSecondary(primary, announcedEpoch, id(), serial, surface, hdr, new Object() {
                // Called on the render thread, which destroy() must be able to join.
                @SuppressWarnings("unused")
                public void onFallback() {
                    handler.post(() -> pipelineLost(child));
                }
            })) {
                child.destroy();
                primary.displayResourcesUnavailable(epoch, id(), serial);
                if (hdr)
                    recoverTransport();
                return;
            }
            pipeline = child;
            handler.removeCallbacks(connectionTimeout);
            refreshRate.outputReady();
            ProjectionController.changed();
        }

        private void pipelineLost(Native child) {
            if (pipeline == child)
                recoverTransport();
        }

        private void recoverTransport() {
            resetTransport();
            if ((!retried || hdr) && surface != null && surface.isValid()
                    && display.isValid() && primary.activeTransportEpoch() == epoch) {
                if (hdr) {
                    Log.w("AnlandExternal", "Retrying external display " + id() + " in SDR");
                    hdrFailed = true;
                } else {
                    retried = true;
                }
                announce();
            } else if (primary.activeTransportEpoch() == epoch) {
                fail(R.string.projection_extend_failed);
            }
        }

        void resetTransport() {
            if (host != null)
                host.resetInput();
            if (announcedEpoch != 0) {
                primary.displayEvent(announcedEpoch, REMOVE, id(), 0, 0, 0, announcement, false);
                announcedEpoch = 0;
            }
            boolean hadPipeline = pipeline != null;
            if (pipeline != null) {
                Native old = pipeline;
                pipeline = null;
                old.destroy();
            }
            if (hadPipeline)
                ProjectionController.changed();
        }

        @Override public void surfaceDestroyed() {
            resetTransport();
            surface = null;
        }

        @Override public void hostLost() {
            if (!closed && !tryingActivity)
                fail(R.string.projection_extend_failed);
        }

        void close() {
            closed = true;
            handler.removeCallbacks(activityTimeout);
            surfaceDestroyed();
            if (host != null)
                host.close();
        }
    }
}
