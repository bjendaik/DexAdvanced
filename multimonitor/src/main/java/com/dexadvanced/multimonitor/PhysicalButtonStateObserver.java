package com.dexadvanced.multimonitor;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * DEV8 read-only physical mouse button state observer.
 *
 * <p>Strictly excludes the DEV2 virtual mouse ({@code DexAdvanced Drag Reset}) and never alters
 * hardware state or simulates button events. Under non-root Shizuku UID 2000 on Android 17,
 * {@code /dev/input/event*} is commonly SELinux/permission-restricted; when unavailable, state
 * is reported honestly as {@link ButtonState#UNKNOWN} (never inferred from {@code ACTION_CANCEL}
 * or {@code PointerChoreographer} drag END).
 */
final class PhysicalButtonStateObserver {
    private static final String VIRTUAL_RESET_DEVICE_NAME = "DexAdvanced Drag Reset";

    enum ButtonState {
        PRESSED,
        RELEASED,
        UNKNOWN,
        DEVICE_DISCONNECTED
    }

    enum Availability {
        UNKNOWN,
        AVAILABLE,
        PERMISSION_DENIED,
        UNAVAILABLE
    }

    record Snapshot(
            Availability availability,
            ButtonState buttonState,
            String physicalDeviceSummary,
            long lastEventMs,
            boolean continuouslyObserved,
            String detail
    ) {}

    private volatile Availability availability = Availability.UNKNOWN;
    private volatile ButtonState buttonState = ButtonState.UNKNOWN;
    private volatile String physicalDeviceSummary = "UNKNOWN";
    private volatile long lastEventMs = -1L;
    private volatile boolean continuouslyObserved;
    private volatile String detail = "not_probed";

    /** Read-only probe distinguishing real physical mouse devices from the DEV2 virtual mouse. */
    Snapshot probe() {
        File inputDir = new File("/dev/input");
        if (!inputDir.exists()) {
            availability = Availability.UNAVAILABLE;
            buttonState = ButtonState.UNKNOWN;
            detail = "/dev/input missing";
            return snapshot();
        }
        String[] entries;
        try {
            entries = inputDir.list();
        } catch (SecurityException ex) {
            availability = Availability.PERMISSION_DENIED;
            buttonState = ButtonState.UNKNOWN;
            detail = "list_denied:" + ex.getClass().getSimpleName();
            return snapshot();
        }
        if (entries == null || entries.length == 0) {
            availability = Availability.PERMISSION_DENIED;
            buttonState = ButtonState.UNKNOWN;
            detail = "dev_input_unreadable_under_uid2000";
            return snapshot();
        }
        List<String> readable = new ArrayList<>();
        for (String e : entries) {
            if (!e.startsWith("event")) continue;
            File f = new File(inputDir, e);
            if (f.canRead()) readable.add(e);
        }
        if (readable.isEmpty()) {
            availability = Availability.PERMISSION_DENIED;
            buttonState = ButtonState.UNKNOWN;
            detail = "no_readable_event_nodes(" + entries.length + "_entries)";
            return snapshot();
        }
        // Probe metadata via read-only `getevent -lp` excluding the DEV2 virtual mouse.
        String physicalFound = probeGetEventDevices();
        if (physicalFound.isEmpty()) {
            availability = Availability.UNAVAILABLE;
            buttonState = ButtonState.UNKNOWN;
            detail = "no_external_mouse_identified";
        } else if (physicalFound.startsWith("DENIED:")) {
            availability = Availability.PERMISSION_DENIED;
            buttonState = ButtonState.UNKNOWN;
            detail = physicalFound;
        } else {
            availability = Availability.AVAILABLE;
            physicalDeviceSummary = physicalFound;
            // Observation requires an active stream; probe alone leaves buttonState=UNKNOWN!
            buttonState = ButtonState.UNKNOWN;
            detail = "metadata_readable; live stream not started";
        }
        return snapshot();
    }

    private static String probeGetEventDevices() {
        java.lang.Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/timeout", "-k", "1", "2", "/system/bin/getevent", "-lp")
                    .redirectErrorStream(true).start();
            String currentDev = "";
            String currentName = "";
            boolean hasBtnLeft = false;
            List<String> mice = new ArrayList<>();
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String t = line.trim();
                    if (t.toLowerCase(Locale.ROOT).contains("permission denied")) {
                        return "DENIED:" + t;
                    }
                    if (t.startsWith("add device")) {
                        if (hasBtnLeft && !currentName.isEmpty() && !currentName.contains(VIRTUAL_RESET_DEVICE_NAME)) {
                            mice.add(currentDev + ":" + currentName);
                        }
                        currentDev = t;
                        currentName = "";
                        hasBtnLeft = false;
                    } else if (t.startsWith("name:")) {
                        currentName = t.substring(5).trim().replace("\"", "");
                    } else if (t.contains("BTN_LEFT")) {
                        hasBtnLeft = true;
                    }
                }
            }
            if (hasBtnLeft && !currentName.isEmpty() && !currentName.contains(VIRTUAL_RESET_DEVICE_NAME)) {
                mice.add(currentDev + ":" + currentName);
            }
            p.waitFor();
            return mice.isEmpty() ? "" : String.join(" ; ", mice);
        } catch (Throwable ex) {
            return "DENIED:" + ex.getClass().getSimpleName();
        } finally {
            if (p != null) {
                p.destroy();
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    Snapshot snapshot() {
        return new Snapshot(availability, buttonState, physicalDeviceSummary, lastEventMs, continuouslyObserved, detail);
    }

    String formatSummary() {
        return "avail=" + availability.name()
                + " btnLeft=" + buttonState.name()
                + " continuous=" + continuouslyObserved
                + " dev=" + physicalDeviceSummary
                + " (" + detail + ")";
    }
}
