package com.anland.consumer;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.*;

public class SharePointerTest {
    private final SharePointer pointer = new SharePointer();

    private static ByteBuffer packet(int group, int seq, int x, int y) {
        ByteBuffer bytes = ByteBuffer.allocateDirect(12);
        bytes.putInt(group).putInt(seq).putShort((short)x).putShort((short)y);
        bytes.flip();
        return bytes.order(ByteOrder.LITTLE_ENDIAN);
    }

    @Test public void coalesceAndCopyBeforeWebRtcReusesBuffer() {
        assertTrue(pointer.offer(packet(0, 1, 1, 2)));
        ByteBuffer last = packet(0, 3, 65535, 32768);
        assertFalse(pointer.offer(last));
        last.putInt(0, 100);
        assertFalse(pointer.offer(packet(0, 2, 0, 0)));
        SharePointer.Motion m = pointer.take();
        assertEquals(0, m.group);
        assertEquals(3, m.sequence);
        assertEquals(1919, SharePointer.position(m.x,1920),0);
        assertEquals(539.5, SharePointer.position(m.y,1080),0.01);
        assertTrue(pointer.offer(packet(0, 4, 0, 0)));
    }

    @Test public void rejectLateHoverAndDragAcrossActions() {
        assertTrue(pointer.accept(0, 1));
        pointer.boundary(1); // down
        assertFalse(pointer.accept(0, 2));
        assertTrue(pointer.accept(1, 4));
        assertFalse(pointer.accept(1, 3));
        pointer.boundary(2); // up
        assertFalse(pointer.accept(1, 5));
        assertTrue(pointer.accept(2, 6));
    }

    @Test public void reliableFinalPositionRepairsLossOrEarlyArrivalOnce() {
        assertFalse(pointer.accept(1, 12));
        pointer.boundary(1);
        assertTrue(pointer.accept(1, 12));
        assertFalse(pointer.accept(1, 12));
        assertTrue(pointer.accept(1, 20));
        assertFalse(pointer.accept(1, 19));
    }

    @Test public void malformedSamplesDoNotSchedule() {
        assertFalse(pointer.offer(ByteBuffer.allocate(11)));
        assertFalse(pointer.offer(packet(-1, 1, 0, 0)));
        assertFalse(pointer.offer(packet(0, 0, 0, 0)));
    }

    @Test public void latencyPriorityCanBeDisabled() throws Exception {
        JSONObject config = new JSONObject().put("width",1920).put("height",1080)
                .put("fps",60).put("mbps",12).put("sound",true);
        assertTrue(ShareConfig.parse(config).lowLatency);
        assertFalse(ShareConfig.parse(config.put("lowLatency",false)).lowLatency);
    }
}
