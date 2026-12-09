package com.dexadvanced.multimonitor;

import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PointerLayoutStore {
    private static final int LIMIT = 24;
    private final AtomicFile file;
    private List<Map<String, Position>> layouts;

    record Position(float x, float y) {}

    PointerLayoutStore(String packageName) throws Exception {
        file = new AtomicFile(new File(WirelessDisplaySetting.storageDirectory(packageName), "pointer-layouts.json"));
    }

    Map<String, Position> find(Set<String> displays) throws Exception {
        for (var layout : read()) {
            if (layout.keySet().equals(displays)) return layout;
        }
        return Map.of();
    }

    void remember(Map<String, Position> positions) throws Exception {
        var next = new ArrayList<Map<String, Position>>();
        next.add(positions);
        for (var saved : read()) {
            if (next.size() == LIMIT) break;
            if (!saved.keySet().equals(positions.keySet())) next.add(saved);
        }
        var data = new JSONArray();
        for (var saved : next) {
            var layout = new JSONObject();
            for (var entry : saved.entrySet()) {
                layout.put(entry.getKey(), new JSONArray().put(entry.getValue().x()).put(entry.getValue().y()));
            }
            data.put(layout);
        }
        var output = file.startWrite();
        try {
            output.write(data.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (IOException error) {
            file.failWrite(output);
            throw error;
        }
        layouts = next;
    }

    private List<Map<String, Position>> read() throws Exception {
        if (layouts != null) return layouts;
        var result = new ArrayList<Map<String, Position>>();
        if (file.getBaseFile().isFile() || new File(file.getBaseFile().getPath() + ".bak").isFile()) {
            var data = new JSONArray(new String(file.readFully(), StandardCharsets.UTF_8));
            for (int i = 0; i < data.length() && i < LIMIT; i++) {
                JSONObject layout = data.getJSONObject(i);
                var positions = new LinkedHashMap<String, Position>();
                for (var keys = layout.keys(); keys.hasNext();) {
                    String key = keys.next();
                    JSONArray value = layout.getJSONArray(key);
                    positions.put(key, new Position((float) value.getDouble(0), (float) value.getDouble(1)));
                }
                if (positions.size() >= 2) result.add(positions);
            }
        }
        layouts = result;
        return layouts;
    }
}
