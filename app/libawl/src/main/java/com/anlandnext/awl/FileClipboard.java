package com.anlandnext.awl;

import android.content.*;
import android.net.Uri;
import android.os.*;
import android.util.Log;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** A bounded queue keeps slow content providers off Binder and UI threads. */
final class FileClipboard {
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(2, 2, 30,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
    // A provider can block while opening a URI. Never send cancellation on
    // the UI thread or on the two workers waiting for that same provider.
    private static final ScheduledThreadPoolExecutor WATCH = new ScheduledThreadPoolExecutor(2);
    static { WATCH.setRemoveOnCancelPolicy(true); }
    private static final long TIMEOUT_MS = 10_000;
    private static final AtomicLong serial = new AtomicLong();
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private Uri synced;
    private long syncedAt;
    private final Context context;
    private final BooleanSupplier focused;
    private final ClipboardManager manager;
    private final ClipboardSync text;
    private volatile long epoch;

    FileClipboard(Context context, BooleanSupplier focused, ClipboardSync text) {
        this.context = context.getApplicationContext();
        this.manager = context.getSystemService(ClipboardManager.class);
        this.focused = focused;
        this.text = text;
    }
    boolean enabled() {
        return "com.anlandnext".equals(context.getPackageName()) &&
                context.getSharedPreferences("awl", Context.MODE_PRIVATE).getBoolean("clipboard_files", false);
    }
    void cancel() { epoch = 0; synced = null; }
    void changed() { epoch = serial.incrementAndGet(); }
    void forget() { changed(); synced = null; }
    private boolean current(long token) {
        return token != 0 && epoch == token && serial.get() == token && enabled();
    }
    private boolean active(long token) { return current(token) && focused.getAsBoolean(); }

    void send(ClipData item, long id, long host) {
        Uri uri = item.getItemAt(0).getUri();
        if (item.getItemCount() != 1 || uri == null || !"content".equals(uri.getScheme()) || !enabled()) return;
        long timestamp = item.getDescription().getTimestamp();
        if (uri.equals(synced) && timestamp == syncedAt) return;
        // A callback from setPrimaryClip can run before the framework stamps the item.
        if (uri.equals(synced) && ClipProvider.authority(context).equals(uri.getAuthority())) return;
        long token = epoch;
        String mime = fileType(item.getDescription());
        try {
            text.enqueueFile(IO, () -> {
                if (!current(token)) return;
                File file = null;
                try {
                    CancellationSignal signal = new CancellationSignal();
                    long end = SystemClock.elapsedRealtime() + TIMEOUT_MS;
                    ScheduledFuture<?> timer = WATCH.scheduleWithFixedDelay(() -> {
                        if (epoch != token || serial.get() != token || SystemClock.elapsedRealtime() >= end)
                            signal.cancel();
                    }, 100, 100, TimeUnit.MILLISECONDS);
                    try (android.content.res.AssetFileDescriptor asset = context.getContentResolver()
                            .openAssetFileDescriptor(uri, "r", signal)) {
                        timer.cancel(false);
                        if (asset == null || signal.isCanceled() || SystemClock.elapsedRealtime() >= end || !current(token)) return;
                        file = ClipInput.copy(new File(context.getCacheDir(), "awl-out"), asset, mime,
                                () -> current(token), TIMEOUT_MS);
                    } finally {
                        timer.cancel(false);
                    }
                    if (!current(token)) return;
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) {
                        if (current(token) && AwlClient.clipboardFile(id, host, mime, fd)) UI.post(() -> {
                            if (current(token)) { synced = uri; syncedAt = timestamp; }
                        });
                    }
                } catch (IOException | RuntimeException e) { Log.w("Anland", "Clipboard file unavailable"); }
                finally { if (file != null) file.delete(); }
            });
        } catch (RejectedExecutionException busy) { Log.w("Anland", "Clipboard busy"); }
    }
    private static String fileType(ClipDescription description) {
        for (int i = 0; i < description.getMimeTypeCount(); ++i) {
            String mime = description.getMimeType(i);
            if (ClipFiles.extension(mime) != null && !ClipFiles.BINARY.equals(mime)) return mime;
        }
        return ClipFiles.BINARY;
    }
    void receive(String mime, ParcelFileDescriptor fd) {
        if (!enabled() || !focused.getAsBoolean() || ClipFiles.extension(mime) == null) { close(fd); return; }
        forget();
        long token = epoch;
        try {
            text.enqueueFile(IO, () -> {
                File file = null;
                try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                    long size = fd.getStatSize();
                    if (size <= 0 || !current(token)) return;
                    File dir = ClipProvider.directory(context);
                    ClipFiles.prune(dir, System.currentTimeMillis());
                    file = ClipFiles.copy(dir, in, mime, size);
                    File copy = file;
                    if (UI.post(() -> publish(token, mime, copy))) file = null;
                } catch (IOException | RuntimeException e) { Log.w("Anland", "Clipboard file rejected"); }
                finally { if (file != null) file.delete(); }
            });
        } catch (RejectedExecutionException busy) { close(fd); }
    }
    private void publish(long token, String mime, File file) {
        if (!active(token)) { file.delete(); return; }
        Uri uri = ClipProvider.uri(context, file);
        try {
            synced = uri;
            syncedAt = 0;
            manager.setPrimaryClip(new ClipData("Anland", new String[]{mime}, new ClipData.Item(uri)));
        } catch (RuntimeException e) {
            synced = null;
            file.delete();
            Log.w("Anland", "Could not publish clipboard file");
        }
    }
    static void close(ParcelFileDescriptor fd) { try { fd.close(); } catch (IOException ignored) {} }
}
