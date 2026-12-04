package com.anland.consumer;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Owns the output switch and the foreground-service lifetime on the main thread. */
final class ProjectionController implements DisplayManager.DisplayListener,
        ExternalDisplayPresentation.Listener {
    static final String EXTRA_CONTROLLER_TASK = "projection_controller_task";
    static final String EXTRA_SHOW_SETTINGS = "show_projection_settings";
    static final String KEY_DISPLAY = "projection_display";
    private static final String TAG = "AnlandProjection";
    private static final long SURFACE_TIMEOUT_MS = 5000;
    private static final long REFRESH_FALLBACK_DELAY_MS = 1200;
    private enum State { IDLE, STARTING, ACTIVE, STOPPING }

    // One external session at a time. Each Activity still owns its own local desktop.
    private static ProjectionController current;

    private final MainActivity owner;
    private final Native transport;
    private final DisplayManager displays;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<Runnable> observers = new LinkedHashSet<>();
    private final RelativePointerMotion mouse = new RelativePointerMotion(this::movePointer);
    private final Runnable surfaceTimeout = () -> fail(R.string.projection_failed);
    private final Runnable refreshFallback = this::tryHardwareRefresh;
    private final QualcommDisplayConfig hardware = new QualcommDisplayConfig(new SuCommand.SuRunner());
    private final FrameLayout controls;
    private State state = State.IDLE;
    private Display display;
    private ExternalDisplayPresentation presentation;
    private int preferredRefreshRate;
    private int hardwareRefreshRate;
    private volatile int refreshGeneration;
    private boolean hardwareRequested;
    private long session;
    private int width;
    private int height;
    private float x;
    private float y;
    private boolean closed;

    ProjectionController(MainActivity owner, Native transport, Runnable showKeyboard) {
        this.owner = owner;
        this.transport = transport;
        displays = owner.getSystemService(DisplayManager.class);
        displays.registerDisplayListener(this, handler);

        controls = new FrameLayout(owner);
        controls.setBackgroundColor(Color.BLACK);
        controls.setVisibility(View.GONE);
        LinearLayout buttons = new LinearLayout(owner);
        Button keyboard = new Button(owner);
        keyboard.setText(R.string.projection_keyboard);
        keyboard.setOnClickListener(v -> showKeyboard.run());
        buttons.addView(keyboard);
        Button stop = new Button(owner);
        stop.setText(R.string.projection_stop);
        stop.setOnClickListener(v -> stop());
        buttons.addView(stop);
        controls.addView(buttons, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        controls.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, 0);
            return insets;
        });
    }

    View controls() { return controls; }
    boolean isProjecting() { return state == State.ACTIVE; }
    boolean isRequested() { return state == State.STARTING || isProjecting(); }
    boolean isAvailable() { return !closed && !owner.isFinishing(); }
    Display outputDisplay() { return isProjecting() ? display : owner.getDisplay(); }
    Display controllerDisplay() { return owner.getDisplay(); }
    Display projectionDisplay() { return display; }
    boolean canUseProjectionMode(Display.Mode mode) { return owner.canUseProjectionMode(mode); }
    int hardwareRefreshRate() { return hardwareRefreshRate; }
    float outputRefreshRate() {
        return hardwareRefreshRate != 0 ? hardwareRefreshRate / 1000f : display.getRefreshRate();
    }
    long session() { return session; }
    String displayName() { return display == null ? "" : display.getName(); }
    static ProjectionController current() { return current; }

    static Intent settingsIntent(MainActivity owner) {
        return new Intent(owner, SettingsActivity.class)
                .putExtra(EXTRA_CONTROLLER_TASK, owner.getTaskId());
    }

    Intent projectionSettingsIntent() {
        return settingsIntent(owner).putExtra(EXTRA_SHOW_SETTINGS, true)
                .setIdentifier(Long.toString(session));
    }

    void observe(Runnable observer) { observers.add(observer); }
    void unobserve(Runnable observer) { observers.remove(observer); }
    private void changed() {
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

    static String displayKey(Display display) {
        return display.getDisplayId() + ":" + display.getName();
    }

    static Display select(List<Display> displays, String key) {
        if (key.isEmpty())
            return displays.isEmpty() ? null : displays.get(0);
        String name = key.substring(key.indexOf(':') + 1);
        Display match = null;
        int nameMatches = 0;
        for (Display candidate : displays) {
            if (displayKey(candidate).equals(key))
                return candidate;
            if (candidate.getName().equals(name)) {
                match = candidate;
                nameMatches++;
            }
        }
        return nameMatches == 1 ? match : null;
    }

    void start(Context visibleContext, String preferredDisplay, int refreshRate) {
        if (!isAvailable() || state != State.IDLE)
            return;
        if (current != null) {
            toast(R.string.projection_in_use);
            return;
        }
        display = select(choices(owner, owner.getDisplay()), preferredDisplay);
        if (display == null) {
            toast(R.string.projection_no_display);
            return;
        }
        if (!owner.canProjectTo(display)) {
            display = null;
            toast(R.string.projection_hdr_unsupported);
            return;
        }

        preferredRefreshRate = refreshRate;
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
            applyWindowRefreshRate();
            presentation.show();
        } catch (WindowManager.InvalidDisplayException | WindowManager.BadTokenException | SecurityException error) {
            Log.w(TAG, "Could not show external display", error);
            fail(R.string.projection_failed);
        }
    }

    void setPreferredRefreshRate(int rate) {
        preferredRefreshRate = rate;
        applyWindowRefreshRate();
        if (rate == 0) {
            restoreHardwareRefresh();
            if (isProjecting())
                transport.setRefreshRate(outputRefreshRate());
        } else {
            scheduleHardwareRefresh();
        }
        changed();
    }

    private void applyWindowRefreshRate() {
        if (presentation != null && display.isValid()) {
            int modeId = preferredRefreshRate == 0 ? 0 : ProjectionRefreshRate
                    .modeIds(display, this::canUseProjectionMode).getOrDefault(preferredRefreshRate, 0);
            presentation.setPreferredMode(modeId);
        }
    }

    private void scheduleHardwareRefresh() {
        refreshGeneration++;
        handler.removeCallbacks(refreshFallback);
        if (isRequested() && width > 0 && preferredRefreshRate > 0
                && Build.VERSION.SDK_INT >= 34 && owner.allowsProjectionRoot()
                && ("QTI".equalsIgnoreCase(Build.SOC_MANUFACTURER)
                    || "Qualcomm".equalsIgnoreCase(Build.SOC_MANUFACTURER)))
            handler.postDelayed(refreshFallback, REFRESH_FALLBACK_DELAY_MS);
    }

    private void tryHardwareRefresh() {
        int rate = preferredRefreshRate;
        if (!isRequested() || !display.isValid() || !owner.allowsProjectionRoot()
                || !ProjectionRefreshRate.modeIds(display, this::canUseProjectionMode).containsKey(rate))
            return;
        Display.Mode mode = display.getMode();
        if (hardwareRefreshRate == 0 && ProjectionRefreshRate.millihertz(mode) == rate)
            return;
        int id = display.getDisplayId();
        int generation = refreshGeneration;
        hardwareRequested = true;
        QualcommDisplayConfig.WORKER.execute(() -> {
            if (generation != refreshGeneration)
                return;
            boolean applied = hardware.switchMode(id, mode.getPhysicalWidth(), mode.getPhysicalHeight(),
                    rate, () -> generation == refreshGeneration);
            handler.post(() -> {
                if (generation != refreshGeneration)
                    return;
                if (applied) {
                    hardwareRefreshRate = rate;
                    Log.i(TAG, "External display " + id + " hardware refresh: " + rate + " mHz");
                    if (isProjecting())
                        transport.setRefreshRate(outputRefreshRate());
                    changed();
                } else {
                    Log.w(TAG, "External display " + id + " rejected hardware refresh: " + rate + " mHz");
                    toast(R.string.projection_hardware_refresh_failed);
                }
            });
        });
    }

    private void restoreHardwareRefresh() {
        refreshGeneration++;
        handler.removeCallbacks(refreshFallback);
        hardwareRefreshRate = 0;
        if (hardwareRequested) {
            hardwareRequested = false;
            QualcommDisplayConfig.WORKER.execute(hardware::restore);
        }
    }

    @Override public void onOutputChanged(ExternalDisplayPresentation source, Surface surface, int w, int h) {
        if (source != presentation || !isRequested() || !surface.isValid() || w <= 0 || h <= 0)
            return;
        if (!owner.canProjectTo(display)) {
            fail(R.string.projection_hdr_unsupported, true);
            return;
        }
        boolean first = state == State.STARTING;
        boolean initial = width == 0;
        state = State.ACTIVE;
        width = w;
        height = h;
        if (first) {
            x = w / 2f;
            y = h / 2f;
            controls.setVisibility(View.VISIBLE);
            controls.requestApplyInsets();
        } else {
            x = Math.min(x, w - 1);
            y = Math.min(y, h - 1);
        }
        handler.removeCallbacks(surfaceTimeout);
        owner.useProjectionSurface(surface, display, w, h);
        if (initial)
            scheduleHardwareRefresh();
        changed();
    }

    @Override public void onSurfaceDestroyed(ExternalDisplayPresentation source) {
        if (source != presentation || !isProjecting())
            return;
        // Stop rendering before returning. The same window can supply a replacement Surface.
        state = State.STARTING;
        owner.releaseProjectionSurface();
        resetMouse();
        controls.setVisibility(View.GONE);
        handler.postDelayed(surfaceTimeout, SURFACE_TIMEOUT_MS);
        changed();
    }

    @Override public void onOutputLost(ExternalDisplayPresentation source) {
        if (source == presentation && isRequested())
            fail(R.string.projection_disconnected);
    }

    void acceptMouse(MotionEvent event) {
        for (int i = 0; i < event.getHistorySize(); i++) {
            mouse.accept(event.getDeviceId(), event.getHistoricalX(0, i), event.getHistoricalY(0, i),
                    event.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, 0, i),
                    event.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, 0, i));
        }
        mouse.accept(event.getDeviceId(), event.getX(), event.getY(),
                event.getAxisValue(MotionEvent.AXIS_RELATIVE_X), event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y));
    }

    void resetMouse() { mouse.reset(); }

    void movePointer(float dx, float dy) {
        x = Math.max(0, Math.min(x + dx, width - 1));
        y = Math.max(0, Math.min(y + dy, height - 1));
        transport.sendMouseMotion(x, y, dx, dy);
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
        restoreHardwareRefresh();
        if (hadOutput)
            owner.releaseProjectionSurface();
        ExternalDisplayPresentation closing = presentation;
        presentation = null;
        if (closing != null) {
            if (inSurfaceCallback)
                handler.post(closing::dismiss);
            else
                closing.dismiss();
        }
        controls.setVisibility(View.GONE);
        resetMouse();
        display = null;
        current = null;
        ProjectionService.sessionEnded(session);
        session = 0;
        state = State.IDLE;
        if (!closed)
            owner.restoreLocalSurface();
        changed();
    }

    void close() {
        closed = true;
        stop();
        displays.unregisterDisplayListener(this);
        changed();
        observers.clear();
    }

    @Override public void onDisplayAdded(int id) { changed(); }

    @Override public void onDisplayRemoved(int id) {
        if (display != null && display.getDisplayId() == id) {
            fail(R.string.projection_disconnected);
        } else {
            changed();
        }
    }

    @Override public void onDisplayChanged(int id) {
        if (isRequested() && display.getDisplayId() == id) {
            if (isProjecting() && !owner.canProjectTo(display)) {
                fail(R.string.projection_hdr_unsupported);
                return;
            }
            applyWindowRefreshRate();
            if (isProjecting())
                transport.setRefreshRate(outputRefreshRate());
        }
        changed();
    }
}
