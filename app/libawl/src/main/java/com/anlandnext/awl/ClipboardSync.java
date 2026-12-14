package com.anlandnext.awl;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;

/** Shared by the windows of one process, called on the main thread only. */
final class ClipboardSync {
    static final int MAX_BYTES = 256 * 1024;
    interface Transfer { boolean send(String value); }
    private String synced;
    private boolean writing;

    void reset() { synced = null; }
    void enqueueFile(Executor executor, Runnable transfer) {
        // Either peer may already have replaced the text. A repeat must pass
        // even while the copy is queued or after cancellation or rejection.
        reset();
        executor.execute(transfer);
    }
    private static boolean valid(String text) {
        return text != null && text.length() <= MAX_BYTES && text.indexOf('\0') < 0
                && text.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES
                && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }
    boolean push(String text, Transfer transfer) {
        if (writing || !valid(text) || text.equals(synced)) return false;
        if (!transfer.send(text)) return false;
        synced = text;
        return true;
    }
    boolean write(String text, Transfer transfer) {
        if (writing || !valid(text)) return false;
        writing = true;
        try {
            // The peer has already changed. Do not suppress a later retry of the old value.
            reset();
            if (!transfer.send(text)) return false;
            synced = text;
            return true;
        } finally { writing = false; }
    }
}
