package com.anland.consumer.hud;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Root profile managing separate Portrait and Landscape layouts, persistence, and default factory presets.
 */
public final class HudLayoutProfile {
    public int version = 3;
    public String profileName = "Niri WM Profile";
    public boolean firstTimeNoticeShown = false;

    public HudLayout portraitLayout = new HudLayout();
    public HudLayout landscapeLayout = new HudLayout();
    /**
     * Second HUD layer that shows while the virtual keyboard is up. Same kind
     * of widgets, separate layout, and deliberately empty by default: nothing
     * appears until the user puts something there.
     */
    public HudLayout keyboardPortraitLayout = new HudLayout();
    public HudLayout keyboardLandscapeLayout = new HudLayout();

    public HudLayout projectionPortraitLayout = createProjectionLayout(false);
    public HudLayout projectionLandscapeLayout = createProjectionLayout(true);

    private static final String[] LAYOUT_KEYS = {
            "portrait", "landscape", "keyboard_portrait", "keyboard_landscape",
            "projection_portrait", "projection_landscape"
    };

    // Slot 2 has a built-in desktop default. All slots have a projection preset.
    private final HudLayout[][] extraLayouts = {
            {new HudLayout(), new HudLayout(), new HudLayout(), new HudLayout(), null, null},
            {new HudLayout(), new HudLayout(), new HudLayout(), new HudLayout(),
                    createProjectionLayout(false), createProjectionLayout(true)}
    };

    public HudLayout getLayout(int slot, boolean landscape, boolean keyboard) {
        return getLayout(slot, landscape, keyboard ? HudOverlayView.LAYER_KEYBOARD : HudOverlayView.LAYER_HUD);
    }

    public HudLayout getLayout(int slot, boolean landscape, int layer) {
        if (slot >= 1 && slot <= 2) {
            return extraLayouts[slot - 1][layer * 2 + (landscape ? 1 : 0)];
        }
        switch (layer) {
            case HudOverlayView.LAYER_PROJECTION:
                return landscape ? projectionLandscapeLayout : projectionPortraitLayout;
            case HudOverlayView.LAYER_KEYBOARD:
                return landscape ? keyboardLandscapeLayout : keyboardPortraitLayout;
            default:
                return landscape ? landscapeLayout : portraitLayout;
        }
    }

    public HudLayoutProfile() {
        initDefaults();
    }

    private void initDefaults() {
        portraitLayout = createDefaultPortraitLayout();
        landscapeLayout = createSteamDeckLayout();
        try {
            importSlot(new JSONObject(DefaultHudLayout2.JSON), 0, 1);
        } catch (JSONException e) {
            throw new IllegalStateException("Invalid built-in HUD layout 2", e);
        }
    }

