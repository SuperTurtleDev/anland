package com.anlandnext.awl;

import android.content.res.AssetFileDescriptor;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercise the production clipboard reader with real Android file descriptors. */
public final class ClipboardProbe {
    private static final byte[] PAYLOAD = {0, -1, 3, -128, 0, 127, 4};

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void empty(File dir) {
        String[] names = dir.list();
        check(names != null && names.length == 0, "Unexpected snapshots " + Arrays.toString(names));
    }

    private static void verify(File dir, AssetFileDescriptor asset) throws IOException {
        File result = ClipInput.copy(dir, asset, ClipFiles.BINARY, () -> true, 10000);
        check(dir.equals(result.getParentFile()) && ClipFiles.BINARY.equals(ClipFiles.type(result.getName())),
                "Unexpected snapshot path");
        check(Arrays.equals(PAYLOAD, Files.readAllBytes(result.toPath())), "Binary contents changed");
        check(result.delete(), "Cannot remove snapshot");
        empty(dir);
    }

    private static void binaryPipe(File dir) throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        try (AssetFileDescriptor asset = new AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH)) {
            try (OutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                writer.write(PAYLOAD);
            }
            verify(dir, asset);
        }
        System.out.println("Binary pipe passed");
    }

    private static void stalledPipe(File dir, boolean cancel) throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        // The writer stays open throughout copy. In the cancellation case leave
        // a partial item so an early return cannot be mistaken for success.
        try (AssetFileDescriptor asset = new AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH);
             OutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
            if (cancel) writer.write(PAYLOAD);
            AtomicBoolean cancelled = new AtomicBoolean();
            long start = SystemClock.elapsedRealtime();
            try {
                ClipInput.copy(dir, asset, ClipFiles.BINARY, () -> {
                    if (cancel && SystemClock.elapsedRealtime() - start >= 300) cancelled.set(true);
                    return !cancelled.get();
                }, cancel ? 10000 : 300);
                throw new AssertionError("Accepted an unfinished pipe");
            } catch (IOException expected) {
                long elapsed = SystemClock.elapsedRealtime() - start;
                check(cancel == cancelled.get(), "Reader never observed cancellation");
                check(elapsed >= 280 && elapsed < 5000, "Unexpected wait of " + elapsed + " ms");
                empty(dir);
                System.out.println((cancel ? "Cancelled partial pipe" : "Empty pipe timed out")
                        + " after " + elapsed + " ms");
            }
        }
    }

    private static void fileRange(File dir, File source) throws IOException {
        try (OutputStream writer = new FileOutputStream(source)) {
            writer.write(new byte[]{1, 2, 3});
            writer.write(PAYLOAD);
            writer.write(new byte[]{4, 5});
        }
        try (AssetFileDescriptor asset = new AssetFileDescriptor(
                ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY), 3, PAYLOAD.length)) {
            verify(dir, asset);
        }
        check(source.delete(), "Cannot remove source");
        System.out.println("File range passed");
    }

    public static void main(String[] args) {
        try {
            int api = Integer.parseInt(args[1]);
            check(Build.VERSION.SDK_INT == api, "Unexpected API");
            File dir = new File(args[0], "snapshots");
            check(dir.mkdir(), "Cannot create snapshot directory");
            binaryPipe(dir);
            stalledPipe(dir, false);
            stalledPipe(dir, true);
            fileRange(dir, new File(args[0], "source.bin"));
            System.out.println("PASS ClipboardProbe API " + api);
            System.out.flush();
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
