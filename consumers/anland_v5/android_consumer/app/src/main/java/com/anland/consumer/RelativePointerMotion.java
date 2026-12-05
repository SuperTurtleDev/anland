package com.anland.consumer;

import android.view.MotionEvent;

/** Resolves uncaptured mouse motion in view pixels, independent of output size. */
final class RelativePointerMotion {
    interface Receiver {
        void move(float dx, float dy);
    }

    interface PositionReceiver {
        void move(float x, float y, float dx, float dy);
    }

    private final PositionReceiver receiver;
    private int deviceId;
    private float lastX = Float.NaN;
    private float lastY = Float.NaN;

    RelativePointerMotion(Receiver receiver) {
        this((x, y, dx, dy) -> {
            if (dx != 0f || dy != 0f)
                receiver.move(dx, dy);
        });
    }

    RelativePointerMotion(PositionReceiver receiver) {
        this.receiver = receiver;
    }

    void accept(MotionEvent event) {
        int device = event.getDeviceId();
        for (int i = 0; i < event.getHistorySize(); i++) {
            accept(device, event.getHistoricalX(0, i), event.getHistoricalY(0, i),
                    event.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, 0, i),
                    event.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, 0, i));
        }
        accept(device, event.getX(), event.getY(),
                event.getAxisValue(MotionEvent.AXIS_RELATIVE_X),
                event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y));
    }

    void accept(int device, float x, float y, float dx, float dy) {
        if (device != deviceId) {
            reset();
            deviceId = device;
        }
        // Some drivers omit relative axes. Use consecutive controller positions.
        if (dx == 0f && dy == 0f) {
            dx = x - lastX;
            dy = y - lastY;
        }
        lastX = x;
        lastY = y;
        if (!Float.isFinite(dx) || !Float.isFinite(dy)) {
            dx = 0f;
            dy = 0f;
        }
        receiver.move(x, y, dx, dy);
    }

    void reset() {
        lastX = lastY = Float.NaN;
    }
}