    /**
     * User's actual live Portrait Layout:
     * - Right pill Super Gesture widget (Super+Left, Super+Right, Super+F, Toggle IME)
     * - Quick action buttons: Q (Super+Q), OV (Super+O / Overview), CP (Ctrl+Shift+V / Copy-Paste)
     */
    public static HudLayout createDefaultPortraitLayout() {
        HudLayout layout = new HudLayout();
        layout.dockEnabled = false;

        // 1. Super Gesture Bar (Round Pill on right side)
        HudButton gesture = new HudButton();
        gesture.widgetType = HudButton.WIDGET_SUPER_GESTURE;
        gesture.label = "";
        gesture.posXPercent = 0.817f;
        gesture.posYPercent = 0.397f;
        gesture.widthDp = 120;
        gesture.heightDp = 30;
        gesture.cornerRadiusDp = 29;
        gesture.opacity = 0.10f;
        gesture.bgColor = 0xE62A2B3D;
        gesture.textColor = 0xFFFFFFFF;
        gesture.activeColor = 0xFF80DEEA;
        gesture.action = HudAction.key(0);
        gesture.swipeLeftAction = HudAction.combo(125, 105);   // Super + Left
        gesture.swipeRightAction = HudAction.combo(125, 106);  // Super + Right
        gesture.swipeUpAction = HudAction.combo(125, 33);      // Super + F (Fullscreen)
        gesture.swipeDownAction = HudAction.system("toggle_ime"); // Toggle Soft Keyboard
        gesture.swipeThresholdDp = 30;
        layout.floatingButtons.add(gesture);

        // 2. Q button (Super + Q / Settings)
        HudButton btnQ = new HudButton();
        btnQ.label = "Q";
        btnQ.posXPercent = 0.919f;
        btnQ.posYPercent = 0.437f;
        btnQ.widthDp = 36;
        btnQ.heightDp = 36;
        btnQ.cornerRadiusDp = 8;
        btnQ.opacity = 0.10f;
        btnQ.bgColor = 0xE62A2B3D;
        btnQ.textColor = 0xFFFFFFFF;
        btnQ.activeColor = 0xFF80DEEA;
        btnQ.action = HudAction.combo(125, 16); // Super + Q (Close window)
        btnQ.popupAction = HudAction.system("open_settings");
        btnQ.sendOnRelease = true;
        layout.floatingButtons.add(btnQ);

        // 3. OV button (Super + O / Enter)
        HudButton btnOv = new HudButton();
        btnOv.label = "OV";
        btnOv.posXPercent = 0.812f;
        btnOv.posYPercent = 0.437f;
        btnOv.widthDp = 36;
        btnOv.heightDp = 36;
        btnOv.cornerRadiusDp = 8;
        btnOv.opacity = 0.10f;
        btnOv.bgColor = 0xE62A2B3D;
        btnOv.textColor = 0xFFFFFFFF;
        btnOv.activeColor = 0xFF80DEEA;
        btnOv.action = HudAction.combo(125, 24); // Super + O (Overview)
        btnOv.sendOnRelease = true;
        btnOv.popupAction = HudAction.key(28);   // Enter
        layout.floatingButtons.add(btnOv);

        // 4. CP button (Ctrl+Shift+V / Ctrl+Shift+C)
        HudButton btnCp = new HudButton();
        btnCp.label = "CP";
        btnCp.posXPercent = 0.715f;
        btnCp.posYPercent = 0.437f;
        btnCp.widthDp = 36;
        btnCp.heightDp = 36;
        btnCp.cornerRadiusDp = 8;
        btnCp.opacity = 0.10f;
        btnCp.bgColor = 0xE62A2B3D;
        btnCp.textColor = 0xFFFFFFFF;
        btnCp.activeColor = 0xFF80DEEA;
        btnCp.action = HudAction.combo(29, 42, 47);      // Ctrl + Shift + V (Paste)
        btnCp.sendOnRelease = true;
        btnCp.popupAction = HudAction.combo(29, 42, 46); // Ctrl + Shift + C (Copy)
        layout.floatingButtons.add(btnCp);

        return layout;
    }

    /**
     * Authentic Steam Deck Handheld Console Preset (Based on user-refined ergonomics):
     * - Left: keyboard D-pad and Settings.
     * - Right: horizontal scrollbar, touchpad and keyboard toggle.
     */
    /* Always the landscape handheld layout: this preset has no portrait
     * variant, so it takes no orientation argument. */
    public static HudLayout createSteamDeckLayout() {
        HudLayout layout = new HudLayout();
        layout.dockEnabled = false;

        // ===== Left Grip =====

        // 4. D-Pad (Sliding 3D Cross)
        HudButton dpad = new HudButton();
        dpad.widgetType = HudButton.WIDGET_DPAD;
        dpad.label = "D-PAD";
        dpad.widthDp = 124;
        dpad.heightDp = 124;
        dpad.cornerRadiusDp = 62;
        dpad.posXPercent = 0.07046875f;
        dpad.posYPercent = 0.6173611f;
        layout.floatingButtons.add(dpad);

        // 5. Bottom Left: Settings
        HudButton btnSettings = new HudButton();
        btnSettings.label = "⚙";
        btnSettings.action = HudAction.system("open_settings");
        btnSettings.widthDp = 42;
        btnSettings.heightDp = 30;
        btnSettings.cornerRadiusDp = 8;
        btnSettings.posXPercent = 0.1104688f;
        btnSettings.posYPercent = 0.9309028f;
        layout.floatingButtons.add(btnSettings);

        // ===== Right Grip =====

        // 4. Horizontal ScrollBar Widget (placed directly on top of Touchpad)
        HudButton deckScroll = new HudButton();
        deckScroll.widgetType = HudButton.WIDGET_SCROLLBAR;
        deckScroll.label = "☰";
        deckScroll.trackpointMode = "horizontal";
        deckScroll.trackpointSensitivity = 1.5f;
        deckScroll.trackpointDeadzoneDp = 4;
        deckScroll.widthDp = 92;
        deckScroll.heightDp = 22;
        deckScroll.cornerRadiusDp = 11;
        deckScroll.posXPercent = 0.9200000f;
        deckScroll.posYPercent = 0.6173611f;
        layout.floatingButtons.add(deckScroll);

        // 5. Dedicated Steam Deck Haptic Trackpad
        HudButton deckTrackpad = new HudButton();
        deckTrackpad.widgetType = HudButton.WIDGET_TOUCHPAD;
        deckTrackpad.label = "TOUCHPAD";
        deckTrackpad.trackpointMode = "mouse";
        deckTrackpad.trackpointSensitivity = 1.4f;
        deckTrackpad.trackpointDeadzoneDp = 4;
        deckTrackpad.widthDp = 92;
        deckTrackpad.heightDp = 92;
        deckTrackpad.cornerRadiusDp = 18;
        deckTrackpad.posXPercent = 0.9200000f;
        deckTrackpad.posYPercent = 0.7729167f;
        layout.floatingButtons.add(deckTrackpad);

        // 6. Bottom Right: KB and MENU
        HudButton btnVk = new HudButton();
        btnVk.label = "KB";
        btnVk.action = HudAction.system("toggle_vk");
        btnVk.sendOnRelease = true;
        btnVk.longPressAction = HudAction.system("toggle_hud_hidden");
        btnVk.widthDp = 42;
        btnVk.heightDp = 30;
        btnVk.cornerRadiusDp = 8;
        btnVk.posXPercent = 0.8926563f;
        btnVk.posYPercent = 0.9333333f;
        layout.floatingButtons.add(btnVk);

        return layout;
    }

