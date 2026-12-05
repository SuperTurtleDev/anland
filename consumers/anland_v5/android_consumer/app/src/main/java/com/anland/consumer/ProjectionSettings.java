package com.anland.consumer;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.text.TextUtils;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Switch;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Inline source selection and direct start/stop controls for the external display page. */
final class ProjectionSettings extends LinearLayout implements DisplayManager.DisplayListener {
    static final String KEY_USE_HUD = "projection_use_hud";

    private final Activity settings;
    private final SharedPreferences prefs;
    private final DisplayManager displays;
    private final Runnable observer = this::update;
    private final RadioGroup sources;
    private final Switch extend;
    private final Switch autoExtend;
    private final Button reload;
    private final TextView discoveryStatus;
    private final TextView outputStatus;
    private final TextView outputDetail;
    private final LinearLayout targets;
    private final Button stop;
    private final Button openController;
    private final ProjectionRefreshRate refreshRate;

    private Map<String, String> containers = Collections.emptyMap();
    private Map<String, String> availableSources = Collections.emptyMap();
    private List<Map.Entry<String, String>> shownSources = Collections.emptyList();
    private Map<Integer, String> shownTargets = Collections.emptyMap();
    private String standalone;
    private String selected;
    private boolean discovering;
    private boolean discoveryFailed;

