package com.anlandnext.awl;

import android.content.res.AssetFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.function.BooleanSupplier;

/** A provider may hand us a pipe and keep its write end open indefinitely. */
final class ClipInput {
    static File copy(File dir, AssetFileDescriptor asset, String mime, BooleanSupplier current,
                     long timeoutMillis) throws IOException {
        long expected = asset.getLength();
        long deadline = SystemClock.elapsedRealtime() + timeoutMillis;
        StructPollfd poll = new StructPollfd();
        poll.fd = asset.getFileDescriptor();
        poll.events = (short) OsConstants.POLLIN;
        StructPollfd[] descriptors = {poll};
        // AssetFileDescriptor's stream preserves the offset and length of a file slice.
        File snapshot = null;
        try (InputStream input = new FilterInputStream(asset.createInputStream()) {
            long remaining = asset.getDeclaredLength();
            @Override public int read(byte[] data, int offset, int count) throws IOException {
                if (remaining == 0) return -1;
                for (;;) {
                    long left = deadline - SystemClock.elapsedRealtime();
                    if (!current.getAsBoolean() || left <= 0)
                        throw new InterruptedIOException("Stale or timed out clipboard stream");
                    try {
                        if (Os.poll(descriptors, (int) Math.min(100L, left)) == 0) continue;
                    } catch (ErrnoException e) {
                        if (e.errno == OsConstants.EINTR) continue;
                        throw new IOException(e);
                    }
                    // POLLHUP can coexist with buffered data. Drain it and read EOF.
                    if ((poll.revents & (OsConstants.POLLERR | OsConstants.POLLNVAL)) != 0)
                        throw new IOException("Failed clipboard stream");
                    int n = super.read(data, offset, count);
                    if (remaining > 0 && n > 0) remaining -= n;
                    return n;
                }
            }
        }) {
            snapshot = ClipFiles.copy(dir, input, mime, expected);
            return snapshot;
        } catch (IOException | RuntimeException e) {
            if (snapshot != null) snapshot.delete(); // close failed after a successful copy
            throw e;
        }
    }
}
