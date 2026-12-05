package com.anland.consumer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Runs one shell command as root and reports how it went, bounded in both time
 * and bytes so a wedged helper can never pin the caller.
 *
 * <p>Android-free on purpose: everything that decides what a result means lives
 * in the callers, and they are unit tested on the JVM.
 */
final class SuCommand {

    /** Maximum bytes retained per stream. */
    static final int MAX_OUTPUT_BYTES = 4096;

    /** Runs one already-built shell command. */
    interface CommandRunner {
        CommandResult run(String command, long timeoutMs);
    }

    static final class CommandResult {
        final int exitCode;
        final String stdout;
        final String stderr;
        final boolean timedOut;
        final boolean truncated;
        /** {@code su} itself never produced a process to talk to. */
        final boolean unavailable;

        CommandResult(int exitCode, String stdout, String stderr, boolean timedOut,
                      boolean truncated, boolean unavailable) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.timedOut = timedOut;
            this.truncated = truncated;
            this.unavailable = unavailable;
        }

        /** Whether the call itself was clean enough for its stdout to mean anything. */
        boolean isClean() {
            return !unavailable && !timedOut && !truncated && exitCode == 0
                    && stderr.trim().isEmpty();
        }
    }

    private SuCommand() {
    }

    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /** Production runner: one {@code su -c} per call. */
    static final class SuRunner implements CommandRunner {
        // Give the root-side timeout time to escalate from TERM to KILL.
        private static final long EXIT_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(1100);
        private final int maxOutputBytes;

        SuRunner() {
            this(MAX_OUTPUT_BYTES);
        }

        SuRunner(int maxOutputBytes) {
            // A non-positive cap would make readAvailable() reject the very first byte
            // and report every call as truncated, so refuse it at construction time.
            if (maxOutputBytes <= 0)
                throw new IllegalArgumentException("maxOutputBytes must be > 0: " + maxOutputBytes);
            this.maxOutputBytes = maxOutputBytes;
        }

        @Override
        public CommandResult run(String command, long timeoutMs) {
            if (timeoutMs <= 0)
                return new CommandResult(-1, "", "", true, false, false);
            String duration = String.format(Locale.ROOT, "%d.%03ds",
                    timeoutMs / 1000, timeoutMs % 1000);
            String guarded = "exec /system/bin/timeout -k 1s " + duration
                    + " /system/bin/sh -c " + shellQuote(command);
            Process process;
            try {
                process = new ProcessBuilder("su", "-c", guarded).start();
            } catch (IOException e) {
                return new CommandResult(-1, "", String.valueOf(e.getMessage()), false, false,
                        true);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            byte[] buffer = new byte[512];
            long start = System.nanoTime();
            long limit = Math.min(TimeUnit.MILLISECONDS.toNanos(timeoutMs),
                    Long.MAX_VALUE - EXIT_GRACE_NANOS) + EXIT_GRACE_NANOS;
            try (InputStream stdout = process.getInputStream();
                 InputStream stderr = process.getErrorStream()) {
                process.getOutputStream().close();
                while (System.nanoTime() - start < limit) {
                    if (Thread.currentThread().isInterrupted())
                        return result(-1, out, err, false, false);
                    boolean exited = !process.isAlive();
                    int stdoutRead = readAvailable(stdout, out, buffer);
                    int stderrRead = readAvailable(stderr, err, buffer);
                    if (stdoutRead < 0 || stderrRead < 0)
                        return result(-1, out, err, false, true);
                    if (stdoutRead == 0 && stderrRead == 0) {
                        if (exited) {
                            int code = process.exitValue();
                            return result(code, out, err, code == 124 || code == 137, false);
                        }
                        Thread.sleep(10);
                    }
                }
                return result(-1, out, err, true, false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return result(-1, out, err, false, false);
            } catch (IOException e) {
                return result(-1, out, err, false, false);
            } finally {
                if (process.isAlive())
                    process.destroyForcibly();
            }
        }

        // Read only bytes that are ready. A descendant can keep a pipe open
        // after su exits, so waiting for EOF would defeat the deadline.
        private int readAvailable(InputStream in, ByteArrayOutputStream out, byte[] buffer)
                throws IOException {
            int ready = in.available();
            if (ready <= 0)
                return 0;
            int remaining = maxOutputBytes - out.size();
            int read = in.read(buffer, 0, Math.min(ready, Math.min(buffer.length, remaining + 1)));
            if (read <= 0)
                return 0;
            out.write(buffer, 0, Math.min(read, remaining));
            return read > remaining ? -1 : read;
        }

        private static CommandResult result(int code, ByteArrayOutputStream out,
                                            ByteArrayOutputStream err, boolean timedOut,
                                            boolean truncated) {
            return new CommandResult(code, new String(out.toByteArray(), StandardCharsets.UTF_8),
                    new String(err.toByteArray(), StandardCharsets.UTF_8), timedOut, truncated, false);
        }
    }
}
