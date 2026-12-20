package com.anland.consumer;

/** Owned by the SurfaceTexture thread. Never hold a texture while waiting for a newer one. */
final class ShareFramePolicy {
    enum Decision { SEND, SKIP, REFINE }
    private long lastStamp, lastDelivery, offset;
    private boolean started, pending;
    private int refinements;
    volatile long discarded, refreshed;

    Decision receive(long stamp, long now, int fps, boolean lowLatency) {
        // forceFrame reuses the SurfaceTexture timestamp. An actual update racing
        // the request always wins, even when the encoder held the texture.
        boolean forced = pending;
        pending = false;
        if (started && stamp == lastStamp && forced) {
            refinements++;
            refreshed++;
            lastDelivery = now;
            return Decision.REFINE;
        }
        long delta = now - stamp;
        boolean reset = !started || stamp <= 0 || stamp <= lastStamp;
        if (reset) offset = Math.abs(delta) > 2_000_000_000L ? delta : 0;
        offset = Math.min(offset, delta);
        started = true;
        lastStamp = stamp;
        refinements = 0;
        long budget = Math.max(35_000_000L, 2_000_000_000L / fps);
        if (!reset && lowLatency && delta - offset > budget && now - lastDelivery < 250_000_000L) {
            discarded++;
            return Decision.SKIP;
        }
        // A periodic delivery under load must not turn a persistent queue
        // into the new clock origin. Only realign large clock discontinuities.
        if (delta - offset > 2_000_000_000L) offset = delta;
        lastDelivery = now;
        return Decision.SEND;
    }

    int delayMs(Decision decision) {
        if (decision == Decision.SKIP) return 45;
        return refinements == 0 ? 350 : refinements == 1 ? 650 : 0;
    }

    void request() { pending = true; }
}
