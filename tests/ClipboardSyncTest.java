package com.anlandnext.awl;

public final class ClipboardSyncTest {
    static void check(boolean success) { if (!success) throw new AssertionError(); }
    public static void main(String[] args) {
        ClipboardSync state = new ClipboardSync();
        StringBuilder events = new StringBuilder();
        ClipboardSync.Transfer send = t -> { events.append('[').append(t).append(']'); return true; };
        check(state.push("A", send));
        check(!state.push("A", send));
        check(state.write("B", t -> { check(!state.push(t, send)); return true; }));
        check(!state.push("B", send));
        check(state.push("A", send));
        check(!state.push(null, send));
        check(!state.push("", t -> false));
        check(state.push("", send));
        check(!state.push("", send));
        check(!state.write("D", t -> false));
        check(state.push("A", send));
        state.reset();
        check(state.push("A", send));
        check(events.toString().equals("[A][A][][A][A]"));
        check(!state.push("🙂".repeat(65537), send));
        check(!state.write("\ud800", send));
        check(!state.push("ab\0cd", send));
        check(state.push("🙂".repeat(65536), t -> true));
        System.out.println("PASS clipboard echo, A/B/A, clear, retry, reconnect and Unicode limits");
    }
}
