package com.anland.consumer;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class ExternalDisplayRefreshRateTest {
    @Test public void skipsTheHardwareSwitchWhenTheModeAlreadyMatches() {
        assertFalse(ExternalDisplayRefreshRate.needsHardwareSwitch(false, 60000, 60000));
        assertFalse(ExternalDisplayRefreshRate.needsHardwareSwitch(false, 144000, 144000));
    }

    @Test public void switchesWhenTheModeDoesNotMatchYet() {
        assertTrue(ExternalDisplayRefreshRate.needsHardwareSwitch(false, 60000, 144000));
        assertTrue(ExternalDisplayRefreshRate.needsHardwareSwitch(false, 144000, 60000));
    }

    @Test public void alwaysSwitchesAfterAnEarlierHardwareOverride() {
        // Regression: switching back to the system rate (60 Hz after a 144 Hz override)
        // must reach the hardware even though display.getMode() already reports 60 Hz,
        // otherwise the panel stays on the old override forever.
        assertTrue(ExternalDisplayRefreshRate.needsHardwareSwitch(true, 60000, 60000));
        assertTrue(ExternalDisplayRefreshRate.needsHardwareSwitch(true, 144000, 144000));
    }
}
