package com.anland.consumer.hud;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static com.anland.consumer.hud.HudOverlayView.LAYER_PROJECTION;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

public final class HudLayoutProfileProjectionTest {
    @Test public void sixProjectionLayoutsRoundTripIndependentlyOfDesktopAndKeyboard() throws Exception {
        HudLayoutProfile profile = new HudLayoutProfile();
        for (int slot = 0; slot < 3; slot++) {
            profile.getLayout(slot, false, LAYER_PROJECTION).floatingButtons.get(0).label = "Portrait " + slot;
            profile.getLayout(slot, true, LAYER_PROJECTION).floatingButtons.get(0).label = "Landscape " + slot;
        }
        HudLayoutProfile restored = HudLayoutProfile.fromJSON(profile.toJSON().toString());
        for (int slot = 0; slot < 3; slot++) {
            assertEquals("Portrait " + slot,
                    restored.getLayout(slot, false, LAYER_PROJECTION).floatingButtons.get(0).label);
            assertEquals("Landscape " + slot,
                    restored.getLayout(slot, true, LAYER_PROJECTION).floatingButtons.get(0).label);
            for (boolean landscape : new boolean[]{false, true}) {
                for (boolean keyboard : new boolean[]{false, true}) {
                    assertEquals(profile.getLayout(slot, landscape, keyboard).toJSON().toString(),
                            restored.getLayout(slot, landscape, keyboard).toJSON().toString());
                }
            }
        }
        assertNotSame(restored.projectionPortraitLayout, restored.getLayout(1, false, LAYER_PROJECTION));
    }

    @Test public void missingProjectionKeysLoadDefaultsForOldProfilesAndPortableSlots() throws Exception {
        HudLayoutProfile profile = new HudLayoutProfile();
        JSONObject old = profile.toJSON();
        old.remove("projection_portrait_layout");
        old.remove("projection_landscape_layout");
        for (int slot = 1; slot <= 2; slot++) {
            JSONObject layouts = old.getJSONObject("layout_" + (slot + 1));
            layouts.remove("projection_portrait");
            layouts.remove("projection_landscape");
        }
        HudLayoutProfile restored = HudLayoutProfile.fromJSON(old.toString());
        for (int slot = 0; slot < 3; slot++) {
            assertPreset(restored.getLayout(slot, false, LAYER_PROJECTION));
            assertPreset(restored.getLayout(slot, true, LAYER_PROJECTION));
        }
        JSONObject portable = profile.exportSlot(1);
        portable.getJSONObject("layout").remove("projection_portrait");
        portable.getJSONObject("layout").remove("projection_landscape");
        restored.importSlot(portable, 0, 2);
        assertPreset(restored.getLayout(2, false, LAYER_PROJECTION));
        assertPreset(restored.getLayout(2, true, LAYER_PROJECTION));
        assertEquals(profile.getLayout(1, false, false).toJSON().toString(),
                restored.getLayout(2, false, false).toJSON().toString());

        restored.importSlot(new JSONObject(DefaultHudLayout2.JSON), 0, 0);
        assertPreset(restored.projectionPortraitLayout);
        assertPreset(restored.projectionLandscapeLayout);
    }

    @Test public void emptyProjectionLayoutsStayEmptyAcrossProfileAndPortableImports() throws Exception {
        HudLayoutProfile profile = new HudLayoutProfile();
        JSONObject json = profile.toJSON();
        json.put("projection_portrait_layout", new JSONArray());
        json.getJSONObject("layout_2").put("projection_landscape", new JSONArray());
        HudLayoutProfile restored = HudLayoutProfile.fromJSON(json.toString());
        assertTrue(restored.getLayout(0, false, LAYER_PROJECTION).floatingButtons.isEmpty());
        assertTrue(restored.getLayout(1, true, LAYER_PROJECTION).floatingButtons.isEmpty());
        assertPreset(restored.getLayout(1, false, LAYER_PROJECTION));

        profile.importSlot(restored.exportSlot(1), 0, 2);
        assertTrue(profile.getLayout(2, true, LAYER_PROJECTION).floatingButtons.isEmpty());
        assertPreset(profile.getLayout(2, false, LAYER_PROJECTION));

        JSONObject portable = restored.exportSlot(0);
        portable.getJSONObject("layout").put("projection_landscape", new JSONArray());
        profile.importSlot(portable, 0, 0);
        assertTrue(profile.projectionPortraitLayout.floatingButtons.isEmpty());
        assertTrue(profile.projectionLandscapeLayout.floatingButtons.isEmpty());
    }

