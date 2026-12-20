package com.anland.consumer;

import org.json.JSONException;
import org.json.JSONObject;

/** Values are validated at the network boundary as well as in Settings. */
final class ShareConfig {
    final int width, height, fps, mbps;
    final boolean sound, lowLatency, keepResolution, testPattern, udpOnly;

    ShareConfig(int width, int height, int fps, int mbps, boolean sound) {
        this(width, height, fps, mbps, sound, true, true, false, true);
    }

    private ShareConfig(int width, int height, int fps, int mbps, boolean sound,
                        boolean lowLatency, boolean keepResolution, boolean testPattern, boolean udpOnly) {
        if (width < 320 || height < 320 || width > 4096 || height > 4096
                || (long) width * height > 3840 * 2160 || fps < 5 || fps > 120
                || mbps < 1 || mbps > 100)
            throw new IllegalArgumentException("Invalid stream dimensions or rate");
        this.width = width & ~1;
        this.height = height & ~1;
        this.fps = fps;
        this.mbps = mbps;
        this.testPattern = testPattern;
        this.udpOnly = udpOnly;
        this.sound = sound && !testPattern;
        this.lowLatency = lowLatency;
        this.keepResolution = keepResolution || !lowLatency;
    }

    boolean adaptivePacing() { return lowLatency && keepResolution; }

    static ShareConfig parse(JSONObject json) throws JSONException {
        return new ShareConfig(json.getInt("width"), json.getInt("height"),
                json.getInt("fps"), json.getInt("mbps"), json.getBoolean("sound"),
                json.optBoolean("lowLatency", true), json.optBoolean("keepResolution", true),
                json.optBoolean("testPattern", false), json.optBoolean("udpOnly", true));
    }
}
