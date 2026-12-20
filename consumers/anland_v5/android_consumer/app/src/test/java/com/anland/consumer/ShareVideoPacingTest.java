package com.anland.consumer;

import org.json.JSONObject;
import org.junit.Test;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class ShareVideoPacingTest {
    private final ShareConfig config = new ShareConfig(1920, 1080, 60, 12, true);
    private final ShareVideoPacing pacing = new ShareVideoPacing(config);

    private static Map<String, Object> stats(int frames, int encodeMs, int queueMs) {
        Map<String, Object> result = new HashMap<>();
        result.put("framesEncoded", (long) frames);
        result.put("packetsSent", BigInteger.valueOf(frames * 10L));
        result.put("totalEncodeTime", frames * encodeMs / 1000.0);
        result.put("totalPacketSendDelay", frames * 10L * queueMs / 1000.0);
        return result;
    }

    @Test public void measuresIntervalPerFrameAndPerPacketAndIgnoresOneSpike() {
        pacing.sample("a", stats(60, 4, 2));
        assertEquals(-1, pacing.encodeMs());
        pacing.sample("a", stats(120, 6, 16));
        assertEquals(8, pacing.encodeMs());
        assertEquals(30, pacing.queueMs());
        assertEquals(60, pacing.fps());
        pacing.sample("a", stats(180, 6, 11));
        pacing.sample("a", stats(240, 6, 18));
        assertEquals(60, pacing.fps());
    }

    @Test public void sustainedQueuingReducesCadenceThenRecoversGradually() {
        for (int i = 0; i <= 2; i++) pacing.sample("a", stats(i * 60, 4, 30));
        assertEquals(9000000, pacing.limit());
        assertEquals(60, pacing.fps());
        pacing.sample("a", stats(180, 4, 30));
        assertEquals(48, pacing.fps());
        for (int i = 1; i <= 6; i++) {
            Map<String, Object> low = stats(180 + 48 * i, 4, 0);
            low.put("totalPacketSendDelay", 54.0 + 0.48 * i);
            pacing.sample("a", low);
            assertEquals(48 + 6 * (i / 3), pacing.fps());
        }
    }

    @Test public void severeQueueStillReducesCadenceImmediatelyAfterTwoSamples() {
        for (int i = 0; i <= 2; i++) pacing.sample("a", stats(i * 60, 4, 55));
        assertEquals(48, pacing.fps());
    }

    @Test public void udpOnlyDefaultsToOriginalPolicyAndCanBeDisabled() throws Exception {
        JSONObject options = new JSONObject().put("width", 1920).put("height", 1080)
                .put("fps", 60).put("mbps", 12).put("sound", true);
        assertTrue(config.udpOnly);
        assertTrue(ShareConfig.parse(options).udpOnly);
        assertFalse(ShareConfig.parse(options.put("udpOnly", false)).udpOnly);
    }

    @Test public void slowEncoderRespectsFloorAndIdleRestoresCadence() {
        for (int i = 0; i <= 10; i++) pacing.sample("a", stats(60 * i, 50, 1));
        assertEquals(30, pacing.fps());
        for (int i = 0; i < 15; i++) pacing.sample("a", stats(600, 50, 1));
        assertEquals(60, pacing.fps());
        assertEquals(-1, pacing.encodeMs());
        assertEquals(-1, pacing.queueMs());
    }

    @Test public void rateTracksPersistentQueueAndRecoversWithinUserLimit() {
        for (int i=0; i<=1; i++) pacing.sample("a", stats(i*60, 3, 30));
        assertEquals(12000000, pacing.limit());
        pacing.sample("a", stats(120, 3, 30));
        assertEquals(9000000, pacing.limit());
        for (int i=0; i<3; i++) pacing.sample("a", stats(120, 3, 30));
        assertEquals(10200000, pacing.limit());
        for (int i=0; i<12; i++) pacing.sample("a", stats(120, 3, 30));
        assertEquals(12000000, pacing.limit());
        for (int i=3; i<60; i++) pacing.sample("a", stats(i*60, 3, 30));
        assertEquals(1500000, pacing.limit());
    }

    @Test public void lowRequestedRateIsNeverIncreased() {
        ShareVideoPacing low = new ShareVideoPacing(new ShareConfig(1280, 720, 15, 3, true));
        for (int i = 0; i <= 6; i++) low.sample("a", stats(i * 6, 90, 100));
        assertEquals(15, low.fps());
    }

    @Test public void newStreamOrCounterResetStartsWithFreshBaseline() {
        for (int i = 0; i <= 2; i++) pacing.sample("a", stats(i * 60, 30, 2));
        assertEquals(48, pacing.fps());
        pacing.sample("b", stats(180, 40, 4));
        assertEquals(60, pacing.fps());
        assertEquals(-1, pacing.encodeMs());
        pacing.sample("b", stats(10, 40, 4));
        assertEquals(-1, pacing.queueMs());
        Map<String, Object> partial = stats(70, 40, 4);
        partial.remove("totalPacketSendDelay");
        pacing.sample("b", partial);
        assertEquals(-1, pacing.queueMs());
        assertEquals(40, pacing.encodeMs());
        assertEquals(60, pacing.fps());
    }

    @Test public void onlySharpModeEnablesAdaptivePacing() throws Exception {
        JSONObject options = new JSONObject().put("width", 1920).put("height", 1080)
                .put("fps", 60).put("mbps", 12).put("sound", true);
        assertTrue(ShareConfig.parse(options).adaptivePacing());
        ShareConfig smooth = ShareConfig.parse(options.put("keepResolution", false));
        assertFalse(smooth.keepResolution);
        ShareConfig stable = ShareConfig.parse(options.put("lowLatency", false));
        assertTrue(stable.keepResolution);
        for (ShareConfig fixed : new ShareConfig[] {smooth, stable}) {
            assertFalse(fixed.adaptivePacing());
            ShareVideoPacing monitor = new ShareVideoPacing(fixed);
            for (int i = 0; i <= 4; i++) monitor.sample("a", stats(60 * i, 40, 80));
            assertEquals(60, monitor.fps());
            assertEquals(80, monitor.queueMs());
        }
    }
}
