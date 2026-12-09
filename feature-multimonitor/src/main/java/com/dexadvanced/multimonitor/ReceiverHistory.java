package com.dexadvanced.multimonitor;

import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

final class ReceiverHistory {
    private static final int MAX_ENTRIES = 32;
    private static final Pattern WEB_RECEIVER = Pattern.compile("DeX Web [0-9a-f]{10}", Pattern.CASE_INSENSITIVE);

    private final AtomicFile file;
    private Map<String, MiracastPlatform.Receiver> entries;

    ReceiverHistory(String packageName) throws Exception {
        file = new AtomicFile(new File(WirelessDisplaySetting.storageDirectory(packageName), "known-receivers.json"));
    }

    Map<String, MiracastPlatform.Receiver> read(MiracastPlatform.Status status) throws Exception {
        if (entries != null) return entries;
        var loaded = new LinkedHashMap<String, MiracastPlatform.Receiver>();
        if (file.getBaseFile().isFile() || new File(file.getBaseFile().getPath() + ".bak").isFile()) {
            JSONArray data = new JSONArray(new String(file.readFully(), StandardCharsets.UTF_8));
            for (int i = 0; i < data.length() && loaded.size() < MAX_ENTRIES; i++) {
                JSONObject row = data.getJSONObject(i);
                String address = MiracastPlatform.receiverKey(row.getString("address"));
                if (!address.isEmpty()) loaded.putIfAbsent(address,
                        new MiracastPlatform.Receiver(address, row.getString("name"), false, false));
            }
            entries = loaded;
        } else {
            for (var receiver : status.receivers()) {
                if (isPreviouslyConnected(receiver)) loaded.putIfAbsent(receiver.key(), receiver);
                if (loaded.size() == MAX_ENTRIES) break;
            }
            // Some firmware exposes the remembered list only once Wireless Display is enabled.
            if (!loaded.isEmpty() || status.feature() == MiracastPlatform.WFD_ON) save(loaded);
        }
        return loaded;
    }

    Map<String, MiracastPlatform.Receiver> cached() {
        return entries == null ? Map.of() : entries;
    }

    static boolean isPreviouslyConnected(MiracastPlatform.Receiver receiver) {
        String address = receiver.key();
        String name = receiver.name();
        return receiver.remembered() && !address.isEmpty()
                && (name == null || !WEB_RECEIVER.matcher(name).matches())
                && !("00:11:22:33:44:55".equals(address) && "DeXter".equalsIgnoreCase(name));
    }

    void remember(MiracastPlatform.Receiver receiver, MiracastPlatform.Status status) throws Exception {
        var next = new LinkedHashMap<String, MiracastPlatform.Receiver>();
        next.put(receiver.key(), receiver);
        for (var entry : read(status).entrySet()) {
            if (next.size() == MAX_ENTRIES) break;
            next.putIfAbsent(entry.getKey(), entry.getValue());
        }
        save(next);
    }

    void remove(String address, MiracastPlatform.Status status) throws Exception {
        var next = new LinkedHashMap<>(read(status));
        if (next.remove(address) != null) save(next);
    }

    private void save(Map<String, MiracastPlatform.Receiver> next) throws Exception {
        var data = new JSONArray();
        for (var entry : next.entrySet()) data.put(new JSONObject()
                .put("address", entry.getKey())
                .put("name", entry.getValue().name() == null ? "" : entry.getValue().name()));
        FileOutputStream output = file.startWrite();
        try {
            output.write(data.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (IOException error) {
            file.failWrite(output);
            throw error;
        }
        entries = next;
    }
}