    /**
     * Ergonomic Productivity & Niri Desktop Preset (10% Margin):
     * - Left side: TrackPoint Mouse Nub, ESC, TAB, CTRL, ALT.
     * - Right side: Super Gesture Bar, Q (Super+Q), OV (Super+O), CP (Copy-Paste), ENTER, BKSP, KB, Settings.
     */
    public static HudLayout createProductivityLayout(boolean isLandscape) {
        HudLayout layout = new HudLayout();
        layout.dockEnabled = false;

        float leftX = isLandscape ? 0.13f : 0.18f;
        float rightX = isLandscape ? 0.87f : 0.82f;

        // Left Side Controls (10% Margin)
        HudButton mouseNub = new HudButton();
        mouseNub.widgetType = HudButton.WIDGET_TRACKPOINT;
        mouseNub.label = "MOUSE";
        mouseNub.widthDp = 62;
        mouseNub.heightDp = 62;
        mouseNub.cornerRadiusDp = 31;
        mouseNub.posXPercent = isLandscape ? 0.15f : 0.20f;
        mouseNub.posYPercent = 0.68f;
        layout.floatingButtons.add(mouseNub);

        HudButton btnEsc = new HudButton();
        btnEsc.label = "ESC";
        btnEsc.action = HudAction.key(1);
        btnEsc.widthDp = 48;
        btnEsc.heightDp = 34;
        btnEsc.cornerRadiusDp = 8;
        btnEsc.posXPercent = leftX;
        btnEsc.posYPercent = 0.16f;
        layout.floatingButtons.add(btnEsc);

        HudButton btnTab = new HudButton();
        btnTab.label = "TAB";
        btnTab.action = HudAction.key(15);
        btnTab.widthDp = 48;
        btnTab.heightDp = 34;
        btnTab.cornerRadiusDp = 8;
        btnTab.posXPercent = leftX;
        btnTab.posYPercent = 0.28f;
        layout.floatingButtons.add(btnTab);

        HudButton btnCtrl = new HudButton();
        btnCtrl.label = "CTRL";
        btnCtrl.action = HudAction.modifier(29);
        btnCtrl.widthDp = 48;
        btnCtrl.heightDp = 34;
        btnCtrl.cornerRadiusDp = 8;
        btnCtrl.posXPercent = leftX;
        btnCtrl.posYPercent = 0.40f;
        layout.floatingButtons.add(btnCtrl);

        HudButton btnAlt = new HudButton();
        btnAlt.label = "ALT";
        btnAlt.action = HudAction.modifier(56);
        btnAlt.widthDp = 48;
        btnAlt.heightDp = 34;
        btnAlt.cornerRadiusDp = 8;
        btnAlt.posXPercent = leftX + (isLandscape ? 0.07f : 0.12f);
        btnAlt.posYPercent = 0.40f;
        layout.floatingButtons.add(btnAlt);

        // Right Side Controls (10% Margin)
        HudButton superGesture = new HudButton();
        superGesture.widgetType = HudButton.WIDGET_SUPER_GESTURE;
        superGesture.label = "SUPER";
        superGesture.widthDp = 120;
        superGesture.heightDp = 32;
        superGesture.cornerRadiusDp = 29;
        superGesture.posXPercent = isLandscape ? 0.85f : 0.80f;
        superGesture.posYPercent = 0.16f;
        superGesture.swipeLeftAction = HudAction.combo(125, 105);
        superGesture.swipeRightAction = HudAction.combo(125, 106);
        superGesture.swipeUpAction = HudAction.combo(125, 33);
        superGesture.swipeDownAction = HudAction.system("toggle_ime");
        layout.floatingButtons.add(superGesture);

        HudButton btnQ = new HudButton();
        btnQ.label = "Q";
        btnQ.action = HudAction.combo(125, 16);
        btnQ.popupAction = HudAction.system("open_settings");
        btnQ.sendOnRelease = true;
        btnQ.widthDp = 38;
        btnQ.heightDp = 38;
        btnQ.cornerRadiusDp = 8;
        btnQ.posXPercent = rightX;
        btnQ.posYPercent = 0.36f;
        layout.floatingButtons.add(btnQ);

        HudButton btnOv = new HudButton();
        btnOv.label = "OV";
        btnOv.action = HudAction.combo(125, 24);
        btnOv.sendOnRelease = true;
        btnOv.popupAction = HudAction.key(28);
        btnOv.widthDp = 38;
        btnOv.heightDp = 38;
        btnOv.cornerRadiusDp = 8;
        btnOv.posXPercent = rightX - (isLandscape ? 0.06f : 0.10f);
        btnOv.posYPercent = 0.36f;
        layout.floatingButtons.add(btnOv);

        HudButton btnCp = new HudButton();
        btnCp.label = "CP";
        btnCp.action = HudAction.combo(29, 42, 47);
        btnCp.sendOnRelease = true;
        btnCp.popupAction = HudAction.combo(29, 42, 46);
        btnCp.widthDp = 38;
        btnCp.heightDp = 38;
        btnCp.cornerRadiusDp = 8;
        btnCp.posXPercent = rightX - (isLandscape ? 0.12f : 0.20f);
        btnCp.posYPercent = 0.36f;
        layout.floatingButtons.add(btnCp);

        HudButton btnEnter = new HudButton();
        btnEnter.label = "ENTER";
        btnEnter.action = HudAction.key(28);
        btnEnter.widthDp = 58;
        btnEnter.heightDp = 38;
        btnEnter.cornerRadiusDp = 8;
        btnEnter.posXPercent = rightX;
        btnEnter.posYPercent = 0.65f;
        layout.floatingButtons.add(btnEnter);

        HudButton btnBksp = new HudButton();
        btnBksp.label = "BKSP";
        btnBksp.action = HudAction.key(14);
        btnBksp.widthDp = 58;
        btnBksp.heightDp = 38;
        btnBksp.cornerRadiusDp = 8;
        btnBksp.posXPercent = rightX - (isLandscape ? 0.09f : 0.15f);
        btnBksp.posYPercent = 0.65f;
        layout.floatingButtons.add(btnBksp);

        HudButton btnVk = new HudButton();
        btnVk.label = "KB";
        btnVk.action = HudAction.system("toggle_vk");
        btnVk.sendOnRelease = true;
        btnVk.longPressAction = HudAction.system("toggle_hud_hidden");
        btnVk.widthDp = 58;
        btnVk.heightDp = 34;
        btnVk.cornerRadiusDp = 8;
        btnVk.posXPercent = rightX;
        btnVk.posYPercent = 0.85f;
        layout.floatingButtons.add(btnVk);

        HudButton btnSet = new HudButton();
        btnSet.label = "⚙";
        btnSet.action = HudAction.system("open_settings");
        btnSet.widthDp = 58;
        btnSet.heightDp = 34;
        btnSet.cornerRadiusDp = 8;
        btnSet.posXPercent = rightX - (isLandscape ? 0.09f : 0.15f);
        btnSet.posYPercent = 0.85f;
        layout.floatingButtons.add(btnSet);

        return layout;
    }

