package com.anland.consumer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Changes the verified Qualcomm AIDL configuration for a single physical external display. */
final class QualcommDisplayConfig {
    static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    private static final String SERVICE = "vendor.qti.hardware.display.config.IDisplayConfig/default";
    private static final String HASH = "adb3c1078c24e0ad286a2c530e85c3727f8b4240";
    private static final int EXTERNAL = 2;
    private static final int GET_ACTIVE_CONFIG = 5;
    private static final int SET_ACTIVE_CONFIG = 6;
    private static final int GET_ATTRIBUTES = 7;
    private static final int GET_DISPLAY_TYPE = 49;
    private static final int GET_INTERFACE_VERSION = 16777215;
    private static final int GET_INTERFACE_HASH = 16777214;
    private static final Pattern DISPLAY = Pattern.compile("([0-9]+) ([0-9]+)");
    private static final Pattern MODE = Pattern.compile(
            "^\\s*\\{id=[0-9]+, hwcId=([0-9]+), resolution=[0-9]+x[0-9]+, vsyncRate=([0-9.]+) Hz,",
            Pattern.MULTILINE);
    // AOSP prints multi-line Parcel hex dumps with a leading indent, so the offset
    // lines must be allowed to start with whitespace in addition to the header.
    private static final Pattern PARCEL = Pattern.compile(
            "(?:^Result: Parcel\\(\\s*|^\\s*0x[0-9a-f]{8}: )((?:[0-9a-f]{8}(?:[ \\t]+|(?=[')])))+)",
            Pattern.MULTILINE);

    private final SuCommand.CommandRunner root;
    // Accessed on WORKER only. Keep the original configuration across successive selections.
    private int displayId;
    private long physicalId = -1;
    private int originalConfig;
    private int appliedConfig;

    QualcommDisplayConfig(SuCommand.CommandRunner root) {
        this.root = root;
    }

    boolean switchMode(int id, int width, int height, int milliHz, BooleanSupplier current) {
        if (id <= 0 || width <= 0 || height <= 0 || milliHz <= 0)
            return false;
        QualcommDisplayConfig io = bounded(
                System.nanoTime() + TimeUnit.SECONDS.toNanos(7), current);
        long physical = io.externalDisplay(id);
        // AOSP Parcel.writeLong() stores the two's-complement bits and `service call`
        // prints them back as a signed decimal i64, so Long.toString() round-trips a
        // physical id above Long.MAX_VALUE to the exact same bits.
        if (physical == -1 || !io.isVerified() || io.readInt(GET_DISPLAY_TYPE, "i64 " + physical) != EXTERNAL)
            return false;

        for (int config : io.configs(physical, width, height, milliHz)) {
            if (!io.matchesMode(config, width, height, milliHz))
                continue;
            int before = io.activeConfig();
            if (before < 0 || io.externalDisplay(id) != physical || !current.getAsBoolean())
                return false;
            if (before != config) {
                io.setActiveConfig(config);
                if (io.activeConfig() != config || !current.getAsBoolean()) {
                    restoreIfActive(id, physical, config, before);
                    return false;
                }
                if (physicalId != physical || displayId != id || appliedConfig != before)
                    originalConfig = before;
                displayId = id;
                physicalId = physical;
                appliedConfig = config;
            }
            return true;
        }
        return false;
    }

    // Shares one deadline across every command of a single operation. Without it a
    // slow-but-not-hung root shell blocks the single WORKER thread for the sum of the
    // per-command timeouts instead of one bounded wait.
    private QualcommDisplayConfig bounded(long deadline, BooleanSupplier current) {
        return new QualcommDisplayConfig((command, timeout) -> {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            return current.getAsBoolean() && remaining > 0 ? root.run(command, Math.min(remaining, timeout))
                    : new SuCommand.CommandResult(-1, "", "", true, false, false);
        });
    }

