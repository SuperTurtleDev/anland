package com.anland.consumer;

import org.junit.Test;
import static org.junit.Assert.*;
import static com.anland.consumer.ShareFramePolicy.Decision.*;

public class ShareFramePolicyTest {
    private final ShareFramePolicy policy = new ShareFramePolicy();
    private ShareFramePolicy.Decision frame(long stamp, long now) {
        return policy.receive(stamp * 1000000L, now * 1000000L, 60, true);
    }

    @Test public void lateFrameIsSkippedButFinalImageCanStillBeDelivered() {
        assertEquals(SEND, frame(100,100));
        assertEquals(SKIP, frame(110,180));
        assertEquals(1, policy.discarded);
        policy.request();
        assertEquals(REFINE, frame(110,225));
        assertEquals(650, policy.delayMs(REFINE));
        policy.request();
        assertEquals(REFINE, frame(110,875));
        assertEquals(0, policy.delayMs(REFINE));
        assertEquals(2, policy.refreshed);
    }

    @Test public void newerFrameWinsRaceWithIdleRefresh() {
        assertEquals(SEND, frame(100,100));
        policy.request();
        assertEquals(SEND, frame(450,451));
        assertEquals(0, policy.refreshed);
        assertEquals(350, policy.delayMs(SEND));
    }

    @Test public void noStarvationAndUnrelatedClockOrigins() {
        assertEquals(SEND, frame(100,60100));
        assertEquals(SEND, frame(120,60123));
        assertEquals(SKIP, frame(130,60180));
        assertEquals(SEND, frame(160,60400));
        assertEquals(SKIP, frame(165,60405));
        assertEquals(SEND, policy.receive(170000000L,60600000000L,60,false));
    }

    @Test public void expiredOnlyWhenOverTwoFramePeriodsAndOutsideJitterTolerance() {
        assertEquals(SEND, frame(10,10));
        assertEquals(SEND, frame(20,55));
        assertEquals(SKIP, frame(21,57));
        assertEquals(SEND, policy.receive(40000000L,150000000L,15,true));
    }
}