    public static HudLayout createProjectionLayout(boolean landscape) {
        HudLayout layout = new HudLayout();
        layout.dockEnabled = false;
        ProjectionAction[] tools = {
                ProjectionAction.ROTATE, ProjectionAction.DIM_LOCK, ProjectionAction.HDR_PANEL,
                ProjectionAction.CENTER_CURSOR, ProjectionAction.SETTINGS
        };
        for (int i = 0; i < tools.length; i++) {
            ProjectionAction tool = tools[i];
            float x = landscape ? (i < 2 ? 0.08f + i * 0.09f : 0.74f + (i - 2) * 0.09f) : (i + 1) / 6f;
            HudButton button = addProjectionButton(layout, "", tool.binding(), x, landscape ? 0.17f : 0.135f);
            button.iconId = tool.icon;
            button.sendOnRelease = true;
            button.widthDp = 38;
            if (tool == ProjectionAction.SETTINGS) {
                button.longPressAction = ProjectionAction.STOP.binding();
                button.longPressMs = 1000;
            }
        }

        float left = landscape ? 0.08f : 0.105f;
        float right = 1f - left;
        HudButton gesture = addProjectionButton(layout, "Super", HudAction.key(125), left, 0.45f);
        gesture.widgetType = HudButton.WIDGET_SUPER_GESTURE;
        gesture.widthDp = 58;
        gesture.swipeLeftAction = HudAction.combo(125, 105);
        gesture.swipeRightAction = HudAction.combo(125, 106);
        gesture.swipeUpAction = HudAction.combo(125, 33);
        gesture.swipeDownAction = HudAction.system("toggle_ime");

        float y = landscape ? 0.64f : 0.54f;
        float step = landscape ? 0.14f : 0.066f;
        addProjectionButton(layout, "Ctrl", HudAction.modifier(29), left, y);
        addProjectionButton(layout, "Alt", HudAction.modifier(56), left, y + step);
        addProjectionButton(layout, "Shift", HudAction.modifier(42), left, y + step * 2);
        float outer = landscape ? 0.165f : left;
        addProjectionButton(layout, "Esc", HudAction.key(1), outer, y + step * (landscape ? 1 : 3));
        addProjectionButton(layout, "Tab", HudAction.key(15), outer, y + step * (landscape ? 2 : 4));

        HudButton scroll = addProjectionButton(layout, "", HudAction.key(0), right, landscape ? 0.42f : 0.39f);
        scroll.widgetType = HudButton.WIDGET_SCROLLBAR;
        scroll.trackpointMode = "vertical";
        scroll.widthDp = 28;
        scroll.heightDp = landscape ? 80 : 90;

        HudButton mouseLeft = addProjectionButton(layout, "", HudAction.system("mouse_left"), right, y);
        mouseLeft.iconId = HudVectorIcons.ICON_MOUSE_L;
        HudButton mouseRight = addProjectionButton(layout, "", HudAction.system("mouse_right"), right, y + step);
        mouseRight.iconId = HudVectorIcons.ICON_MOUSE_R;
        HudButton keyboard = addProjectionButton(layout, "", HudAction.system("toggle_ime"), right,
                y + step * 2);
        keyboard.iconId = HudVectorIcons.ICON_KEYBOARD;
        keyboard.sendOnRelease = true;
        keyboard.popupAction = HudAction.system("toggle_vk");
        return layout;
    }

