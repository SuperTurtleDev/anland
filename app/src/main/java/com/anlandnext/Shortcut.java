package com.anlandnext;

import static android.view.KeyEvent.META_ALT_ON;
import static android.view.KeyEvent.META_CTRL_ON;
import static android.view.KeyEvent.META_SHIFT_ON;

/** The label is printed on the key. Codes use the same evdev namespace as Session.key. */
enum Shortcut {
    ESC("Esc", 1), TAB("Tab", 15), LEFT("←", 105), UP("↑", 103), DOWN("↓", 108), RIGHT("→", 106),
    ENTER("Enter", 28), BACKSPACE("Backspace", 14), DELETE("Del", 111),
    COPY("Ctrl+C", 46, META_CTRL_ON), PASTE("Ctrl+V", 47, META_CTRL_ON),
    CUT("Ctrl+X", 45, META_CTRL_ON), SELECT_ALL("Ctrl+A", 30, META_CTRL_ON),
    UNDO("Ctrl+Z", 44, META_CTRL_ON), SAVE("Ctrl+S", 31, META_CTRL_ON),
    TERMINAL_COPY("Ctrl+Shift+C", 46, META_CTRL_ON | META_SHIFT_ON),
    TERMINAL_PASTE("Ctrl+Shift+V", 47, META_CTRL_ON | META_SHIFT_ON),
    SWITCH("Alt+Tab", 15, META_ALT_ON), HOME("Home", 102), END("End", 107),
    PAGE_UP("PgUp", 104), PAGE_DOWN("PgDn", 109);

    interface Output { void key(int code, boolean pressed, int meta); }
    final String label;
    private final int code, modifiers;

    Shortcut(String label, int code) { this(label, code, 0); }
    Shortcut(String label, int code, int modifiers) {
        this.label = label;
        this.code = code;
        this.modifiers = modifiers;
    }

    void tap(Output output) { send(output, 0); }

    /** Nest each press with its release, including when an inner key fails. */
    private void send(Output output, int held) {
        int next = Integer.highestOneBit(modifiers & ~held);
        int key = switch (next) {
            case META_CTRL_ON -> 29;
            case META_SHIFT_ON -> 42;
            case META_ALT_ON -> 56;
            case 0 -> code;
            default -> throw new IllegalStateException("Unknown modifier");
        };
        try {
            output.key(key, true, held | next);
            if (next != 0) send(output, held | next);
        } finally {
            output.key(key, false, held);
        }
    }
}
