package com.anland.consumer;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.nio.charset.StandardCharsets;

/**
 * Bridges the Android system clipboard with the remote compositor.
 *
 * An instance is handed to {@code Native.nativeStart} as the callback target, so
 * the native event thread invokes {@link #nativeSetClipboardText},
 * {@link #nativeClipboardSync} and {@link #nativeClipListening} directly on it
 * (resolved by name via JNI) — those three names and signatures must stay in sync
 * with {@code jni/native_consumer.c}.
 */
public final class Clipboard {
    private static final String TAG = "AnlandClipboard";
    private final ClipboardManager manager;
    private final Native mNative;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ClipboardManager.OnPrimaryClipChangedListener listener = this::pushClipboard;

    // JNI updates the epoch before posting work. Clipboard state lives on the main thread.
    private volatile long transportEpoch;
    private long appliedEpoch;
    private String lastSentClip;
    private boolean listening;

    Clipboard(Context context, Native n) {
        manager = context.getSystemService(ClipboardManager.class);
        mNative = n;
    }

    public void nativeSetClipboardText(long epoch, byte[] utf8) {
        handler.post(() -> {
            if (manager == null || !isCurrentTransport(epoch))
                return;
            String text = new String(utf8, StandardCharsets.UTF_8);
            if (text.equals(lastSentClip))
                return;
            String previous = lastSentClip;
            lastSentClip = text; // Suppress the listener echo.
            try {
                manager.setPrimaryClip(ClipData.newPlainText("anland", text));
            } catch (RuntimeException e) {
                lastSentClip = previous;
                Log.w(TAG, "Could not set system clipboard", e);
            }
        });
    }

    public void nativeClipTransport(long epoch) {
        transportEpoch = epoch;
        handler.post(() -> {
            if (epoch != transportEpoch)
                return;
            appliedEpoch = epoch;
            lastSentClip = null;
            boolean active = isCurrentTransport(epoch);
            setListening(active);
            if (active)
                pushClipboard();
        });
    }

    private boolean isCurrentTransport(long epoch) {
        return epoch != 0 && epoch == transportEpoch && epoch == appliedEpoch
                && epoch == mNative.activeTransportEpoch();
    }

    private void setListening(boolean enable) {
        if (manager == null || listening == enable)
            return;
        try {
            if (enable) {
                manager.addPrimaryClipChangedListener(listener);
            } else {
                manager.removePrimaryClipChangedListener(listener);
            }
            listening = enable;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not update system clipboard listener", e);
        }
    }

    public void pushClipboard() {
        long epoch = transportEpoch;
        if (manager == null || !isCurrentTransport(epoch))
            return;
        String clipText;
        try {
            ClipData clip = manager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0)
                return;
            CharSequence text = clip.getItemAt(0).getText();
            if (text == null)
                return;
            clipText = text.toString();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read system clipboard", e);
            return;
        }
        if (!clipText.equals(lastSentClip)
                && mNative.sendClipboard(epoch, clipText.getBytes(StandardCharsets.UTF_8)))
            lastSentClip = clipText;
    }
}