    private static HudButton addProjectionButton(HudLayout layout, String label, HudAction action, float x, float y) {
        HudButton button = new HudButton();
        button.label = label;
        button.action = action;
        button.posXPercent = x;
        button.posYPercent = y;
        button.widthDp = 42;
        button.heightDp = 36;
        button.opacity = 0.78f;
        button.bgColor = 0xFF222733;
        button.textColor = 0xFFDDE6F1;
        button.borderColor = 0xFF353D4C;
        layout.floatingButtons.add(button);
        return button;
    }

    /** A portable file contains the six layouts in one slot. */
    public JSONObject exportSlot(int slot) throws JSONException {
        if (slot < 0 || slot > 2) throw new JSONException("Invalid layout slot");
        JSONObject result = new JSONObject();
        result.put("format", "anland-hud-layout");
        result.put("version", 1);
        result.put("layout", writeLayouts(new JSONObject(), slot, false));
        return result;
    }

    /** Imports one slot from a portable file or an older full-profile export. */
    public void importSlot(JSONObject document, int source, int destination) throws JSONException {
        if (source < 0 || source > 2 || destination < 0 || destination > 2)
            throw new JSONException("Invalid layout slot");
        boolean portable = "anland-hud-layout".equals(document.optString("format"));
        if (document.has("format") && !portable) throw new JSONException("Unknown layout format");
        JSONObject layouts = portable ? document.getJSONObject("layout")
                : source == 0 ? document : document.getJSONObject("layout_" + (source + 1));
        boolean topLevel = !portable && source == 0;
        HudLayout[] parsed = new HudLayout[LAYOUT_KEYS.length];
        for (int i = 0; i < LAYOUT_KEYS.length; i++) {
            String key = layoutKey(i, topLevel);
            if (!layouts.has(key) && (i >= 4 || (topLevel && i >= 2))) {
                parsed[i] = i >= 4 ? createProjectionLayout((i & 1) != 0) : new HudLayout();
                continue;
            }
            if (i >= 4 && layouts.optJSONArray(key) != null) {
                parsed[i] = projectionLayoutFromJSON(layouts, key);
                continue;
            }
            JSONObject item = layouts.getJSONObject(key);
            if (item.has("floating_buttons") && item.optJSONArray("floating_buttons") == null ||
                    item.has("dock_items") && item.optJSONArray("dock_items") == null)
                throw new JSONException("Invalid layout controls");
            parsed[i] = HudLayout.fromJSON(item);
        }
        for (int i = 0; i < parsed.length; i++)
            setLayout(destination, i, parsed[i]);
    }

