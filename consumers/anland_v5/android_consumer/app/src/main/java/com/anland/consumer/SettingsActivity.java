package com.anland.consumer;

import android.app.Activity;
import android.app.AlertDialog;

import org.json.JSONObject;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar; // ===== 新增导入
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;



import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;


public class SettingsActivity extends Activity {
    private static final String TAG = "AnlandSettings";
    private static final String PREFS_NAME = "anland_settings";
    private static final String KEY_SOCKET_PATH = "socket_path";
    private static final String KEY_USE_ROOT = "use_root";
    private static final String KEY_MIC_ENABLED = "mic_enabled";
    private static final String KEY_CAMERA_ENABLED = "camera_enabled";
    private static final String KEY_AUDIO_KEEPALIVE = "audio_keepalive";
    private static final String KEY_SPEAKER_LATENCY_MS = "speaker_latency_ms";
    private static final String KEY_MIC_LATENCY_MS = "mic_latency_ms";
    private static final String KEY_ACCESSIBILITY_ENABLED = "accessibility_key_intercept";
    private static final String KEY_IMMERSIVE_ENABLED = ImmersiveMode.KEY_ENABLED;
    private static final String KEY_IMMERSIVE_KEYCODE = ImmersiveMode.KEY_KEYCODE;
    private static final String KEY_IMMERSIVE_SCANCODE = ImmersiveMode.KEY_SCANCODE;
    private static final String KEY_OPLUS_REFRESH_RATE_LOCK =
            OplusRefreshRateLease.KEY_ENABLED;
    private static final String KEY_KEYBOARD_FLOATING = "keyboard_floating";
    private static final String KEY_LANDSCAPE_SPLIT_ARC =
            VirtualKeyboardView.KEY_LANDSCAPE_SPLIT_ARC;
    private static final String KEY_KEYBOARD_HANDEDNESS =
            VirtualKeyboardView.KEY_KEYBOARD_HANDEDNESS;
    private static final String KEY_KEYBOARD_THEME = VirtualKeyboardView.KEY_KEYBOARD_THEME;
    private static final String KEY_HAPTIC_FEEDBACK = VirtualKeyboardView.KEY_HAPTIC_FEEDBACK;
    private static final String KEY_USE_HUD_OVERLAY = "use_hud_overlay";
    private static final String KEY_HUD_LAYOUT_PROFILE = "hud_layout_profile_v2";
    private static final String KEY_NOTIFICATION_ENABLED = "settings_notification";
    private static final String KEY_ORIENTATION = "screen_orientation";
    private static final String[] ORIENTATION_VALUES = {"default", "landscape", "portrait"};
    private static final String DEFAULT_SOCKET_PATH = "/data/local/tmp/display_daemon.sock";
    private static final int UNBOUND = -1;

    // ===== 新增：触摸板 Key =====
    private static final String KEY_TOUCHPAD_MODE = "touchpad_mode";
    private static final String KEY_MOUSE_ACCEL = "mouse_speed";
    private static final String KEY_POINTER_CAPTURE = "pointer_capture";
    private static final String KEY_SCROLL_SPEED = "scroll_speed";
    private static final String KEY_SCROLL_REVERSE = "scroll_reverse";
    private static final String KEY_SCROLL_THRESHOLD = "touchpad_scroll_threshold";
    private static final String KEY_MOVE_THRESHOLD = "touchpad_move_threshold";
    private static final String KEY_GESTURE_SCALE = "touchpad_gesture_scale";
    private static final String KEY_DISABLE_MULTI_FINGER_GESTURES =
            "disable_multi_finger_gestures";
    private static final String KEY_PAD_TAP = "pad_tap";
    private static final String KEY_PAD_SCROLL_GUARD_MS = "pad_scroll_guard_ms";
    private static final String KEY_PAD_DEBUG = "pad_debug";

    // Latency presets: target buffer in ms (0 = auto). The user-visible labels live
    // in the R.array.latency_labels string-array, parallel to this array.
    private static final int[] LATENCY_MS = {0, 1, 3, 5, 10, 20};

    // Which secondary page is on screen. Back walks up to the parent page;
    // Back from HOME exits the activity.
    private enum Page {
        HOME, KEYBOARD, TOUCHPAD, CONNECTION, RESOLUTION, GENERAL,
        IMMERSIVE, IMMERSIVE_INPUTS, PROJECTION
    }
    private Page currentPage = Page.HOME;
    private ProjectionController observedProjection;
    private Runnable projectionObserver;

    /**
     * Where Back goes from each page. Immersive inputs is reached from the
     * Immersive page, so it returns there rather than all the way home.
     */
    private static Page parentOf(Page page) {
        if (page == Page.IMMERSIVE_INPUTS)
            return Page.IMMERSIVE;
        return Page.HOME;
    }

    /**
     * Bumped whenever the immersive-inputs page is rebuilt. The discovery and
     * status lookups are asynchronous, and an answer that arrives after the user
     * has left the page must not touch the view hierarchy it was built for.
     */
    private int immersivePageToken;

    /**
     * The last discovery and occupancy answers, kept so the rows can be redrawn
     * the moment a setting changes. Without them, flipping "choose automatically"
     * would save the preference and leave the checkboxes exactly as they were —
     * disabled — until the user left the page and came back.
     */
    private List<InputGrab.DiscoveredDevice> immersiveDevices;
    private GoldInputStatusClient.Result immersiveGold;

    // The key-binding row currently counting down, if any: it gets the next key
    // press. The rows themselves live in the page's view hierarchy.
    private KeyBinding listeningBinding;
    private final KeyPresses bindingPresses = new KeyPresses();

