package com.anland.consumer;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class DroidspacesAnlandTest {
    private static final String SOCKET_A = "/data/local/Droidspaces/Net/anland-"
            + "0123456789abcdef0123456789abcdef.sock";
    private static final String SOCKET_B = "/data/local/Droidspaces/Net/anland-"
            + "fedcba9876543210fedcba9876543210.sock";

    @Test public void keepsOnlyContainersWithATrustedAnlandSocket() {
        Map<String, String> sessions = DroidspacesAnland.parseSessions("{\"running\":["
                + "{\"name\":\"  desktop  \",\"anland_sock\":\"" + SOCKET_A + "\"},"
                + "{\"name\":\"\t\",\"anland_sock\":\"" + SOCKET_B + "\"},"
                + "{\"name\":\"no-socket\"},"
                + "{\"name\":\"wrong-path\",\"anland_sock\":\"/tmp/anland-a.sock\"},"
                + "{\"name\":\"short-hash\","
                + "\"anland_sock\":\"/data/local/Droidspaces/Net/anland-abc.sock\"},"
                + "\"not-an-object\""
                + "]}");

        assertNotNull(sessions);
        assertEquals(1, sessions.size());
        // Names are trimmed so the settings list never shows stray whitespace.
        assertEquals("desktop", sessions.get(SOCKET_A));
    }

    @Test public void keepsTheFirstContainerWhenTwoShareOneSocket() {
        Map<String, String> sessions = DroidspacesAnland.parseSessions("{\"running\":["
                + "{\"name\":\"first\",\"anland_sock\":\"" + SOCKET_A + "\"},"
                + "{\"name\":\"second\",\"anland_sock\":\"" + SOCKET_A + "\"}"
                + "]}");

        assertNotNull(sessions);
        assertEquals(1, sessions.size());
        assertEquals("first", sessions.get(SOCKET_A));
    }

    @Test public void treatsAMissingRunningListAsNoContainers() {
        Map<String, String> sessions = DroidspacesAnland.parseSessions("{\"running\":null}");

        assertNotNull(sessions);
        assertTrue(sessions.isEmpty());
    }

    @Test public void rejectsOutputThatIsNotAContainerList() {
        // A CLI that printed something else must not be mistaken for an empty list:
        // the settings page reports that as a failed discovery instead.
        assertNull(DroidspacesAnland.parseSessions("{\"running\":{}}"));
        assertNull(DroidspacesAnland.parseSessions("not json at all"));
        assertNull(DroidspacesAnland.parseSessions(""));
    }

    @Test public void takesTheCommandResultOnlyWhenTheProbeWasClean() {
        SuCommand.CommandResult clean = new SuCommand.CommandResult(0, "{\"running\":[]}", "",
                false, false, false);
        assertEquals(0, DroidspacesAnland.runningSessions(clean).size());
        assertNull(DroidspacesAnland.runningSessions(
                new SuCommand.CommandResult(1, "", "denied", false, false, false)));
        // timedOut / unavailable both mean "no list", not "no containers".
        assertNull(DroidspacesAnland.runningSessions(
                new SuCommand.CommandResult(-1, "", "", true, false, false)));
        assertNull(DroidspacesAnland.runningSessions(
                new SuCommand.CommandResult(-1, "", "", false, false, true)));
    }
}
