package com.anlandnext;

import android.app.Activity;
import android.os.Bundle;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

/** Window behavior settings.
 *  IME mode → SharedPreferences (APK-local, read by WlWindowActivity);
 *  display zoom → daemon config.json (the daemon is the single source of
 *  truth, read/written over binder, #31).
 *  (The exit-behavior setting is gone: swiping away / killing the background
 *  is fixed to minimize-and-keep-alive, and the only close entry is the
 *  window-list long-press menu — all decisions live in the daemon, the APK
 *  has no policy left to configure.) */
public class WlSettingsActivity extends Activity {
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.Map<String, Integer> confirmed = new java.util.HashMap<>();
    private boolean restoring;
    private Runnable applyZoom, applySize;
    private boolean zoomPending, sizePending;

    private int read(String key, int fallback) {
        int value = WlBinder.configGet(key);
        if (value < 0) return confirmed.getOrDefault(key, fallback);
        confirmed.put(key, value);
        return value;
    }
    private boolean save(String key, int value) {
        if (WlBinder.configSet(key, value) == 0) {
            if ("init_size".equals(key)) {
                confirmed.put("init_w", value >>> 16);
                confirmed.put("init_h", value & 65535);
            } else confirmed.put(key, value);
            return true;
        }
        android.widget.Toast.makeText(this, R.string.settings_write_failed,
                android.widget.Toast.LENGTH_LONG).show();
        return false;
    }
    private android.widget.Switch localSwitch(String key, int text) {
        android.content.SharedPreferences prefs = getSharedPreferences("awl", MODE_PRIVATE);
        android.widget.Switch view = new android.widget.Switch(this);
        view.setText(text);
        view.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
        view.setChecked(prefs.getBoolean(key, false));
        view.setOnCheckedChangeListener((button, on) -> prefs.edit().putBoolean(key, on).apply());
        return view;
    }
    private void bindSwitch(android.widget.Switch view, String key, int fallback) {
        view.setChecked(read(key, fallback) == 1);
        view.setOnCheckedChangeListener((button, on) -> {
            if (restoring || save(key, on ? 1 : 0)) return;
            restoring = true;
            try { button.setChecked(read(key, fallback) == 1); }
            finally { restoring = false; }
        });
    }
    @Override protected void onPause() {
        if (zoomPending) applyZoom.run();
        if (sizePending) applySize.run();
        handler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.settings_title);

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding(48, 64, 48, 48);

        android.widget.Button plugins = new android.widget.Button(this);
        plugins.setText(com.anlandnext.awl.R.string.awl_plugins_title);
        plugins.setOnClickListener(v -> startActivity(new android.content.Intent(this, com.anlandnext.awl.AwlPluginSettingsActivity.class)));
        root.addView(plugins);
        root.addView(localSwitch("background_audio", R.string.background_audio));
        root.addView(localSwitch("clipboard_files", R.string.clipboard_files));

        /* ---- IME display mode ---- */
        TextView imeTip = new TextView(this);
        imeTip.setText(R.string.ime_mode_tip);
        root.addView(imeTip);

        RadioGroup imeRg = new RadioGroup(this);
        RadioButton inset = new RadioButton(this);
        inset.setId(3);
        inset.setText(R.string.ime_mode_inset);
        RadioButton overlay = new RadioButton(this);
        overlay.setId(4);
        overlay.setText(R.string.ime_mode_overlay);

        imeRg.addView(inset);
        imeRg.addView(overlay);
        int imeMode = getSharedPreferences("awl", MODE_PRIVATE).getInt("ime_mode", 0);
        (imeMode != 0 ? overlay : inset).setChecked(true);
        imeRg.setOnCheckedChangeListener((g, checkedId) ->
                getSharedPreferences("awl", MODE_PRIVATE).edit()
                        .putInt("ime_mode", checkedId == 4 ? 1 : 0)
                        .apply());
        root.addView(imeRg);

        /* ---- Display zoom (arbitrary ratio, daemon-side; #31) ---- */
        android.widget.Space gap2 = new android.widget.Space(this);
        gap2.setMinimumHeight(64);
        root.addView(gap2);

        TextView zoomTip = new TextView(this);
        zoomTip.setText(R.string.zoom_tip);
        root.addView(zoomTip);

        TextView zoomVal = new TextView(this);
        zoomVal.setTextSize(20);
        root.addView(zoomVal);

        int got = read("zoom", 100);
        final int[] cur = {(got < 50 || got > 300) ? 100 : got};   /* daemon down / unknown → 100 */

