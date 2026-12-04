package com.anland.consumer;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;

public final class ProjectionBackdropMappingTest {
    private static final float EPSILON = 0.001f;

    @Test public void wideOutputFitsCenteredInPortraitSafeArea() {
        assertArrayEquals(new float[]{40, 403.125f, 740, 796.875f},
                ProjectionBackdropView.fitViewport(40, 100, 740, 1100, 1920, 1080), EPSILON);
    }

    @Test public void tallOutputFitsCenteredInLandscapeSafeArea() {
        assertArrayEquals(new float[]{425, 40, 695, 520},
                ProjectionBackdropView.fitViewport(60, 40, 1060, 520, 1080, 1920), EPSILON);
    }

    @Test public void mapsPenCenterAndClampsPointsOutsideFrame() {
        assertArrayEquals(new float[]{959.5f, 539.5f},
                ProjectionBackdropView.mapPoint(300, 200, 100, 100, 500, 300, 1920, 1080), EPSILON);
        assertArrayEquals(new float[]{0, 1079},
                ProjectionBackdropView.mapPoint(-50, 900, 100, 100, 500, 300, 1920, 1080), EPSILON);
        assertArrayEquals(new float[]{1919, 0},
                ProjectionBackdropView.mapPoint(600, -1, 100, 100, 500, 300, 1920, 1080), EPSILON);
    }

    @Test public void rejectsMissingOutputOrEmptyFrame() {
        assertArrayEquals(new float[4],
                ProjectionBackdropView.fitViewport(50, 10, 50, 1080, 1920, 1080), EPSILON);
        assertNull(ProjectionBackdropView.mapPoint(100, 100, 0, 0, 0, 500, 1920, 1080));
        assertNull(ProjectionBackdropView.mapPoint(100, 100, 0, 0, 500, 500, 0, 0));
    }
}
