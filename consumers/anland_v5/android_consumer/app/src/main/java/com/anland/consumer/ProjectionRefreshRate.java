package com.anland.consumer;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.view.Display;
import android.widget.Button;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

final class ProjectionRefreshRate extends Button {
    static final String KEY = "projection_refresh_millihz";

    private final SharedPreferences prefs;
    private final Predicate<Display.Mode> allowed;
    private final IntConsumer onSelection;
    private Display display;
    private int hardwareRate;
    private AlertDialog dialog;

    ProjectionRefreshRate(Context context, SharedPreferences prefs, Predicate<Display.Mode> allowed,
                          IntConsumer onSelection) {
        super(context);
        this.prefs = prefs;
        this.allowed = allowed;
        this.onSelection = onSelection;
        setOnClickListener(v -> choose());
    }

    void update(Display target, int hardwareRate) {
        display = target;
        this.hardwareRate = hardwareRate;
        if (target == null || !target.isValid()) {
            setVisibility(GONE);
            return;
        }
        TreeMap<Integer, Integer> modes = modeIds(target, allowed);
        int selected = prefs.getInt(KEY, 0);
        int actual = hardwareRate != 0 ? hardwareRate : millihertz(target.getMode());
        String summary = getContext().getString(R.string.projection_refresh_summary,
                label(modes.containsKey(selected) ? selected : 0), label(actual));
        if (!TextUtils.equals(getText(), summary))
            setText(summary);
        setEnabled(!modes.isEmpty());
        setVisibility(VISIBLE);
    }

    @Override protected void onDetachedFromWindow() {
        // The chooser would outlive this view's window otherwise, leaking it once the
        // hosting activity is gone. Dismissing is safe after the activity is destroyed
        // only because the window may already be detached, which dismiss() reports as
        // an IllegalArgumentException.
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (IllegalArgumentException ignored) {
                // The window manager already dropped the dialog's window.
            }
            dialog = null;
        }
        super.onDetachedFromWindow();
    }

    private void choose() {
        Display target = display;
        if (target == null || !target.isValid())
            return;
        List<Integer> rates = new ArrayList<>(modeIds(target, allowed).keySet());
        rates.add(0, 0);
        String[] labels = new String[rates.size()];
        for (int i = 0; i < rates.size(); i++)
            labels[i] = label(rates.get(i));

        if (dialog != null && dialog.isShowing())
            dialog.dismiss();
        dialog = new AlertDialog.Builder(getContext()).setTitle(R.string.projection_refresh_rate)
                .setSingleChoiceItems(labels, Math.max(0, rates.indexOf(prefs.getInt(KEY, 0))), (dialog, which) -> {
                    int rate = rates.get(which);
                    if (display == target && target.isValid()
                            && (rate == 0 || modeIds(target, allowed).containsKey(rate))) {
                        prefs.edit().putInt(KEY, rate).apply();
                        onSelection.accept(rate);
                        update(display, hardwareRate);
                    }
                    dialog.dismiss();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private String label(int rate) {
        if (rate == 0)
            return getContext().getString(R.string.projection_automatic);
        NumberFormat format = NumberFormat.getNumberInstance(getResources().getConfiguration().getLocales().get(0));
        format.setMaximumFractionDigits(3);
        return format.format(rate / 1000.0) + " Hz";
    }

    static TreeMap<Integer, Integer> modeIds(Display display, Predicate<Display.Mode> allowed) {
        TreeMap<Integer, Integer> modes = new TreeMap<>();
        // A display that is going away reports no active mode; return no choices instead
        // of throwing from getMode().
        Display.Mode current = display == null ? null : display.getMode();
        if (current == null)
            return modes;
        for (Display.Mode mode : display.getSupportedModes()) {
            if (mode.getPhysicalWidth() != current.getPhysicalWidth()
                    || mode.getPhysicalHeight() != current.getPhysicalHeight() || !allowed.test(mode))
                continue;
            int rate = millihertz(mode);
            if (mode.getModeId() == current.getModeId())
                modes.put(rate, mode.getModeId());
            else
                modes.putIfAbsent(rate, mode.getModeId());
        }
        return modes;
    }

    static int millihertz(Display.Mode mode) {
        return mode == null ? 0 : Math.round(mode.getRefreshRate() * 1000);
    }
}
