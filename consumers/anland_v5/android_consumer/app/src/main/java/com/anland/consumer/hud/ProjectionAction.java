package com.anland.consumer.hud;

import com.anland.consumer.R;

/** System commands shared by the HUD picker, presets, and the projection controller. */
public enum ProjectionAction {
    SETTINGS("projection_settings", R.string.projection_title, HudVectorIcons.ICON_MONITOR),
    ROTATE("projection_rotate", R.string.projection_rotate, HudVectorIcons.ICON_ROTATE),
    DIM_LOCK("projection_dim_lock", R.string.projection_dim_lock, HudVectorIcons.ICON_MOON_LOCK),
    HDR_PANEL("projection_hdr_panel", R.string.projection_hdr_panel, HudVectorIcons.ICON_SUN),
    CENTER_CURSOR("projection_center_cursor", R.string.projection_center_cursor, HudVectorIcons.ICON_CROSSHAIR),
    STOP("projection_stop", R.string.projection_stop, HudVectorIcons.ICON_POWER);


    static final String PREVIOUS_REFRESH_COMMAND = "projection_refresh_rate";
    static final String REMOVED_TABLET_COMMAND = "projection_tablet_mode";
    private static final ProjectionAction[] ACTIONS = values();
    public final String command;
    public final int label;
    public final String icon;

    ProjectionAction(String command, int label, String icon) {
        this.command = command;
        this.label = label;
        this.icon = icon;
    }

    public HudAction binding() {
        return HudAction.system(command);
    }

    public static ProjectionAction fromCommand(String command) {
        for (ProjectionAction action : ACTIONS) {
            if (action.command.equals(command)) return action;
        }
        return null;
    }

    static ProjectionAction fromBinding(HudAction action) {
        return action != null && HudAction.TYPE_SYSTEM.equals(action.type)
                ? fromCommand(action.systemCommand) : null;
    }
}
