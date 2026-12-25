package com.dexadvanced.multimonitor;

import android.content.Context;
import android.provider.Settings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Reads and writes the system Settings.Secure flag controlling pointer flow to display 0. */
final class FlowPointerSetting {
    static final String KEY = "include_default_display_in_topology";

    private FlowPointerSetting() {}

    static int parseValue(String raw) {
        if (raw == null) return 0;
        String trimmed = raw.trim();
        if ("1".equals(trimmed)) return 1;
        if ("0".equals(trimmed) || trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) return 0;
        return -1;
    }

    static int read(Context context) throws Exception {
        if (context != null) {
            try {
                String value = Settings.Secure.getString(context.getContentResolver(), KEY);
                int parsed = parseValue(value);
                if (parsed >= 0) return parsed;
            } catch (RuntimeException ignored) {
                // Fall back to /system/bin/settings under Shizuku shell UID 2000.
            }
        }
        String raw = command("get", null);
        int parsed = parseValue(raw);
        if (parsed < 0) throw new IOException("Unexpected " + KEY + " value: " + raw);
        return parsed;
    }

    static int write(Context context, boolean enabled) throws Exception {
        int target = enabled ? 1 : 0;
        boolean wrote = false;
        if (context != null) {
            try {
                wrote = Settings.Secure.putInt(context.getContentResolver(), KEY, target);
            } catch (RuntimeException ignored) {
                wrote = false;
            }
        }
        if (!wrote) {
            command("put", Integer.toString(target));
        }
        int actual = read(context);
        if (actual != target) {
            throw new IOException(KEY + " did not update to " + target + " (actual=" + actual + ")");
        }
        return actual;
    }

    private static String command(String operation, String value) throws Exception {
        var cmd = new java.util.ArrayList<>(List.of(
                "/system/bin/timeout", "3", "/system/bin/settings", operation, "secure", KEY));
        if (value != null) cmd.add(value);
        var process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try (var input = process.getInputStream()) {
            var out = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int count;
            while ((count = input.read(buf)) != -1) {
                out.write(buf, 0, Math.min(count, 1024 - out.size()));
            }
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            if (process.waitFor() != 0 || text.startsWith("Error") || text.contains("SecurityException")) {
                throw new IOException("settings " + operation + " secure " + KEY + ": " + text);
            }
            return text;
        } finally {
            process.destroy();
        }
    }
}