    void restore() {
        // Rollback is best effort: bound the whole verify-and-revert sequence so a
        // wedged root shell cannot hold WORKER for the sum of all its timeouts.
        long physical = physicalId;
        if (physical != -1) {
            QualcommDisplayConfig io = bounded(
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5), () -> true);
            if (io.isVerified())
                io.restoreIfActive(displayId, physical, appliedConfig, originalConfig);
        }
        physicalId = -1;
    }

    private void restoreIfActive(int id, long physical, int expected, int original) {
        if (original != expected && externalDisplay(id) == physical && activeConfig() == expected)
            setActiveConfig(original);
    }

    private long externalDisplay(int id) {
        SuCommand.CommandResult result = root.run("cmd display get-displays -t external"
                + " | sed -nE 's/^Display id ([0-9]+):.*uniqueId \"local:([0-9]+)\".*/\\1 \\2/p'", 2500);
        Matcher found = DISPLAY.matcher(result.stdout.trim());
        if (!result.isClean() || !found.matches() || !found.group(1).equals(Integer.toString(id)))
            return -1;
        try {
            return Long.parseUnsignedLong(found.group(2));
        } catch (NumberFormatException malformed) {
            return -1;
        }
    }

    private List<Integer> configs(long physical, int width, int height, int rate) {
        String key = Long.toUnsignedString(physical);
        SuCommand.CommandResult result = root.run("dumpsys SurfaceFlinger --scheduler"
                + " | awk '/^[^[:space:]]/ {display=0}"
                + " /^(Follower|Pacesetter) Display / {sub(/:$/, \"\", $NF); display=(\"id\" $NF)==\"id" + key + "\"}"
                + " display && /^[[:space:]]+\\{id=/ && /resolution=" + width + "x" + height + ",/ {print}'", 2500);
        List<Integer> matches = new ArrayList<>();
        if (result.isClean()) {
            Matcher mode = MODE.matcher(result.stdout);
            while (mode.find()) {
                try {
                    if (Math.abs(Double.parseDouble(mode.group(2)) * 1000 - rate) < 20)
                        matches.add(Integer.parseInt(mode.group(1)));
                } catch (NumberFormatException ignored) {
                    // Skip a malformed mode line.
                }
            }
        }
        return matches;
    }

    private boolean matchesMode(int config, int width, int height, int rate) {
        List<Integer> words = call(GET_ATTRIBUTES, "i32 " + config + " i32 " + EXTERNAL);
        // AIDL status, non-null Attributes, parcelable size, period (ns), width, height.
        return words.size() >= 6 && words.get(0) == 0 && words.get(1) == 1 && words.get(2) >= 16
                && words.get(3) > 0 && words.get(4) == width && words.get(5) == height
                && Math.abs(1e12 / words.get(3) - rate) < 20;
    }

    private boolean isVerified() {
        if (readInt(GET_INTERFACE_VERSION, "") != 12)
            return false;
        List<Integer> words = call(GET_INTERFACE_HASH, "");
        if (words.size() != 3 + HASH.length() / 2 || words.get(0) != 0
                || words.get(1) != HASH.length() || words.get(words.size() - 1) != 0)
            return false;
        for (int i = 0; i < HASH.length(); i++) {
            if ((char) (words.get(2 + i / 2) >>> (16 * (i % 2))) != HASH.charAt(i))
                return false;
        }
        return true;
    }

    private int activeConfig() {
        return readInt(GET_ACTIVE_CONFIG, "i32 " + EXTERNAL);
    }

    private void setActiveConfig(int config) {
        call(SET_ACTIVE_CONFIG, "i32 " + EXTERNAL + " i32 " + config);
    }

    private int readInt(int transaction, String arguments) {
        List<Integer> words = call(transaction, arguments);
        return words.size() == 2 && words.get(0) == 0 ? words.get(1) : -1;
    }

    private List<Integer> call(int transaction, String arguments) {
        SuCommand.CommandResult result = root.run("service call " + SERVICE + " "
                + transaction + " " + arguments, 1800);
        if (!result.isClean())
            return Collections.emptyList();
        List<Integer> words = new ArrayList<>();
        Matcher lines = PARCEL.matcher(result.stdout);
        while (lines.find()) {
            for (String word : lines.group(1).trim().split("\\s+"))
                words.add(Integer.parseUnsignedInt(word, 16));
        }
        return words;
    }
}
