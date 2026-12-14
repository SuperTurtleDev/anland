package com.anlandnext.awl;

/** Checks wire payloads and the virtual Android view, without a phone. */
public final class ImeEditorTest {
    static String sent;
    static boolean accept = true;
    static int checks;
    static final ImeEditor editor = new ImeEditor((op, a, b, value) -> {
        sent = op + "/" + a + "/" + b + "/" + value;
        return accept;
    });
    static void eq(Object actual, Object expected) {
        checks++;
        if (!java.util.Objects.equals(actual, expected))
            throw new AssertionError(actual + " != " + expected);
    }
    static void start(String s, int cursor, int anchor) {
        editor.update(s, cursor, anchor, ImeEditor.RESET | ImeEditor.GROUPED);
        sent = null;
    }
    public static void main(String[] args) {
        start("abc", 3, 0);
        eq(editor.start(), 0); eq(editor.end(), 3); eq(editor.selected(), "abc");
        eq(editor.commit("中文"), true); eq(editor.text(), "中文"); eq(editor.end(), 2);
        start("🙂中文!", 4, 10);
        eq(editor.start(), 4); eq(editor.end(), 2); eq(editor.selected(), "中文");
        eq(editor.before(1), 2); eq(editor.before(Integer.MAX_VALUE), 0);
        eq(editor.after(Integer.MAX_VALUE), 5);
        eq(editor.delete(1, 1, false), true); eq(sent, "3/4/1/");
        eq(editor.text(), "中文"); eq(editor.end(), 0); eq(editor.start(), 2);
        eq(editor.commit(""), true); eq(editor.text(), "");
        start("abcdef", 6, 6);
        eq(editor.replace(0, 2, "X"), true); eq(sent, "5/6/0/Xcdef");
        eq(editor.text(), "Xcdef"); eq(editor.end(), 5);
        start("abc中文🙂d", 1, 1);
        eq(editor.replace(7, 3, "X"), true); eq(sent, "5/0/12/bcX"); eq(editor.text(), "abcXd");
        start("a中🙂bc", 4, 4);
        eq(editor.region(0, 1), false); eq(editor.select(0, 1), false); eq(sent, null);
        eq(editor.region(1, 4), true); eq(sent, "6/3/4/中🙂"); eq(editor.end(), 2);
        eq(editor.select(3, 3), false); eq(editor.select(4, 4), true); eq(sent, "2/7/7/中🙂");
        eq(editor.compose("你好", 0), true); eq(editor.start(), 1); eq(sent, "2/0/0/你好");
        eq(editor.compose("好🙂", 1), true); eq(editor.end(), 4); eq(sent, "2/7/7/好🙂");
        eq(editor.finish(), true); eq(sent, "1/0/0/好🙂"); eq(editor.text(), "a好🙂bc");
        eq(editor.delete(1, Integer.MAX_VALUE, true), true); eq(sent, "3/4/2/"); eq(editor.text(), "a好");
        start("abc", 2, 1); eq(editor.compose("人", 1), true); eq(editor.text(), "a人c");
        eq(editor.replace(0, 1, "d"), true); eq(editor.text(), "d人c");
        start("🙂abc", 4, 4);
        eq(editor.replace(1, 3, "s"), false); eq(editor.commit("中".repeat(1334)), false);
        eq(editor.commit("\ud800"), false); eq(editor.commit("abc\0def"), false); eq(sent, null);
        accept = false;
        eq(editor.delete(1, 2, true), false); eq(editor.replace(0, 2, "Q"), false); eq(editor.text(), "🙂abc");
        accept = true; editor.update("abcdef", 6, 6, 0); sent = null;
        eq(editor.replace(0, 2, "X"), false); eq(sent, null);
        // Exhaustive ranges, forward and reversed cursor/anchor pairs, including gaps.
        String s = "abcdef";
        for (int c = 0; c <= 6; c++) for (int h = 0; h <= 6; h++)
            for (int a = 0; a <= 6; a++) for (int b = 0; b <= 6; b++) {
                start(s, c, h);
                eq(editor.replace(a, b, "X"), true);
                String expected = s.substring(0, Math.min(a,b)) + "X" + s.substring(Math.max(a,b));
                eq(editor.text(), expected);
                String[] msg = sent.split("/", 4);
                eq(s.substring(0, Math.min(c,h) - Integer.parseInt(msg[1])) + msg[3]
                        + s.substring(Math.max(c,h) + Integer.parseInt(msg[2])), expected);
            }
        System.out.println("PASS " + checks + " IME checks");
    }
}
