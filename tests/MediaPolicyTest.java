package com.anlandnext.awl;

import com.anlandnext.awl.PlaybackPolicy.Focus;
import java.util.Set;

public final class MediaPolicyTest {
    public static void main(String[] args) {
        PlaybackPolicy playback = new PlaybackPolicy();
        int old = playback.begin();
        assert playback.update(old, Focus.WAIT);
        assert playback.focus() == Focus.WAIT;
        assert playback.update(old, Focus.PLAY);
        assert playback.update(old, Focus.STOP);
        assert !playback.update(old, Focus.PLAY);
        assert playback.focus() == Focus.STOP;
        playback.end();
        int current = playback.begin();
        assert !playback.update(old, Focus.WAIT);
        assert playback.focus() == Focus.PLAY && current != old;
        assert PlaybackPolicy.keepOnPause(true, 0);
        assert !PlaybackPolicy.keepOnPause(false, 0);
        assert !PlaybackPolicy.keepOnPause(true, 1);
        assert !PlaybackPolicy.keepOnPause(false, 1);

        String mac = "10:10:20:30:40:50";
        assert PlaybackPolicy.sameDevice(1, 1, "", false, 1, 1, "");
        assert PlaybackPolicy.sameDevice(1, 8, mac, true, 2, 8, mac);
        assert !PlaybackPolicy.sameDevice(1, 8, mac, true, 1, 8, "10:10:20:30:40:51");
        assert !PlaybackPolicy.sameDevice(1, 8, mac, true, 1, 9, mac);
        assert !PlaybackPolicy.sameDevice(1, 8, mac, false, 2, 8, mac);
        for (String address : new String[]{null, "", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "masked"})
            assert !PlaybackPolicy.sameDevice(1, 8, address, true, 2, 8, address);
        PlaybackPolicy.Retry retry = new PlaybackPolicy.Retry();
        retry.lost(10);
        retry.lost(9_000);
        assert !retry.expired(10_009) && retry.expired(10_010);
        retry.routed();
        assert !retry.expired(20_000);

        var groups = Set.of(Set.of("0", "1"), Set.of("1", "2"), Set.of("0", "2"));
        assert CameraPolicy.supports(new String[]{"0"}, null);
        assert CameraPolicy.supports(new String[]{"1", "0"}, groups);
        assert !CameraPolicy.supports(new String[]{"0", "1"}, null);
        assert !CameraPolicy.supports(new String[]{"0", "0"}, groups);
        assert !CameraPolicy.supports(new String[]{"0", "1", "2"}, groups);
        assert CameraPolicy.supports(new String[]{"2", "1", "0"}, Set.of(Set.of("0", "1", "2")));
        System.out.println("PASS focus, background, device identity, reconnect deadline and camera groups");
    }
}
