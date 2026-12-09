package com.dexadvanced.multimonitor;

import android.net.wifi.WifiManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class WifiRadio {
    private WifiRadio() {}

    static boolean needsEnable(int state) {
        return state == WifiManager.WIFI_STATE_DISABLED || state == WifiManager.WIFI_STATE_DISABLING
                || state == WifiManager.WIFI_STATE_ENABLING;
    }

    static void enable() throws Exception {
        var process = new ProcessBuilder("/system/bin/timeout", "3", "/system/bin/cmd", "wifi",
                "set-wifi-enabled", "enabled").redirectErrorStream(true).start();
        try (var output = process.getInputStream()) {
            var message = new ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int count;
            while ((count = output.read(buffer)) != -1) {
                message.write(buffer, 0, Math.min(count, 1024 - message.size()));
            }
            String details = new String(message.toByteArray(), StandardCharsets.UTF_8).trim();
            if (process.waitFor() != 0 || details.startsWith("Error") || details.contains("Exception")) {
                throw new IOException("Wi-Fi enable request: " + details);
            }
        } finally {
            process.destroy();
        }
    }
}
