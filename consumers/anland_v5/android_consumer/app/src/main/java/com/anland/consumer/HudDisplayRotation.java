package com.anland.consumer;

import android.os.SystemClock;
import android.view.Display;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** A session-owned WindowManager rotation override for an external display. */
final class HudDisplayRotation {
    private static final long COMMAND_TIMEOUT_MS = 2500;
    private static final long ROTATION_TIMEOUT_MS = 1400;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final SuCommand.CommandRunner ROOT = new SuCommand.SuRunner();

    private final Display display;
    private final String userRotation;
    private final String fixedRotation;
    private final AtomicBoolean rotating = new AtomicBoolean();
    private volatile boolean closed;

    // Accessed only by WORKER. Close and the next session's rotate are serialized.
    private Policy original;
    private int requested = -1;

    HudDisplayRotation(Display display) {
        this.display = display;
        int id = display.getDisplayId();
        userRotation = "wm user-rotation -d " + id;
        fixedRotation = "wm fixed-to-user-rotation -d " + id;
    }

    void rotate(Consumer<Boolean> onResult) {
        if (closed || !rotating.compareAndSet(false, true)) return;
        WORKER.execute(() -> {
            try {
                if (closed) return;
                boolean changed = rotateOnce();
                if (!closed) onResult.accept(changed);
            } finally {
                rotating.set(false);
            }
        });
    }

    private boolean rotateOnce() {
        Policy before = readPolicy();
        if (closed || before == null || !display.isValid()) return false;

        int next = (display.getRotation() + 3) % 4;
        String command = userRotation + " lock " + next;
        if (!"enabled".equals(before.fixed))
            command += " && " + fixedRotation + " enabled";
        boolean applied = ROOT.run(command, COMMAND_TIMEOUT_MS).isClean();
        if (!applied || !awaitRotation(next)) {
            Policy current = readPolicy();
            if (current != null && current.locked && current.rotation == next
                    && ("enabled".equals(current.fixed) || before.fixed.equals(current.fixed)))
                restore(before, current);
            return false;
        }

        if (original == null || !before.matchesOverride(requested))
            original = before;
        requested = next;
        return true;
    }

    void close() {
        closed = true;
        WORKER.execute(() -> {
            if (original == null) return;
            Policy current = readPolicy();
            if (current != null && current.matchesOverride(requested))
                restore(original, current);
        });
    }

    private boolean awaitRotation(int rotation) {
        long deadline = SystemClock.uptimeMillis() + ROTATION_TIMEOUT_MS;
        while (display.isValid() && !closed) {
            if (display.getRotation() == rotation) return true;
            if (SystemClock.uptimeMillis() >= deadline) break;
            SystemClock.sleep(40);
        }
        return false;
    }

    private void restore(Policy to, Policy current) {
        if (!display.isValid()) return;
        String command = userRotation + " lock " + to.rotation;
        if (!to.locked) command += " && " + userRotation + " free";
        if (!to.fixed.equals(current.fixed))
            command += " && " + fixedRotation + " " + to.fixed;
        ROOT.run(command, COMMAND_TIMEOUT_MS);
    }

    private Policy readPolicy() {
        if (!display.isValid() || display.getDisplayId() <= Display.DEFAULT_DISPLAY) return null;
        SuCommand.CommandResult result = ROOT.run(userRotation + " && " + fixedRotation, COMMAND_TIMEOUT_MS);
        return result.isClean() ? parsePolicy(result.stdout, display.getRotation()) : null;
    }

    static Policy parsePolicy(String output, int currentRotation) {
        String[] lines = output.trim().split("\\s*\\R\\s*");
        if (lines.length != 2 || !lines[1].matches("default|enabled|disabled|enabled_if_no_auto_rotation"))
            return null;
        if ("free".equals(lines[0]) && currentRotation >= 0 && currentRotation <= 3)
            return new Policy(false, currentRotation, lines[1]);
        if (lines[0].matches("lock [0-3]"))
            return new Policy(true, lines[0].charAt(5) - '0', lines[1]);
        return null;
    }

    static final class Policy {
        final boolean locked;
        final int rotation;
        final String fixed;

        Policy(boolean locked, int rotation, String fixed) {
            this.locked = locked;
            this.rotation = rotation;
            this.fixed = fixed;
        }

        boolean matchesOverride(int requested) {
            return locked && rotation == requested && "enabled".equals(fixed);
        }
    }
}
