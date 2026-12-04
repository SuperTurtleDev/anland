package com.anland.consumer;

/** Resolves uncaptured mouse motion in controller pixels, independent of output size. */
final class RelativePointerMotion {
    interface Receiver {
        void move(float dx, float dy);
    }

    private final Receiver receiver;
    private int deviceId;
    private float lastX = Float.NaN;
    private float lastY = Float.NaN;

    RelativePointerMotion(Receiver receiver) {
        this.receiver = receiver;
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
        if (Float.isFinite(dx) && Float.isFinite(dy) && (dx != 0f || dy != 0f))
            receiver.move(dx, dy);
    }

    void reset() {
        lastX = lastY = Float.NaN;
    }
}
