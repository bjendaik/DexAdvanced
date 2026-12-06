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

    String scheduler() {
        try {
            return dump();
        } catch (Exception ignored) {
            return "";
        }
    }

    enum Ownership {
        IDLE,
        OWNED_BY_OTHER,
        FIELD_ABSENT,
        UNREADABLE
    }

    static Ownership parseOwnership(String lines) {
        if (lines == null || lines.trim().isEmpty()) return Ownership.UNREADABLE;
        var match = FORCED.matcher(lines);
        if (!match.find()) return Ownership.FIELD_ABSENT;
        do {
            String value = match.group(1);
            if (!value.matches("(?i)none|null|nullopt|unset|invalid|n/a|-1")) {
                return Ownership.OWNED_BY_OTHER;
            }
        } while (match.find());
        return Ownership.IDLE;
    }

    Ownership ownership() {
        return parseOwnership(scheduler());
    }

    boolean hasForcedPacesetterField() {
        Ownership state = ownership();
        return state == Ownership.IDLE || state == Ownership.OWNED_BY_OTHER;
    }

    boolean idleForModeChange() {
        Ownership state = ownership();
        // Missing forcedPacesetterDisplayId (common on Android 12/13) must not be treated as another app's lock.
        return state == Ownership.IDLE || state == Ownership.FIELD_ABSENT;
    }

    static boolean surfaceControlModeSpecsSupported() {
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Class<?> specs = Class.forName("android.view.SurfaceControl$DesiredDisplayModeSpecs");
            sc.getMethod("getDesiredDisplayModeSpecs", android.os.IBinder.class);
            sc.getMethod("setDesiredDisplayModeSpecs", android.os.IBinder.class, specs);
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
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