    private static String layoutKey(int index, boolean topLevel) {
        return LAYOUT_KEYS[index] + (topLevel ? "_layout" : "");
    }

    private void setLayout(int slot, int index, HudLayout layout) {
        if (slot != 0) {
            extraLayouts[slot - 1][index] = layout;
            return;
        }
        switch (index) {
            case 0: portraitLayout = layout; break;
            case 1: landscapeLayout = layout; break;
            case 2: keyboardPortraitLayout = layout; break;
            case 3: keyboardLandscapeLayout = layout; break;
            case 4: projectionPortraitLayout = layout; break;
            case 5: projectionLandscapeLayout = layout; break;
            default: throw new IllegalArgumentException("Invalid layout index");
        }
    }

    private static HudLayout projectionLayoutFromJSON(JSONObject layouts, String key) throws JSONException {
        JSONArray buttons = layouts.optJSONArray(key);
        JSONObject object = layouts.optJSONObject(key);
        if (buttons != null) {
            object = new JSONObject().put("dock_enabled", false).put("floating_buttons", buttons);
        }
        if (object == null) {
            HudLayout empty = new HudLayout();
            empty.dockEnabled = false;
            return empty;
        }
        return HudLayout.fromJSON(object);
    }

    private JSONObject writeLayouts(JSONObject object, int slot, boolean topLevel) throws JSONException {
        for (int i = 0; i < LAYOUT_KEYS.length; i++)
            object.put(layoutKey(i, topLevel), getLayout(slot, (i & 1) != 0, i / 2).toJSON());
        return object;
    }

    public JSONObject toJSON() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("version", version);
        obj.put("profile_name", profileName);
        obj.put("first_time_notice_shown", firstTimeNoticeShown);
        writeLayouts(obj, 0, true);
        for (int slot = 1; slot <= 2; slot++)
            obj.put("layout_" + (slot + 1), writeLayouts(new JSONObject(), slot, false));
        return obj;
    }

    public static HudLayoutProfile fromJSON(String jsonStr) {
        if (jsonStr == null || jsonStr.trim().isEmpty()) return new HudLayoutProfile();
        try {
            JSONObject obj = new JSONObject(jsonStr);
            HudLayoutProfile profile = new HudLayoutProfile();
            profile.profileName = obj.optString("profile_name", "Niri WM Profile");
            profile.firstTimeNoticeShown = obj.optBoolean("first_time_notice_shown", false);
            for (int slot = 0; slot <= 2; slot++) {
                JSONObject layouts = slot == 0 ? obj : obj.optJSONObject("layout_" + (slot + 1));
                if (layouts == null) continue;
                for (int i = 0; i < LAYOUT_KEYS.length; i++) {
                    String key = layoutKey(i, slot == 0);
                    if (!layouts.has(key)) continue;
                    if (i >= 4) {
                        profile.setLayout(slot, i, projectionLayoutFromJSON(layouts, key));
                    } else {
                        JSONObject layout = layouts.optJSONObject(key);
                        if (layout != null || (slot == 0 && i < 2))
                            profile.setLayout(slot, i, HudLayout.fromJSON(layout));
                    }
                }
            }
            return profile;
        } catch (JSONException e) {
            return new HudLayoutProfile();
        }
    }
}
