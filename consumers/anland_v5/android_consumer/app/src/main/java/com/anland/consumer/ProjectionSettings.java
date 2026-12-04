package com.anland.consumer;

import android.app.Activity;
import android.app.ActivityManager;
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

    private void discover() {
        if (discovering)
            return;
        discovering = true;
        discoveryFailed = false;
        update();
        Context context = settings.getApplicationContext();
        boolean useRoot = prefs.getBoolean(SettingsActivity.KEY_USE_ROOT, true);
        new Thread(() -> {
            Map<String, String> running = useRoot ? DroidspacesAnland.runningSessions() : Collections.emptyMap();
            String socket = MainActivity.configuredSocket(context);
            boolean foundStandalone = (running == null || !running.containsKey(socket))
                    && MainActivity.isSocketFile(context, socket, useRoot);
            settings.runOnUiThread(() -> {
                discovering = false;
                if (!isAttachedToWindow())
                    return;
                discoveryFailed = running == null;
                containers = discoveryFailed ? Collections.emptyMap() : running;
                standalone = foundStandalone ? socket : null;
                update();
            });
        }, "anland-projection-sources").start();
    }

    private void update() {
        ProjectionController active = ProjectionController.current();
        boolean busy = active != null || SecondaryActivity.Projection.isOpening();
        availableSources = new LinkedHashMap<>(containers);
        MainActivity.addOpenProjectionSources(availableSources);
        if (standalone != null)
            availableSources.putIfAbsent(standalone, settings.getString(R.string.projection_standalone_source));
        List<Map.Entry<String, String>> ordered = new ArrayList<>(availableSources.entrySet());
        ordered.sort(Map.Entry.<String, String>comparingByValue(String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Map.Entry.comparingByKey()));

        if (active != null)
            selected = active.owner().resolveSocketPath();
        else if (!availableSources.containsKey(selected) && (!discovering || selected == null))
            selected = ordered.size() == 1 ? ordered.get(0).getKey() : null;

        updateSources(ordered, busy);
        reload.setEnabled(!busy && !discovering);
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
        targets.setVisibility(active == null ? VISIBLE : GONE);
        stop.setVisibility(active == null ? GONE : VISIBLE);
        openController.setVisibility(active == null ? GONE : VISIBLE);
        openController.setEnabled(active != null && active.isProjecting());
        if (active != null) {
            setLabel(outputStatus, active.isProjecting()
                    ? settings.getString(R.string.projection_status_active, active.displayName())
                    : settings.getString(R.string.projection_starting));
            outputDetail.setVisibility(GONE);
            refreshRate.update(active.projectionDisplay(), active.hardwareRefreshRate());
        } else {
            refreshRate.update(null, 0);
            setLabel(outputStatus, settings.getString(R.string.projection_targets));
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
        if (name == null || ProjectionController.current() != null || SecondaryActivity.Projection.isOpening())
            return;
        MainActivity owner = MainActivity.windowForSocket(selected);
        if (owner != null)
            owner.startProjection(settings, displayId);
        else
            SecondaryActivity.Projection.launch(settings, selected, name, displayId);
    }

    private void openController() {
        ProjectionController active = ProjectionController.current();
        if (active == null || !active.isProjecting())
            return;
        int task = active.owner().getTaskId();
        if (settings.getTaskId() == task)
            settings.finish();
        else
            settings.getSystemService(ActivityManager.class).moveTaskToFront(task, 0);
    }

    private static void setLabel(TextView view, String text) {
        if (!TextUtils.equals(view.getText(), text))
            view.setText(text);
    }

    @Override public void onDisplayAdded(int id) { updateOutput(); }
    @Override public void onDisplayRemoved(int id) { updateOutput(); }
    @Override public void onDisplayChanged(int id) {
        if (id != Display.DEFAULT_DISPLAY && ProjectionController.current() == null)
            updateOutput();
    }
}
