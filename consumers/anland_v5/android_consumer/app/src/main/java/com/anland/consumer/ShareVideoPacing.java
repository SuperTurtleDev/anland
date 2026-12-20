package com.anland.consumer;

import java.util.Map;

/** Per-session feedback. The user's bitrate remains the hard ceiling. */
final class ShareVideoPacing {
    private final int ceiling, minimum;
    private final boolean tuneRate;
    private int limit, congested, clearIntervals;
    private final int requested, floor;
    private final boolean adaptive;
    private int fps, busy, healthy;
    private String stream;
    private long frames, packets;
    private double encoding, waiting;
    private int encodeMs = -1, queueMs = -1;

    ShareVideoPacing(ShareConfig config) {
        requested = fps = config.fps;
        floor = Math.min(requested, Math.max(24, (requested + 1) / 2));
        adaptive = config.adaptivePacing();
        tuneRate = !config.testPattern;
        limit = ceiling = config.mbps * 1000000;
        minimum = Math.max(1000000, ceiling / 8);
    }

    int fps() { return fps; }
    int limit() { return limit; }
    int encodeMs() { return encodeMs; }
    int queueMs() { return queueMs; }

    private static double count(Map<String, Object> values, String key) {
        Object n = values.get(key);
        return n instanceof Number ? ((Number) n).doubleValue() : -1;
    }

    private static int averageMs(double total, double previous, long samples) {
        if (previous < 0 || total < previous || samples <= 0) return -1;
        return (int) Math.round(1000 * (total - previous) / samples);
    }

    // WebRTC reports cumulative seconds. Encoding is measured per frame, sending per packet.
    void sample(String id, Map<String, Object> values) {
        long frameCount = (long) count(values, "framesEncoded");
        long packetCount = (long) count(values, "packetsSent");
        double encodeTime = count(values, "totalEncodeTime");
        double queueTime = count(values, "totalPacketSendDelay");
        long produced = frameCount - frames;
        boolean reset = !id.equals(stream) || produced < 0 || packetCount < packets;
        encodeMs = reset ? -1 : averageMs(encodeTime, encoding, produced);
        queueMs = reset ? -1 : averageMs(queueTime, waiting, packetCount - packets);
        stream = id;
        frames = frameCount;
        packets = packetCount;
        encoding = encodeTime;
        waiting = queueTime;
        // Respond only to sustained transport pressure. A slow encoder alone
        // should reduce cadence, not take bits away from detailed text.
        int previousLimit = limit;
        if (tuneRate) {
            boolean quiet = produced >= 0 && produced < 3;
            congested = !reset && !quiet && queueMs >= 25 ? congested + 1 : 0;
            clearIntervals = !reset && (quiet || (queueMs >= 0 && queueMs < 12))
                    ? clearIntervals + 1 : 0;
            if (congested >= 2) {
                limit = Math.max(minimum, limit * 3 / 4);
                congested = 0;
            } else if (clearIntervals >= 3) {
                limit = Math.min(ceiling, limit + Math.max(250000, ceiling / 10));
                clearIntervals = 0;
            }
        }
        if (!adaptive) return;
        if (reset) {
            busy = healthy = 0;
            fps = requested;
            return;
        }

        // Ignore isolated keyframes and short bursts. A mostly static desktop should
        // regain the configured cadence before the next interaction.
        double budget = 1000.0 / fps;
        int recover = Math.min(requested, fps + Math.max(2, requested / 10));
        boolean idle = produced < 3;
        boolean overloaded = !idle && (encodeMs > budget || queueMs > Math.max(20, budget * 1.25));
        boolean clear = idle || (encodeMs < 900.0 / recover && queueMs < 15);
        busy = overloaded ? busy + 1 : 0;
        healthy = clear && !overloaded ? healthy + 1 : 0;
        // Give the bitrate cut one sample to drain a moderate queue before
        // lowering FPS. Slow encoding and large backlogs still need quick relief.
        boolean allowDrain = limit < previousLimit && encodeMs <= budget && queueMs < 50;
        if (busy >= (allowDrain ? 3 : 2)) {
            fps = Math.max(floor, fps * 4 / 5);
            busy = 0;
        } else if (healthy >= 3) {
            fps = recover;
            healthy = 0;
        }
    }
}