    @Test public void projectionOnlyAndUnlockBindingsIncludeMixedAndNestedActions() {
        HudButton button = new HudButton();
        button.action = ProjectionAction.ROTATE.binding();
        assertTrue(button.isProjectionOnlyAction());
        button.popupAction = HudAction.key(1);
        assertFalse(button.isProjectionOnlyAction());

        HudButton settings = new HudButton();
        settings.action = ProjectionAction.SETTINGS.binding();
        settings.longPressAction = ProjectionAction.STOP.binding();
        assertFalse(settings.isProjectionOnlyAction());

        HudButton dpad = new HudButton();
        dpad.widgetType = HudButton.WIDGET_DPAD;
        dpad.dpadLeftAction = ProjectionAction.DIM_LOCK.binding();
        HudButton group = new HudButton();
        group.widgetType = HudButton.WIDGET_GROUP;
        group.children.add(dpad);
        assertTrue(group.hasDimLockAction());
        assertFalse(group.isProjectionOnlyAction());

        HudButton gesture = new HudButton();
        gesture.widgetType = HudButton.WIDGET_SUPER_GESTURE;
        gesture.swipeDownAction = ProjectionAction.DIM_LOCK.binding();
        assertTrue(gesture.hasDimLockAction());
    }

    @Test public void legacyRefreshBindingsBecomeRotationWithoutChangingLayout() throws Exception {
        HudLayoutProfile profile = new HudLayoutProfile();
        JSONObject portable = profile.exportSlot(0);
        JSONObject first = portable.getJSONObject("layout").getJSONObject("projection_landscape")
                .getJSONArray("floating_buttons").getJSONObject(0);
        first.put("icon_id", "refresh_cw");
        first.put("pos_x_pct", 0.271);
        first.put("pos_y_pct", 0.421);
        first.getJSONObject("action").put("command", "projection_refresh_rate");
        first.put("popup_action", HudAction.system("projection_refresh_rate").toJSON());

        profile.importSlot(portable, 0, 2);

        HudButton restored = profile.getLayout(2, true, LAYER_PROJECTION).floatingButtons.get(0);
        assertEquals(ProjectionAction.ROTATE.command, restored.action.systemCommand);
        assertEquals(ProjectionAction.ROTATE.command, restored.popupAction.systemCommand);
        assertEquals(HudVectorIcons.ICON_ROTATE, restored.iconId);
        assertEquals(0.271f, restored.posXPercent, 0.0001f);
        assertEquals(0.421f, restored.posYPercent, 0.0001f);
        assertEquals(ProjectionAction.ROTATE.command, HudLayoutProfile.fromJSON(profile.toJSON().toString())
                .getLayout(2, true, LAYER_PROJECTION).floatingButtons.get(0).action.systemCommand);
    }

    @Test public void removedTabletModeToggleButtonsAreDroppedOnLoad() throws Exception {
        HudLayoutProfile profile = new HudLayoutProfile();
        JSONObject portable = profile.exportSlot(0);
        org.json.JSONArray buttons = portable.getJSONObject("layout")
                .getJSONObject("projection_landscape")
                .getJSONArray("floating_buttons");
        int before = buttons.length();
        HudButton legacy = new HudButton();
        legacy.action = HudAction.system("projection_tablet_mode");
        buttons.put(legacy.toJSON());

        profile.importSlot(portable, 0, 2);

        HudLayout imported = profile.getLayout(2, true, LAYER_PROJECTION);
        assertEquals(before, imported.floatingButtons.size());
        assertFalse(imported.floatingButtons.stream()
                .anyMatch(b -> "projection_tablet_mode".equals(b.action.systemCommand)));
    }

    private static void assertPreset(HudLayout layout) {
        assertFalse(layout.dockEnabled);
        assertTrue(layout.floatingButtons.stream().anyMatch(HudButton::hasDimLockAction));
        assertFalse(layout.floatingButtons.stream().anyMatch(b -> HudButton.WIDGET_TOUCHPAD.equals(b.widgetType)));
        HudButton settings = layout.floatingButtons.stream()
                .filter(b -> ProjectionAction.SETTINGS.command.equals(b.action.systemCommand)).findFirst().get();
        assertEquals(ProjectionAction.STOP.command, settings.longPressAction.systemCommand);
        assertEquals(1000, settings.longPressMs);
    }
}
