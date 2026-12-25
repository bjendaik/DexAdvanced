package com.dexadvanced.multimonitor;

import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PointerLayoutStore {
    private static final int LIMIT = 24;
    private final AtomicFile file;
    private final AtomicFile recovery;
    private final AtomicFile paused;
    private List<Map<String, Position>> layouts;

    record Position(float x, float y) {}

    PointerLayoutStore(String packageName) throws Exception {
        var directory = WirelessDisplaySetting.storageDirectory(packageName);
        file = new AtomicFile(new File(directory, "pointer-layouts.json"));
        recovery = new AtomicFile(new File(directory, "pointer-recovery.json"));
        paused = new AtomicFile(new File(directory, "pointer-restore-paused"));
    }

    boolean isRestorePaused() { return paused.getBaseFile().isFile(); }
    void pauseRestore() throws IOException { write(paused, "paused"); }
    void resumeRestore() { paused.delete(); }

    PointerLayout.Ownership ownership() throws Exception {
        if (!atomicFilePresent(recovery.getBaseFile())) return null;
        var data = new JSONObject(new String(recovery.readFully(), StandardCharsets.UTF_8));
        var original = new LinkedHashMap<String, Position>();
        var saved = data.getJSONObject("original");
        for (var keys = saved.keys(); keys.hasNext();) {
            String key = keys.next();
            var value = saved.getJSONArray(key);
            float x = (float) value.getDouble(0);
            float y = (float) value.getDouble(1);
            if (key.isEmpty() || !Float.isFinite(x) || !Float.isFinite(y)) {
                throw new IOException("Malformed pointer recovery entry");
            }
            original.put(key, new Position(x, y));
        }
        if (original.size() < 2) throw new IOException("Pointer recovery journal has fewer than two displays");
        return new PointerLayout.Ownership(data.getString("revision"), original,
                !data.isNull("priorRevision") ? data.getString("priorRevision") : null);
    }

    void saveOwnership(PointerLayout.Ownership ownership) throws Exception {
        if (ownership == null) {
            recovery.delete();
            if (atomicFilePresent(recovery.getBaseFile())) throw new IOException("Could not retire the pointer recovery journal");
            return;
        }
        var original = new JSONObject();
        for (var entry : ownership.original().entrySet()) {
            original.put(entry.getKey(), new JSONArray().put(entry.getValue().x()).put(entry.getValue().y()));
        }
        write(recovery, new JSONObject().put("revision", ownership.revision())
                .put("priorRevision", ownership.priorRevision()).put("original", original).toString());
    }

    static boolean atomicFilePresent(File base) throws IOException {
        for (String suffix : List.of("", ".bak", ".new")) {
            try {
                Files.readAttributes(new File(base.getPath() + suffix).toPath(), BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                return true;
            } catch (NoSuchFileException absent) {
                // Only an explicit absence counts as cleared.
            }
        }
        return false;
    }

    Map<String, Position> find(Set<String> displays) throws Exception {
        for (var layout : read()) {
            if (layout.keySet().equals(displays)) return layout;
        }
        return Map.of();
    }

    Map<String, Position> findContaining(Set<String> displays) throws Exception {
        var exact = find(displays);
        if (!exact.isEmpty()) return exact;
        for (var layout : read()) {
            if (layout.keySet().containsAll(displays)) return layout;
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
        write(file, data.toString());
        layouts = next;
    }

    private static void write(AtomicFile file, String data) throws IOException {
        var output = file.startWrite();
        try {
            output.write(data.getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (IOException error) {
            file.failWrite(output);
            throw error;
        }
        if (!data.equals(new String(file.readFully(), StandardCharsets.UTF_8))) {
            throw new IOException("Could not verify the pointer file write");
        }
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
                    float x = (float) value.getDouble(0);
                    float y = (float) value.getDouble(1);
                    if (!key.isEmpty() && Float.isFinite(x) && Float.isFinite(y)) {
                        positions.put(key, new Position(x, y));
                    }
                }
                if (positions.size() >= 2) result.add(positions);
            }
        }
        layouts = result;
        return layouts;
    }
}
