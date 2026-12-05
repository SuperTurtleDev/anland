package com.anland.consumer;

import android.os.SystemClock;
import android.view.Display;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/** A session-owned WindowManager rotation override for an external display. */
final class HudDisplayRotation {
    private static final long COMMAND_TIMEOUT_MS = 2500;
    private static final long ROTATION_TIMEOUT_MS = 1400;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    /** Re-reads the WindowManager policy; a seam so one step can be unit tested. */
    interface PolicyReader {
        Policy read();
    }

    private final Display display;
    private final SuCommand.CommandRunner root;
    private final String userRotation;
    private final String fixedRotation;
    private final AtomicBoolean rotating = new AtomicBoolean();
    private volatile boolean closed;

    // Accessed only by WORKER. Close and the next session's rotate are serialized.
    private Policy original;
    private int requested = -1;

    HudDisplayRotation(Display display) {
        this(display, new SuCommand.SuRunner());
    }

    HudDisplayRotation(Display display, SuCommand.CommandRunner root) {
        this.display = display;
        this.root = root;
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

        int next = rotateStep(root, userRotation, fixedRotation, before, display.getRotation(),
                this::readPolicy, this::awaitRotation);
        if (next < 0) return false;

        if (original == null || !before.matchesOverride(requested))
            original = before;
        requested = next;
        return true;
    }

    /**
     * One rotation step expressed in terms of the WindowManager policy only, so
     * the success and rollback paths are unit testable without an Android
     * {@link Display}.
     *
     * @param before policy observed before the click
     * @param currentRotation the display rotation before the click
     * @param reread re-reads the policy after a failed attempt, to find out
     *               whether the override was applied anyway
     * @param awaitApplied reports whether the display landed on the requested
     *                     rotation within the usual timeout
     * @return the new override rotation, or -1 when the step failed
     */
    static int rotateStep(SuCommand.CommandRunner root, String userRotation, String fixedRotation,
                          Policy before, int currentRotation, PolicyReader reread,
                          IntPredicate awaitApplied) {
        int next = nextRotation(currentRotation);
        String command = userRotation + " lock " + next;
        if (!"enabled".equals(before.fixed))
            command += " && " + fixedRotation + " enabled";
        boolean applied = root.run(command, COMMAND_TIMEOUT_MS).isClean();
        if (!applied || !awaitApplied.test(next)) {
            // A half-applied override still has to be undone, or the display
            // would keep a lock the user never got any feedback for.
            Policy current = reread.read();
            if (current != null && current.locked && current.rotation == next
                    && ("enabled".equals(current.fixed) || before.fixed.equals(current.fixed)))
                root.run(restoreCommand(userRotation, fixedRotation, before, current),
                        COMMAND_TIMEOUT_MS);
            return -1;
        }
        return next;
    }

    /**
     * {@code wm user-rotation} counts up counter-clockwise, so one quarter turn
     * counter-clockwise is one step down through this index space.
     */
    static int nextRotation(int currentRotation) {
        return (currentRotation + 3) % 4;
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
        root.run(restoreCommand(userRotation, fixedRotation, to, current), COMMAND_TIMEOUT_MS);
    }

    static String restoreCommand(String userRotation, String fixedRotation, Policy to, Policy current) {
        String command = userRotation + " lock " + to.rotation;
        if (!to.locked) command += " && " + userRotation + " free";
        if (!to.fixed.equals(current.fixed))
            command += " && " + fixedRotation + " " + to.fixed;
        return command;
    }

    private Policy readPolicy() {
        if (!display.isValid() || display.getDisplayId() <= Display.DEFAULT_DISPLAY) return null;
        SuCommand.CommandResult result = root.run(userRotation + " && " + fixedRotation, COMMAND_TIMEOUT_MS);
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
