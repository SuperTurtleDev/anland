package com.anland.consumer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Absolute positions may skip samples, but must never cross a button or reset boundary. */
final class SharePointer {
    static final class Motion {
        final int group, sequence;
        final double x, y;

        Motion(int group, int sequence, double x, double y) {
            this.group = group;
            this.sequence = sequence;
            this.x = x;
            this.y = y;
        }
    }

    private int group, sequence;
    private Motion pending;

    // Called on the WebRTC callback thread. Copy before the native buffer expires.
    // Only the first pending sample queues work. A busy encoder cannot build a backlog.
    synchronized boolean offer(ByteBuffer bytes) {
        if (bytes.remaining() != 12) return false;
        bytes.order(ByteOrder.BIG_ENDIAN);
        int epoch = bytes.getInt();
        int serial = bytes.getInt();
        if (epoch < 0 || serial <= 0 || (pending != null && serial <= pending.sequence))
            return false;
        boolean schedule = pending == null;
        pending = new Motion(epoch, serial, (bytes.getShort() & 65535) / 65535.0,
                (bytes.getShort() & 65535) / 65535.0);
        return schedule;
    }

    synchronized Motion take() {
        Motion result = pending;
        pending = null;
        return result;
    }

    // The ordered control channel supplies exact positions with every boundary.
    // Early samples from the next group are repaired by the reliable final position.
    void boundary(int next) {
        group = next;
    }

    boolean accept(int epoch, int serial) {
        if (epoch != group || serial <= sequence) return false;
        sequence = serial;
        return true;
    }

    static float position(double fraction, int size) {
        if (!(fraction >= 0 && fraction <= 1)) throw new IllegalArgumentException();
        return (float) (fraction * (size - 1));
    }
}
