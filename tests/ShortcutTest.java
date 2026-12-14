package com.anlandnext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class ShortcutTest {
    public static void main(String[] args) {
        List<String> events = new ArrayList<>();
        Shortcut.Output sink = (code, down, meta) -> events.add((down ? "+" : "-") + code + "/" + meta);
        Shortcut.ESC.tap(sink);
        Shortcut.TAB.tap(sink);
        Shortcut.ENTER.tap(sink);
        assert events.equals(Arrays.asList("+1/0", "-1/0", "+15/0", "-15/0", "+28/0", "-28/0")) : events;
        events.clear();
        Shortcut.PASTE.tap(sink);
        assert events.equals(Arrays.asList("+29/4096", "+47/4096", "-47/4096", "-29/0")) : events;
        events.clear();
        Shortcut.SWITCH.tap(sink);
        assert events.equals(Arrays.asList("+56/2", "+15/2", "-15/2", "-56/0")) : events;
        events.clear();
        try {
            Shortcut.TERMINAL_COPY.tap((code, down, meta) -> {
                sink.key(code, down, meta);
                if (code == 46 && down) throw new IllegalStateException("lost window");
            });
            throw new AssertionError("expected simulated failure");
        } catch (IllegalStateException expected) {
            assert events.equals(Arrays.asList("+29/4096", "+42/4097", "+46/4097", "-46/4097", "-42/4096", "-29/0")) : events;
        }
        for (Shortcut shortcut : Shortcut.values()) {
            List<Integer> held = new ArrayList<>();
            shortcut.tap((code, down, meta) -> {
                if (down) held.add(code);
                else assert held.remove(held.size()-1) == code : shortcut;
                if (held.isEmpty()) assert meta == 0 : shortcut;
            });
            assert held.isEmpty() : shortcut;
        }
        System.out.println("PASS " + Shortcut.values().length + " shortcuts and interrupted chord cleanup");
    }
}
