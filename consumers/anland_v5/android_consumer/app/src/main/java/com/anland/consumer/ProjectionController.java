package com.anland.consumer;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Owns the output switch and the foreground-service lifetime on the main thread. */
final class ProjectionController implements DisplayManager.DisplayListener,
        ExternalDisplayPresentation.Listener {
    static final String EXTRA_SHOW_SETTINGS = "show_projection_settings";
    private static final String TAG = "AnlandProjection";
    private static final long SURFACE_TIMEOUT_MS = 5000;
    private enum State { IDLE, STARTING, ACTIVE, STOPPING }

    // One external session at a time. Each Activity still owns its own local desktop.
    private static ProjectionController current;
    private static final Set<Runnable> observers = new LinkedHashSet<>();

    private final MainActivity owner;
    private final Native transport;
    private final DisplayManager displays;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final RelativePointerMotion mouse = new RelativePointerMotion(this::movePointer);
    private final Runnable surfaceTimeout = () -> fail(R.string.projection_failed);
    private final ProjectionBackdropView backdrop;
    private AlertDialog controllerDialog;
    private boolean dimLocked;
    private State state = State.IDLE;
    private Display display;
    private ExternalDisplayPresentation presentation;
    private HudDisplayRotation rotation;
    private Surface outputSurface;
    private int surfaceWidth;
    private int surfaceHeight;
    private int softwareTurns;
    private int previousSoftwareTurns;
    private boolean softwareRotationUsed;
    private boolean softwareRotationPending;
    private ExternalDisplayRefreshRate refreshRate;
    private long session;
    private int width;
    private int height;
    private float x;
    private float y;
    private boolean closed;

    ProjectionController(MainActivity owner, Native transport) {
        this.owner = owner;
        this.transport = transport;
        displays = owner.getSystemService(DisplayManager.class);
        displays.registerDisplayListener(this, handler);

        backdrop = new ProjectionBackdropView(owner, false);
        backdrop.setVisibility(View.GONE);
    }

    ProjectionBackdropView backdrop() { return backdrop; }
    boolean hasController() { return isRequested() && width > 0; }
    boolean isDimLocked() { return dimLocked; }
    boolean isProjecting() { return state == State.ACTIVE; }
    boolean isRequested() { return state == State.STARTING || isProjecting(); }
    boolean isAvailable() { return !closed && !owner.isFinishing(); }
    Display outputDisplay() { return isProjecting() ? display : owner.getDisplay(); }
    MainActivity owner() { return owner; }
    Display projectionDisplay() { return display; }
    boolean canUseProjectionMode(Display.Mode mode) { return owner.canUseProjectionMode(mode); }
    // The refresh-rate helper only lives while a session does; callers reach these
    // from UI code that can still run one frame after stop().
    int hardwareRefreshRate() { return refreshRate == null ? 0 : refreshRate.hardwareRate(); }
    float outputRefreshRate() { return refreshRate == null ? 0f : refreshRate.actualRate(); }
    long session() { return session; }
    String displayName() { return display == null ? "" : display.getName(); }
    static ProjectionController current() { return current; }

    static Intent settingsIntent(MainActivity owner) {
        return new Intent(owner, SettingsActivity.class);
    }

    Intent projectionSettingsIntent() {
        return settingsIntent(owner).putExtra(EXTRA_SHOW_SETTINGS, true)
                .setIdentifier(Long.toString(session));
    }

    static void observe(Runnable observer) { observers.add(observer); }
    static void unobserve(Runnable observer) { observers.remove(observer); }
    static void changed() {
        for (Runnable observer : new ArrayList<>(observers))
            observer.run();
    }

    static List<Display> choices(Context context, Display local) {
        List<Display> choices = new ArrayList<>();
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        for (Display candidate : manager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (candidate.isValid() && candidate.getDisplayId() != Display.DEFAULT_DISPLAY
                    && (local == null || candidate.getDisplayId() != local.getDisplayId()))
                choices.add(candidate);
        }
        return choices;
    }

    void start(Context visibleContext, int displayId, int refreshRate) {
        if (ShareService.reserved(owner.resolveSocketPath())) {
            toast(R.string.share_busy);
            return;
        }
        if (!isAvailable() || state != State.IDLE)
            return;
        if (current != null) {
            toast(R.string.projection_in_use);
            return;
        }
        for (Display candidate : choices(owner, owner.getDisplay())) {
            if (candidate.getDisplayId() == displayId) {
                display = candidate;
                break;
            }
        }
        if (display == null) {
            toast(R.string.projection_no_display);
            return;
        }
        if (!owner.canProjectTo(display)) {
            display = null;
            toast(R.string.projection_hdr_unsupported);
            return;
        }
        ExtendedDisplayController extended = ExtendedDisplayController.current();
        if (extended != null)
            extended.stop();

        this.refreshRate = new ExternalDisplayRefreshRate(owner, display, this::canUseProjectionMode,
                refreshRate, this::refreshChanged);
        width = 0;
        state = State.STARTING;
        session = SystemClock.elapsedRealtimeNanos();
        current = this;
        changed();
        handler.postDelayed(surfaceTimeout, SURFACE_TIMEOUT_MS);
        try {
            ProjectionService.launch(visibleContext, session);
        } catch (IllegalStateException | SecurityException error) {
            Log.w(TAG, "Could not start projection service", error);
            fail(R.string.projection_failed);
        }
    }

    void showOutput(long requestedSession) {
        if (state != State.STARTING || presentation != null || session != requestedSession)
            return;
        if (!display.isValid()) {
            fail(R.string.projection_disconnected);
            return;
        }
        try {
            presentation = new ExternalDisplayPresentation(owner, display, this);
            if (refreshRate != null)
                refreshRate.setWindow(presentation::setPreferredMode);
            presentation.show();
        } catch (WindowManager.InvalidDisplayException | WindowManager.BadTokenException | SecurityException error) {
            Log.w(TAG, "Could not show external display", error);
            fail(R.string.projection_failed);
        }
    }

    void setPreferredRefreshRate(int rate) {
        if (refreshRate != null)
            refreshRate.setPreferredRate(rate);
    }

    private void refreshChanged() {
        if (isProjecting())
            transport.setRefreshRate(outputRefreshRate());
        updateBackdrop();
        changed();
    }

    @Override public void onOutputChanged(ExternalDisplayPresentation source, Surface surface, int w, int h) {
        if (source != presentation || !isRequested() || surface == null || !surface.isValid()
                || w <= 0 || h <= 0)
            return;
        if (!owner.canProjectTo(display)) {
            fail(R.string.projection_hdr_unsupported, true);
            return;
        }
        outputSurface = surface;
        surfaceWidth = w;
        surfaceHeight = h;
        connectOutput();
    }

    private void connectOutput() { connectOutput(false); }

    private void connectOutput(boolean rotationAttempt) {
        // The buffer-transform failure of a rotation is reported later, from the
        // render thread (onDisplayError). Any reconnect that a rotation did not
        // trigger supersedes that window, so a stale request must not roll the
        // turns back on an unrelated error later in the session.
        if (!rotationAttempt)
            softwareRotationPending = false;
        boolean initial = width == 0;
        boolean sideways = (softwareTurns & 1) != 0;
        int w = sideways ? surfaceHeight : surfaceWidth;
        int h = sideways ? surfaceWidth : surfaceHeight;
        state = State.ACTIVE;
        if (initial) {
            x = w / 2f;
            y = h / 2f;
            backdrop.setVisibility(View.VISIBLE);
        } else {
            x = Math.min(x * w / width, w - 1);
            y = Math.min(y * h / height, h - 1);
        }
        if (width != w || height != h) {
            resetMouse();
            backdrop.setPen(0, 0, false, false);
        }
        width = w;
        height = h;
        handler.removeCallbacks(surfaceTimeout);
        // Android 11 cancels Presentation windows on a display metrics change.
        // On that release the buffer transform rotates within the same window.
        int bufferTurns = Build.VERSION.SDK_INT == 30 && softwareRotationUsed ? softwareTurns : -1;
        owner.useProjectionSurface(outputSurface, display, w, h, bufferTurns);
        updateBackdrop();
        owner.applyHudVisibility();
        if (refreshRate != null)
            refreshRate.outputReady();
        changed();
    }

    @Override public void onSurfaceDestroyed(ExternalDisplayPresentation source) {
        if (source != presentation || !isProjecting())
            return;
        // Stop rendering before returning. The same window can supply a replacement Surface.
        state = State.STARTING;
        outputSurface = null;
        softwareRotationPending = false;
        if (softwareTurns == 0) softwareRotationUsed = false;
        owner.releaseProjectionSurface();
        resetMouse();
        backdrop.setPen(0, 0, false, false);
        handler.postDelayed(surfaceTimeout, SURFACE_TIMEOUT_MS);
        changed();
    }

    @Override public void onOutputLost(ExternalDisplayPresentation source) {
        if (source == presentation && isRequested())
            fail(R.string.projection_disconnected);
    }

    void acceptMouse(MotionEvent event) { mouse.accept(event); }

    void resetMouse() { mouse.reset(); }

    void movePointer(float dx, float dy) {
        // AXIS_RELATIVE_* can carry NaN/garbage from a broken driver. Letting it
        // through would park the remote cursor at NaN and poison the state below.
        if (!isProjecting() || !Float.isFinite(dx) || !Float.isFinite(dy)) return;
        x = Math.max(0, Math.min(x + dx, width - 1));
        y = Math.max(0, Math.min(y + dy, height - 1));
        transport.sendMouseMotion(x, y, dx, dy);
        backdrop.setPointer(x, y);
    }

    void movePointerTo(float targetX, float targetY) {
        if (!isProjecting() || !Float.isFinite(targetX) || !Float.isFinite(targetY)) return;
        float nextX = Math.max(0, Math.min(targetX, width - 1));
        float nextY = Math.max(0, Math.min(targetY, height - 1));
        float dx = nextX - x;
        float dy = nextY - y;
        x = nextX;
        y = nextY;
        transport.sendMouseMotion(x, y, dx, dy);
        backdrop.setPointer(x, y);
    }

    boolean containsFrame(float localX, float localY) {
        return backdrop.containsFrame(localX, localY);
    }

    void movePointerToLocal(float localX, float localY) {
        float[] mapped = backdrop.mapToOutput(localX, localY);
        if (mapped == null || !Float.isFinite(mapped[0]) || !Float.isFinite(mapped[1])) return;
        movePointerTo(mapped[0], mapped[1]);
    }

    void centerPointer() {
        if (!isProjecting()) return;
        movePointerTo(width / 2f, height / 2f);
        backdrop.locatePointer();
    }

    float[] mapTabletPoint(float localX, float localY) {
        // mapPoint() divides by the fitted frame without a finiteness check, so a
        // NaN view coordinate comes back as a NaN output point. Callers already
        // treat null as "drop this sample".
        float[] mapped = backdrop.mapToOutput(localX, localY);
        if (mapped == null || !Float.isFinite(mapped[0]) || !Float.isFinite(mapped[1]))
            return null;
        return mapped;
    }

    void updatePen(float x, float y, boolean proximity, boolean down) {
        backdrop.setPen(x, y, proximity, down);
    }

    void setDimLocked(boolean locked) {
        if (dimLocked == locked || (locked && !isProjecting())) return;
        owner.setProjectionDimmed(locked);
        dimLocked = locked;
        backdrop.setDimLocked(locked);
        owner.applyHudVisibility();
    }

    void rotateOutput() {
        if (!isProjecting() || display == null || !display.isValid()) return;
        if (Build.VERSION.SDK_INT == 30) {
            if (outputSurface != null && outputSurface.isValid()) {
                previousSoftwareTurns = softwareTurns;
                // `wm user-rotation` counts up counter-clockwise while the buffer
                // transform turns the buffer clockwise, so the software turn index
                // must count down to get the same visual rotation as the API 31+
                // path (0 -> 3 is one quarter turn counter-clockwise).
                softwareTurns = (softwareTurns + 3) % 4;
                softwareRotationUsed = true;
                softwareRotationPending = true;
                connectOutput(true);
            }
            return;
        }
        if (!owner.allowsProjectionRoot()) {
            toast(R.string.projection_rotate_requires_root);
            return;
        }
        if (rotation == null) rotation = new HudDisplayRotation(display);
        HudDisplayRotation request = rotation;
        request.rotate(changed -> handler.post(() -> {
            if (rotation != request || !isRequested()) return;
            if (changed) updateBackdrop();
            else toast(R.string.projection_rotate_failed);
        }));
    }

    void failRotation() {
        if (Build.VERSION.SDK_INT == 30 && softwareRotationPending
                && outputSurface != null && outputSurface.isValid()) {
            softwareRotationPending = false;
            softwareTurns = previousSoftwareTurns;
            if (softwareTurns == 0) softwareRotationUsed = false;
            toast(R.string.projection_rotate_failed);
            connectOutput();
            return;
        }
        fail(R.string.projection_rotate_failed);
    }

    void showHdrDialog(SharedPreferences prefs) {
        if (!owner.isProjectionHdrEnabled()) {
            toast(R.string.projection_hdr_inactive);
            return;
        }
        showControllerDialog(ProjectionHdrPanel.show(owner, prefs));
    }

    private void showControllerDialog(AlertDialog dialog) {
        dismissControllerDialog();
        controllerDialog = dialog;
        if (dialog != null) dialog.setOnDismissListener(v -> {
            if (controllerDialog == dialog) controllerDialog = null;
        });
    }

    private void dismissControllerDialog() {
        AlertDialog dialog = controllerDialog;
        controllerDialog = null;
        if (dialog == null)
            return;
        try {
            dialog.dismiss();
        } catch (IllegalArgumentException | IllegalStateException error) {
            // The dialog's window is already gone when the external display died under
            // it, and dismiss() reports that by throwing. Teardown must keep going.
            Log.w(TAG, "Could not dismiss the projection dialog", error);
        }
    }

    private void updateBackdrop() {
        if (!hasController() || display == null || !display.isValid()) return;
        Display.Mode mode = display.getMode();
        if (mode == null) return;
        boolean sideways = ((display.getRotation() + softwareTurns) & 1) != 0;
        int displayWidth = sideways ? mode.getPhysicalHeight() : mode.getPhysicalWidth();
        int displayHeight = sideways ? mode.getPhysicalWidth() : mode.getPhysicalHeight();
        backdrop.setOutput(owner.projectionSourceName(), displayName(), width, height,
                displayWidth, displayHeight, outputRefreshRate(), owner.isProjectionHdrEnabled());
        backdrop.setPointer(x, y);
    }

    void fail(int message) {
        fail(message, false);
    }

    private void fail(int message, boolean inSurfaceCallback) {
        toast(message);
        stop(inSurfaceCallback);
    }

    private void toast(int message) {
        Toast.makeText(owner.getApplicationContext(), message, Toast.LENGTH_SHORT).show();
    }

    void stop() {
        stop(false);
    }

    private void stop(boolean inSurfaceCallback) {
        if (!isRequested())
            return;
        boolean hadOutput = isProjecting();
        state = State.STOPPING;
        handler.removeCallbacks(surfaceTimeout);
        try {
            if (refreshRate != null) {
                refreshRate.close();
                refreshRate = null;
            }
            dismissControllerDialog();
            setDimLocked(false);
            owner.cancelProjectionTabletInput();
            if (hadOutput)
                owner.releaseProjectionSurface();
            ExternalDisplayPresentation closing = presentation;
            presentation = null;
            if (closing != null) {
                if (inSurfaceCallback)
                    handler.post(() -> dismissQuietly(closing));
                else
                    dismissQuietly(closing);
            }
            if (rotation != null) {
                rotation.close();
                rotation = null;
            }
        } catch (RuntimeException error) {
            // An external display can die between the frame and the dismiss. The
            // teardown below must still run, otherwise the controller would stay
            // in STOPPING and the foreground service would never be released.
            Log.w(TAG, "Could not tear down the projection session", error);
        } finally {
            // close() above may have thrown half way; none of these may outlive the
            // session, and a stale presentation would make showOutput() bail out.
            refreshRate = null;
            presentation = null;
            rotation = null;
            outputSurface = null;
            surfaceWidth = surfaceHeight = softwareTurns = previousSoftwareTurns = 0;
            softwareRotationUsed = softwareRotationPending = false;
            backdrop.setVisibility(View.GONE);
            backdrop.setPen(0, 0, false, false);
            width = height = 0;
            resetMouse();
            display = null;
            current = null;
            ProjectionService.sessionEnded(session);
            session = 0;
            state = State.IDLE;
            owner.applyHudVisibility();
            if (!closed)
                owner.restoreLocalSurface();
            changed();
        }
    }

    // Presentation.dismiss() throws when the display went away underneath it, and
    // the deferred variant runs on the main looper where nobody could catch it.
    private void dismissQuietly(ExternalDisplayPresentation closing) {
        try {
            closing.dismiss();
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not dismiss external display", error);
        }
    }

    void close() {
        closed = true;
        stop();
        displays.unregisterDisplayListener(this);
        changed();
    }

    @Override public void onDisplayAdded(int id) {}

    @Override public void onDisplayRemoved(int id) {
        if (display != null && display.getDisplayId() == id) {
            fail(R.string.projection_disconnected);
        }
    }

    @Override public void onDisplayChanged(int id) {
        if (isRequested() && display != null && display.getDisplayId() == id) {
            if (isProjecting() && !owner.canProjectTo(display)) {
                fail(R.string.projection_hdr_unsupported);
                return;
            }
            if (refreshRate != null)
                refreshRate.displayChanged();
        }
    }
}
