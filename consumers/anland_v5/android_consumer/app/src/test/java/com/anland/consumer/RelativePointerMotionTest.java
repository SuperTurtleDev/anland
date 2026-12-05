package com.anland.consumer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class RelativePointerMotionTest {
    private final List<float[]> events = new ArrayList<>();
    private final RelativePointerMotion motion = new RelativePointerMotion(
            (dx, dy) -> events.add(new float[]{dx, dy}));

    @Test
    public void usesReportedAxesEvenAtControllerEdge() {
        motion.accept(1, 100, 200, 3, -2);
        motion.accept(1, 100, 200, 4, 0);
        assertEquals(2, events.size());
        assertArrayEquals(new float[]{3, -2}, events.get(0), 0);
        assertArrayEquals(new float[]{4, 0}, events.get(1), 0);
    }

    @Test
    public void derivesDeltasForMiceWithOnlyAbsoluteAxes() {
        motion.accept(1, 200, 300, 0, 0);
        motion.accept(1, 203, 298, 0, 0);
        assertEquals(1, events.size());
        assertArrayEquals(new float[]{3, -2}, events.get(0), 0);
    }

    @Test
    public void doesNotJumpAcrossDeviceReplacementOrFocusChange() {
        motion.accept(1, 200, 300, 0, 0);
        motion.accept(2, 600, 400, 0, 0);
        motion.reset();
        motion.accept(2, 40, 80, 0, 0);
        assertEquals(0, events.size());
        motion.accept(2, 39, 84, 0, 0);
        assertEquals(1, events.size());
        assertArrayEquals(new float[]{-1, 4}, events.get(0), 0);
    }

    @Test
    public void doesNotEmitFramesWithoutDisplacement() {
        motion.accept(1, 200, 300, 0, 0);   // first sample: no previous position yet
        motion.accept(1, 200, 300, 0, 0);   // unchanged
        motion.accept(1, 200, 300, 0f, 0f);
        assertEquals(0, events.size());
        motion.accept(1, 200, 300, 1, 0);
        assertEquals(1, events.size());
        assertArrayEquals(new float[]{1, 0}, events.get(0), 0);
    }

    @Test
    public void dropsNonFiniteAxesInsteadOfPoisoningThePointer() {
        motion.accept(1, 100, 200, 0, 0);
        motion.accept(1, 100, 200, Float.NaN, 5);
        motion.accept(1, 100, 200, 3, Float.NaN);
        assertEquals(0, events.size());
        motion.accept(1, 103, 200, 0, 0);
        assertEquals(1, events.size());
        assertArrayEquals(new float[]{3, 0}, events.get(0), 0);
    }

    @Test
    public void aNonFinitePositionOnlyDropsItsOwnFrame() {
        motion.accept(1, 100, 200, 0, 0);
        motion.accept(1, Float.NaN, Float.NaN, 0, 0);
        // The comparison base was NaN, so this frame cannot make a safe delta.
        motion.accept(1, 120, 220, 0, 0);
        assertEquals(0, events.size());
        motion.accept(1, 125, 215, 0, 0);
        assertEquals(1, events.size());
        assertArrayEquals(new float[]{5, -5}, events.get(0), 0);
    }

    @Test
    public void reportsAbsolutePositionOnEntryWithoutInventingDelta() {
        RelativePointerMotion absolute = new RelativePointerMotion(
                (x, y, dx, dy) -> events.add(new float[]{x, y, dx, dy}));
        absolute.accept(1, 200, 300, 0, 0);
        absolute.accept(1, 204, 302, 0, 0);
        absolute.reset();
        absolute.accept(1, 10, 20, 0, 0);

        assertEquals(3, events.size());
        assertArrayEquals(new float[]{200, 300, 0, 0}, events.get(0), 0);
        assertArrayEquals(new float[]{204, 302, 4, 2}, events.get(1), 0);
        assertArrayEquals(new float[]{10, 20, 0, 0}, events.get(2), 0);
    }
}
