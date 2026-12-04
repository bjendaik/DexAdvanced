package com.nhb.sda;

import android.content.Context;
import android.provider.Settings;
import android.database.ContentObserver;
import android.os.Handler;
import java.util.function.Consumer;

final class PhoneRefreshController implements AutoCloseable {
    private static final String SAMSUNG_MODE = "refresh_rate_mode";
    private final Context context;
    private final ContentObserver observer;

    PhoneRefreshController(Context context, Handler handler, Consumer<String> onChanged) {
        this.context = context;
        observer = new ContentObserver(handler) {
            @Override public void onChange(boolean selfChange) { onChanged.accept(configured(context)); }
        };
        context.getContentResolver().registerContentObserver(Settings.System.getUriFor(SAMSUNG_MODE),
                false, observer);
    }

    static String configured(Context context) {
        try {
            String value = Settings.System.getString(context.getContentResolver(), SAMSUNG_MODE);
            return value == null ? "Firmware không công khai chế độ" : label(value);
        } catch (RuntimeException ignored) {
            return "Không đọc được chế độ Samsung";
        }
    }

    private static String label(String value) {
        return switch (value) {
            case "0" -> "Standard";
            case "1" -> "High";
            case "2" -> "Adaptive";
            default -> "Chế độ Samsung " + value;
        };
    }

    static String readWithShell() {
        try {
            Process command = new ProcessBuilder("/system/bin/cmd", "settings", "get", "--user", "current", "system",
                    SAMSUNG_MODE).redirectErrorStream(true).start();
            try {
                if (!command.waitFor(1, java.util.concurrent.TimeUnit.SECONDS) || command.exitValue() != 0) return "";
                byte[] buffer = new byte[32];
                int count = command.getInputStream().read(buffer);
                if (count <= 0 || count == buffer.length) return "";
                String value = new String(buffer, 0, count, java.nio.charset.StandardCharsets.US_ASCII).trim();
                return value.matches("[0-9]{1,3}") ? label(value) + " (Settings qua ADB shell)" : "";
            } finally {
                command.destroy();
            }
        } catch (java.io.IOException ignored) {
            return "";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    @Override public void close() { context.getContentResolver().unregisterContentObserver(observer); }
}