        android.widget.SeekBar seek = new android.widget.SeekBar(this);
        seek.setMax(250);          /* progress = pct - 50 → any value in 50..300 */
        seek.setProgress(cur[0] - 50);
        root.addView(seek);

        /* 200ms drag debounce + immediate on release/preset — applies
         * dynamically without bombarding per tick (each set = a
         * preferred_scale broadcast + re-configure of every window) */
        java.util.function.IntConsumer showZoom = pct ->
                zoomVal.setText(pct + "%  =  " + (pct / 100.0) + "×");

        applyZoom = () -> {
            handler.removeCallbacks(applyZoom);
            zoomPending = false;
            if (!save("zoom", cur[0])) {
                cur[0] = read("zoom", 100);
                seek.setProgress(cur[0] - 50);
                showZoom.accept(cur[0]);
            }
        };
        java.util.function.IntConsumer setZoom = pct -> {
            cur[0] = pct;
            seek.setProgress(pct - 50);
            showZoom.accept(pct);
            applyZoom.run();
        };
        seek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar sb, int prog, boolean fromUser) {
                if (!fromUser) return;
                cur[0] = prog + 50;
                showZoom.accept(cur[0]);
                handler.removeCallbacks(applyZoom);
                zoomPending = true;
                handler.postDelayed(applyZoom, 200);
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) {
                if (zoomPending) applyZoom.run();
            }
        });
        showZoom.accept(cur[0]);

        android.widget.LinearLayout presets = new android.widget.LinearLayout(this);
        presets.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        int[] ratios = {100, 150, 175, 200, 250};
        for (int r : ratios) {
            android.widget.Button btn = new android.widget.Button(this);
            btn.setText(r + "%");
            btn.setOnClickListener(v -> setZoom.accept(r));
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            presets.addView(btn, lp);
        }
        root.addView(presets);

        /* ---- Window scaling mode (fixed-size windows under resize, daemon
         *      config scale_mode; #34 — stretch/fit-letterbox/centered 1:1) ---- */
        android.widget.Space gap25 = new android.widget.Space(this);
        gap25.setMinimumHeight(64);
        root.addView(gap25);

        TextView scaleTip = new TextView(this);
        scaleTip.setText(R.string.scale_mode_tip);
        root.addView(scaleTip);

        RadioGroup scaleRg = new RadioGroup(this);
        RadioButton stretch = new RadioButton(this);
        stretch.setId(5);   /* unique within this activity (IME group uses 3/4) */
        stretch.setText(R.string.scale_mode_stretch);
        RadioButton fit = new RadioButton(this);
        fit.setId(6);
        fit.setText(R.string.scale_mode_fit);
        RadioButton center = new RadioButton(this);
        center.setId(7);
        center.setText(R.string.scale_mode_center);
        scaleRg.addView(stretch);
        scaleRg.addView(fit);
        scaleRg.addView(center);
        int gotMode = read("scale_mode", 0);
        if (gotMode < 0 || gotMode > 2) gotMode = 0;   /* daemon down / unknown → stretch */
        (gotMode == 2 ? center : gotMode == 1 ? fit : stretch).setChecked(true);
        /* listener AFTER the initial setChecked: opening the page must not
         * fire a write back to the daemon */
        scaleRg.setOnCheckedChangeListener((g, checkedId) -> {
            if (restoring || checkedId < 5 || checkedId > 7 || save("scale_mode", checkedId - 5)) return;
            restoring = true;
            try { g.check(5 + read("scale_mode", 0)); }
            finally { restoring = false; }
        });
        root.addView(scaleRg);

        /* ---- XWayland scaling (daemon config xwayland_scale: X11 clients
         *      receive the zoom-adjusted X size on resize, then the existing
         *      stretch path scales them over the Android window) ---- */
        android.widget.Space gap26 = new android.widget.Space(this);
        gap26.setMinimumHeight(64);
        root.addView(gap26);

        TextView xwaylandScaleTip = new TextView(this);
        xwaylandScaleTip.setText(R.string.xwayland_scale_tip);
        root.addView(xwaylandScaleTip);

        android.widget.Switch xwaylandScaleSw = new android.widget.Switch(this);
        xwaylandScaleSw.setText(R.string.xwayland_scale);
        bindSwitch(xwaylandScaleSw, "xwayland_scale", 1);
        root.addView(xwaylandScaleSw);

        /* ---- Auto attach (daemon config auto_attach: on = the daemon am-starts
         *      the host window the moment a wayland window is created; off =
         *      the window waits for a binder SURFACE from its app — the
         *      third-party path. Effective for windows created from now on.) */
        android.widget.Space gap24 = new android.widget.Space(this);
        gap24.setMinimumHeight(64);
        root.addView(gap24);

        TextView autoTip = new TextView(this);
        autoTip.setText(R.string.auto_attach_tip);
        root.addView(autoTip);

        android.widget.Switch autoSw = new android.widget.Switch(this);
        autoSw.setText(R.string.auto_attach);
        bindSwitch(autoSw, "auto_attach", 0);
        root.addView(autoSw);

        /* ---- Initial window size (first-frame configure placeholder; #33,
         *      daemon config init_w/init_h — new windows only) ---- */
        android.widget.Space gap3 = new android.widget.Space(this);
        gap3.setMinimumHeight(64);
        root.addView(gap3);

        TextView sizeTip = new TextView(this);
        sizeTip.setText(R.string.init_size_tip);
        root.addView(sizeTip);

        final TextView sizeVal = new TextView(this);
        sizeVal.setTextSize(20);
        root.addView(sizeVal);

        /* pickers bounded to the daemon's accepted domain (a set outside it
         * is rejected — keep the UI from producing one) */
        final android.widget.NumberPicker wp = new android.widget.NumberPicker(this);
        final android.widget.NumberPicker hp = new android.widget.NumberPicker(this);
        android.widget.LinearLayout pickers = new android.widget.LinearLayout(this);
        pickers.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        TextView wl = new TextView(this);
        wl.setText(R.string.init_size_w);
        android.widget.LinearLayout.LayoutParams plp =
                new android.widget.LinearLayout.LayoutParams(
                        0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        android.widget.LinearLayout.LayoutParams tlp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        pickers.addView(wl, tlp);
        pickers.addView(wp, plp);
        TextView hl = new TextView(this);
        hl.setText(R.string.init_size_h);
        pickers.addView(hl, tlp);
        pickers.addView(hp, plp);
        root.addView(pickers);

        int gw = read("init_w", 800);
        int gh = read("init_h", 600);
        final int[] sz = {(gw >= 100 && gw <= 7680) ? gw : 800,   /* daemon down → defaults */
                          (gh >= 100 && gh <= 4320) ? gh : 600};

        /* debounce like zoom (a scroll fires many changes); presets apply
         * immediately */
        final Runnable showSz = () -> sizeVal.setText(sz[0] + " × " + sz[1]);
        applySize = () -> {
            handler.removeCallbacks(applySize);
            sizePending = false;
            if (!save("init_size", (sz[0] << 16) | sz[1])) {
                sz[0] = read("init_w", 800);
                sz[1] = read("init_h", 600);
                wp.setValue(sz[0]);
                hp.setValue(sz[1]);
                showSz.run();
            }
        };
        final Runnable changedSz = () -> {
            showSz.run();
            handler.removeCallbacks(applySize);
            sizePending = true;
            handler.postDelayed(applySize, 300);
        };
        android.widget.NumberPicker.OnValueChangeListener ncl = (p, o, n) -> {
            if (p == wp) sz[0] = n; else sz[1] = n;
            changedSz.run();
        };
        wp.setMinValue(100);
        wp.setMaxValue(7680);
        wp.setWrapSelectorWheel(false);
        wp.setValue(sz[0]);
        wp.setOnValueChangedListener(ncl);
        hp.setMinValue(100);
        hp.setMaxValue(4320);
        hp.setWrapSelectorWheel(false);
        hp.setValue(sz[1]);
        hp.setOnValueChangedListener(ncl);

        android.widget.LinearLayout sizes = new android.widget.LinearLayout(this);
        sizes.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        int[][] presets2 = {{800, 600}, {1024, 768}, {1280, 720}, {1920, 1080}};
        for (int[] s : presets2) {
            android.widget.Button btn = new android.widget.Button(this);
            btn.setText(s[0] + "×" + s[1]);
            btn.setOnClickListener(v -> {
                sz[0] = s[0];
                sz[1] = s[1];
                wp.setValue(s[0]);
                hp.setValue(s[1]);
                showSz.run();
                applySize.run();
            });
            sizes.addView(btn, lp1());
        }
        root.addView(sizes);
        showSz.run();

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root);
        setContentView(scroll);
    }

    private static android.widget.LinearLayout.LayoutParams lp1() {
        return new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }
}
