package com.anlandnext.awl;

import java.nio.charset.StandardCharsets;

/** UI-thread mirror of Wayland surrounding text. Indices are UTF-16 except on the wire. */
final class ImeEditor {
    static final int COMMIT = 1, PREEDIT = 2, DELETE = 3, REPLACE = 5, RECOMPOSE = 6;
    static final int RESET = 1, GROUPED = 2, V1 = 4;
    interface Sender { boolean send(int op, int a, int b, String value); }
    private final Sender sender;
    private String surrounding = "";
    private int cursor, anchor, flags;
    private String composing = "";
    private int caret;

    ImeEditor(Sender sender) { this.sender = sender; }

    void update(String s, int cursorBytes, int anchorBytes, int stateFlags) {
        surrounding = s == null ? "" : s;
        cursor = fromBytes(surrounding, cursorBytes);
        anchor = anchorBytes < 0 ? cursor : fromBytes(surrounding, anchorBytes);
        flags = stateFlags;
        if ((flags & RESET) != 0) resetComposition();
    }
    void resetComposition() { composing = ""; caret = 0; }
    private int left() { return Math.min(cursor, anchor); }
    private int right() { return Math.max(cursor, anchor); }
    String composition() { return composing; }
    int compositionStart() { return composing.isEmpty() ? -1 : left(); }
    int compositionEnd() { return composing.isEmpty() ? -1 : left() + composing.length(); }
    int start() { return composing.isEmpty() ? anchor : left() + caret; }
    int end() { return composing.isEmpty() ? cursor : left() + caret; }
    int first() { return Math.min(start(), end()); }
    int last() { return Math.max(start(), end()); }
    String text() {
        return composing.isEmpty() ? surrounding :
                surrounding.substring(0, left()) + composing + surrounding.substring(right());
    }
    String selected() { return first() == last() ? null : text().substring(first(), last()); }
    int before(int length) { return boundary(text(), first() - Math.max(0, length), true); }
    int after(int length) {
        String s = text();
        return boundary(s, last() + Math.min(s.length() - last(), Math.max(0, length)), false);
    }
    static int bytes(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }
    static int fromBytes(String s, int n) {
        int i = 0;
        while (i < s.length() && n > 0) {
            int cp = s.codePointAt(i);
            n -= cp <= 127 ? 1 : cp <= 2047 ? 2 : cp <= 65535 ? 3 : 4;
            if (n < 0) break;
            i += Character.charCount(cp);
        }
        return i;
    }
    private static int boundary(String s, int i, boolean forward) {
        if (i <= 0) return 0;
        if (i >= s.length()) return s.length();
        if (Character.isSurrogatePair(s.charAt(i - 1), s.charAt(i))) return forward ? i + 1 : i - 1;
        return i;
    }
    private static boolean valid(String s) {
        return s.length() <= 4000 && s.indexOf('\0') < 0 && bytes(s) <= 4000
                && StandardCharsets.UTF_8.newEncoder().canEncode(s);
    }
    boolean commit(String s) {
        if (!valid(s) || !sender.send(COMMIT, 0, 0, s)) return false;
        insert(left(), right(), s);
        return true;
    }
    private void insert(int a, int b, String s) {
        surrounding = surrounding.substring(0, a) + s + surrounding.substring(b);
        cursor = anchor = a + s.length();
        resetComposition();
    }
    boolean compose(String s, int position) {
        // Android's 1 is after the inserted text and 0 is before it.
        return preedit(s, position > 0 ? s.length() : 0);
    }
    private boolean preedit(String s, int offset) {
        if (!valid(s)) return false;
        int n = bytes(s.substring(0, offset));
        if (!sender.send(PREEDIT, n, n, s)) return false;
        composing = s;
        caret = offset;
        return true;
    }
    boolean finish() { return composing.isEmpty() || commit(composing); }
    boolean select(int a, int b) {
        if (a == start() && b == end()) return true;
        if (a != b || composing.isEmpty() || a < compositionStart() || a > compositionEnd()) return false;
        int i = a - left();
        return boundary(composing, i, true) == i && preedit(composing, i);
    }
    boolean delete(int before, int after, boolean codePoints) {
        if (before < 0 || after < 0) return false;
        int l = left(), r = right();
        if ((flags & V1) != 0 && (l != r || !composing.isEmpty())) return false;
        int a, b;
        if (codePoints) {
            a = surrounding.offsetByCodePoints(l, -Math.min(before, surrounding.codePointCount(0, l)));
            b = surrounding.offsetByCodePoints(r, Math.min(after, surrounding.codePointCount(r, surrounding.length())));
        } else {
            a = boundary(surrounding, l - before, false);
            b = boundary(surrounding, r + Math.min(after, surrounding.length() - r), true);
        }
        if (a == l && b == r) return true;
        if (!sender.send(DELETE, bytes(surrounding.substring(a, l)), bytes(surrounding.substring(r, b)), ""))
            return false;
        surrounding = surrounding.substring(0, a) + surrounding.substring(l, r) + surrounding.substring(b);
        anchor -= l - a;
        cursor -= l - a;
        return true;
    }
    boolean region(int start, int end) {
        String s = text();
        int a = Math.min(start, end), b = Math.max(start, end);
        if (boundary(s, a, false) != a || boundary(s, b, true) != b) return false;
        if (a == b) return finish();
        if (!composing.isEmpty()) return a == compositionStart() && b == compositionEnd();
        if (cursor != anchor || cursor < a || cursor > b || (flags & (GROUPED | V1)) != GROUPED) return false;
        String region = s.substring(a, b);
        if (!valid(region) || !sender.send(RECOMPOSE, bytes(s.substring(a, cursor)),
                bytes(s.substring(cursor, b)), region)) return false;
        caret = cursor - a;
        composing = region;
        surrounding = s.substring(0, a) + s.substring(b);
        cursor = anchor = a;
        return true;
    }
    boolean replace(int start, int end, String value) {
        String s = text();
        int a = Math.min(start, end), b = Math.max(start, end);
        if (boundary(s, a, false) != a || boundary(s, b, true) != b || !valid(value)) return false;
        // Removing a preedit/selection and inserting a commit are implicit. Extend
        // the replaced interval to that span and reinsert the unchanged gap.
        int l = left(), r = composing.isEmpty() ? right() : l + composing.length();
        int from = Math.min(l, a), to = Math.max(r, b);
        String payload = s.substring(from, a) + value + s.substring(b, to);
        if (from == l && to == r) return commit(payload);
        if ((flags & GROUPED) == 0 || ((flags & V1) != 0 && cursor != anchor) || !valid(payload)) return false;
        if (!sender.send(REPLACE, bytes(s.substring(from, l)), bytes(s.substring(r, to)), payload)) return false;
        insert(from, right() + (to - r), payload);
        return true;
    }
}
