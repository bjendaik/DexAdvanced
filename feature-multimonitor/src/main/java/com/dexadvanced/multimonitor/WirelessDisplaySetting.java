package com.dexadvanced.multimonitor;

import android.system.Os;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class WirelessDisplaySetting {
    private static final String KEY = "wifi_display_on";
    private final AtomicFile journal;

    WirelessDisplaySetting(String packageName) throws Exception {
        journal = new AtomicFile(new File(storageDirectory(packageName), "wireless-display"));
    }

    static File storageDirectory(String packageName) throws Exception {
        File directory = new File("/data/local/tmp", packageName + "-multimonitor-recovery");
        if ((!directory.isDirectory() && !directory.mkdir()) || !directory.getCanonicalFile().equals(directory)) {
            throw new IOException("Wireless Display recovery directory unavailable");
        }
        Os.chmod(directory.getPath(), 0700);
        return directory;
    }

    boolean hasBackup() {
        return journal.getBaseFile().isFile();
    }

    String readValue() throws Exception {
        return settings("get", null);
    }

    void enable() throws Exception {
        String before = readValue();
        if ("1".equals(before)) return;
        if (!"0".equals(before) && !"null".equals(before)) {
            throw new IllegalStateException("Wireless Display is off in the framework but " + KEY + "=" + before);
        }
        FileOutputStream file = journal.startWrite();
        try {
            file.write(before.getBytes(StandardCharsets.UTF_8));
            journal.finishWrite(file);
        } catch (IOException error) {
            journal.failWrite(file);
            throw error;
        }
        settings("put", "1");
        if (!"1".equals(readValue())) throw new IOException("Wireless Display setting did not change");
    }

    void restore() throws Exception {
        String before = new String(journal.readFully(), StandardCharsets.UTF_8);
        if (!"0".equals(before) && !"null".equals(before)) throw new IOException("Invalid recovery value");
        if ("1".equals(readValue())) {
            if ("null".equals(before)) settings("delete", null);
            else settings("put", before);
            if (!before.equals(readValue())) throw new IOException("Wireless Display setting was not restored");
        }
        journal.delete();
    }

    private static String settings(String operation, String value) throws Exception {
        var command = new java.util.ArrayList<>(java.util.List.of("/system/bin/timeout", "3",
                "/system/bin/settings", operation, "global", KEY));
        if (value != null) command.add(value);
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (var input = process.getInputStream()) {
            var outputBytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int count;
            while ((count = input.read(buffer)) != -1) {
                outputBytes.write(buffer, 0, Math.min(count, 1024 - outputBytes.size()));
            }
            String output = new String(outputBytes.toByteArray(), StandardCharsets.UTF_8).trim();
            if (process.waitFor() != 0 || output.startsWith("Error") || output.contains("SecurityException")) {
                throw new IOException("settings " + operation + ": " + output);
            }
            return output;
        } finally {
            process.destroy();
        }
    }
}
