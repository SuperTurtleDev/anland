package com.anland.consumer.hud;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Model representing a single customizable on-screen widget (Button, TrackPoint, Super Gesture).
 */
public final class HudButton {
    public static final String WIDGET_STANDARD = "button";
    public static final String WIDGET_SUPER_GESTURE = "super_gesture";
    public static final String WIDGET_TRACKPOINT = "trackpoint";
    public static final String WIDGET_TOUCHPAD = "touchpad";
    public static final String WIDGET_SCROLLBAR = "scrollbar";
    public static final String WIDGET_DPAD = "dpad";
    /** Container that holds child keys and moves them as one unit. */
    public static final String WIDGET_GROUP = "group";

    // Strongly-typed mirror of WIDGET_* above, used by code that switches
    // over the widget kind (e.g. the toolbar's add-widget chooser).
    public enum WidgetKind {
        KEY,           // WIDGET_STANDARD
        SUPER_GESTURE, // WIDGET_SUPER_GESTURE
        TRACKPOINT,    // WIDGET_TRACKPOINT
        TOUCHPAD,      // WIDGET_TOUCHPAD
        SCROLLBAR,     // WIDGET_SCROLLBAR
        DPAD,          // WIDGET_DPAD
        GROUP          // WIDGET_GROUP
    }

    public String id = UUID.randomUUID().toString();
    public String widgetType = WIDGET_STANDARD;
    public String label = "BTN";

    // Position as screen percentages [0.0 - 1.0] for resolution/rotation independence
    public float posXPercent = 0.5f;
    public float posYPercent = 0.5f;

    // Size in density-independent pixels (dp)
    public int widthDp = 64;
    public int heightDp = 40;
    /** Inner padding for WIDGET_GROUP, in dp. */
    public int padDp = 8;
    // Zalith-style 8 button corner shapes:
    // 1: Top-Left, 2: Top-Right, 3: Bottom-Left, 4: Bottom-Right,
    // 5: Left Both, 6: Right Both, 7: All 4 Corners (default), 8: None (Sharp 90deg)
    public static final int CORNER_TOP_LEFT = 1;
    public static final int CORNER_TOP_RIGHT = 2;
    public static final int CORNER_BOTTOM_LEFT = 3;
    public static final int CORNER_BOTTOM_RIGHT = 4;
    public static final int CORNER_LEFT_BOTH = 5;
    public static final int CORNER_RIGHT_BOTH = 6;
    public static final int CORNER_ALL = 7;
    public static final int CORNER_NONE = 8;
    public int cornerShape = CORNER_ALL;

    public int cornerRadiusDp = 8;
    public float opacity = 0.85f;

    // Styling colors (ARGB hex)
    public int bgColor = 0xFF424242; // Alight Motion dark charcoal C23C479
    public int textColor = 0xFFFFFFFF;
    public int activeColor = 0xFFA39CB8; // Lilac pastel C23C479
    public int borderStrokeWidthDp = 1;  // 0 = none, 1..10 dp
    public int borderColor = 0xFFFFFFFF; // Clean white border default
    public String iconId = null;         // Pure vector icon identifier (e.g. "save", "copy", "up"...)
    public int styleVariant = 0;         // Widget-specific visual variant (0=default/minimal, 1=classic/matte, 2=outline/glass)

    // Text Alignment: 0 = Center (default), 1 = Left, 2 = Right
    public static final int ALIGN_CENTER = 0;
    public static final int ALIGN_LEFT = 1;
    public static final int ALIGN_RIGHT = 2;
    public int textAlign = ALIGN_CENTER;

    // Action mappings
    public HudAction action = new HudAction();
    /** Defer the primary action until release, allowing an upward swipe to replace it. */
    public boolean sendOnRelease = false;

    /**
     * Children of a WIDGET_GROUP container. They are drawn by HudGroupView,
     * which arranges them in a centred grid inside the container, so moving the
     * group moves them all as one unit. Their posXPercent / posYPercent are
     * ignored for group children and only kept so old profiles still load.
     */
    public List<HudButton> children = new ArrayList<>();
    public HudAction popupAction = null; // optional swipe-up secondary action
    public HudAction longPressAction = null;
    public static final int LONG_PRESS_MIN_MS = 500;
    public static final int LONG_PRESS_MAX_MS = 3000;
    public int longPressMs = 1000;

