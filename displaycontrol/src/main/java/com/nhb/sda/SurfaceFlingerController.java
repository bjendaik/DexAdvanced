package com.nhb.sda;

import android.os.IBinder;
import java.lang.reflect.Array;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class SurfaceFlingerController {
    private static final String SC = "android.view.SurfaceControl";
    private static final Pattern FORCED = Pattern.compile(
            "(?i)forcedPacesetterDisplayId\\s*[:=]\\s*([^\\s,}]+)");
    private static final Pattern SCHEDULER_LINE = Pattern.compile(
            "(?i)scheduler|pacesetter|activeMode|refreshRateSelector");

    enum PacesetterOwnership {
        UNSUPPORTED,
        UNKNOWN,
        IDLE,
        OWNED,
        CONFLICT
    }

    record PacesetterStatus(PacesetterOwnership ownership, String forcedDisplayId,
                            String sourceDisplayId, DisplayCapability.PacingSource foreignSource) {}

    private static final Pattern SOURCE = Pattern.compile(
            "(?i)\\bpacesetterDisplayId\\s*[:=]\\s*([^\\s,}]+)");
    private static final Pattern DISPLAY_HEADER = Pattern.compile(
            "(?i)(?:Pacesetter|Follower)?\\s*Display\\s+(\\d+)");
    private static final Pattern RENDER_RATE = Pattern.compile(
            "(?i)\\brenderRate\\s*=\\s*([0-9]+(?:\\.[0-9]+)?)\\s*Hz");

    float renderRateForDisplay(String schedulerDump, String physicalDisplayId) {
        if (schedulerDump == null || schedulerDump.isEmpty()
                || physicalDisplayId == null || physicalDisplayId.isEmpty()) {
            return Float.NaN;
        }
        String currentId = "";
        for (String line : schedulerDump.split("\\r?\\n")) {
            var header = DISPLAY_HEADER.matcher(line);
            if (header.find()) {
                currentId = header.group(1);
                continue;
            }
            if (physicalDisplayId.equals(currentId)) {
                var rate = RENDER_RATE.matcher(line);
                if (rate.find()) {
                    try {
                        float parsed = Float.parseFloat(rate.group(1));
                        if (Float.isFinite(parsed) && parsed > 0) return parsed;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return Float.NaN;
    }

    String scheduler() {
        try {
            return dump();
        } catch (Exception ignored) {
            return "";
        }
    }

    PacesetterOwnership ownership(String ownForcedPhysical) {
        return classifyOwnership(scheduler(), ownForcedPhysical);
    }

    PacesetterStatus inspect(String schedulerDump, String ownForcedPhysical,
                             String externalPhysical, String phonePhysical) {
        PacesetterOwnership ownership = classifyOwnership(schedulerDump, ownForcedPhysical);
        String forcedId = firstToken(FORCED, schedulerDump);
        String sourceId = firstToken(SOURCE, schedulerDump);
        DisplayCapability.PacingSource foreign = DisplayCapability.PacingSource.NONE;
        if (ownership == PacesetterOwnership.CONFLICT && !forcedId.isEmpty()) {
            if (externalPhysical != null && !externalPhysical.isEmpty() && forcedId.equals(externalPhysical)) {
                foreign = DisplayCapability.PacingSource.EXTERNAL_MONITOR;
            } else if (phonePhysical != null && !phonePhysical.isEmpty() && forcedId.equals(phonePhysical)) {
                foreign = DisplayCapability.PacingSource.PHONE_PANEL;
            }
        }
        return new PacesetterStatus(ownership, forcedId, sourceId, foreign);
    }

    private static String firstToken(Pattern pattern, String dump) {
        if (dump == null || dump.isEmpty()) return "";
        var match = pattern.matcher(dump);
        while (match.find()) {
            String value = match.group(1);
            if (value != null && !value.matches("(?i)none|null|nullopt|unset|invalid|n/a|-1")) {
                return value;
            }
        }
        return "";
    }

    static PacesetterOwnership classifyOwnership(String schedulerDump, String ownForcedPhysical) {
        if (schedulerDump == null || schedulerDump.trim().isEmpty()) {
            return PacesetterOwnership.UNKNOWN;
        }
        var match = FORCED.matcher(schedulerDump);
        if (!match.find()) {
            // Absent forcedPacesetterDisplayId means the firmware does not expose it, not a foreign conflict.
            return PacesetterOwnership.UNSUPPORTED;
        }
        boolean owned = false;
        do {
            String value = match.group(1);
            if (value.matches("(?i)none|null|nullopt|unset|invalid|n/a|-1")) continue;
            if (ownForcedPhysical != null && !ownForcedPhysical.isEmpty() && value.equals(ownForcedPhysical)) {
                owned = true;
            } else {
                return PacesetterOwnership.CONFLICT;
            }
        } while (match.find());
        return owned ? PacesetterOwnership.OWNED : PacesetterOwnership.IDLE;
    }

    boolean idleForModeChange() {
        PacesetterOwnership state = ownership("");
        return state == PacesetterOwnership.IDLE || state == PacesetterOwnership.UNSUPPORTED;
    }

    ModeSpec activeMode(String physical) {
        if (physical.isEmpty()) return null;
        try {
            long id = Long.parseUnsignedLong(physical);
            Object info;
            try {
                info = HiddenApi.call(null, SC, "getDynamicDisplayInfo", new Class<?>[]{long.class}, id);
            } catch (NoSuchMethodException e) {
                IBinder token = (IBinder) HiddenApi.call(null, SC, "getPhysicalDisplayToken",
                        new Class<?>[]{long.class}, id);
                if (token == null) return null;
                info = HiddenApi.call(null, SC, "getDynamicDisplayInfo", new Class<?>[]{IBinder.class}, token);
            }
            int active = (int) HiddenApi.field(info, "activeDisplayModeId");
            Object modes = HiddenApi.field(info, "supportedDisplayModes");
            for (int i = 0; i < Array.getLength(modes); i++) {
                Object mode = Array.get(modes, i);
                if ((int) HiddenApi.field(mode, "id") == active) {
                    float rate;
                    try { rate = (float) HiddenApi.field(mode, "peakRefreshRate"); }
                    catch (NoSuchFieldException fallback) { rate = (float) HiddenApi.field(mode, "refreshRate"); }
                    return new ModeSpec((int) HiddenApi.field(mode, "width"),
                            (int) HiddenApi.field(mode, "height"), rate);
                }
            }
        } catch (Exception ignored) {
            // Framework signatures vary by version.
        }
        return null;
    }

    String active(String physical) {
        ModeSpec mode = activeMode(physical);
        return mode == null ? "SurfaceControl không trả về mode vật lý" : mode.encode();
    }

    String apiStatus() {
        try {
            Class<?> control = Class.forName(SC);
            control.getMethod("forcePacesetter", long.class);
            control.getMethod("resetForcedPacesetter");
            return "Có API pacesetter theo tên; không có giao thức xác minh quyền sở hữu và khôi phục";
        } catch (Exception ignored) {
            return "Firmware không công khai cặp API pacesetter có thể xác minh";
        }
    }

    private String dump() throws Exception {
        Process process = new ProcessBuilder("/system/bin/dumpsys", "-t", "2", "SurfaceFlinger")
                .directory(new File("/data/local/tmp")).redirectErrorStream(true).start();
        FutureTask<String> reader = new FutureTask<>(() -> {
            StringBuilder lines = new StringBuilder();
            try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null;) {
                    if (SCHEDULER_LINE.matcher(line).find() && lines.length() < 12000) lines.append(line).append('\n');
                }
            }
            return lines.toString();
        });
        Thread thread = new Thread(reader, "sf-diagnostics");
        thread.setDaemon(true);
        thread.start();
        try {
            if (!process.waitFor(2300, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return "";
            return reader.get(150, TimeUnit.MILLISECONDS);
        } finally {
            process.destroyForcibly();
        }
    }
}
