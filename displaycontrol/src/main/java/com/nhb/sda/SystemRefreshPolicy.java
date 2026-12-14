package com.nhb.sda;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Reads, overrides, and cleanly restores Android {@code Settings.System} refresh-rate keys via
 * Shizuku UID 2000 so Legacy Phone Panel Pacing prevents Adaptive mode from dropping DeX Home
 * and background/non-animating apps back to 60 Hz.
 */
final class SystemRefreshPolicy {
    static final String MIN_REFRESH_RATE = "min_refresh_rate";
    static final String PEAK_REFRESH_RATE = "peak_refresh_rate";
    static final String SAMSUNG_MODE = "refresh_rate_mode";
    static final String UNSET = "__unset__";

    record Backup(String minRate, String peakRate, String samsungMode, int appliedHz, String appliedSamsungMode) {}

    private SystemRefreshPolicy() {}

    static Backup capture(int targetHz) {
        return new Backup(
                readSetting(MIN_REFRESH_RATE),
                readSetting(PEAK_REFRESH_RATE),
                readSetting(SAMSUNG_MODE),
                targetHz,
                "");
    }

    static Backup apply(Backup backup, int targetHz, boolean allowSamsungConstantHigh) {
        String rateStr = String.format(Locale.US, "%.1f", (float) targetHz);
        putSetting(MIN_REFRESH_RATE, rateStr);
        putSetting(PEAK_REFRESH_RATE, rateStr);
        String appliedMode = backup.samsungMode();
        if (allowSamsungConstantHigh && targetHz > 60
                && !UNSET.equals(backup.samsungMode())
                && ("2".equals(backup.samsungMode()) || "0".equals(backup.samsungMode()))) {
            if (putSetting(SAMSUNG_MODE, "1")) {
                appliedMode = "1";
            }
        }
        return new Backup(backup.minRate(), backup.peakRate(), backup.samsungMode(), targetHz, appliedMode);
    }

    static Backup revertSamsungModeOnly(Backup backup) {
        if (backup == null) return null;
        restoreKey(SAMSUNG_MODE, backup.samsungMode());
        return new Backup(backup.minRate(), backup.peakRate(), backup.samsungMode(), backup.appliedHz(), backup.samsungMode());
    }

    static void restore(Backup backup) {
        if (backup == null) return;
        restoreKey(SAMSUNG_MODE, backup.samsungMode());
        restoreKey(MIN_REFRESH_RATE, backup.minRate());
        restoreKey(PEAK_REFRESH_RATE, backup.peakRate());
    }

    static void restoreOwnedSettings(Backup backup) {
        restoreOwnedKey(MIN_REFRESH_RATE, backup.minRate(), sameRate(readSetting(MIN_REFRESH_RATE), backup.appliedHz()));
        restoreOwnedKey(PEAK_REFRESH_RATE, backup.peakRate(), sameRate(readSetting(PEAK_REFRESH_RATE), backup.appliedHz()));
        String appliedMode = backup.appliedSamsungMode();
        restoreOwnedKey(SAMSUNG_MODE, backup.samsungMode(), appliedMode != null && !appliedMode.isEmpty()
                && appliedMode.equals(readSetting(SAMSUNG_MODE)));
    }

    private static void restoreOwnedKey(String key, String original, boolean stillOwned) {
        if (!stillOwned) return;
        restoreKey(key, original);
        if (!java.util.Objects.equals(original, readSetting(key))) {
            throw new IllegalStateException("Could not restore " + key);
        }
    }

    static boolean changedExternally(Backup backup) {
        if (backup == null) return false;
        return changedExternally(
                readSetting(MIN_REFRESH_RATE),
                readSetting(PEAK_REFRESH_RATE),
                readSetting(SAMSUNG_MODE),
                backup);
    }

    static boolean changedExternally(String currentMin, String currentPeak, String currentMode, Backup backup) {
        if (backup == null) return false;
        if (!sameRate(currentMin, backup.appliedHz())) return true;
        if (!sameRate(currentPeak, backup.appliedHz())) return true;
        String expectedMode = backup.appliedSamsungMode();
        if (expectedMode != null && !expectedMode.isEmpty() && !UNSET.equals(expectedMode)
                && !UNSET.equals(currentMode) && !expectedMode.equals(currentMode)) {
            return true;
        }
        return false;
    }

    static boolean sameRate(String raw, float targetHz) {
        if (raw == null || raw.isEmpty() || UNSET.equals(raw)) return false;
        try {
            return Math.abs(Float.parseFloat(raw.trim()) - targetHz) < 0.5f;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    static String normalizeSettingOutput(String output) {
        if (output == null) return UNSET;
        String trimmed = output.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) return UNSET;
        return trimmed;
    }

    private static void restoreKey(String key, String original) {
        if (original == null || UNSET.equals(original)) {
            deleteSetting(key);
        } else {
            putSetting(key, original);
        }
    }

    private static String readSetting(String key) {
        String out = runCmd("get", "--user", "current", "system", key);
        return out == null ? UNSET : normalizeSettingOutput(out);
    }

    private static boolean putSetting(String key, String value) {
        return runCmd("put", "--user", "current", "system", key, value) != null;
    }

    private static void deleteSetting(String key) {
        runCmd("delete", "--user", "current", "system", key);
    }

    private static String runCmd(String... args) {
        try {
            var cmd = new String[args.length + 2];
            cmd[0] = "/system/bin/cmd";
            cmd[1] = "settings";
            System.arraycopy(args, 0, cmd, 2, args.length);
            Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try {
                if (!process.waitFor(1500, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return null;
                byte[] buffer = new byte[128];
                int len = process.getInputStream().read(buffer);
                if (len <= 0) return "";
                return new String(buffer, 0, len, StandardCharsets.UTF_8).trim();
            } finally {
                process.destroy();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