    // Super gesture specific mappings
    public HudAction swipeLeftAction = HudAction.combo(125, 105);   // Super + Left
    public HudAction swipeRightAction = HudAction.combo(125, 106);  // Super + Right
    public HudAction swipeUpAction = HudAction.combo(125, 24);      // Super + O (Overview)
    public HudAction swipeDownAction = HudAction.combo(125, 57);    // Super + Space (Launcher)
    public int swipeThresholdDp = 30;

    // TrackPoint specific mappings
    public float trackpointSensitivity = 1.5f;
    public int trackpointDeadzoneDp = 4;
    public static final String MODE_MOUSE = "mouse";
    public static final String MODE_SCROLL = "scroll";
    public String trackpointMode = MODE_MOUSE;

    // Per-button haptic feedback toggle (default: enabled)
    public boolean hapticEnabled = true;

    // Independent held actions for the sliding cross; Linux keyboard arrows by default.
    public HudAction dpadUpAction = HudAction.key(103);
    public HudAction dpadDownAction = HudAction.key(108);
    public HudAction dpadLeftAction = HudAction.key(105);
    public HudAction dpadRightAction = HudAction.key(106);

    public HudButton() {}

    public HudAction directionalAction(int slot) {
        boolean dpad = WIDGET_DPAD.equals(widgetType);
        switch (slot) {
            case 2: return dpad ? dpadLeftAction : swipeLeftAction;
            case 3: return dpad ? dpadRightAction : swipeRightAction;
            case 4: return dpad ? dpadUpAction : swipeUpAction;
            case 5: return dpad ? dpadDownAction : swipeDownAction;
            default: throw new IllegalArgumentException("Invalid direction slot");
        }
    }

    public void setDirectionalAction(int slot, HudAction value) {
        if (WIDGET_DPAD.equals(widgetType)) {
            switch (slot) {
                case 2: dpadLeftAction = value; break;
                case 3: dpadRightAction = value; break;
                case 4: dpadUpAction = value; break;
                case 5: dpadDownAction = value; break;
                default: throw new IllegalArgumentException("Invalid direction slot");
            }
        } else {
            switch (slot) {
                case 2: swipeLeftAction = value; break;
                case 3: swipeRightAction = value; break;
                case 4: swipeUpAction = value; break;
                case 5: swipeDownAction = value; break;
                default: throw new IllegalArgumentException("Invalid direction slot");
            }
        }
    }

    private static Object actionJSON(HudAction value) throws JSONException {
        return value == null ? JSONObject.NULL : value.toJSON();
    }

    private static HudAction copyAction(HudAction value) {
        return value == null ? null : value.copy();
    }

    public JSONObject toJSON() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", id);
        obj.put("widget_type", widgetType);
        obj.put("label", label);
        obj.put("pos_x_pct", posXPercent);
        obj.put("pos_y_pct", posYPercent);
        obj.put("width_dp", widthDp);
        obj.put("height_dp", heightDp);
        obj.put("corner_shape", cornerShape);
        obj.put("corner_radius_dp", cornerRadiusDp);
        obj.put("opacity", opacity);
        obj.put("bg_color", bgColor);
        obj.put("text_color", textColor);
        obj.put("active_color", activeColor);
        obj.put("border_stroke_width_dp", borderStrokeWidthDp);
        obj.put("border_color", borderColor);
        if (iconId != null) obj.put("icon_id", iconId);
        obj.put("style_variant", styleVariant);
        obj.put("text_align", textAlign);
        obj.put("action", action.toJSON());
        obj.put("send_on_release", sendOnRelease);
        if (popupAction != null) {
            obj.put("popup_action", actionJSON(popupAction));
        }
        // Explicit null distinguishes a cleared binding from a pre-migration profile.
        obj.put("long_press_action", actionJSON(longPressAction));
        obj.put("long_press_ms", longPressMs);