    ProjectionSettings(Activity settings, SharedPreferences prefs, String selected) {
        super(settings);
        this.settings = settings;
        this.prefs = prefs;
        this.selected = selected;
        displays = settings.getSystemService(DisplayManager.class);
        setOrientation(VERTICAL);

        extend = new Switch(settings);
        extend.setText(R.string.projection_extend_mode);
        extend.setChecked(prefs.getBoolean(ExtendedDisplayController.KEY_EXTENDED_MODE, false));
        addView(extend);
        autoExtend = new Switch(settings);
        autoExtend.setText(R.string.projection_auto_extend);
        autoExtend.setChecked(prefs.getBoolean(ExtendedDisplayController.KEY_AUTO_EXTEND, false));
        autoExtend.setEnabled(extend.isChecked());
        addView(autoExtend);

        extend.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean(ExtendedDisplayController.KEY_EXTENDED_MODE, checked).apply();
            autoExtend.setEnabled(checked);
            if (checked && autoExtend.isChecked())
                enableAutomaticExtension();
        });
        autoExtend.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean(ExtendedDisplayController.KEY_AUTO_EXTEND, checked).apply();
            if (checked)
                enableAutomaticExtension();
        });

        LinearLayout header = new LinearLayout(settings);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView sourceLabel = new TextView(settings);
        sourceLabel.setText(R.string.projection_source);
        header.addView(sourceLabel, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        reload = new Button(settings);
        reload.setText(R.string.projection_reload_sources);
        reload.setOnClickListener(v -> discover());
        header.addView(reload);
        addView(header);

        sources = new RadioGroup(settings);
        sources.setOrientation(VERTICAL);
        addView(sources);
        discoveryStatus = new TextView(settings);
        discoveryStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(discoveryStatus);

        outputStatus = new TextView(settings);
        outputStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(outputStatus);
        outputDetail = new TextView(settings);
        addView(outputDetail);
        refreshRate = new ProjectionRefreshRate(settings, prefs, mode -> {
            ProjectionController active = ProjectionController.current();
            return active == null || active.canUseProjectionMode(mode);
        }, rate -> {
            ProjectionController active = ProjectionController.current();
            if (active != null)
                active.setPreferredRefreshRate(rate);
            else {
                ExtendedDisplayController extended = ExtendedDisplayController.current();
                if (extended != null)
                    extended.setPreferredRefreshRate(rate);
            }
        });
        addView(refreshRate);
        targets = new LinearLayout(settings);
        targets.setOrientation(VERTICAL);
        addView(targets);

        stop = new Button(settings);
        stop.setText(R.string.projection_stop);
        stop.setOnClickListener(v -> {
            ProjectionController active = ProjectionController.current();
            if (active != null)
                active.stop();
            else {
                ExtendedDisplayController extended = ExtendedDisplayController.current();
                if (extended != null)
                    extended.stop();
            }
        });
        addView(stop);
        openController = new Button(settings);
        openController.setText(R.string.projection_open_controller);
        openController.setOnClickListener(v -> openController());
        addView(openController);

        Switch useHud = new Switch(settings);
        useHud.setText(R.string.projection_use_hud);
        useHud.setChecked(prefs.getBoolean(KEY_USE_HUD, true));
        useHud.setOnCheckedChangeListener((button, enabled) -> prefs.edit().putBoolean(KEY_USE_HUD, enabled).apply());
        addView(useHud);
        Button edit = new Button(settings);
        edit.setText(R.string.projection_edit_hud);
        edit.setOnClickListener(v -> settings.startActivity(new Intent(settings, HudEditorActivity.class)
                .putExtra(HudEditorActivity.EXTRA_EDIT_PROJECTION, true)));
        addView(edit);
    }

    String selectedSocket() { return selected; }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ProjectionController.observe(observer);
        displays.registerDisplayListener(this, null);
        discover();
    }

    @Override protected void onDetachedFromWindow() {
        displays.unregisterDisplayListener(this);
        ProjectionController.unobserve(observer);
        super.onDetachedFromWindow();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus)
            maybeExtendAutomatically();
    }

    private void discover() {
        if (discovering)
            return;
        discovering = true;
        discoveryFailed = false;
        update();
        // The probe blocks in `su` off the UI thread, so hold this view weakly: a closed
        // settings page must not be kept alive for the whole probe.
        WeakReference<ProjectionSettings> self = new WeakReference<>(this);
        Context context = settings.getApplicationContext();
        boolean useRoot = prefs.getBoolean(SettingsActivity.KEY_USE_ROOT, true);
        Thread probe = new Thread(() -> {
            SuCommand.CommandResult droidspaces = useRoot ? DroidspacesAnland.show() : null;
            Map<String, String> running = droidspaces == null ? Collections.emptyMap()
                    : DroidspacesAnland.runningSessions(droidspaces);
            String socket = MainActivity.configuredSocket(context);
            // A missing or hung `su` already failed this pass, so the rooted socket probe
            // below would only stall again. A CLI that did run and fail is still worth it:
            // it can find the standalone daemon socket even though the list is unavailable.
            boolean rootBroken = droidspaces != null
                    && (droidspaces.unavailable || droidspaces.timedOut);
            boolean foundStandalone = !rootBroken && (running == null || !running.containsKey(socket))
                    && MainActivity.isSocketFile(context, socket, useRoot);
            ProjectionSettings view = self.get();
            if (view == null)
                return;
            view.settings.runOnUiThread(() -> {
                ProjectionSettings target = self.get();
                if (target != null)
                    target.finishDiscovery(running, socket, foundStandalone);
            });
        }, "anland-projection-sources");
        probe.setDaemon(true);
        probe.start();
    }

    private void finishDiscovery(Map<String, String> running, String socket, boolean foundStandalone) {
        discovering = false;
        if (!isAttachedToWindow())
            return;
        discoveryFailed = running == null;
        containers = discoveryFailed ? Collections.emptyMap() : running;
        standalone = foundStandalone ? socket : null;
        update();
        maybeExtendAutomatically();
    }

    private void update() {
        ProjectionController active = ProjectionController.current();
        ExtendedDisplayController extended = ExtendedDisplayController.current();
        boolean busy = active != null || extended != null || SecondaryActivity.Projection.isOpening();
        availableSources = new LinkedHashMap<>(containers);
        MainActivity.addOpenProjectionSources(availableSources);
        if (standalone != null)
            availableSources.putIfAbsent(standalone, settings.getString(R.string.projection_standalone_source));
        List<Map.Entry<String, String>> ordered = new ArrayList<>(availableSources.entrySet());
        ordered.sort(Map.Entry.<String, String>comparingByValue(String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Map.Entry.comparingByKey()));

        if (active != null)
            selected = active.owner().resolveSocketPath();
        else if (extended != null)
            selected = extended.owner().resolveSocketPath();
        else if (!availableSources.containsKey(selected) && (!discovering || selected == null))
            selected = ordered.size() == 1 ? ordered.get(0).getKey() : null;

        updateSources(ordered, busy);
        reload.setEnabled(!busy && !discovering);
        extend.setEnabled(!busy);
        int message = discoveryFailed ? R.string.projection_droidspaces_failed : 0;
        if (message == 0 && ordered.isEmpty())
            message = discovering ? R.string.projection_droidspaces_loading : R.string.projection_no_source;
        discoveryStatus.setVisibility(message == 0 ? GONE : VISIBLE);
        if (message != 0)
            setLabel(discoveryStatus, settings.getString(message));
        updateOutput();
    }

    private void updateSources(List<Map.Entry<String, String>> ordered, boolean busy) {
        if (!shownSources.equals(ordered)) {
            shownSources = ordered;
            sources.removeAllViews();
            sources.clearCheck();
            for (Map.Entry<String, String> entry : ordered) {
                RadioButton source = new RadioButton(settings);
                source.setId(View.generateViewId());
                source.setText(entry.getValue());
                source.setOnClickListener(v -> {
                    selected = entry.getKey();
                    updateOutput();
                    maybeExtendAutomatically();
                });
                sources.addView(source, new RadioGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            }
        }
        int checked = View.NO_ID;
        for (int i = 0; i < ordered.size(); i++) {
            View source = sources.getChildAt(i);
            source.setEnabled(!busy);
            if (ordered.get(i).getKey().equals(selected))
                checked = source.getId();
        }
        if (sources.getCheckedRadioButtonId() != checked)
            sources.check(checked);
    }

    private void updateOutput() {
        ProjectionController active = ProjectionController.current();
        ExtendedDisplayController extended = ExtendedDisplayController.current();
        boolean busy = active != null || extended != null;
        targets.setVisibility(busy ? GONE : VISIBLE);
        stop.setVisibility(busy ? VISIBLE : GONE);
        stop.setText(extended == null ? R.string.projection_stop : R.string.projection_extend_stop);
        openController.setVisibility(busy ? VISIBLE : GONE);
        openController.setText(extended == null ? R.string.projection_open_controller
                : R.string.projection_open_desktop);
        openController.setEnabled((extended != null && extended.isExtending())
                || (active != null && active.isProjecting()));
        outputDetail.setVisibility(GONE);
        if (active != null) {
            setLabel(outputStatus, active.isProjecting()
                    ? settings.getString(R.string.projection_status_active, active.displayName())
                    : settings.getString(R.string.projection_starting));
            refreshRate.update(active.projectionDisplay(), active.hardwareRefreshRate());
        } else {
            refreshRate.update(extended == null ? null : extended.display(),
                    extended == null ? 0 : extended.hardwareRefreshRate());
            setLabel(outputStatus, extended == null ? settings.getString(R.string.projection_targets)
                    : extended.isExtending() ? settings.getString(R.string.projection_extend_active,
                            extended.display().getName()) : settings.getString(R.string.projection_starting));
            if (extended == null)
                updateTargets();
        }
    }

    private void updateTargets() {
        MainActivity owner = MainActivity.windowForSocket(selected);
        Map<Integer, String> labels = new LinkedHashMap<>();
        for (Display display : ProjectionController.choices(settings, owner == null ? settings.getDisplay() : owner.getDisplay()))
            labels.put(display.getDisplayId(), display.getName());
        if (!shownTargets.equals(labels)) {
            shownTargets = labels;
            targets.removeAllViews();
            labels.forEach((id, name) -> {
                Button button = new Button(settings);
                button.setText(settings.getString(R.string.projection_start_on, name));
                button.setOnClickListener(v -> startProjection(id));
                targets.addView(button);
            });
        }

        boolean opening = SecondaryActivity.Projection.isOpening();
        int detail = opening ? R.string.projection_opening_source
                : labels.isEmpty() ? R.string.projection_no_displays : 0;
        outputDetail.setVisibility(detail == 0 ? GONE : VISIBLE);
        if (detail != 0)
            setLabel(outputDetail, settings.getString(detail));
        boolean canStart = availableSources.containsKey(selected) && !opening;
        for (int i = 0; i < targets.getChildCount(); i++)
            targets.getChildAt(i).setEnabled(canStart);
    }

    private void startProjection(int displayId) {
        String name = availableSources.get(selected);
        if (name == null || ProjectionController.current() != null
                || ExtendedDisplayController.current() != null || SecondaryActivity.Projection.isOpening())
            return;
        MainActivity owner = MainActivity.windowForSocket(selected);
        boolean extended = extend.isChecked();
        if (owner == null)
            SecondaryActivity.Projection.launch(settings, selected, name, displayId, extended);
        else if (extended)
            owner.startExtension(settings, displayId);
        else
            owner.startProjection(settings, displayId);
    }

    private void enableAutomaticExtension() {
        ExtendedDisplayController.resetAutomaticRequest();
        maybeExtendAutomatically();
    }

    private void maybeExtendAutomatically() {
        if (!isAttachedToWindow() || !availableSources.containsKey(selected))
            return;
        MainActivity owner = MainActivity.windowForSocket(selected);
        Display local = owner == null ? settings.getDisplay() : owner.getDisplay();
        int id = ExtendedDisplayController.claimAutomaticDisplay(settings, local, prefs);
        if (id != Display.INVALID_DISPLAY)
            startProjection(id);
    }

    private void openController() {
        ExtendedDisplayController extended = ExtendedDisplayController.current();
        if (extended != null) {
            if (extended.isExtending())
                MainActivity.openDesktop(settings, extended.owner());
            return;
        }
        ProjectionController active = ProjectionController.current();
        if (active != null && active.isProjecting())
            MainActivity.openDesktop(settings, active.owner());
    }

    private static void setLabel(TextView view, String text) {
        if (!TextUtils.equals(view.getText(), text))
            view.setText(text);
    }

    @Override public void onDisplayAdded(int id) {
        updateOutput();
        maybeExtendAutomatically();
    }

    @Override public void onDisplayRemoved(int id) {
        ExtendedDisplayController.forgetDisconnectedDisplay(id);
        updateOutput();
    }

    @Override public void onDisplayChanged(int id) {
        if (id != Display.DEFAULT_DISPLAY && ProjectionController.current() == null
                && ExtendedDisplayController.current() == null) {
            updateOutput();
            maybeExtendAutomatically();
        }
    }
}
