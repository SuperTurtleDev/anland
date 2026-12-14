package com.anlandnext.awl;

import java.util.Objects;
import java.util.regex.Pattern;

/** Shared by the audio focus callback and the stream workers. */
final class PlaybackPolicy {
    enum Focus { PLAY, WAIT, STOP }
    private volatile Focus focus = Focus.PLAY;
    private int generation;

    int begin() { focus = Focus.PLAY; return ++generation; }
    void end() { ++generation; focus = Focus.STOP; }
    Focus focus() { return focus; }
    // Changes are serialized by the owner. A stale gain cannot undo a permanent loss.
    boolean update(int request, Focus value) {
        if (request != generation || focus == Focus.STOP) return false;
        focus = value;
        return true;
    }

    static boolean keepOnPause(boolean enabled, int direction) {
        return enabled && direction == 0;
    }

    private static final Pattern MAC = Pattern.compile("(?i)([a-f0-9]{2}:){5}[a-f0-9]{2}");
    static boolean sameDevice(int id, int type, String address, boolean bluetooth,
                              int newId, int newType, String newAddress) {
        if (type != newType || !Objects.equals(address, newAddress)) return false;
        if (id == newId) return true;
        return bluetooth && address != null && MAC.matcher(address).matches()
                && !address.equals("02:00:00:00:00:00") && !address.equals("00:00:00:00:00:00")
                && !address.equalsIgnoreCase("ff:ff:ff:ff:ff:ff");
    }

    static final class Retry {
        private long deadline = -1;
        void lost(long now) { if (deadline < 0) deadline = now + 10_000; }
        boolean expired(long now) { return deadline >= 0 && now >= deadline; }
        void routed() { deadline = -1; }
    }
}