        if (WIDGET_SUPER_GESTURE.equals(widgetType)) {
            obj.put("swipe_left", actionJSON(swipeLeftAction));
            obj.put("swipe_right", actionJSON(swipeRightAction));
            obj.put("swipe_up", actionJSON(swipeUpAction));
            obj.put("swipe_down", actionJSON(swipeDownAction));
            obj.put("swipe_threshold_dp", swipeThresholdDp);
        } else if (WIDGET_TRACKPOINT.equals(widgetType) || WIDGET_TOUCHPAD.equals(widgetType) || WIDGET_SCROLLBAR.equals(widgetType)) {
            obj.put("trackpoint_sensitivity", trackpointSensitivity);
            obj.put("trackpoint_deadzone_dp", trackpointDeadzoneDp);
            obj.put("trackpoint_mode", trackpointMode != null ? trackpointMode : MODE_MOUSE);
        }
        if (WIDGET_DPAD.equals(widgetType)) {
            obj.put("dpad_up", actionJSON(dpadUpAction));
            obj.put("dpad_down", actionJSON(dpadDownAction));
            obj.put("dpad_left", actionJSON(dpadLeftAction));
            obj.put("dpad_right", actionJSON(dpadRightAction));
        }
        obj.put("haptic_enabled", hapticEnabled);
        if (WIDGET_GROUP.equals(widgetType)) {
            obj.put("pad_dp", padDp);
            JSONArray kids = new JSONArray();
            for (HudButton child : children) kids.put(child.toJSON());
            obj.put("children", kids);
        }
        return obj;
    }

    public static HudButton fromJSON(JSONObject obj) {
        if (obj == null) return null;
        // Old gamepad-only buttons have no desktop action and must not remain as dead keys.
        JSONObject oldAction = obj.optJSONObject("action");
        if (WIDGET_STANDARD.equals(obj.optString("widget_type", WIDGET_STANDARD))
                && oldAction != null && "gamepad".equals(oldAction.optString("type"))) return null;
        // Drop dedicated obsolete mode buttons, but keep buttons with a separate popup action.
        if (WIDGET_STANDARD.equals(obj.optString("widget_type", WIDGET_STANDARD))
                && HudAction.isRemovedDeckCommand(oldAction)
                && obj.optJSONObject("popup_action") == null) return null;
        HudButton b = new HudButton();
        b.id = obj.optString("id", UUID.randomUUID().toString());
        b.widgetType = obj.optString("widget_type", WIDGET_STANDARD);
        b.label = obj.optString("label", "BTN");
        b.posXPercent = (float) obj.optDouble("pos_x_pct", 0.5);
        b.posYPercent = (float) obj.optDouble("pos_y_pct", 0.5);
        b.widthDp = obj.optInt("width_dp", 64);
        b.heightDp = obj.optInt("height_dp", 40);
        b.cornerShape = obj.optInt("corner_shape", CORNER_ALL);
        b.cornerRadiusDp = obj.optInt("corner_radius_dp", 8);
        b.opacity = (float) obj.optDouble("opacity", 0.85);
        b.bgColor = obj.optInt("bg_color", 0xFF424242);
        b.textColor = obj.optInt("text_color", 0xFFFFFFFF);
        b.activeColor = obj.optInt("active_color", 0xFFA39CB8);
        b.borderStrokeWidthDp = obj.optInt("border_stroke_width_dp", 1);
        b.borderColor = obj.optInt("border_color", 0xFFFFFFFF);
        if (obj.has("icon_id")) b.iconId = obj.optString("icon_id", null);
        b.styleVariant = obj.optInt("style_variant", 0);
        b.textAlign = obj.optInt("text_align", ALIGN_CENTER);
        JSONObject primary = obj.optJSONObject("action");
        b.action = HudAction.fromJSON(primary);
        if (HudVectorIcons.ICON_REFRESH.equals(b.iconId)
                && ProjectionAction.fromBinding(b.action) == ProjectionAction.ROTATE
                && ProjectionAction.PREVIOUS_REFRESH_COMMAND.equals(primary.optString("command")))
            b.iconId = HudVectorIcons.ICON_ROTATE;
        if (obj.has("popup_action")) {
            b.popupAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("popup_action")));
        }
        if (obj.has("long_press_action")) {
            JSONObject longAction = obj.optJSONObject("long_press_action");
            b.longPressAction = longAction == null ? null : dropRemovedProjectionAction(HudAction.fromJSON(longAction));
        } else if (WIDGET_STANDARD.equals(b.widgetType) && b.isVirtualKeyboardToggle()) {
            // Preserve the old hard-coded keyboard hold as an ordinary editable binding.
            b.longPressAction = HudAction.system("toggle_hud_hidden");
        }
        if (isRemovedTabletAction(b.action)) {
            if (WIDGET_STANDARD.equals(b.widgetType) && b.popupAction == null && b.longPressAction == null)
                return null;
            b.action = HudAction.key(0);
        }
        b.longPressMs = Math.max(LONG_PRESS_MIN_MS,
                Math.min(LONG_PRESS_MAX_MS, obj.optInt("long_press_ms", 1000)));
        // Existing popup buttons need to defer their primary action for the swipe to replace it.
        b.sendOnRelease = obj.optBoolean("send_on_release",
                ((b.popupAction != null || b.longPressAction != null) && !b.action.repeat));

        if (obj.has("swipe_left")) b.swipeLeftAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("swipe_left")));
        if (obj.has("swipe_right")) b.swipeRightAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("swipe_right")));
        if (obj.has("swipe_up")) b.swipeUpAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("swipe_up")));
        if (obj.has("swipe_down")) b.swipeDownAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("swipe_down")));
        if (obj.has("dpad_up")) b.dpadUpAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("dpad_up")));
        if (obj.has("dpad_down")) b.dpadDownAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("dpad_down")));
        if (obj.has("dpad_left")) b.dpadLeftAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("dpad_left")));
        if (obj.has("dpad_right")) b.dpadRightAction = dropRemovedProjectionAction(HudAction.fromJSON(obj.optJSONObject("dpad_right")));
        b.swipeThresholdDp = obj.optInt("swipe_threshold_dp", 30);

        b.trackpointSensitivity = (float) obj.optDouble("trackpoint_sensitivity", 1.5);
        b.trackpointDeadzoneDp = obj.optInt("trackpoint_deadzone_dp", 4);
        // Default to mouse mode when an old profile does not record a mode.
        b.trackpointMode = obj.optString("trackpoint_mode", MODE_MOUSE);
        if ("stick_left".equals(b.trackpointMode) || "stick_right".equals(b.trackpointMode))
            b.trackpointMode = MODE_MOUSE;
        b.hapticEnabled = obj.optBoolean("haptic_enabled", true);

        if (WIDGET_GROUP.equals(b.widgetType)) {
            b.padDp = obj.optInt("pad_dp", 8);
            JSONArray kids = obj.optJSONArray("children");
            if (kids != null) {
                for (int i = 0; i < kids.length(); i++) {
                    HudButton child = HudButton.fromJSON(kids.optJSONObject(i));
                    if (child != null) b.children.add(child);
                }
            }
        }

        return b;
    }

    /** True for the on-screen KB key: tapping it toggles the virtual keyboard. */
    public boolean isVirtualKeyboardToggle() {
        return action != null && HudAction.TYPE_SYSTEM.equals(action.type)
                && "toggle_vk".equals(action.systemCommand);
    }

    /** Controls that can bring the HUD back remain visible when it is hidden. */
    public boolean canToggleHudVisibility() {
        if (WIDGET_STANDARD.equals(widgetType) && (isHudVisibilityAction(action)
                || isHudVisibilityAction(popupAction) || isHudVisibilityAction(longPressAction))) return true;
        if (WIDGET_SUPER_GESTURE.equals(widgetType)
                && (isHudVisibilityAction(action) || isHudVisibilityAction(swipeLeftAction) || isHudVisibilityAction(swipeRightAction)
                || isHudVisibilityAction(swipeUpAction) || isHudVisibilityAction(swipeDownAction))) return true;
        if (WIDGET_DPAD.equals(widgetType)
                && (isHudVisibilityAction(dpadUpAction) || isHudVisibilityAction(dpadDownAction)
                || isHudVisibilityAction(dpadLeftAction) || isHudVisibilityAction(dpadRightAction))) return true;
        if (WIDGET_GROUP.equals(widgetType)) {
            for (HudButton child : children) if (child.canToggleHudVisibility()) return true;
        }
        return false;
    }

    private static boolean isHudVisibilityAction(HudAction action) {
        return action != null && HudAction.TYPE_SYSTEM.equals(action.type)
                && "toggle_hud_hidden".equals(action.systemCommand);
    }

    /** Keep mixed bindings usable when only their projection action is unavailable. */
    public boolean isProjectionOnlyAction() {
        return hasActionMatching(HudButton::isProjectionOnly)
                && !hasActionMatching(action -> !isProjectionOnly(action));
    }

    public boolean hasDimLockAction() {
        return hasProjectionAction(ProjectionAction.DIM_LOCK);
    }

    boolean hasProjectionAction(ProjectionAction action) {
        return hasActionMatching(binding -> ProjectionAction.fromBinding(binding) == action);
    }

    private static boolean isProjectionOnly(HudAction binding) {
        ProjectionAction action = ProjectionAction.fromBinding(binding);
        return action != null && action != ProjectionAction.SETTINGS;
    }

    private boolean hasActionMatching(Predicate<HudAction> predicate) {
        switch (widgetType) {
            case WIDGET_STANDARD:
                return matches(action, predicate) || matches(popupAction, predicate)
                        || matches(longPressAction, predicate);
            case WIDGET_SUPER_GESTURE:
                return matches(action, predicate) || matches(swipeLeftAction, predicate)
                        || matches(swipeRightAction, predicate) || matches(swipeUpAction, predicate)
                        || matches(swipeDownAction, predicate);
            case WIDGET_DPAD:
                return matches(dpadUpAction, predicate) || matches(dpadDownAction, predicate)
                        || matches(dpadLeftAction, predicate) || matches(dpadRightAction, predicate);
            case WIDGET_GROUP:
                for (HudButton child : children)
                    if (child.hasActionMatching(predicate)) return true;
                return false;
            default:
                return false;
        }
    }

    private static boolean isRemovedTabletAction(HudAction action) {
        return action != null && HudAction.TYPE_SYSTEM.equals(action.type)
                && ProjectionAction.REMOVED_TABLET_COMMAND.equals(action.systemCommand);
    }

    private static HudAction dropRemovedProjectionAction(HudAction action) {
        return isRemovedTabletAction(action) ? null : action;
    }

    private static boolean matches(HudAction action, Predicate<HudAction> predicate) {
        return action != null && (!HudAction.TYPE_KEY.equals(action.type) || action.code != 0)
                && predicate.test(action);
    }

    public HudButton duplicate() {
        HudButton d = new HudButton();
        d.id = UUID.randomUUID().toString();
        d.widgetType = this.widgetType;
        d.label = this.label;
        d.posXPercent = Math.min(0.95f, this.posXPercent + 0.04f);
        d.posYPercent = Math.min(0.95f, this.posYPercent + 0.04f);
        d.widthDp = this.widthDp;
        d.heightDp = this.heightDp;
        d.cornerShape = this.cornerShape;
        d.cornerRadiusDp = this.cornerRadiusDp;
        d.opacity = this.opacity;
        d.bgColor = this.bgColor;
        d.textColor = this.textColor;
        d.activeColor = this.activeColor;
        d.borderStrokeWidthDp = this.borderStrokeWidthDp;
        d.borderColor = this.borderColor;
        d.iconId = this.iconId;
        d.styleVariant = this.styleVariant;
        d.textAlign = this.textAlign;
        d.action = this.action.copy();
        d.sendOnRelease = this.sendOnRelease;
        if (this.popupAction != null) d.popupAction = copyAction(this.popupAction);
        d.longPressAction = copyAction(this.longPressAction);
        d.longPressMs = this.longPressMs;
        d.swipeLeftAction = copyAction(this.swipeLeftAction);
        d.swipeRightAction = copyAction(this.swipeRightAction);
        d.swipeUpAction = copyAction(this.swipeUpAction);
        d.swipeDownAction = copyAction(this.swipeDownAction);
        d.dpadUpAction = copyAction(this.dpadUpAction);
        d.dpadDownAction = copyAction(this.dpadDownAction);
        d.dpadLeftAction = copyAction(this.dpadLeftAction);
        d.dpadRightAction = copyAction(this.dpadRightAction);
        d.swipeThresholdDp = this.swipeThresholdDp;
        d.trackpointSensitivity = this.trackpointSensitivity;
        d.trackpointDeadzoneDp = this.trackpointDeadzoneDp;
        d.trackpointMode = this.trackpointMode;
        d.hapticEnabled = this.hapticEnabled;
        d.padDp = this.padDp;
        for (HudButton child : this.children) d.children.add(child.duplicate());
        return d;
    }
}
