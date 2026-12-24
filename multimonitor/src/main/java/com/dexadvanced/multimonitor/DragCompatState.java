package com.dexadvanced.multimonitor;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The exact system-server compat dump format used by Samsung's Android 17 build. */
final class DragCompatState {
    static final String CHANGE = "460405642";
    static final String NAME = "ENABLE_FLUID_RESIZING";
    private static final Pattern PKG = Pattern.compile("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+");
    private static final Pattern RAW = Pattern.compile("([A-Za-z0-9_.]+)=(true|false|\\[-?\\d+,-?\\d+,(?:true|false)\\])");
    private static final Pattern EVALUATED = Pattern.compile("([A-Za-z0-9_.]+)=(true|false)");
    final Map<String, String> raw;
    final Map<String, String> evaluated;

    private DragCompatState(Map<String, String> raw, Map<String, String> evaluated) {
        this.raw = raw;
        this.evaluated = evaluated;
    }

    static boolean validPackage(String value) { return value != null && PKG.matcher(value).matches(); }

    static boolean eligible(String value) {
        return validPackage(value) && !Set.of("com.android.systemui", "com.sec.android.app.launcher",
                "com.android.launcher3", "com.dexadvanced.app", "com.dexadvanced.app.lab").contains(value);
    }

    static DragCompatState parse(String output) {
        String prefix = "ChangeId(" + CHANGE + ";";
        String found = null;
        for (String line : output.split("\\R")) {
            if (!line.trim().startsWith(prefix)) continue;
            if (found != null) throw new IllegalArgumentException("Duplicate fluid resizing compat change");
            found = line.trim();
        }
        if (found == null || !found.contains("; name=" + NAME + ";") ||
                !found.contains("; disabled") || !found.contains("; overridable") || !found.endsWith(")")) {
            throw new IllegalArgumentException("Unsupported ENABLE_FLUID_RESIZING compat change");
        }
        var raw = readMap(found, "rawOverrides", RAW);
        var evaluated = readMap(found, "packageOverrides", EVALUATED);
        // A parsed evaluated override must have a raw owner. Fail closed on unexpected formats.
        if (!raw.keySet().containsAll(evaluated.keySet())) throw new IllegalArgumentException("Unrecognized compat override dump");
        return new DragCompatState(raw, evaluated);
    }

    private static Map<String, String> readMap(String line, String key, Pattern entry) {
        var result = new LinkedHashMap<String, String>();
        String marker = "; " + key + "=";
        int offset = line.indexOf(marker);
        if (offset < 0) return result;
        int start = offset + marker.length();
        int end = line.indexOf('}', start);
        if (end < 0 || line.charAt(start) != '{') throw new IllegalArgumentException("Invalid " + key);
        String body = line.substring(start + 1, end).trim();
        if (body.isEmpty()) return result;
        var match = entry.matcher(body);
        int consumed = 0;
        while (match.find()) {
            String separator = body.substring(consumed, match.start()).trim();
            if ((!result.isEmpty() && !separator.equals(",")) || (result.isEmpty() && !separator.isEmpty()) ||
                    !validPackage(match.group(1)) || result.put(match.group(1), match.group(2)) != null) {
                throw new IllegalArgumentException("Invalid " + key + " entry");
            }
            consumed = match.end();
        }
        if (consumed != body.length()) throw new IllegalArgumentException("Incomplete " + key);
        return result;
    }

    boolean hasOverride(String pkg) { return raw.containsKey(pkg) || evaluated.containsKey(pkg); }
    boolean enabled(String pkg) { return "true".equals(evaluated.get(pkg)); }
    boolean isOwnedValue(String pkg) { return "true".equals(raw.get(pkg)); }

    static Set<String> packages(String thirdParty, String launchers, String installed) {
        var all = new LinkedHashSet<String>();
        var installedSet = new LinkedHashSet<String>();
        for (String row : installed.split("\\R")) {
            if (row.startsWith("package:") && validPackage(row.substring(8).trim())) installedSet.add(row.substring(8).trim());
        }
        for (String row : thirdParty.split("\\R")) {
            if (row.startsWith("package:")) all.add(row.substring(8).trim());
        }
        for (String row : launchers.split("\\R")) {
            row = row.trim();
            int slash = row.indexOf('/');
            if (slash > 0) all.add(row.substring(0, slash));
        }
        all.add("com.android.settings");
        all.add("moe.shizuku.privileged.api");
        all.removeIf(pkg -> !eligible(pkg) || !installedSet.contains(pkg));
        return all;
    }
}
