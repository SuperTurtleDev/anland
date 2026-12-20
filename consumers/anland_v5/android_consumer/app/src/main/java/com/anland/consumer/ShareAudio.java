package com.anland.consumer;

import java.nio.ByteBuffer;

/** PCM transport on the peer worker. The native 60 ms ring must drain even while muted. */
final class ShareAudio {
    interface Source { int read(ByteBuffer pcm); }
    interface Sender { boolean send(ByteBuffer pcm); }

    // 5 ms at 48 kHz, stereo S16LE. Avoid splitting an unreliable message across SCTP packets.
    private final ByteBuffer pcm = ByteBuffer.allocateDirect(960);
    private final Source source;
    private final Sender realtime, reliable;
    private long unconfirmedSince = -1;
    private long lastSent = -1;
    private boolean fallback;

    ShareAudio(Source source, Sender realtime, Sender reliable) {
        this.source = source;
        this.realtime = realtime;
        this.reliable = reliable;
    }

    void received() {
        unconfirmedSince = -1;
    }

    boolean drain(long now, boolean enabled) {
        boolean hasInput = false;
        if (!enabled) unconfirmedSince = -1;
        for (int i = 0; i < 12; i++) {
            pcm.clear();
            int bytes = source.read(pcm);
            if (bytes == 0) break;
            hasInput = true;
            if (enabled) {
                pcm.position(0);
                pcm.limit(bytes);
                // A negotiated channel can report OPEN locally without delivering to the browser.
                if (now - lastSent > 500) unconfirmedSince = -1;
                lastSent = now;
                if (!fallback && unconfirmedSince >= 0 && now - unconfirmedSince >= 1500)
                    fallback = true;
                if (fallback || !realtime.send(pcm)) {
                    // DataChannel.send consumes the buffer even when nativeSend fails.
                    pcm.position(0);
                    reliable.send(pcm);
                } else if (unconfirmedSince < 0) {
                    unconfirmedSince = now;
                }
            }
            if (bytes < pcm.capacity()) break;
        }
        return hasInput;
    }
}
