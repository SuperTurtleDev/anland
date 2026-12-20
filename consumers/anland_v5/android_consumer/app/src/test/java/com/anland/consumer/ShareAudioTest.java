package com.anland.consumer;

import org.junit.Test;

import java.nio.ByteBuffer;

import static org.junit.Assert.*;

public class ShareAudioTest {
    private int packets;
    private int live, backup;

    private int read(ByteBuffer buffer) {
        if (packets == 0) return 0;
        packets--;
        buffer.putInt(0, 123456);
        return 4;
    }

    private boolean sendLive(ByteBuffer packet) {
        live++;
        assertEquals(4, packet.remaining());
        assertEquals(123456, packet.getInt());
        return true;
    }

    private boolean sendBackup(ByteBuffer packet) {
        backup++;
        assertEquals(4, packet.remaining());
        assertEquals(123456, packet.getInt());
        return true;
    }

    @Test public void failedSendRewindsAndRetriesSameAudio() {
        ShareAudio pump = new ShareAudio(this::read, packet -> !sendLive(packet), this::sendBackup);
        packets = 1;
        assertTrue(pump.drain(0, true));
        assertEquals(1, live);
        assertEquals(1, backup);
    }

    @Test public void noReceiptSwitchesToReliableChannel() {
        ShareAudio pump = new ShareAudio(this::read, this::sendLive, this::sendBackup);
        packets = 5;
        for (int i = 0; i < 5; i++) pump.drain(i * 500, true);
        assertEquals(3, live);
        assertEquals(2, backup);
    }

    @Test public void receiptsAndPausesKeepLowLatencyChannel() {
        ShareAudio pump = new ShareAudio(this::read, this::sendLive, this::sendBackup);
        packets = 10;
        for (int i = 0; i < 9; i++) {
            pump.drain(i * 400, true);
            if (i % 2 == 1) pump.received();
        }
        pump.drain(9000, true);
        assertEquals(10, live);
        assertEquals(0, backup);
    }

    @Test public void mutedAudioIsDrainedAndNeverReplayed() {
        ShareAudio pump = new ShareAudio(this::read, this::sendLive, this::sendBackup);
        packets = 1;
        assertTrue(pump.drain(10, false));
        assertFalse(pump.drain(20, true));
        assertEquals(0, live + backup);
    }
}
