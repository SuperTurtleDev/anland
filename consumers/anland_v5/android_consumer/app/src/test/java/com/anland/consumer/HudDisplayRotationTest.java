package com.anland.consumer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class HudDisplayRotationTest {
    @Test public void recordsOriginalFreePolicyWithTheCurrentOrientation() {
        HudDisplayRotation.Policy policy = HudDisplayRotation.parsePolicy("free\r\ndefault\n", 3);
        assertFalse(policy.locked);
        assertEquals(3, policy.rotation);
        assertEquals("default", policy.fixed);
        assertFalse(policy.matchesOverride(3));
    }

    @Test public void onlyAnExactLockedOverrideCanBeRestored() {
        HudDisplayRotation.Policy policy = HudDisplayRotation.parsePolicy("lock 0\nenabled\n", 3);
        assertTrue(policy.matchesOverride(0));
        assertFalse(policy.matchesOverride(3));
        assertFalse(HudDisplayRotation.parsePolicy("lock 0\ndisabled\n", 0).matchesOverride(0));
    }

    @Test public void rejectsUnknownOrIncompleteWindowManagerReplies() {
        assertNull(HudDisplayRotation.parsePolicy("Unknown command: user-rotation", 0));
        assertNull(HudDisplayRotation.parsePolicy("lock 4\nenabled\n", 0));
        assertNull(HudDisplayRotation.parsePolicy("lock 1\nunknown\n", 0));
    }
}
