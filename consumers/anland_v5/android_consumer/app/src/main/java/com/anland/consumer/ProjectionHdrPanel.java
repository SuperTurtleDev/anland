package com.anland.consumer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.ContextThemeWrapper;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.anland.consumer.theme.M3;

import java.util.function.IntFunction;

final class ProjectionHdrPanel {
    private ProjectionHdrPanel() {}

    static AlertDialog show(Activity activity, SharedPreferences prefs) {
        Context context = new ContextThemeWrapper(activity, android.R.style.Theme_Material_Dialog_Alert);
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding / 2, padding, 0);

        SeekBar white = addSlider(content, prefs, R.string.projection_sdr_white,
                HdrBrightness.KEY_SDR_WHITE_NITS, HdrBrightness.MIN_NITS, HdrBrightness.MAX_NITS,
                HdrBrightness.DEFAULT_NITS, 1, nits -> context.getString(R.string.hdr_brightness_value, nits));
        SeekBar gain = addSlider(content, prefs, R.string.hdr_content_gain_title,
                HdrContentGain.KEY_PERCENT, HdrContentGain.MIN_PERCENT, HdrContentGain.MAX_PERCENT,
                HdrContentGain.DEFAULT_PERCENT, HdrContentGain.STEP_PERCENT,
                percent -> context.getString(R.string.hdr_content_gain_value, percent / 100f));

        ScrollView scroll = new ScrollView(context);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(R.string.projection_hdr_panel)
                .setView(scroll)
                .setNeutralButton(R.string.projection_restore_defaults, null)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getWindow().setBackgroundDrawable(M3.shape(context, M3.RADIUS_CARD,
                    0xF2212028, M3.COLOR_BORDER_SUBTLE, 1f));
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(M3.COLOR_PRIMARY);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(M3.COLOR_PRIMARY);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                prefs.edit().putInt(HdrBrightness.KEY_SDR_WHITE_NITS, HdrBrightness.DEFAULT_NITS)
                        .putInt(HdrContentGain.KEY_PERCENT, HdrContentGain.DEFAULT_PERCENT).apply();
                white.setProgress(HdrBrightness.DEFAULT_NITS - HdrBrightness.MIN_NITS);
                gain.setProgress((HdrContentGain.DEFAULT_PERCENT - HdrContentGain.MIN_PERCENT)
                        / HdrContentGain.STEP_PERCENT);
            });
        });
        dialog.show();
        return dialog;
    }

    private static SeekBar addSlider(LinearLayout content, SharedPreferences prefs, int title,
                                     String key, int min, int max, int initial, int step,
                                     IntFunction<String> format) {
        Context context = content.getContext();
        TextView value = new TextView(context);
        value.setTextColor(M3.COLOR_TEXT_PRIMARY);
        value.setTextSize(15);
        content.addView(value);
        SeekBar seek = new SeekBar(context);
        seek.setMax((max - min) / step);
        seek.setProgress(Math.round((prefs.getInt(key, initial) - min) / (float) step));
        seek.setContentDescription(context.getString(title));
        M3.styleSeekBar(seek, M3.COLOR_PRIMARY);
        updateSlider(context, value, seek, title, format.apply(min + seek.getProgress() * step));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int current = min + progress * step;
                updateSlider(context, value, bar, title, format.apply(current));
                if (fromUser) prefs.edit().putInt(key, current).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        content.addView(seek);
        return seek;
    }

    private static void updateSlider(Context context, TextView label, SeekBar seek, int title, String value) {
        label.setText(context.getString(R.string.projection_slider_value, context.getString(title), value));
        seek.setStateDescription(value);
    }
}