    // Custom extra-keys layout editor (JSON), and the SAF file-picker request code.
    private static final int REQ_EXPORT_HUD_LAYOUT = 2002;
    private static final int REQ_IMPORT_HUD_LAYOUT = 2003;
    private String pendingHudExport;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) pendingHudExport = savedInstanceState.getString("pending_hud_export");
        if (getIntent().getBooleanExtra(ProjectionController.EXTRA_SHOW_SETTINGS, false)
                || (savedInstanceState != null && savedInstanceState.getBoolean("projection_page")))
            showProjectionPage();
        else
            showHome();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("pending_hud_export", pendingHudExport);
        outState.putBoolean("projection_page", currentPage == Page.PROJECTION);
    }

    // ============================================================
    // Navigation: a home list of categories, each opening a page.
    // Every page is a fresh LinearLayout wrapped by setContent().
    // ============================================================

    // Wrap `content` in the standard white ScrollView, apply edge-to-edge insets,
    // and install it. Reused by the home list and every secondary page.
    private void setContent(final LinearLayout content) {
        stopObservingProjection();
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.addView(content);
        setContentView(scroll);

        // Edge-to-edge is enforced on Android 15+ (targetSdk 36): the system no
        // longer auto-resizes the window for the IME, so a manifest "adjustResize"
        // is ignored and the soft keyboard overlaps the bottom EditTexts. Take over
        // inset handling and pad the scrollable content by the system-bar + IME
        // insets ourselves, so the ScrollView can scroll the focused field above
        // the keyboard. Base padding (dp(24)) is preserved on all edges.
        getWindow().setDecorFitsSystemWindows(false);
        final int base = dp(24);
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets in = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(base + in.left, base + in.top,
                         base + in.right, base + in.bottom);
            return insets;
        });
    }

    private void showHome() {
        stopListening();
        currentPage = Page.HOME;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(R.string.settings_title);
        title.setTextSize(24);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.START);
        title.setPadding(0, 0, 0, dp(24));
        root.addView(title);

        addCategoryRow(root, R.string.cat_keyboard_title,
            R.string.cat_keyboard_subtitle, this::showKeyboardPage);
        addCategoryRow(root, R.string.cat_touchpad_title,
            R.string.cat_touchpad_subtitle, this::showTouchpadPage);
        addCategoryRow(root, R.string.section_connection,
            R.string.cat_connection_subtitle, this::showConnectionPage);
        addCategoryRow(root, R.string.section_resolution,
            R.string.cat_resolution_subtitle, this::showResolutionPage);
        addCategoryRow(root, R.string.projection_title,
            R.string.projection_settings_description, this::showProjectionPage);
        addCategoryRow(root, R.string.cat_immersive_title,
            R.string.cat_immersive_subtitle, this::showImmersivePage);
        addCategoryRow(root, R.string.cat_general_title,
            R.string.cat_general_subtitle, this::showGeneralPage);

        // Build version, injected from git at build time (see app/build.gradle).
        TextView version = new TextView(this);
        version.setText(BuildConfig.VERSION_NAME
            + " (" + BuildConfig.VERSION_CODE + ")");
        version.setTextSize(12);
        version.setGravity(Gravity.START);
        version.setPadding(0, dp(24), 0, 0);
        version.setAlpha(0.5f);
        root.addView(version);

        setContent(root);
    }

    // A tappable "title / subtitle ›" row plus a hairline divider.
    private void addCategoryRow(LinearLayout parent, int titleRes, int subtitleRes,
                                final Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(16), 0, dp(16));
        row.setClickable(true);
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(
                android.R.attr.selectableItemBackground, tv, true)) {
            row.setBackgroundResource(tv.resourceId);
        }
        row.setOnClickListener(v -> onClick.run());

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView t = new TextView(this);
        t.setText(titleRes);
        t.setTextSize(18);
        t.setTextColor(Color.BLACK);
        texts.addView(t);

        TextView s = new TextView(this);
        s.setText(subtitleRes);
        s.setTextSize(13);
        s.setTextColor(Color.GRAY);
        s.setPadding(0, dp(2), 0, 0);
        texts.addView(s);

        row.addView(texts);

        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextSize(22);
        chevron.setTextColor(Color.GRAY);
        row.addView(chevron);

        parent.addView(row);

        View divider = new View(this);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        divider.setBackgroundColor(0xFFE0E0E0);
        parent.addView(divider);
    }

    // A fresh page root with a back link and a bold page title.
    private LinearLayout newPage(int titleRes) {
        stopListening();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        TextView back = new TextView(this);
        back.setText(R.string.nav_back);
        back.setTextSize(16);
        back.setTextColor(0xFF1565C0);
        back.setPadding(0, 0, 0, dp(12));
        back.setClickable(true);
        back.setOnClickListener(v -> showPage(parentOf(currentPage)));
        root.addView(back);

        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextSize(24);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.START);
        title.setPadding(0, 0, 0, dp(24));
        root.addView(title);

        return root;
    }

    /** Dispatches to a page by enum, for nested Back navigation. */
    private void showPage(Page page) {
        switch (page) {
            case KEYBOARD: showKeyboardPage(); break;
            case TOUCHPAD: showTouchpadPage(); break;
            case CONNECTION: showConnectionPage(); break;
            case RESOLUTION: showResolutionPage(); break;
            case GENERAL: showGeneralPage(); break;
            case IMMERSIVE: showImmersivePage(); break;
            case IMMERSIVE_INPUTS: showImmersiveInputsPage(); break;
            case PROJECTION: showProjectionPage(); break;
            case HOME:
            default: showHome(); break;
        }
    }

    private void showKeyboardPage() {
        currentPage = Page.KEYBOARD;
        LinearLayout root = newPage(R.string.cat_keyboard_title);
        buildVirtualKeyboardSection(root);
        buildAccessibilitySection(root);
        setContent(root);
    }

    private void showTouchpadPage() {
        currentPage = Page.TOUCHPAD;
        LinearLayout root = newPage(R.string.cat_touchpad_title);
        buildTouchpadSection(root);
        setContent(root);
    }

    private void showConnectionPage() {
        currentPage = Page.CONNECTION;
        LinearLayout root = newPage(R.string.section_connection);
        addConnectionSection(root);
        setContent(root);
    }

    private void showResolutionPage() {
        currentPage = Page.RESOLUTION;
        LinearLayout root = newPage(R.string.section_resolution);
        addResolutionSection(root);
        addHdrSection(root);
        setContent(root);
    }

    private void showGeneralPage() {
        currentPage = Page.GENERAL;
        LinearLayout root = newPage(R.string.cat_general_title);
        buildOrientationSection(root);
        buildNotificationSection(root);
        setContent(root);
    }

    private void showProjectionPage() {
        currentPage = Page.PROJECTION;
        int task = getIntent().getIntExtra(ProjectionController.EXTRA_CONTROLLER_TASK, -1);
        ProjectionController controller = MainActivity.projectionForTask(task);
        Display local = controller == null ? getDisplay() : controller.controllerDisplay();
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        LinearLayout root = newPage(R.string.projection_title);
        Switch toggle = new Switch(this);
        toggle.setText(R.string.projection_title);
        root.addView(toggle);
        Button target = new Button(this);
        root.addView(target);
        ProjectionRefreshRate refresh = new ProjectionRefreshRate(this, prefs,
                mode -> controller == null || controller.canUseProjectionMode(mode),
                rate -> {
                    if (controller != null)
                        controller.setPreferredRefreshRate(rate);
                });
        root.addView(refresh);
        TextView status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);
        setContent(root);

        String key = ProjectionController.KEY_DISPLAY;
        Runnable update = () -> {
            String preference = prefs.getString(key, "");
            Display selected = ProjectionController.select(ProjectionController.choices(this, local), preference);
            boolean requested = controller != null && controller.isRequested();
            refresh.update(requested ? controller.projectionDisplay() : selected,
                    requested ? controller.hardwareRefreshRate() : 0);
            toggle.setChecked(requested);
            toggle.setEnabled(requested || (controller != null && controller.isAvailable() && selected != null));
            target.setEnabled(!requested);
            String name = preference.isEmpty() ? getString(R.string.projection_automatic)
                    : preference.substring(preference.indexOf(':') + 1);
            target.setText(getString(R.string.projection_target, name));
            if (controller == null || !controller.isAvailable())
                status.setText(R.string.projection_open_desktop);
            else if (controller.isProjecting())
                status.setText(getString(R.string.projection_status_active, controller.displayName()));
            else if (requested)
                status.setText(R.string.projection_starting);
            else
                status.setText(selected == null ? R.string.projection_no_display : R.string.projection_status_idle);
        };
        toggle.setOnClickListener(v -> {
            if (controller == null)
                return;
            if (toggle.isChecked())
                controller.start(this, prefs.getString(key, ""), prefs.getInt(ProjectionRefreshRate.KEY, 0));
            else
                controller.stop();
            update.run();
        });
        target.setOnClickListener(v -> {
            List<Display> choices = ProjectionController.choices(this, local);
            String[] labels = new String[choices.size() + 1];
            labels[0] = getString(R.string.projection_automatic);
            for (int i = 0; i < choices.size(); i++)
                labels[i + 1] = getString(R.string.projection_display_label,
                        choices.get(i).getName(), choices.get(i).getDisplayId());
            new AlertDialog.Builder(this).setTitle(R.string.projection_select_display)
                    .setItems(labels, (dialog, item) -> {
                        prefs.edit().putString(key, item == 0 ? ""
                                : ProjectionController.displayKey(choices.get(item - 1))).apply();
                        update.run();
                    }).show();
        });
        if (controller != null) {
            observedProjection = controller;
            projectionObserver = update;
            controller.observe(update);
        }
        update.run();
    }

    private void stopObservingProjection() {
        if (observedProjection != null) {
            observedProjection.unobserve(projectionObserver);
            observedProjection = null;
            projectionObserver = null;
        }
    }

    @Override
    protected void onDestroy() {
        stopObservingProjection();
        super.onDestroy();
    }

    // ============================================================
    // Immersive page and its input-source page
    // ============================================================

    private void showImmersivePage() {
        currentPage = Page.IMMERSIVE;
        LinearLayout root = newPage(R.string.cat_immersive_title);
        buildImmersiveSection(root);
        addCategoryRow(root, R.string.immersive_inputs_title,
            R.string.immersive_inputs_subtitle, this::showImmersiveInputsPage);
        setContent(root);
    }

    private void showImmersiveInputsPage() {
        currentPage = Page.IMMERSIVE_INPUTS;
        // Any lookup still in flight belongs to the page being replaced, and the
        // answers it was going to fill in belong to it too.
        final int token = ++immersivePageToken;
        immersiveDevices = null;
        immersiveGold = null;

        LinearLayout root = newPage(R.string.immersive_inputs_title);
        addSectionHeader(root, R.string.section_immersive_inputs_source, dp(8));

        ImmersiveInputSource source = ImmersiveInputSource.read(
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE));

        // Three ways to get input, in the order the string-array lists them.
        final ImmersiveInputSource[] sources = ImmersiveInputSource.ORDER;
        int selectedIndex = source.menuIndex();

        Spinner sourcePicker = new Spinner(this);
        // Which sources need the Gold module, resolved once: it is a device
        // lookup, not a preference read.
        final boolean goldAvailable = GoldKeyboard.goldKeyboardPresent(this);
        final boolean[] sourceUsable = new boolean[sources.length];
        for (int index = 0; index < sources.length; index++)
            sourceUsable[index] = sources[index].isAvailable(this);
        // The unavailable ones stay on the list, greyed and unselectable. An
        // option that vanished would leave the user wondering where it went;
        // an option that can be picked but does nothing is worse than both.
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
            android.R.layout.simple_spinner_item,
            getResources().getStringArray(R.array.immersive_source_options)) {
            @Override
            public boolean isEnabled(int position) {
                return position >= 0 && position < sourceUsable.length && sourceUsable[position];
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                return greyWhenUnusable(super.getView(position, convertView, parent), position);
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                return greyWhenUnusable(
                        super.getDropDownView(position, convertView, parent), position);
            }

            private View greyWhenUnusable(View row, int position) {
                if (row instanceof TextView)
                    ((TextView) row).setTextColor(isEnabled(position) ? Color.BLACK : Color.GRAY);
                row.setEnabled(isEnabled(position));
                return row;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sourcePicker.setAdapter(adapter);
        // Set before the listener, so restoring the stored value does not look
        // like the user changing it.
        sourcePicker.setSelection(selectedIndex);
        root.addView(sourcePicker);

        TextView sourceHint = new TextView(this);
        sourceHint.setText(sourceHintFor(source));
        sourceHint.setTextSize(13);
        sourceHint.setTextColor(Color.GRAY);
        sourceHint.setPadding(0, 0, 0, dp(8));
        root.addView(sourceHint);

        // While the panel is grabbed the HUD would otherwise be dead: every
        // touch goes to the desktop. This lets the on-screen controls stay live.
        SharedPreferences inputPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        Switch hudTouchSwitch = new Switch(this);
        hudTouchSwitch.setText(R.string.immersive_hud_touch_switch);
        hudTouchSwitch.setTextSize(14);
        hudTouchSwitch.setPadding(0, 0, 0, 0);
        hudTouchSwitch.setChecked(inputPrefs.getBoolean(ImmersiveMode.KEY_HUD_TOUCH,
                ImmersiveMode.DEFAULT_HUD_TOUCH));
        hudTouchSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(ImmersiveMode.KEY_HUD_TOUCH, checked).apply());
        root.addView(hudTouchSwitch);

        TextView hudTouchHint = new TextView(this);
        hudTouchHint.setText(R.string.immersive_hud_touch_hint);
        hudTouchHint.setTextSize(13);
        hudTouchHint.setTextColor(Color.GRAY);
        hudTouchHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(hudTouchHint);

        sourcePicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= sources.length)
                    return;
                ImmersiveInputSource picked = sources[position];
                // A Spinner applies its selection during layout, not when
                // setSelection is called, so this fires once for the value the
                // page was built with as well. Acting on that would rebuild the
                // page, build another Spinner, and fire again -- a loop that
                // also spawns a process each time round. Nothing to do unless
                // the user actually picked something else.
                if (picked == ImmersiveInputSource.read(
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)))
                    return;
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(ImmersiveInputSource.KEY_PREFERENCE, picked.preferenceValue)
                    .apply();
                // Rebuild so the page describes the source now selected, and
                // nothing else.
                showImmersiveInputsPage();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        setContent(root);
        // Gold output is discovered by identity; only physical nodes need a picker.
        if (source == ImmersiveInputSource.EXISTING_UINPUT_BUS) {
            Switch autoEnter = new Switch(this);
            autoEnter.setText(R.string.immersive_auto_enter);
            autoEnter.setTextSize(14);
            autoEnter.setChecked(getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(ImmersiveInputController.KEY_AUTO_ENTER, false));
            autoEnter.setOnCheckedChangeListener((v, checked) ->
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putBoolean(ImmersiveInputController.KEY_AUTO_ENTER, checked).apply());
            root.addView(autoEnter);

            TextView autoHint = new TextView(this);
            autoHint.setText(R.string.immersive_auto_enter_hint);
            autoHint.setTextSize(13);
            autoHint.setTextColor(Color.GRAY);
            autoHint.setPadding(0, 0, 0, dp(8));
            root.addView(autoHint);

            addSectionHeader(root, R.string.section_immersive_inputs_scope, dp(16));
            TextView scope = new TextView(this);
            scope.setText(R.string.immersive_inputs_bus_scope);
            scope.setTextSize(13);
            scope.setTextColor(Color.GRAY);
            root.addView(scope);
        } else {
            buildDirectNodeSection(root, token);
        }
    }

    /** The line under the source picker, describing the source it names. */
    private int sourceHintFor(ImmersiveInputSource source) {
        switch (source) {
            case EXISTING_UINPUT_BUS:
                return R.string.immersive_inputs_bus_hint;
            case DIRECT_PLUS_GOLD_KEYBOARD:
                return R.string.immersive_inputs_combined_hint;
            case DIRECT_EVENT_NODES:
            default:
                return R.string.immersive_inputs_direct_blurb;
        }
    }

    private void buildDirectNodeSection(LinearLayout root, final int token) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        addSectionHeader(root, R.string.section_immersive_inputs_direct, dp(16));

        Switch autoSwitch = new Switch(this);
        autoSwitch.setText(R.string.immersive_inputs_auto);
        autoSwitch.setTextSize(14);
        autoSwitch.setChecked(ImmersiveInputSource.isAutomatic(prefs));
        root.addView(autoSwitch);

        final TextView status = new TextView(this);
        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        autoSwitch.setOnCheckedChangeListener((v, checked) -> {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(ImmersiveInputSource.KEY_AUTO, checked).apply();
            // The rows below are what the setting acts on, so they have to follow
            // it now — not on the next visit to the page.
            renderImmersiveInputRows(status, list);
        });

        TextView directHint = new TextView(this);
        directHint.setText(R.string.immersive_inputs_direct_hint);
        directHint.setTextSize(13);
        directHint.setTextColor(Color.GRAY);
        root.addView(directHint);

        status.setText(R.string.immersive_inputs_loading);
        status.setTextSize(13);
        status.setPadding(0, dp(12), 0, dp(6));
        root.addView(status);
        root.addView(list);

        loadImmersiveInputs(token, status, list);
    }

    /** Redraws the rows from the answers already in hand, without asking again. */
    private void renderImmersiveInputRows(TextView status, LinearLayout list) {
        if (immersiveDevices == null)
            return;
        showImmersiveInputRows(status, list, immersiveDevices, immersiveGold);
    }

    /** The device type, in the same terms Gold's own list uses. */
    private String deviceTypeLabel(InputGrab.DiscoveredDevice device) {
        switch (device.cls) {
            case InputGrab.CLASS_TOUCHSCREEN:
                return getString(R.string.device_class_touchscreen);
            case InputGrab.CLASS_TOUCHPAD:
                return getString(R.string.device_class_touchpad);
            case InputGrab.CLASS_MOUSE:
                return getString(R.string.device_class_mouse);
            case InputGrab.CLASS_GAMEPAD:
                return getString(R.string.device_class_gamepad);
            case InputGrab.CLASS_KEYBOARD:
            default:
                // A node that merely carries a few keys — gpio-keys, a powerkey —
                // is not the keyboard anyone types on, and labelling it as one
                // makes the list harder to read than no label at all.
                return getString(device.alphaKeys
                    ? R.string.device_class_keyboard
                    : R.string.device_class_keys);
        }
    }

    /** How the device is attached — the same distinction Gold's list draws. */
    private String deviceBusLabel(InputGrab.DiscoveredDevice device) {
        switch (device.bus) {
            case InputGrab.BUS_USB:
                return getString(R.string.bus_usb);
            case InputGrab.BUS_BLUETOOTH:
                return getString(R.string.bus_bluetooth);
            case InputGrab.BUS_VIRTUAL:
                return getString(R.string.bus_virtual);
            case 0:  // panel and platform devices report no bus at all
            case InputGrab.BUS_I8042:
            case InputGrab.BUS_HOST:
                return getString(R.string.bus_builtin);
            case InputGrab.BUS_I2C:
                return getString(R.string.bus_i2c);
            case InputGrab.BUS_SPI:
                return getString(R.string.bus_spi);
            default:
                return getString(R.string.bus_other,
                    String.format(Locale.ROOT, "%04x", device.bus));
        }
    }

    /**
     * Looks up the nodes and Gold's occupancy off the main thread, then fills the
     * page in. Both answers are needed before anything can be shown: the nodes to
     * list, and what Gold holds so those rows can be shown as taken.
     */
    private void loadImmersiveInputs(final int token, final TextView status,
                                     final LinearLayout list) {
        final Context appContext = getApplicationContext();
        Thread worker = new Thread(() -> {
            final List<InputGrab.DiscoveredDevice> devices =
                InputGrab.discoverDevices(appContext);
            final GoldInputStatusClient.Result gold = new GoldInputStatusClient(
                new GoldController(new SuCommand.SuRunner(), GoldController.DEFAULT_CONTROLLER,
                    new SecureRandom())).query();
            runOnUiThread(() -> {
                // The page may have been rebuilt or left while this was in
                // flight; its views are gone and must not be touched.
                if (token != immersivePageToken)
                    return;
                showImmersiveInputRows(status, list, devices, gold);
            });
        }, "anland-immersive-discovery");
        worker.setDaemon(true);
        worker.start();
    }

    private void showImmersiveInputRows(TextView status, LinearLayout list,
                                        List<InputGrab.DiscoveredDevice> devices,
                                        GoldInputStatusClient.Result gold) {
        immersiveDevices = devices;
        immersiveGold = gold;
        list.removeAllViews();

        if (devices == null) {
            status.setText(R.string.immersive_inputs_unavailable);
            return;
        }

        // Only a verified snapshot may mark anything as Gold's. An unreadable
        // Gold marks nothing and says so, rather than looking like an idle Gold.
        //
        // The whole claimed set, not just the held node: a keyboard offered over
        // two transports is Gold's whichever one it happens to be holding.
        Set<String> occupied = new LinkedHashSet<>();
        if (gold.state == GoldInputStatusClient.State.VERIFIED)
            occupied.addAll(gold.snapshot.claimed);

        if (gold.state == GoldInputStatusClient.State.UNKNOWN)
            status.setText(R.string.immersive_inputs_unknown);
        else if (devices.isEmpty())
            status.setText(R.string.immersive_inputs_none);
        else
            status.setText(R.string.immersive_inputs_found);

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        boolean automatic = ImmersiveInputSource.isAutomatic(prefs);
        Set<String> saved = ImmersiveInputSource.savedNodes(prefs);
        final Set<String> selected = new TreeSet<>(saved);

        // Power, volume and the other button nodes are not offered at all: they
        // belong to Android's own wake and volume paths, and a row nobody should
        // ever tick is worse than no row.
        List<InputGrab.DiscoveredDevice> visible = new ArrayList<>();
        for (InputGrab.DiscoveredDevice device : devices) {
            if (InputGrab.isVisible(device))
                visible.add(device);
        }
        if (visible.isEmpty()) {
            status.setText(R.string.immersive_inputs_none);
            return;
        }

        for (InputGrab.DiscoveredDevice device : visible) {
            boolean held = occupied.contains(device.node);
            CheckBox row = new CheckBox(this);
            String label = device.node + "  ·  " + device.name
                + "  ·  " + deviceTypeLabel(device)
                + "  ·  " + deviceBusLabel(device);
            if (!InputGrab.isSelectable(device)) {
                row.setText(getString(R.string.immersive_inputs_system_power, label));
                row.setChecked(false);
                row.setEnabled(false);
            } else if (held) {
                // Gold's. Deliberately not ticked: a tick reads as "you selected
                // this", which is the opposite of what the row means. It is
                // marked as unavailable instead.
                row.setText(getString(R.string.immersive_inputs_occupied, label));
                row.setChecked(false);
                row.setEnabled(false);
            } else if (automatic) {
                // Show what automatic selection is about to take. Leaving these
                // blank next to a switch that says "choose automatically" tells
                // the user nothing about what is going to be taken from Android.
                row.setText(label);
                row.setChecked(true);
                row.setEnabled(false);
            } else {
                row.setText(label);
                row.setChecked(selected.contains(device.node));
                row.setEnabled(true);
                row.setOnCheckedChangeListener((v, isChecked) -> {
                    if (isChecked)
                        selected.add(device.node);
                    else
                        selected.remove(device.node);
                    saveSelectedNodes(selected);
                });
            }
            list.addView(row);
        }

        // Saved intent that the current occupancy cannot honour is still the
        // user's intent. Show the difference; never rewrite what they saved.
        Set<String> effective = new TreeSet<>(saved);
        effective.removeAll(occupied);
        if (!saved.isEmpty() && effective.isEmpty()) {
            addNote(list, getString(R.string.immersive_inputs_all_filtered));
        } else if (effective.size() != saved.size()) {
            addNote(list, getString(R.string.immersive_inputs_remembered,
                TextUtils.join(", ", new TreeSet<>(saved)),
                TextUtils.join(", ", effective)));
        }
    }

    private void addNote(LinearLayout parent, String text) {
        TextView note = new TextView(this);
        note.setText(text);
        note.setTextSize(13);
        note.setTextColor(0xFFC62828);
        note.setPadding(0, dp(12), 0, 0);
        parent.addView(note);
    }

    /** Persists the selection sorted, so the stored value never depends on row order. */
    private void saveSelectedNodes(Set<String> nodes) {
        StringBuilder value = new StringBuilder();
        for (String node : new TreeSet<>(nodes)) {
            if (value.length() > 0)
                value.append(',');
            value.append(node);
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(ImmersiveInputSource.KEY_NODES, value.toString())
            .apply();
    }

    @Override
    public void onBackPressed() {
        // While listening for a key binding, let onKeyDown capture the Back key
        // instead of navigating back.
        if (listeningBinding != null) return;
        if (currentPage != Page.HOME) {
            showPage(parentOf(currentPage));
        } else {
            super.onBackPressed();
        }
    }

    // ============================================================
    // Keyboard & Keys page sections
    // ============================================================

    private void buildVirtualKeyboardSection(LinearLayout root) {
        addSectionHeader(root, R.string.section_virtual_keyboard, 0);
        // Constructing the row appends it to `root`.
        new KeyBinding(root, false, R.string.bind_key_button);

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        Switch splitKeyboardSwitch = new Switch(this);
        splitKeyboardSwitch.setText(R.string.landscape_split_keyboard);
        splitKeyboardSwitch.setTextSize(14);
        splitKeyboardSwitch.setPadding(0, dp(8), 0, 0);
        splitKeyboardSwitch.setChecked(prefs.getBoolean(KEY_LANDSCAPE_SPLIT_ARC, true));
        splitKeyboardSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_LANDSCAPE_SPLIT_ARC, checked).apply());
        root.addView(splitKeyboardSwitch);

        TextView splitKeyboardHint = new TextView(this);
        splitKeyboardHint.setText(R.string.landscape_split_keyboard_hint);
        splitKeyboardHint.setTextSize(12);
        splitKeyboardHint.setTextColor(Color.GRAY);
        splitKeyboardHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(splitKeyboardHint);

        Button customizeWingsButton = new Button(this);
        customizeWingsButton.setText(R.string.customize_keyboard_wings);
        customizeWingsButton.setOnClickListener(v -> KeyboardWingsDialog.show(this, null));
        root.addView(customizeWingsButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView handednessLabel = new TextView(this);
        handednessLabel.setText(R.string.keyboard_handedness);
        handednessLabel.setTextSize(14);
        handednessLabel.setPadding(0, dp(8), 0, dp(4));
        root.addView(handednessLabel);
        Spinner handednessSpinner = new Spinner(this);
        ArrayAdapter<CharSequence> handednessAdapter = ArrayAdapter.createFromResource(
                this, R.array.keyboard_handedness_options, android.R.layout.simple_spinner_item);
        handednessAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        handednessSpinner.setAdapter(handednessAdapter);
        handednessSpinner.setSelection("right".equals(
                prefs.getString(KEY_KEYBOARD_HANDEDNESS, "left")) ? 1 : 0);
        handednessSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(KEY_KEYBOARD_HANDEDNESS, position == 1 ? "right" : "left")
                    .apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        root.addView(handednessSpinner);

        TextView themeLabel = new TextView(this);
        themeLabel.setText(R.string.keyboard_theme);
        themeLabel.setTextSize(14);
        themeLabel.setPadding(0, dp(8), 0, dp(4));
        root.addView(themeLabel);
        Spinner themeSpinner = new Spinner(this);
        ArrayAdapter<CharSequence> themeAdapter = ArrayAdapter.createFromResource(
                this, R.array.keyboard_theme_options, android.R.layout.simple_spinner_item);
        themeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        themeSpinner.setAdapter(themeAdapter);
        themeSpinner.setSelection(Math.max(VirtualKeyboardView.THEME_FILLED,
                Math.min(VirtualKeyboardView.THEME_TRANSPARENT_FULL,
                        prefs.getInt(KEY_KEYBOARD_THEME, VirtualKeyboardView.THEME_FILLED))));
        themeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(KEY_KEYBOARD_THEME, position).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        root.addView(themeSpinner);

        Switch hapticSwitch = new Switch(this);
        hapticSwitch.setText(R.string.keyboard_haptic_feedback);
        hapticSwitch.setTextSize(14);
        hapticSwitch.setPadding(0, dp(8), 0, 0);
        hapticSwitch.setChecked(prefs.getBoolean(KEY_HAPTIC_FEEDBACK, true));
        hapticSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_HAPTIC_FEEDBACK, checked).apply());
        root.addView(hapticSwitch);

        Switch raiseDesktopSwitch = new Switch(this);
        raiseDesktopSwitch.setText(R.string.raise_desktop_for_soft_keyboard);
        raiseDesktopSwitch.setTextSize(14);
        raiseDesktopSwitch.setPadding(0, dp(8), 0, 0);
        raiseDesktopSwitch.setChecked(!prefs.getBoolean(KEY_KEYBOARD_FLOATING, false));
        raiseDesktopSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_KEYBOARD_FLOATING, !checked).apply());
        root.addView(raiseDesktopSwitch);

        TextView raiseDesktopHint = new TextView(this);
        raiseDesktopHint.setText(R.string.raise_desktop_for_soft_keyboard_hint);
        raiseDesktopHint.setTextSize(12);
        raiseDesktopHint.setTextColor(Color.GRAY);
        raiseDesktopHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(raiseDesktopHint);

        Switch hudSwitch = new Switch(this);
        hudSwitch.setText(R.string.hud_controls_switch);
        hudSwitch.setTextSize(14);
        hudSwitch.setPadding(0, dp(16), 0, 0);
        hudSwitch.setChecked(prefs.getBoolean(KEY_USE_HUD_OVERLAY, true));
        hudSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_USE_HUD_OVERLAY, checked).apply());
        root.addView(hudSwitch);

        TextView hudHint = new TextView(this);
        hudHint.setText(R.string.hud_controls_hint);
        hudHint.setTextSize(12);
        hudHint.setTextColor(Color.GRAY);
        hudHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(hudHint);

        Button editHudButton = new Button(this);
        editHudButton.setText(R.string.hud_edit_layout);
        editHudButton.setOnClickListener(v -> {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putBoolean(KEY_USE_HUD_OVERLAY, true)
                    .apply();
            startActivity(new Intent(this, HudEditorActivity.class));
        });
        root.addView(editHudButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button exportHudButton = new Button(this);
        exportHudButton.setText(R.string.hud_export_layout);
        exportHudButton.setOnClickListener(v -> exportHudLayout());
        root.addView(exportHudButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button importHudButton = new Button(this);
        importHudButton.setText(R.string.hud_import_layout);
        importHudButton.setOnClickListener(v -> importHudLayout());
        root.addView(importHudButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /**
     * Immersive mode: a root helper takes the touchscreen, keyboard and pointer
     * away from Android for as long as the session lasts, so every input goes to
     * the Linux desktop instead. The switch is a safety gate rather than the
     * feature itself — with it off the bound key does nothing — and the binding
     * below records the key's raw scan code, which is the only thing the root
     * helper can compare while Android is no longer in the loop.
     */
    private void buildImmersiveSection(LinearLayout root) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        addSectionHeader(root, R.string.section_immersive, dp(24));

        Switch immersiveSwitch = new Switch(this);
        immersiveSwitch.setText(R.string.immersive_switch);
        immersiveSwitch.setTextSize(14);
        immersiveSwitch.setPadding(0, 0, 0, 0);
        immersiveSwitch.setChecked(prefs.getBoolean(KEY_IMMERSIVE_ENABLED, false));
        immersiveSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_IMMERSIVE_ENABLED, checked).apply());
        root.addView(immersiveSwitch);

        TextView immersiveHint = new TextView(this);
        immersiveHint.setText(R.string.immersive_hint);
        immersiveHint.setTextSize(12);
        immersiveHint.setTextColor(Color.GRAY);
        immersiveHint.setPadding(0, dp(4), 0, dp(12));
        root.addView(immersiveHint);

        Switch refreshRateSwitch = new Switch(this);
        refreshRateSwitch.setText(R.string.immersive_oplus_refresh_rate_switch);
        refreshRateSwitch.setTextSize(14);
        refreshRateSwitch.setChecked(prefs.getBoolean(KEY_OPLUS_REFRESH_RATE_LOCK,
                OplusRefreshRateLease.DEFAULT_ENABLED));
        refreshRateSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_OPLUS_REFRESH_RATE_LOCK, checked).apply());
        root.addView(refreshRateSwitch);

        TextView refreshRateHint = new TextView(this);
        refreshRateHint.setText(R.string.immersive_oplus_refresh_rate_hint);
        refreshRateHint.setTextSize(12);
        refreshRateHint.setTextColor(Color.GRAY);
        refreshRateHint.setPadding(0, dp(4), 0, dp(12));
        root.addView(refreshRateHint);

        // Constructing the row appends it to `root`.
        new KeyBinding(root, true, R.string.bind_immersive_key_button);
    }

    private void addSectionHeader(LinearLayout root, int titleRes, int topPadding) {
        TextView header = new TextView(this);
        header.setText(titleRes);
        header.setTextSize(16);
        header.setTypeface(null, Typeface.BOLD);
        header.setPadding(0, topPadding, 0, dp(8));
        root.addView(header);
    }

    /**
     * One "bind a key" row: a status line plus a button that listens for the next
     * key press for five seconds. Both bindings on this page use it, so the
     * listening state lives per row instead of on the activity.
     */
    private final class KeyBinding {
        private final boolean immersive;
        private final String keyPref;
        private final String scanPref;
        private final String chordPref;
        private final String labelPref;
        private final int buttonLabelRes;
        private final Button button;
        private final TextView status;
        private CountDownTimer timer;
        private final LinkedHashMap<Long, KeyEvent> held = new LinkedHashMap<>();
        private boolean attempted;
        private boolean invalidChord;

        KeyBinding(LinearLayout root, boolean immersive, int buttonLabelRes) {
            this.immersive = immersive;
            keyPref = immersive ? KEY_IMMERSIVE_KEYCODE : MainActivity.KEY_BOUND_KEYCODE;
            scanPref = immersive ? KEY_IMMERSIVE_SCANCODE : MainActivity.KEY_BOUND_SCANCODE;
            chordPref = immersive ? ImmersiveMode.KEY_CHORD : MainActivity.KEY_BOUND_CHORD;
            labelPref = immersive ? ImmersiveMode.KEY_CHORD_LABEL : MainActivity.KEY_BOUND_CHORD_LABEL;
            this.buttonLabelRes = buttonLabelRes;

            status = new TextView(SettingsActivity.this);
            status.setTextSize(14);
            status.setTextColor(Color.GRAY);
            status.setPadding(0, 0, 0, dp(16));
            root.addView(status);

            button = new Button(SettingsActivity.this);
            button.setText(buttonLabelRes);
            button.setOnClickListener(v -> startListening());
            root.addView(button);

            updateStatus();
        }

        private void startListening() {
            boolean wasListening = listeningBinding == this;
            stopListening();
            if (wasListening)
                return;
            listeningBinding = this;
            startCountdown();
        }

        private void startCountdown() {
            button.setText(getString(R.string.listening_countdown, 5));
            timer = new CountDownTimer(5000, 1000) {
                @Override
                public void onTick(long millisUntilFinished) {
                    button.setText(getString(R.string.listening_countdown,
                        (int) (millisUntilFinished / 1000)));
                }

                @Override
                public void onFinish() {
                    if (attempted)
                        stopListening();
                    else
                        bind(UNBOUND, UNBOUND, "", "");
                }
            }.start();
        }

        /** Stop listening without changing what is bound. */
        void cancel() {
            held.clear();
            attempted = false;
            invalidChord = false;
            stopCountdown();
            button.setText(buttonLabelRes);
        }

        private void stopCountdown() {
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
        }

        void bind(int keycode, int scancode, String chord, String label) {
            cancel();
            listeningBinding = null;
            SharedPreferences.Editor edit =
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit();
            edit.putInt(keyPref, keycode).putInt(scanPref, scancode)
                    .putString(chordPref, chord).putString(labelPref, label);
            if (immersive)
                edit.remove(ImmersiveMode.KEY_MODIFIERS);
            edit.apply();
            updateStatus();
        }

        void updateStatus() {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            int bound = prefs.getInt(keyPref, UNBOUND);
            int scan = prefs.getInt(scanPref, UNBOUND);
            KeyChord chord = KeyChord.parse(prefs.getString(chordPref, ""));
            if (chord.isBound()) {
                status.setText(getString(R.string.status_current,
                        chord.statusLabel(SettingsActivity.this, prefs.getString(labelPref, ""))));
                status.setTextColor(Color.GRAY);
                return;
            }
            if ((bound == UNBOUND && scan <= 0)
                    || (immersive && prefs.getInt(ImmersiveMode.KEY_MODIFIERS, 0) != 0)) {
                status.setText(R.string.status_current_none);
                status.setTextColor(Color.GRAY);
                return;
            }
            String name = KeyChord.statusLabel(SettingsActivity.this, bound, scan);
            // A binding that resolves to no evdev code is useless to the root
            // helper, so say so here rather than let the key quietly do nothing.
            if (immersive && resolveEvdev(bound, scan) <= 0) {
                status.setText(getString(R.string.status_current_no_scancode, name));
                status.setTextColor(0xFFC62828);  // red
                return;
            }
            status.setText(getString(R.string.status_current, name));
            status.setTextColor(Color.GRAY);
        }

        private int resolveEvdev(int keycode, int scancode) {
            return scancode > 0 ? scancode
                    : (keycode == UNBOUND ? -1 : KeyCodeMapper.getScanCode(keycode));
        }

        void onKeyDown(KeyEvent event) {
            if (!KeyPresses.isFreshDown(event)
                    || (event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN && event.getScanCode() <= 0))
                return;
            if (held.isEmpty()) {
                attempted = true;
                stopCountdown();
                button.setText(R.string.key_binding_release);
            } else if (held.values().iterator().next().getDeviceId() != event.getDeviceId()) {
                invalidChord = true;
            }
            held.putIfAbsent(KeyPresses.identity(event), new KeyEvent(event));
            invalidChord |= held.size() > KeyChord.MAX_KEYS;
        }

        void onKeyUp(KeyEvent event) {
            long key = KeyPresses.identity(event);
            KeyEvent released = held.get(key);
            if (released == null)
                return;
            if (!invalidChord && !event.isCanceled()) {
                if (held.size() == 1) {
                    bind(released.getKeyCode(), released.getScanCode(), "", "");
                    return;
                }
                ArrayList<String> codes = new ArrayList<>(held.size());
                for (KeyEvent member : held.values())
                    codes.add(Integer.toString(member.getScanCode()));
                String chord = String.join(",", codes);
                if (KeyChord.parse(chord).isBound()) {
                    bind(UNBOUND, UNBOUND, chord, KeyChord.label(held.values()));
                    return;
                }
            }

            // Let the whole rejected attempt lift before starting another one.
            held.remove(key);
            invalidChord = !held.isEmpty();
            if (!invalidChord)
                startCountdown();
        }
    }

    private void buildAccessibilitySection(LinearLayout root) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        Switch accessibilitySwitch = new Switch(this);
        accessibilitySwitch.setText(R.string.accessibility_switch);
        accessibilitySwitch.setTextSize(14);
        accessibilitySwitch.setPadding(0, dp(16), 0, 0);
        accessibilitySwitch.setChecked(prefs.getBoolean(KEY_ACCESSIBILITY_ENABLED, false));
        accessibilitySwitch.setOnCheckedChangeListener((v, checked) -> {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_ACCESSIBILITY_ENABLED, checked).apply();
            if (checked) {
                KeyInterceptor.launch(SettingsActivity.this);
            } else {
                KeyInterceptor.shutdown(false);
            }
        });
        root.addView(accessibilitySwitch);

        TextView accessibilityHint = new TextView(this);
        accessibilityHint.setText(R.string.accessibility_hint);
        accessibilityHint.setTextSize(12);
        accessibilityHint.setTextColor(Color.GRAY);
        accessibilityHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(accessibilityHint);
    }

    private void buildOrientationSection(LinearLayout root) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        TextView header = new TextView(this);
        header.setText(R.string.section_orientation);
        header.setTextSize(16);
        header.setTypeface(null, Typeface.BOLD);
        header.setPadding(0, 0, 0, dp(8));
        root.addView(header);

        TextView label = new TextView(this);
        label.setText(R.string.orientation_label);
        label.setTextSize(14);
        label.setPadding(0, dp(8), 0, dp(4));
        root.addView(label);

        Spinner spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this,
            android.R.layout.simple_spinner_dropdown_item,
            getResources().getStringArray(R.array.orientation_options)));

        String cur = prefs.getString(KEY_ORIENTATION, "default");
        int idx = 0;
        for (int i = 0; i < ORIENTATION_VALUES.length; i++) {
            if (ORIENTATION_VALUES[i].equals(cur)) { idx = i; break; }
        }
        spinner.setSelection(idx);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(KEY_ORIENTATION, ORIENTATION_VALUES[pos]).apply();
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        root.addView(spinner);
    }

    private void buildNotificationSection(LinearLayout root) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        TextView header = new TextView(this);
        header.setText(R.string.section_notification);
        header.setTextSize(16);
        header.setTypeface(null, Typeface.BOLD);
        header.setPadding(0, 0, 0, dp(8));
        root.addView(header);

        Switch notificationSwitch = new Switch(this);
        notificationSwitch.setText(R.string.notification_switch);
        notificationSwitch.setTextSize(14);
        notificationSwitch.setPadding(0, dp(8), 0, 0);
        notificationSwitch.setChecked(prefs.getBoolean(KEY_NOTIFICATION_ENABLED, true));
        notificationSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_NOTIFICATION_ENABLED, checked).apply());
        root.addView(notificationSwitch);

        TextView notificationHint = new TextView(this);
        notificationHint.setText(R.string.notification_hint);
        notificationHint.setTextSize(12);
        notificationHint.setTextColor(Color.GRAY);
        notificationHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(notificationHint);
    }

    // ============================================================
    // ===== 触摸板设置区域 =====
    // ============================================================
    private void buildTouchpadSection(LinearLayout root) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        // 触摸板模式开关
        Switch touchpadModeSwitch = new Switch(this);
        touchpadModeSwitch.setText(R.string.touchpad_mode_switch);
        touchpadModeSwitch.setTextSize(14);
        touchpadModeSwitch.setPadding(0, dp(8), 0, 0);
        touchpadModeSwitch.setChecked(prefs.getBoolean(KEY_TOUCHPAD_MODE, false));
        touchpadModeSwitch.setOnCheckedChangeListener((v, checked) ->
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putBoolean(KEY_TOUCHPAD_MODE, checked).apply());
        root.addView(touchpadModeSwitch);

        TextView touchpadHint = new TextView(this);
        touchpadHint.setText(R.string.touchpad_hint);
        touchpadHint.setTextSize(12);
        touchpadHint.setTextColor(Color.GRAY);
        touchpadHint.setPadding(0, dp(4), 0, dp(12));
        root.addView(touchpadHint);

        Switch tapSwitch = new Switch(this);
        tapSwitch.setText(R.string.pad_tap);
        tapSwitch.setTextSize(14);
        tapSwitch.setPadding(0, dp(8), 0, 0);
        tapSwitch.setChecked(prefs.getBoolean(KEY_PAD_TAP, true));
        tapSwitch.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean(KEY_PAD_TAP, checked).apply());
        root.addView(tapSwitch);

        TextView padHint = new TextView(this);
        padHint.setText(R.string.pad_tip);
        padHint.setTextSize(12);
        padHint.setTextColor(Color.GRAY);
        padHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(padHint);

        TextView guardValue = new TextView(this);
        int guard = Math.max(0, Math.min(1000,
                prefs.getInt(KEY_PAD_SCROLL_GUARD_MS, 0)));
        guardValue.setText(getString(R.string.pad_guard, guard));
        guardValue.setTextSize(14);
        guardValue.setTextColor(Color.BLUE);
        root.addView(guardValue);
        SeekBar guardSeek = new SeekBar(this);
        guardSeek.setMax(20);
        guardSeek.setProgress(Math.round(guard / 50f));
        guardSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                guardValue.setText(getString(R.string.pad_guard, progress * 50));
                if (fromUser) prefs.edit().putInt(KEY_PAD_SCROLL_GUARD_MS, progress * 50).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        root.addView(guardSeek);

        Switch padDebug = new Switch(this);
        padDebug.setText(R.string.pad_debug);
        padDebug.setTextSize(14);
        padDebug.setPadding(0, dp(8), 0, 0);
        padDebug.setChecked(prefs.getBoolean(KEY_PAD_DEBUG, false));
        padDebug.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean(KEY_PAD_DEBUG, checked).apply());
        root.addView(padDebug);

        // External mouse pointer capture.  This is opt-in because it changes
        // Android's mouse event mode from absolute coordinates to relative motion.
        Switch pointerCaptureSwitch = new Switch(this);
        pointerCaptureSwitch.setText(R.string.pointer_capture_switch);
        pointerCaptureSwitch.setTextSize(14);
        pointerCaptureSwitch.setPadding(0, dp(8), 0, 0);
        pointerCaptureSwitch.setChecked(prefs.getBoolean(KEY_POINTER_CAPTURE, false));
        pointerCaptureSwitch.setOnCheckedChangeListener((v, checked) ->
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putBoolean(KEY_POINTER_CAPTURE, checked).apply());
        root.addView(pointerCaptureSwitch);

        TextView pointerCaptureHint = new TextView(this);
        pointerCaptureHint.setText(R.string.pointer_capture_hint);
        pointerCaptureHint.setTextSize(12);
        pointerCaptureHint.setTextColor(Color.GRAY);
        pointerCaptureHint.setPadding(0, dp(4), 0, dp(12));
        root.addView(pointerCaptureHint);

        // 鼠标加速度（灵敏度）—— 范围 0.5 ~ 10.0
        LinearLayout accelLayout = new LinearLayout(this);
        accelLayout.setOrientation(LinearLayout.VERTICAL);
        accelLayout.setPadding(0, dp(8), 0, dp(16));

        TextView accelLabel = new TextView(this);
        accelLabel.setText(R.string.mouse_sensitivity_label);
        accelLabel.setTextSize(14);
        accelLayout.addView(accelLabel);

        final TextView accelValue = new TextView(this);
        accelValue.setTextSize(14);
        accelValue.setTextColor(Color.BLUE);
        accelLayout.addView(accelValue);

        SeekBar accelSeek = new SeekBar(this);
        accelSeek.setMax(190); // 0.5 ~ 10.0 step 0.05
        float curAccel = prefs.getFloat(KEY_MOUSE_ACCEL, 1.0f);
        curAccel = Math.max(0.5f, Math.min(10.0f, curAccel));
        accelSeek.setProgress((int)((curAccel - 0.5f) / 0.05f));
        accelValue.setText(getString(R.string.mouse_accel_value, curAccel));
        accelSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float val = 0.5f + progress * 0.05f;
                accelValue.setText(getString(R.string.mouse_accel_value, val));
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putFloat(KEY_MOUSE_ACCEL, val).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        accelLayout.addView(accelSeek);
        root.addView(accelLayout);

        // ===== 双指滚动 =====
        Switch reverseScrollSwitch = new Switch(this);
        reverseScrollSwitch.setText(R.string.scroll_reverse_switch);
        reverseScrollSwitch.setTextSize(14);
        reverseScrollSwitch.setPadding(0, dp(8), 0, 0);
        reverseScrollSwitch.setChecked(prefs.getBoolean(KEY_SCROLL_REVERSE, false));
        reverseScrollSwitch.setOnCheckedChangeListener((v, checked) ->
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putBoolean(KEY_SCROLL_REVERSE, checked).apply());
        root.addView(reverseScrollSwitch);

        TextView reverseScrollHint = new TextView(this);
        reverseScrollHint.setText(R.string.scroll_reverse_hint);
        reverseScrollHint.setTextSize(12);
        reverseScrollHint.setTextColor(Color.GRAY);
        reverseScrollHint.setPadding(0, dp(4), 0, dp(12));
        root.addView(reverseScrollHint);

        // Disable pinch (two-finger spread) and three-or-more-finger gestures.
        Switch disableMultiFingerSwitch = new Switch(this);
        disableMultiFingerSwitch.setText(R.string.disable_multi_finger_switch);
        disableMultiFingerSwitch.setTextSize(14);
        disableMultiFingerSwitch.setPadding(0, dp(8), 0, 0);
        disableMultiFingerSwitch.setChecked(prefs.getBoolean(
                KEY_DISABLE_MULTI_FINGER_GESTURES, false));
        disableMultiFingerSwitch.setOnCheckedChangeListener((v, checked) ->
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putBoolean(KEY_DISABLE_MULTI_FINGER_GESTURES, checked).apply());
        root.addView(disableMultiFingerSwitch);

        TextView disableMultiFingerHint = new TextView(this);
        disableMultiFingerHint.setText(R.string.disable_multi_finger_hint);
        disableMultiFingerHint.setTextSize(12);
        disableMultiFingerHint.setTextColor(Color.GRAY);
        disableMultiFingerHint.setPadding(0, dp(4), 0, dp(12));
        root.addView(disableMultiFingerHint);

        addFloatSlider(root, R.string.scroll_speed_label, R.string.scroll_speed_value,
                null, KEY_SCROLL_SPEED, 0.05f, 3.0f, 0.05f, 0.5f);
        addFloatSlider(root, R.string.scroll_threshold_label,
                R.string.threshold_factor_value, R.string.scroll_threshold_hint,
                KEY_SCROLL_THRESHOLD, 0.05f, 3.0f, 0.05f, 0.5f);
        addFloatSlider(root, R.string.move_threshold_label,
                R.string.threshold_factor_value, R.string.move_threshold_hint,
                KEY_MOVE_THRESHOLD, 0.1f, 8.0f, 0.05f, 2.35f);
        addFloatSlider(root, R.string.gesture_scale_label, R.string.gesture_scale_value,
                R.string.gesture_scale_hint,
                KEY_GESTURE_SCALE, 100f, 3000f, 20f, 800f);
    }

    /**
     * A labelled slider over a float preference, with the live value beside the label
     * and an optional grey hint underneath.
     */
    private void addFloatSlider(LinearLayout root, int labelRes, int valueFormatRes,
                                Integer hintRes, final String key,
                                final float min, float max, final float step,
                                float defValue) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(0, dp(8), 0, hintRes == null ? dp(16) : 0);

        TextView label = new TextView(this);
        label.setText(labelRes);
        label.setTextSize(14);
        layout.addView(label);

        final TextView value = new TextView(this);
        value.setTextSize(14);
        value.setTextColor(Color.BLUE);
        layout.addView(value);

        SeekBar seek = new SeekBar(this);
        seek.setMax(Math.round((max - min) / step));
        float cur = Math.max(min, Math.min(max, prefs.getFloat(key, defValue)));
        seek.setProgress(Math.round((cur - min) / step));
        value.setText(getString(valueFormatRes, cur));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float val = min + progress * step;
                value.setText(getString(valueFormatRes, val));
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putFloat(key, val).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        layout.addView(seek);
        root.addView(layout);

        if (hintRes != null) {
            TextView hint = new TextView(this);
            hint.setText(hintRes);
            hint.setTextSize(12);
            hint.setTextColor(Color.GRAY);
            hint.setPadding(0, dp(2), 0, dp(12));
            root.addView(hint);
        }
    }

    private void addHdrSection(LinearLayout root) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(16), 0, 0);
        Switch hdrSwitch = new Switch(this);
        hdrSwitch.setText(R.string.hdr_switch);
        hdrSwitch.setTextSize(14);
        hdrSwitch.setMinWidth(0);
        hdrSwitch.setPadding(0, 0, dp(8), 0);
        hdrSwitch.setChecked(prefs.getBoolean(MainActivity.KEY_EXPERIMENTAL_HDR, false));
        row.addView(hdrSwitch, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button brightness = new Button(this);
        brightness.setTextSize(12);
        brightness.setAllCaps(false);
        brightness.setMinWidth(0);
        brightness.setMinimumWidth(0);
        brightness.setMaxWidth(dp(148));
        brightness.setPadding(dp(8), 0, dp(8), 0);
        updateHdrBrightnessButton(brightness, prefs);
        brightness.setEnabled(hdrSwitch.isChecked());
        brightness.setOnClickListener(view -> showHdrBrightnessDialog(brightness, prefs));
        row.addView(brightness, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Button contentGain = new Button(this);
        contentGain.setTextSize(14);
        contentGain.setAllCaps(false);
        updateHdrContentGainButton(contentGain, prefs);
        contentGain.setEnabled(hdrSwitch.isChecked());
        contentGain.setOnClickListener(view -> showHdrContentGainDialog(contentGain, prefs));
        hdrSwitch.setOnCheckedChangeListener((view, checked) -> {
            prefs.edit().putBoolean(MainActivity.KEY_EXPERIMENTAL_HDR, checked).apply();
            brightness.setEnabled(checked);
            contentGain.setEnabled(checked);
        });
        root.addView(row);
        root.addView(contentGain, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setText(R.string.hdr_hint);
        hint.setTextSize(12);
        hint.setTextColor(Color.GRAY);
        hint.setPadding(0, dp(4), 0, dp(12));
        root.addView(hint);
    }

    private void updateHdrContentGainButton(Button button, SharedPreferences prefs) {
        int percent = HdrContentGain.clamp(prefs.getInt(
                HdrContentGain.KEY_PERCENT, HdrContentGain.DEFAULT_PERCENT));
        button.setText(getString(R.string.hdr_content_gain_button, percent / 100.0f));
        button.setContentDescription(getString(
                R.string.hdr_content_gain_accessibility, percent / 100.0f));
    }

    private void showHdrContentGainDialog(Button button, SharedPreferences prefs) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(12), dp(24), 0);
        TextView explanation = new TextView(this);
        explanation.setText(R.string.hdr_content_gain_hint);
        explanation.setTextSize(14);
        content.addView(explanation);

        TextView value = new TextView(this);
        value.setTextSize(20);
        value.setPadding(0, dp(16), 0, dp(8));
        content.addView(value);
        SeekBar seek = new SeekBar(this);
        seek.setContentDescription(getString(R.string.hdr_content_gain_title));
        seek.setMax((HdrContentGain.MAX_PERCENT - HdrContentGain.MIN_PERCENT)
                / HdrContentGain.STEP_PERCENT);
        int current = HdrContentGain.clamp(prefs.getInt(
                HdrContentGain.KEY_PERCENT, HdrContentGain.DEFAULT_PERCENT));
        seek.setProgress((current - HdrContentGain.MIN_PERCENT) / HdrContentGain.STEP_PERCENT);
        value.setText(getString(R.string.hdr_content_gain_value, current / 100.0f));
        seek.setStateDescription(value.getText());
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int percent = HdrContentGain.MIN_PERCENT + progress * HdrContentGain.STEP_PERCENT;
                value.setText(getString(R.string.hdr_content_gain_value, percent / 100.0f));
                seek.setStateDescription(value.getText());
                prefs.edit().putInt(HdrContentGain.KEY_PERCENT, percent).apply();
                updateHdrContentGainButton(button, prefs);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        content.addView(seek, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout presets = new LinearLayout(this);
        for (int percent : new int[] {50, 100, 150, 200}) {
            Button preset = new Button(this);
            preset.setText(getString(R.string.hdr_content_gain_value, percent / 100.0f));
            preset.setTextSize(12);
            preset.setAllCaps(false);
            preset.setMinWidth(0);
            preset.setMinimumWidth(0);
            preset.setPadding(dp(4), 0, dp(4), 0);
            preset.setOnClickListener(view -> seek.setProgress(
                    (percent - HdrContentGain.MIN_PERCENT) / HdrContentGain.STEP_PERCENT));
            presets.addView(preset, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        content.addView(presets);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.hdr_content_gain_title)
                .setView(scroll)
                .setNeutralButton(R.string.hdr_content_gain_reset, null)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener(view -> seek.setProgress(
                        (HdrContentGain.DEFAULT_PERCENT - HdrContentGain.MIN_PERCENT)
                                / HdrContentGain.STEP_PERCENT)));
        dialog.show();
    }

    private void updateHdrBrightnessButton(Button button, SharedPreferences prefs) {
        int nits = HdrBrightness.clamp(prefs.getInt(
                HdrBrightness.KEY_SDR_WHITE_NITS, HdrBrightness.DEFAULT_NITS));
        button.setText(getString(R.string.hdr_brightness_button, nits));
        button.setContentDescription(getString(R.string.hdr_brightness_accessibility, nits));
    }

    private void showHdrBrightnessDialog(Button button, SharedPreferences prefs) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(12), dp(24), 0);
        TextView explanation = new TextView(this);
        explanation.setText(R.string.hdr_brightness_hint);
        explanation.setTextSize(14);
        content.addView(explanation);

        TextView value = new TextView(this);
        value.setTextSize(20);
        value.setPadding(0, dp(16), 0, dp(8));
        content.addView(value);
        SeekBar seek = new SeekBar(this);
        seek.setContentDescription(getString(R.string.hdr_brightness_title));
        seek.setMin(HdrBrightness.MIN_NITS);
        seek.setMax(HdrBrightness.MAX_NITS);
        int current = HdrBrightness.clamp(prefs.getInt(
                HdrBrightness.KEY_SDR_WHITE_NITS, HdrBrightness.DEFAULT_NITS));
        seek.setProgress(current);
        seek.setStateDescription(getString(R.string.hdr_brightness_value, current));
        value.setText(getString(R.string.hdr_brightness_value, current));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int nits = progress;
                value.setText(getString(R.string.hdr_brightness_value, nits));
                seek.setStateDescription(getString(R.string.hdr_brightness_value, nits));
                prefs.edit().putInt(HdrBrightness.KEY_SDR_WHITE_NITS, nits).apply();
                updateHdrBrightnessButton(button, prefs);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        content.addView(seek, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout presets = new LinearLayout(this);
        for (int nits : new int[] {HdrBrightness.DEFAULT_NITS, 300, 400}) {
            Button preset = new Button(this);
            preset.setText(getString(R.string.hdr_brightness_value, nits));
            preset.setTextSize(12);
            preset.setAllCaps(false);
            preset.setMinWidth(0);
            preset.setMinimumWidth(0);
            preset.setPadding(dp(4), 0, dp(4), 0);
            preset.setOnClickListener(view -> seek.setProgress(nits));
            presets.addView(preset, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        content.addView(presets);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.hdr_brightness_title)
                .setView(scroll)
                .setNeutralButton(R.string.hdr_brightness_reset, null)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener(view -> seek.setProgress(
                        HdrBrightness.DEFAULT_NITS)));
        dialog.show();
    }

    // Connection settings: a custom daemon socket path and a "connect with root"
    // toggle. In root mode the app launches the bundled helper via `su -c`, which
    // connects to the socket and passes the fd back (see MainActivity).
    private void addConnectionSection(LinearLayout root) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        // Socket path
        TextView sockLabel = new TextView(this);
        sockLabel.setText(R.string.socket_path_label);
        sockLabel.setTextSize(14);
        sockLabel.setTextColor(Color.GRAY);
        sockLabel.setPadding(0, 0, 0, dp(4));
        root.addView(sockLabel);

        EditText socketInput = new EditText(this);
        socketInput.setSingleLine(true);
        socketInput.setText(prefs.getString(KEY_SOCKET_PATH, DEFAULT_SOCKET_PATH));
        socketInput.setHint(DEFAULT_SOCKET_PATH);
        socketInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(KEY_SOCKET_PATH, s.toString().trim()).apply();
            }
        });
        root.addView(socketInput);

        // Open a second window: an independent pipeline in the same process, targeting
        // its own daemon socket and shown with its own title. Launched as a new task
        // (freeform / split-screen) via SecondaryActivity.
        TextView secLabel = new TextView(this);
        secLabel.setText(R.string.second_window_label);
        secLabel.setTextSize(14);
        secLabel.setTextColor(Color.GRAY);
        secLabel.setPadding(0, dp(16), 0, dp(4));
        root.addView(secLabel);

        EditText secName = new EditText(this);
        secName.setSingleLine(true);
        secName.setHint(R.string.second_window_name_hint);
        root.addView(secName);

        EditText secSocket = new EditText(this);
        secSocket.setSingleLine(true);
        secSocket.setHint(DEFAULT_SOCKET_PATH);
        root.addView(secSocket);

        Button secOpen = new Button(this);
        secOpen.setText(R.string.second_window_open);
        secOpen.setOnClickListener(v -> {
            Intent i = new Intent(this, SecondaryActivity.class);
            String sp = secSocket.getText().toString().trim();
            String wn = secName.getText().toString().trim();
            if (!sp.isEmpty()) i.putExtra(MainActivity.EXTRA_SOCKET_PATH, sp);
            if (!wn.isEmpty()) i.putExtra(MainActivity.EXTRA_WINDOW_NAME, wn);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            startActivity(i);
        });
        root.addView(secOpen);

        // Connect with root
        Switch rootSwitch = new Switch(this);
        rootSwitch.setText(R.string.root_switch);
        rootSwitch.setTextSize(14);
        rootSwitch.setPadding(0, dp(16), 0, 0);
        rootSwitch.setChecked(prefs.getBoolean(KEY_USE_ROOT, true));
        rootSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_USE_ROOT, checked).apply());
        root.addView(rootSwitch);

        TextView rootHint = new TextView(this);
        rootHint.setText(R.string.root_hint);
        rootHint.setTextSize(12);
        rootHint.setTextColor(Color.GRAY);
        rootHint.setPadding(0, dp(4), 0, 0);
        root.addView(rootHint);

        // Foreground scheduling (root). The selected scope mode is snapshotted
        // on connect so an active helper always has one consistent restore path.
        Switch topappSwitch = new Switch(this);
        topappSwitch.setText(R.string.topapp_switch);
        topappSwitch.setTextSize(14);
        topappSwitch.setPadding(0, dp(16), 0, 0);
        topappSwitch.setChecked(prefs.getBoolean(MainActivity.KEY_TOPAPP, false));
        root.addView(topappSwitch);

        TextView topappHint = new TextView(this);
        topappHint.setText(R.string.topapp_hint);
        topappHint.setTextSize(12);
        topappHint.setTextColor(Color.GRAY);
        topappHint.setPadding(0, dp(4), 0, 0);
        root.addView(topappHint);

        TextView topappModeLabel = new TextView(this);
        topappModeLabel.setText(R.string.topapp_mode_label);
        topappModeLabel.setTextSize(14);
        topappModeLabel.setPadding(0, dp(12), 0, dp(4));
        root.addView(topappModeLabel);

        Spinner topappModeSpinner = new Spinner(this);
        topappModeSpinner.setAdapter(new ArrayAdapter<>(this,
            android.R.layout.simple_spinner_dropdown_item,
            getResources().getStringArray(R.array.topapp_mode_options)));
        int savedTopappMode = prefs.getInt(MainActivity.KEY_TOPAPP_MODE, 1);
        topappModeSpinner.setSelection(savedTopappMode == 2 ? 1 : 0);
        root.addView(topappModeSpinner);

        TextView topappModeHint = new TextView(this);
        topappModeHint.setTextSize(12);
        topappModeHint.setTextColor(Color.GRAY);
        topappModeHint.setPadding(0, dp(4), 0, dp(4));
        root.addView(topappModeHint);

        TextView topappStopsLabel = new TextView(this);
        topappStopsLabel.setText(R.string.topapp_stops_label);
        topappStopsLabel.setTextSize(14);
        topappStopsLabel.setPadding(0, dp(8), 0, dp(4));
        root.addView(topappStopsLabel);

        EditText topappStopsInput = new EditText(this);
        topappStopsInput.setSingleLine(true);
        topappStopsInput.setText(prefs.getString(MainActivity.KEY_TOPAPP_STOPS, ""));
        topappStopsInput.setHint(R.string.topapp_stops_hint);
        topappStopsInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(MainActivity.KEY_TOPAPP_STOPS, s.toString().trim()).apply();
            }
        });
        root.addView(topappStopsInput);

        Runnable updateTopappControls = () -> {
            boolean enabled = topappSwitch.isChecked();
            boolean wholeSession = topappModeSpinner.getSelectedItemPosition() == 1;
            topappModeLabel.setEnabled(enabled);
            topappModeSpinner.setEnabled(enabled);
            topappModeHint.setEnabled(enabled);
            topappModeHint.setText(wholeSession
                    ? R.string.topapp_mode_whole_hint
                    : R.string.topapp_mode_focused_hint);
            topappStopsLabel.setEnabled(enabled);
            topappStopsInput.setEnabled(enabled);
        };

        topappSwitch.setOnCheckedChangeListener((v, checked) -> {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(MainActivity.KEY_TOPAPP, checked).apply();
            updateTopappControls.run();
        });
        topappModeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(MainActivity.KEY_TOPAPP_MODE, pos + 1).apply();
                updateTopappControls.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        updateTopappControls.run();

        // Forward microphone: capture the device mic and expose it to the Linux
        // desktop as a recording source. Requires the RECORD_AUDIO permission, which
        // MainActivity requests when this is on.
        Switch micSwitch = new Switch(this);
        micSwitch.setText(R.string.mic_switch);
        micSwitch.setTextSize(14);
        micSwitch.setPadding(0, dp(16), 0, 0);
        micSwitch.setChecked(prefs.getBoolean(KEY_MIC_ENABLED, false));
        micSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_MIC_ENABLED, checked).apply());
        root.addView(micSwitch);

        TextView micHint = new TextView(this);
        micHint.setText(R.string.mic_hint);
        micHint.setTextSize(12);
        micHint.setTextColor(Color.GRAY);
        micHint.setPadding(0, dp(4), 0, 0);
        root.addView(micHint);

        // Forward camera: expose the device camera(s) to the Linux desktop. When on,
        // the app pre-creates the camera service resources at startup (CameraX is only
        // opened once the desktop actually requests a recording). Requires the CAMERA
        // permission, which MainActivity requests when this is enabled.
        Switch cameraSwitch = new Switch(this);
        cameraSwitch.setText(R.string.camera_switch);
        cameraSwitch.setTextSize(14);
        cameraSwitch.setPadding(0, dp(16), 0, 0);
        cameraSwitch.setChecked(prefs.getBoolean(KEY_CAMERA_ENABLED, false));
        cameraSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_CAMERA_ENABLED, checked).apply());
        root.addView(cameraSwitch);

        TextView cameraHint = new TextView(this);
        cameraHint.setText(R.string.camera_hint);
        cameraHint.setTextSize(12);
        cameraHint.setTextColor(Color.GRAY);
        cameraHint.setPadding(0, dp(4), 0, 0);
        root.addView(cameraHint);

        // Audio keep-alive: keep the AAudio output stream running (fed near-silent
        // keepalive) so short Linux UI sounds (volume ticks, key clicks) always play
        // immediately. Off by default so the audio path can sleep when the desktop is
        // silent and save standby power.
        Switch keepaliveSwitch = new Switch(this);
        keepaliveSwitch.setText(R.string.audio_keepalive_switch);
        keepaliveSwitch.setTextSize(14);
        keepaliveSwitch.setPadding(0, dp(16), 0, 0);
        keepaliveSwitch.setChecked(prefs.getBoolean(KEY_AUDIO_KEEPALIVE, false));
        keepaliveSwitch.setOnCheckedChangeListener((v, checked) ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_AUDIO_KEEPALIVE, checked).apply());
        root.addView(keepaliveSwitch);

        TextView keepaliveHint = new TextView(this);
        keepaliveHint.setText(R.string.audio_keepalive_hint);
        keepaliveHint.setTextSize(12);
        keepaliveHint.setTextColor(Color.GRAY);
        keepaliveHint.setPadding(0, dp(4), 0, 0);
        root.addView(keepaliveHint);

        // Audio latency presets, separately for the speaker (playback) and microphone
        // (capture) paths. The chosen buffer is forwarded to the producer's PipeWire
        // nodes; smaller = lower latency but more risk of audio glitches.
        TextView latTitle = new TextView(this);
        latTitle.setText(R.string.audio_latency_title);
        latTitle.setTextSize(15);
        latTitle.setTypeface(Typeface.DEFAULT_BOLD);
        latTitle.setPadding(0, dp(20), 0, 0);
        root.addView(latTitle);

        root.addView(makeLatencySpinner(getString(R.string.latency_speaker_label),
                                        KEY_SPEAKER_LATENCY_MS, prefs));
        root.addView(makeLatencySpinner(getString(R.string.latency_mic_label),
                                        KEY_MIC_LATENCY_MS, prefs));

        TextView latHint = new TextView(this);
        latHint.setText(R.string.latency_hint);
        latHint.setTextSize(12);
        latHint.setTextColor(Color.GRAY);
        latHint.setPadding(0, dp(4), 0, 0);
        root.addView(latHint);
    }

    private void addResolutionSection(LinearLayout root) {
    SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

    // Width / height fields. Created first (but added below the preset picker) so
    // the picker can populate them; their TextWatchers are the single source of
    // truth that persists custom_width/custom_height.
    final EditText widthInput = new EditText(this);
    widthInput.setSingleLine(true);
    widthInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    widthInput.setHint(R.string.width_hint);
    widthInput.setText(String.valueOf(prefs.getInt("custom_width", 0)));
    widthInput.addTextChangedListener(new TextWatcher() {
        public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
        public void onTextChanged(CharSequence s, int a, int b, int c) {}
        public void afterTextChanged(Editable s) {
            try {
                int w = Integer.parseInt(s.toString().trim());
                prefs.edit().putInt("custom_width", w).apply();
            } catch (NumberFormatException e) {}
        }
    });

    final EditText heightInput = new EditText(this);
    heightInput.setSingleLine(true);
    heightInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    heightInput.setHint(R.string.height_hint);
    heightInput.setText(String.valueOf(prefs.getInt("custom_height", 0)));
    heightInput.addTextChangedListener(new TextWatcher() {
        public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
        public void onTextChanged(CharSequence s, int a, int b, int c) {}
        public void afterTextChanged(Editable s) {
            try {
                int h = Integer.parseInt(s.toString().trim());
                prefs.edit().putInt("custom_height", h).apply();
            } catch (NumberFormatException e) {}
        }
    });

    // Preset picker: fills width/height (which persist via their watchers). Index
    // 0 is a no-op placeholder so the Spinner's initial auto-selection and manual
    // edits leave the fields untouched.
    Spinner presetSpinner = new Spinner(this);
    presetSpinner.setAdapter(new ArrayAdapter<>(this,
        android.R.layout.simple_spinner_dropdown_item,
        getResources().getStringArray(R.array.res_preset_labels)));
    presetSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
        @Override
        public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
            int[] wh = resolvePreset(pos);
            if (wh == null) return;
            widthInput.setText(String.valueOf(wh[0]));
            heightInput.setText(String.valueOf(wh[1]));
        }
        @Override
        public void onNothingSelected(AdapterView<?> parent) {}
    });
    root.addView(presetSpinner);

    root.addView(widthInput);
    root.addView(heightInput);

    TextView hint = new TextView(this);
    hint.setText(R.string.resolution_hint);
    hint.setTextSize(12);
    hint.setTextColor(Color.GRAY);
    hint.setPadding(0, dp(4), 0, 0);
    root.addView(hint);

    Switch autoStretchSwitch = new Switch(this);
    autoStretchSwitch.setText(R.string.auto_stretch_switch);
    autoStretchSwitch.setTextSize(14);
    autoStretchSwitch.setPadding(0, dp(16), 0, 0);
    autoStretchSwitch.setChecked(prefs.getBoolean("auto_stretch", true));
    autoStretchSwitch.setOnCheckedChangeListener((v, checked) ->
        prefs.edit().putBoolean("auto_stretch", checked).apply());
    root.addView(autoStretchSwitch);

    TextView autoStretchHint = new TextView(this);
    autoStretchHint.setText(R.string.auto_stretch_hint);
    autoStretchHint.setTextSize(12);
    autoStretchHint.setTextColor(Color.GRAY);
    autoStretchHint.setPadding(0, dp(4), 0, 0);
    root.addView(autoStretchHint);
    }

    // Maps a res_preset_labels index to {width, height}, or null for the index-0
    // placeholder. "Screen ×" presets are derived from the live panel size.
    private int[] resolvePreset(int pos) {
        switch (pos) {
            case 1: return new int[]{0, 0};
            case 2: return new int[]{3840, 2160};
            case 3: return new int[]{2560, 1440};
            case 4: return new int[]{1920, 1080};
            case 5: return new int[]{1280, 720};
            case 6: return new int[]{854, 480};
            case 7: return scaleScreen(1.0f);
            case 8: return scaleScreen(0.8f);
            case 9: return scaleScreen(0.75f);
            case 10: return scaleScreen(0.5f);
            case 11: return scaleScreen(0.25f);
            default: return null;
        }
    }

    // Scales the device panel by `f`, normalised to landscape (long side = width)
    // and rounded down to even dimensions, which compositors/encoders expect.
    private int[] scaleScreen(float f) {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        Rect b = wm.getMaximumWindowMetrics().getBounds();
        int longSide = Math.max(b.width(), b.height());
        int shortSide = Math.min(b.width(), b.height());
        int w = Math.round(longSide * f) & ~1;
        int h = Math.round(shortSide * f) & ~1;
        return new int[]{w, h};
    }

    /* A labelled latency picker that persists the selected preset (ms) under `key`. */
    private View makeLatencySpinner(String label, final String key, SharedPreferences prefs) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(12), 0, 0);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(14);
        box.addView(tv);

        Spinner sp = new Spinner(this);
        sp.setAdapter(new ArrayAdapter<>(this,
            android.R.layout.simple_spinner_dropdown_item,
            getResources().getStringArray(R.array.latency_labels)));

        int cur = prefs.getInt(key, 0);
        int idx = 0;
        for (int i = 0; i < LATENCY_MS.length; i++) {
            if (LATENCY_MS[i] == cur) { idx = i; break; }
        }
        sp.setSelection(idx);

        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(key, LATENCY_MS[pos]).apply();
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        box.addView(sp);
        return box;
    }

    /** Stop whichever row is counting down, leaving its binding untouched. */
    private void stopListening() {
        if (listeningBinding != null) {
            listeningBinding.cancel();
            listeningBinding = null;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        boolean tail = bindingPresses.consumeTail(event);
        if (listeningBinding == null)
            return tail || super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (KeyPresses.isFreshDown(event))
                bindingPresses.add(event);
            listeningBinding.onKeyDown(event);
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            listeningBinding.onKeyUp(event);
        }
        return true;
    }

    // ---- HUD layout export / import (SAF, no storage permission needed) ----

    private void chooseHudSlot(int title, java.util.function.IntConsumer onSelected) {
        String[] labels = {getString(R.string.hud_slot_1), getString(R.string.hud_slot_2),
                getString(R.string.hud_slot_3)};
        new AlertDialog.Builder(this).setTitle(title).setItems(labels,
                (dialog, which) -> onSelected.accept(which)).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void exportHudLayout() {
        chooseHudSlot(R.string.hud_export_choose, slot -> {
            try {
                String json = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .getString(KEY_HUD_LAYOUT_PROFILE, null);
                pendingHudExport = com.anland.consumer.hud.HudLayoutProfile.fromJSON(json)
                        .exportSlot(slot).toString();
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE, "anland-hud-layout-" + (slot + 1) + ".json");
                startActivityForResult(intent, REQ_EXPORT_HUD_LAYOUT);
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(this, R.string.toast_no_picker, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Log.w(TAG, "HUD export preparation failed", e);
                Toast.makeText(this, R.string.hud_export_failed, Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** Ask the user for a JSON file and replace the HUD profile with it. */
    private void importHudLayout() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[]{"application/json", "text/plain"});
        try {
            startActivityForResult(intent, REQ_IMPORT_HUD_LAYOUT);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, R.string.toast_no_picker, Toast.LENGTH_SHORT).show();
        }
    }

    private void writeTextToUri(Uri uri, String text) {
        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new java.io.IOException("no output stream");
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            Toast.makeText(this, R.string.hud_export_done, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.w(TAG, "writeTextToUri failed", e);
            Toast.makeText(this, R.string.hud_export_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void applyImportedHudLayout(JSONObject document, int source, int destination) {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            com.anland.consumer.hud.HudLayoutProfile profile =
                    com.anland.consumer.hud.HudLayoutProfile.fromJSON(
                            prefs.getString(KEY_HUD_LAYOUT_PROFILE, null));
            profile.importSlot(document, source, destination);
            prefs.edit().putString(KEY_HUD_LAYOUT_PROFILE, profile.toJSON().toString())
                    .putBoolean(KEY_USE_HUD_OVERLAY, true).apply();
            Toast.makeText(this, R.string.hud_import_done, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.w(TAG, "Invalid HUD layout import", e);
            Toast.makeText(this, R.string.hud_import_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void chooseHudImportDestination(JSONObject document, int source) {
        chooseHudSlot(R.string.hud_import_choose, destination ->
                applyImportedHudLayout(document, source, destination));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        if (requestCode == REQ_EXPORT_HUD_LAYOUT) {
            if (pendingHudExport == null) {
                Toast.makeText(this, R.string.hud_export_failed, Toast.LENGTH_SHORT).show();
            } else {
                writeTextToUri(uri, pendingHudExport);
                pendingHudExport = null;
            }
        } else if (requestCode == REQ_IMPORT_HUD_LAYOUT) {
            String text = readTextFromUri(uri);
            if (text == null) {
                Toast.makeText(this, R.string.toast_read_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                JSONObject document = new JSONObject(text);
                if (!document.has("format") && (document.has("layout_2") || document.has("layout_3"))) {
                    chooseHudSlot(R.string.hud_import_source_choose, source ->
                            chooseHudImportDestination(document, source));
                } else {
                    chooseHudImportDestination(document, 0);
                }
            } catch (Exception e) {
                Toast.makeText(this, R.string.hud_import_failed, Toast.LENGTH_SHORT).show();
            }
        }
    }

    private String readTextFromUri(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            if (in == null) return null;
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "readTextFromUri failed", e);
            return null;
        }
    }

    private int dp(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density);
    }
}
