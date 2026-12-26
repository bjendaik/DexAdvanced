package com.dexadvanced.multimonitor;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV9 read-only physical mouse discovery & button-state observer.
 *
 * <p>Fixes the DEV8 composite-HID blind spot where multifunction devices like
 * {@code SIGMACHIP USB Keyboard Mouse} ({@code Sources: KEYBOARD | DPAD | MOUSE | JOYSTICK},
 * EventHub {@code Classes: CURSOR | EXTERNAL}) were missed. Strictly excludes the DEV2 virtual
 * mouse ({@code DexAdvanced Drag Reset}, port {@code dexadvanced-window-drag-reset}, 6353:57005).
 * Never alters hardware state, never reads unrelated keyboard events, and never infers
 * {@code RELEASED} from {@code ACTION_CANCEL} or {@code PointerChoreographer} drag END.
 */
final class PhysicalButtonStateObserver {
    private static final String VIRTUAL_RESET_DEVICE_NAME = "DexAdvanced Drag Reset";
    private static final String VIRTUAL_RESET_PORT = "dexadvanced-window-drag-reset";

    private static final Pattern READER_DEVICE_HEADER = Pattern.compile("^\\s*Device\\s+(-?\\d+):\\s*(.+)$");
    private static final Pattern EVENT_HUB_ID_PATTERN = Pattern.compile("^\\s*(\\d+):\\s*(.+)$");
    private static final Pattern SOURCES_LINE = Pattern.compile("Sources:\\s*(.+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLASSES_LINE = Pattern.compile("Classes:\\s*(.+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern VIRTUAL_FLAG = Pattern.compile("IsVirtualDevice:\\s*(true|false)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOCATION_LINE = Pattern.compile("Location:\\s*(.+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DESCRIPTOR_LINE = Pattern.compile("Descriptor:\\s*([0-9a-fA-F]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH_LINE = Pattern.compile("Path:\\s*(/dev/input/event\\d+)", Pattern.CASE_INSENSITIVE);

    enum ButtonState {
        PRESSED,
        RELEASED,
        UNKNOWN,
        DEVICE_DISCONNECTED
    }

    enum Availability {
        UNKNOWN,
        AVAILABLE,
        DEVICE_FOUND_EVENTS_DENIED,
        PERMISSION_DENIED,
        UNAVAILABLE
    }

    record DiscoveredMouse(
            int inputReaderId,
            int eventHubId,
            String name,
            String sources,
            String classes,
            String path,
            String descriptor,
            String location,
            boolean virtualFlag
    ) {
        String summary() {
            return name + " (reader=" + inputReaderId
                    + (eventHubId >= 0 ? ", hub=" + eventHubId : "")
                    + ", sources=" + sources
                    + (classes.isEmpty() ? "" : ", classes=" + classes)
                    + (path.isEmpty() ? "" : ", path=" + path) + ")";
        }
    }

    record Snapshot(
            Availability availability,
            ButtonState buttonState,
            List<DiscoveredMouse> physicalMice,
            String physicalDeviceSummary,
            long lastEventMs,
            boolean continuouslyObserved,
            String detail
    ) {}

    private volatile Availability availability = Availability.UNKNOWN;
    private volatile ButtonState buttonState = ButtonState.UNKNOWN;
    private volatile List<DiscoveredMouse> discovered = List.of();
    private volatile String physicalDeviceSummary = "UNKNOWN";
    private volatile long lastEventMs = -1L;
    private volatile boolean continuouslyObserved;
    private volatile String detail = "not_probed";

    /**
     * Parses composite HID mice, USB mice, wireless receivers, Bluetooth mice, and touchpads
     * from {@code dumpsys input}. Never requires {@code MOUSE} to be the sole input source!
     */
    static List<DiscoveredMouse> parseDumpsysInputDevices(String dumpsysInput) {
        if (dumpsysInput == null || dumpsysInput.isBlank()) return List.of();
        List<DiscoveredMouse> results = new ArrayList<>();
        // First collect EventHub device paths/classes by name so we can correlate with InputReader IDs.
        List<DiscoveredMouse> hubDevices = new ArrayList<>();
        boolean inEventHub = false;
        boolean inInputReader = false;

        int curId = -1;
        String curName = "";
        String curSources = "";
        String curClasses = "";
        String curPath = "";
        String curDesc = "";
        String curLoc = "";
        boolean curVirtual = false;

        for (String raw : dumpsysInput.split("\n")) {
            String trimmed = raw.trim();
            if (trimmed.startsWith("Event Hub State:")) {
                flushMouse(inEventHub ? hubDevices : results, curId, -1, curName, curSources, curClasses, curPath, curDesc, curLoc, curVirtual, inEventHub);
                curId = -1; curName = ""; curSources = ""; curClasses = ""; curPath = ""; curDesc = ""; curLoc = ""; curVirtual = false;
                inEventHub = true; inInputReader = false;
                continue;
            }
            if (trimmed.startsWith("Input Reader State:")) {
                flushMouse(inEventHub ? hubDevices : results, curId, -1, curName, curSources, curClasses, curPath, curDesc, curLoc, curVirtual, inEventHub);
                curId = -1; curName = ""; curSources = ""; curClasses = ""; curPath = ""; curDesc = ""; curLoc = ""; curVirtual = false;
                inEventHub = false; inInputReader = true;
                continue;
            }
            if (inInputReader) {
                Matcher rm = READER_DEVICE_HEADER.matcher(raw);
                if (rm.find()) {
                    flushMouse(results, curId, -1, curName, curSources, curClasses, curPath, curDesc, curLoc, curVirtual, false);
                    curId = safeParseInt(rm.group(1), -1);
                    curName = rm.group(2).trim();
                    curSources = ""; curClasses = ""; curPath = ""; curDesc = ""; curLoc = ""; curVirtual = false;
                    continue;
                }
            } else if (inEventHub) {
                Matcher hm = EVENT_HUB_ID_PATTERN.matcher(raw);
                if (hm.find() && !trimmed.startsWith("Generation:") && !trimmed.startsWith("BuiltInKeyboardId:")) {
                    String maybeName = hm.group(2).trim();
                    if (!maybeName.startsWith("0x") && maybeName.length() > 1) {
                        flushMouse(hubDevices, curId, curId, curName, curSources, curClasses, curPath, curDesc, curLoc, curVirtual, true);
                        curId = safeParseInt(hm.group(1), -1);
                        curName = maybeName;
                        curSources = ""; curClasses = ""; curPath = ""; curDesc = ""; curLoc = ""; curVirtual = false;
                        continue;
                    }
                }
            }
            if (curId < 0) continue;
            Matcher sm = SOURCES_LINE.matcher(trimmed);
            if (sm.find()) { curSources = sm.group(1).trim(); continue; }
            Matcher cm = CLASSES_LINE.matcher(trimmed);
            if (cm.find()) { curClasses = cm.group(1).trim(); continue; }
            Matcher vf = VIRTUAL_FLAG.matcher(trimmed);
            if (vf.find()) { curVirtual = Boolean.parseBoolean(vf.group(1)); continue; }
            Matcher lm = LOCATION_LINE.matcher(trimmed);
            if (lm.find()) { curLoc = lm.group(1).trim(); continue; }
            Matcher dm = DESCRIPTOR_LINE.matcher(trimmed);
            if (dm.find()) { curDesc = dm.group(1).trim(); continue; }
            Matcher pm = PATH_LINE.matcher(trimmed);
            if (pm.find()) { curPath = pm.group(1).trim(); }
        }
        flushMouse(inEventHub ? hubDevices : results, curId, -1, curName, curSources, curClasses, curPath, curDesc, curLoc, curVirtual, inEventHub);

        if (results.isEmpty() && !hubDevices.isEmpty()) {
            return hubDevices;
        }
        // Enrich InputReader entries with matching EventHub id/classes/path.
        List<DiscoveredMouse> merged = new ArrayList<>();
        for (DiscoveredMouse r : results) {
            int hubId = -1;
            String classes = r.classes();
            String path = r.path();
            for (DiscoveredMouse h : hubDevices) {
                if (h.name().equalsIgnoreCase(r.name())) {
                    hubId = h.inputReaderId();
                    if (classes.isEmpty()) classes = h.classes();
                    if (path.isEmpty()) path = h.path();
                    break;
                }
            }
            merged.add(new DiscoveredMouse(
                    r.inputReaderId(), hubId, r.name(), r.sources(), classes, path,
                    r.descriptor(), r.location(), r.virtualFlag()));
        }
        return merged;
    }

    private static void flushMouse(
            List<DiscoveredMouse> out, int id, int hubId, String name,
            String sources, String classes, String path, String desc, String loc,
            boolean virtualFlag, boolean isEventHub
    ) {
        if (id < 0 || name.isEmpty()) return;
        String lowerName = name.toLowerCase(Locale.ROOT);
        String lowerLoc = loc.toLowerCase(Locale.ROOT);
        // Strictly exclude the DEV2 uinput virtual reset mouse!
        if (lowerName.contains(VIRTUAL_RESET_DEVICE_NAME.toLowerCase(Locale.ROOT))
                || lowerLoc.contains(VIRTUAL_RESET_PORT)) {
            return;
        }
        if (virtualFlag) return;
        String upperSrc = sources.toUpperCase(Locale.ROOT);
        String upperCls = classes.toUpperCase(Locale.ROOT);
        // Composite HID devices (e.g. KEYBOARD | DPAD | MOUSE | JOYSTICK) MUST be recognized!
        boolean hasMouseSource = upperSrc.contains("MOUSE") || upperSrc.contains("TOUCHPAD");
        boolean hasCursorClass = upperCls.contains("CURSOR") && !upperCls.contains("VIRTUAL");
        if (isEventHub ? !hasCursorClass : !(hasMouseSource || hasCursorClass)) {
            return;
        }
        out.add(new DiscoveredMouse(id, hubId, name, sources, classes, path, desc, loc, false));
    }

    /** Read-only probe combining {@code dumpsys input} discovery and {@code /dev/input} read check. */
    Snapshot probe() {
        String dump = runDumpsysInput();
        List<DiscoveredMouse> mice = parseDumpsysInputDevices(dump);
        discovered = mice;
        if (mice.isEmpty()) {
            availability = Availability.UNAVAILABLE;
            physicalDeviceSummary = "NONE";
            buttonState = ButtonState.UNKNOWN;
            detail = "no_physical_mouse_in_dumpsys_input";
            return snapshot();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < mice.size(); i++) {
            if (i > 0) sb.append(" ; ");
            sb.append(mice.get(i).summary());
        }
        physicalDeviceSummary = sb.toString();

        // Check whether live BTN_LEFT event reading is actually permitted under UID 2000.
        boolean anyReadable = false;
        for (DiscoveredMouse m : mice) {
            if (!m.path().isEmpty() && new File(m.path()).canRead()) {
                anyReadable = true;
                break;
            }
        }
        if (anyReadable) {
            availability = Availability.AVAILABLE;
            buttonState = ButtonState.UNKNOWN; // Live stream not active yet
            detail = "physical_mouse_found_and_event_node_readable";
        } else {
            availability = Availability.DEVICE_FOUND_EVENTS_DENIED;
            buttonState = ButtonState.UNKNOWN; // Never infer PRESSED/RELEASED when events are denied!
            detail = "physical_mouse_identified; /dev/input/event* denied under UID 2000";
        }
        return snapshot();
    }

    private static String runDumpsysInput() {
        java.lang.Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/timeout", "-k", "1", "3", "/system/bin/dumpsys", "input")
                    .redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (out.length() > 350_000) break;
                    out.append(line).append('\n');
                }
            }
            p.waitFor();
            return out.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (p != null) {
                p.destroy();
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    int primaryPhysicalDeviceId() {
        List<DiscoveredMouse> mice = discovered;
        if (mice == null || mice.isEmpty()) return -1;
        return mice.get(0).inputReaderId();
    }

    String formatPrimaryDeviceId() {
        int id = primaryPhysicalDeviceId();
        return id >= 0 ? Integer.toString(id) : "UNKNOWN";
    }

    Snapshot snapshot() {
        return new Snapshot(availability, buttonState, discovered, physicalDeviceSummary,
                lastEventMs, continuouslyObserved, detail);
    }

    String formatSummary() {
        return "avail=" + availability.name()
                + " btnLeft=" + buttonState.name()
                + " continuous=" + continuouslyObserved
                + " devices=" + discovered.size()
                + " dev=" + physicalDeviceSummary
                + " (" + detail + ")";
    }

    private static int safeParseInt(String s, int fallback) {
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return fallback; }
    }
}
