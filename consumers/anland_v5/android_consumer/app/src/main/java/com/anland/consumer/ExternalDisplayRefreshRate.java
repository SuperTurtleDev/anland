package com.anland.consumer;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.function.IntConsumer;
import java.util.function.Predicate;

/** Applies a window's preferred mode and the Qualcomm fallback for one external session. */
final class ExternalDisplayRefreshRate {
    private static final String TAG = "AnlandProjection";
    private static final long FALLBACK_DELAY_MS = 1200;

    private final MainActivity owner;
    private final Display display;
    private final Predicate<Display.Mode> allowed;
    private final Runnable onChanged;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final QualcommDisplayConfig hardware = new QualcommDisplayConfig(new SuCommand.SuRunner());
    private final Runnable fallback = this::tryHardwareRefresh;
    private int preferredRate;
    private int hardwareRate;
    private volatile int generation;
    private boolean hardwareRequested;
    private boolean outputReady;
    private boolean closed;
    private IntConsumer setPreferredMode;

    ExternalDisplayRefreshRate(MainActivity owner, Display display, Predicate<Display.Mode> allowed,
                               int preferredRate, Runnable onChanged) {
        this.owner = owner;
        this.display = display;
        this.allowed = allowed;
        this.preferredRate = preferredRate;
        this.onChanged = onChanged;
    }

    int hardwareRate() { return hardwareRate; }

    float actualRate() {
        return hardwareRate != 0 ? hardwareRate / 1000f : display.getRefreshRate();
    }

    int preferredMode() {
        return preferredRate == 0 || !display.isValid() ? 0
                : ProjectionRefreshRate.modeIds(display, allowed).getOrDefault(preferredRate, 0);
    }

    void setWindow(IntConsumer setPreferredMode) {
        this.setPreferredMode = setPreferredMode;
        applyWindowMode();
    }

    static void applyWindowMode(Window window, int mode) {
        WindowManager.LayoutParams attributes = window.getAttributes();
        if (attributes.preferredDisplayModeId != mode) {
            attributes.preferredDisplayModeId = mode;
            window.setAttributes(attributes);
        }
    }

    private void applyWindowMode() {
        if (setPreferredMode != null && display.isValid())
            setPreferredMode.accept(preferredMode());
    }

    void setPreferredRate(int rate) {
        preferredRate = rate;
        applyWindowMode();
        // Both branches drop any earlier hardware override; only a rate of 0 also
        // rolls the verified Qualcomm config back to the session's original one.
        if (rate == 0)
            restoreHardwareRefresh();
        else
            scheduleHardwareRefresh();
        onChanged.run();
    }

    void displayChanged() {
        applyWindowMode();
        onChanged.run();
    }

    void outputReady() {
        if (!outputReady) {
            outputReady = true;
            scheduleHardwareRefresh();
        }
    }

    // A new rate request invalidates the override the previous request applied: the
    // window mode may already satisfy the new rate (or Root may have been switched off
    // meanwhile), so tryHardwareRefresh() never runs and actualRate() would keep
    // reporting the stale value upstream and in the UI. Every caller bumps generation
    // before calling this, so an in-flight WORKER callback already sees itself as
    // expired and can never write the old rate back after this reset. Notifying here is
    // intentional: actualRate() changes even though the display mode did not.
    private void invalidateHardwareRate() {
        if (hardwareRate == 0)
            return;
        hardwareRate = 0;
        onChanged.run();
    }

    private void scheduleHardwareRefresh() {
        generation++;
        handler.removeCallbacks(fallback);
        invalidateHardwareRate();
        if (outputReady && preferredRate > 0 && Build.VERSION.SDK_INT >= 34
                && owner.allowsProjectionRoot()
                && ("QTI".equalsIgnoreCase(Build.SOC_MANUFACTURER)
                    || "Qualcomm".equalsIgnoreCase(Build.SOC_MANUFACTURER)))
            handler.postDelayed(fallback, FALLBACK_DELAY_MS);
    }

    /**
     * Whether the Qualcomm fallback still has to run for this request.
     *
     * Only a session that never touched the hardware may skip a request the display
     * already reports: {@code hardwareRate} is reset by {@link #invalidateHardwareRate()}
     * on every new request, so using it here turned "switch back to the system rate"
     * (60 Hz after a 144 Hz override) into a no-op and left the panel on the old
     * override. {@code hardwareRequested} survives until {@link #restoreHardwareRefresh()}.
     */
    static boolean needsHardwareSwitch(boolean hardwareRequested, int currentMilliHz, int rate) {
        return hardwareRequested || currentMilliHz != rate;
    }

    private void tryHardwareRefresh() {
        int rate = preferredRate;
        if (closed || preferredMode() == 0 || !owner.allowsProjectionRoot())
            return;
        Display.Mode mode = display.getMode();
        // A display that is going away reports no active mode.
        if (mode == null)
            return;
        if (!needsHardwareSwitch(hardwareRequested, ProjectionRefreshRate.millihertz(mode), rate))
            return;
        int id = display.getDisplayId();
        int request = generation;
        hardwareRequested = true;
        QualcommDisplayConfig.WORKER.execute(() -> {
            if (request != generation)
                return;
            boolean applied = hardware.switchMode(id, mode.getPhysicalWidth(), mode.getPhysicalHeight(),
                    rate, () -> request == generation);
            handler.post(() -> {
                if (request != generation)
                    return;
                if (applied) {
                    hardwareRate = rate;
                    Log.i(TAG, "External display " + id + " hardware refresh: " + rate + " mHz");
                    onChanged.run();
                } else {
                    Log.w(TAG, "External display " + id + " rejected hardware refresh: " + rate + " mHz");
                    Toast.makeText(owner.getApplicationContext(), R.string.projection_hardware_refresh_failed,
                            Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void restoreHardwareRefresh() {
        generation++;
        handler.removeCallbacks(fallback);
        hardwareRate = 0;
        if (hardwareRequested) {
            hardwareRequested = false;
            QualcommDisplayConfig.WORKER.execute(hardware::restore);
        }
    }

    void close() {
        closed = true;
        setPreferredMode = null;
        restoreHardwareRefresh();
    }
}
