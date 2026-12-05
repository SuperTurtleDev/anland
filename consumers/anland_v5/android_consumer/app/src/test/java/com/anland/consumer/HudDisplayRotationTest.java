package com.anland.consumer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class HudDisplayRotationTest {
    private static final String USER = "wm user-rotation -d 2";
    private static final String FIXED = "wm fixed-to-user-rotation -d 2";
    private static final String READ = USER + " && " + FIXED;

    @Test public void recordsOriginalFreePolicyWithTheCurrentOrientation() {
        HudDisplayRotation.Policy policy = HudDisplayRotation.parsePolicy("free\r\ndefault\n", 3);
        assertFalse(policy.locked);
        assertEquals(3, policy.rotation);
        assertEquals("default", policy.fixed);
        assertFalse(policy.matchesOverride(3));
    }

    @Test public void onlyAnExactLockedOverrideCanBeRestored() {
        HudDisplayRotation.Policy policy = HudDisplayRotation.parsePolicy("lock 0\nenabled\n", 3);
        assertTrue(policy.matchesOverride(0));
        assertFalse(policy.matchesOverride(3));
        assertFalse(HudDisplayRotation.parsePolicy("lock 0\ndisabled\n", 0).matchesOverride(0));
    }

    @Test public void rejectsUnknownOrIncompleteWindowManagerReplies() {
        assertNull(HudDisplayRotation.parsePolicy("Unknown command: user-rotation", 0));
        assertNull(HudDisplayRotation.parsePolicy("lock 4\nenabled\n", 0));
        assertNull(HudDisplayRotation.parsePolicy("lock 1\nunknown\n", 0));
    }

    // wm user-rotation counts up counter-clockwise, so one step from any
    // rotation walks the index space downwards.
    @Test public void oneStepTurnsTheDisplayCounterClockwise() {
        assertEquals(3, HudDisplayRotation.nextRotation(0));
        assertEquals(0, HudDisplayRotation.nextRotation(1));
        assertEquals(1, HudDisplayRotation.nextRotation(2));
        assertEquals(2, HudDisplayRotation.nextRotation(3));
    }

    @Test public void successfulStepLocksTheNextRotationAndEnablesFixedRotation() {
        FakeRunner runner = new FakeRunner();
        HudDisplayRotation.Policy before = HudDisplayRotation.parsePolicy("free\ndefault\n", 1);

        List<Integer> awaited = new ArrayList<>();
        int next = HudDisplayRotation.rotateStep(runner, USER, FIXED, before, 1,
                reader(runner, 1), rotation -> {
                    awaited.add(rotation);
                    return true;
                });

        assertEquals(0, next);
        assertEquals(1, awaited.size());
        assertEquals(Integer.valueOf(0), awaited.get(0));
        assertEquals(1, runner.commands.size());
        assertEquals(USER + " lock 0 && " + FIXED + " enabled", runner.commands.get(0));
    }

    @Test public void anAlreadyEnabledFixedRotationNeedsNoSecondCommand() {
        FakeRunner runner = new FakeRunner();
        HudDisplayRotation.Policy before = HudDisplayRotation.parsePolicy("lock 2\nenabled\n", 2);

        int next = HudDisplayRotation.rotateStep(runner, USER, FIXED, before, 2,
                reader(runner, 2), rotation -> true);

        assertEquals(1, next);
        assertEquals(1, runner.commands.size());
        assertEquals(USER + " lock 1", runner.commands.get(0));
    }

    @Test public void failedCommandThatChangedNothingIsLeftAlone() {
        FakeRunner runner = new FakeRunner()
                .fail(USER + " lock 2 && " + FIXED + " enabled")
                .reply(READ, "free\ndefault\n");
        HudDisplayRotation.Policy before = HudDisplayRotation.parsePolicy("free\ndefault\n", 3);

        int next = HudDisplayRotation.rotateStep(runner, USER, FIXED, before, 3,
                reader(runner, 3), rotation -> true);

        assertEquals(-1, next);
        // The attempt plus the verify read; no restore, nothing was applied.
        assertEquals(2, runner.commands.size());
        assertEquals(READ, runner.commands.get(1));
    }

    @Test public void failedAttemptThatStillAppliedTheOverrideIsRolledBack() {
        FakeRunner runner = new FakeRunner().reply(READ, "lock 0\nenabled\n");
        HudDisplayRotation.Policy before = HudDisplayRotation.parsePolicy("free\ndefault\n", 1);

        // The command was clean but the display never landed on rotation 0.
        int next = HudDisplayRotation.rotateStep(runner, USER, FIXED, before, 1,
                reader(runner, 1), rotation -> false);

        assertEquals(-1, next);
        assertEquals(3, runner.commands.size());
        assertEquals(USER + " lock 0 && " + FIXED + " enabled", runner.commands.get(0));
        assertEquals(READ, runner.commands.get(1));
        assertEquals(USER + " lock 1 && " + USER + " free && " + FIXED + " default",
                runner.commands.get(2));
    }

    @Test public void rollbackKeepsAnAlreadyDisabledFixedRotation() {
        FakeRunner runner = new FakeRunner().reply(READ, "lock 2\ndisabled\n");
        HudDisplayRotation.Policy before = HudDisplayRotation.parsePolicy("lock 1\ndisabled\n", 3);

        int next = HudDisplayRotation.rotateStep(runner, USER, FIXED, before, 3,
                reader(runner, 3), rotation -> false);

        assertEquals(-1, next);
        assertEquals(USER + " lock 1", runner.commands.get(runner.commands.size() - 1));
    }

    private static HudDisplayRotation.PolicyReader reader(FakeRunner runner, int currentRotation) {
        return () -> HudDisplayRotation.parsePolicy(runner.run(READ, 0).stdout, currentRotation);
    }

    /** Answers wm calls from a fixed table so the policy machine can run on the JVM. */
    private static final class FakeRunner implements SuCommand.CommandRunner {
        private final Map<String, String> replies = new HashMap<>();
        private final Set<String> failures = new HashSet<>();
        private final List<String> commands = new ArrayList<>();

        FakeRunner reply(String command, String stdout) {
            replies.put(command, stdout);
            return this;
        }

        FakeRunner fail(String command) {
            failures.add(command);
            return this;
        }

        @Override public SuCommand.CommandResult run(String command, long timeoutMs) {
            commands.add(command);
            boolean failed = failures.contains(command);
            String stdout = replies.getOrDefault(command, "");
            return new SuCommand.CommandResult(failed ? 1 : 0, stdout, failed ? "wm: error" : "",
                    false, false, false);
        }
    }
}
