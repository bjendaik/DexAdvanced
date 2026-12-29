package com.nhb.sda;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.view.Display;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

final class DisplayDetectionManager {
    static final String DMS = "android.hardware.display.IDisplayManager";
    static final String GLOBAL = "android.hardware.display.DisplayManagerGlobal";
    static final String INFO = "android.view.DisplayInfo";
    static final int INTERNAL = 1;
    static final int EXTERNAL = 2;
    static final int WIFI = 3;
    static final int VIRTUAL = 5;
    private final DisplayManager manager;

    DisplayDetectionManager(Context context) {
        manager = context == null ? null : context.getSystemService(DisplayManager.class);
    }

    List<Screen> list() {
        ArrayList<Screen> result = new ArrayList<>();
        if (manager == null) {
            try {
                Object global = HiddenApi.call(null, GLOBAL, "getInstance", new Class<?>[0]);
                int[] ids = (int[]) HiddenApi.call(global, GLOBAL, "getDisplayIds",
                        new Class<?>[]{boolean.class}, false);
                if (ids != null) {
                    for (int id : ids) {
                        try {
                            Display display = (Display) HiddenApi.call(global, GLOBAL, "getRealDisplay",
                                    new Class<?>[]{int.class}, id);
                            if (display != null && display.isValid()) {
                                result.add(read(display, true));
                            }
                        } catch (Exception ignored) {
                            // Isolate per-display failures so remaining displays stay visible.
                        }
                    }
                }
            } catch (Exception ignored) {
                // An empty inventory disables privileged writes.
            }
        } else {
            Display[] displays;
            try {
                displays = manager.getDisplays();
            } catch (Exception ignored) {
                return result;
            }
            if (displays != null) {
                for (Display display : displays) {
                    try {
                        if (display != null && display.isValid()) result.add(read(display, false));
                    } catch (Exception ignored) {
                        // Isolate per-display failures.
                    }
                }
            }
        }
        return result;
    }

    Screen external(int id, String identity) {
        if (identity == null || identity.isEmpty()) return null;
        List<Screen> screens = list();
        long count = screens.stream().filter(screen -> identity.equals(screen.identity)).count();
        if (count != 1) return null;
        for (Screen screen : screens) {
            if (screen.external() && screen.identityVerified && screen.id == id && identity.equals(screen.identity)) {
                return screen;
            }
        }
        return null;
    }

    static String fallbackDisplayTypeName(int id, String name, int rawType) {
        if (rawType == INTERNAL) return "INTERNAL";
        if (rawType == EXTERNAL) return "WIRED_EXTERNAL";
        if (rawType == WIFI) return "WIRELESS";
        if (rawType == VIRTUAL) return "VIRTUAL";
        if (id == Display.DEFAULT_DISPLAY) return "INTERNAL";
        if (name != null && name.toLowerCase(java.util.Locale.ROOT).contains("virtual")) return "VIRTUAL";
        return "UNKNOWN";
    }

    static boolean shouldMarkIdentityVerified(int type, String uniqueId, String pnp, String product) {
        if (uniqueId == null || uniqueId.trim().isEmpty() || uniqueId.startsWith("virtual:") || type == VIRTUAL) {
            return false;
        }
        if (type == EXTERNAL) {
            return pnp != null && !pnp.isEmpty() && product != null && !product.isEmpty();
        }
        return type == INTERNAL || type == WIFI;
    }

    private static Screen read(Display display, boolean privileged) {
        Screen screen = new Screen();
        screen.id = display.getDisplayId();
        try { screen.name = display.getName(); }
        catch (Exception e) { screen.name = "Display #" + screen.id; screen.readError = appendError(screen.readError, "name"); }
        if (screen.name == null || screen.name.isEmpty()) screen.name = "Display #" + screen.id;
        try { screen.active = display.getMode(); }
        catch (Exception ignored) { screen.readError = appendError(screen.readError, "mode"); }
        try { screen.modes = display.getSupportedModes(); }
        catch (Exception ignored) { screen.modes = new Display.Mode[0]; }
        if (screen.modes == null) screen.modes = new Display.Mode[0];
        try { screen.reported = display.getRefreshRate(); }
        catch (Exception ignored) { screen.reported = Float.NaN; }
        try { screen.displayState = display.getState(); }
        catch (Exception ignored) { screen.displayState = Display.STATE_UNKNOWN; }
        try {
            android.graphics.Point size = new android.graphics.Point();
            display.getSize(size);
            screen.width = size.x;
            screen.height = size.y;
        } catch (Exception ignored) { }
        try {
            android.hardware.display.DeviceProductInfo product = display.getDeviceProductInfo();
            if (product != null) {
                screen.pnp = safeString(product.getManufacturerPnpId());
                screen.product = safeString(product.getProductId());
                screen.model = safeString(product.getName());
                screen.connectionToSinkType = product.getConnectionToSinkType();
            }
        } catch (Exception ignored) {
            screen.readError = appendError(screen.readError, "productInfo");
        }
        if (screen.id == Display.DEFAULT_DISPLAY) screen.type = INTERNAL;
        else if (screen.name.toLowerCase(java.util.Locale.ROOT).contains("virtual")) screen.type = VIRTUAL;
        if (!privileged) {
            screen.identityVerified = false;
            screen.identityReason = "Android DisplayManager only (read-only)";
            return screen;
        }
        try {
            Object global = HiddenApi.call(null, GLOBAL, "getInstance", new Class<?>[0]);
            Object info = HiddenApi.call(global, GLOBAL, "getDisplayInfo", new Class<?>[]{int.class}, screen.id);
            if (info == null) {
                screen.identityReason = "DisplayInfo unavailable";
                return screen;
            }
            screen.overrideHz = optionalRate(info, "refreshRateOverride");
            screen.renderHz = optionalRate(info, "renderFrameRate");
            try { screen.type = (int) HiddenApi.field(info, "type"); }
            catch (Exception ignored) { screen.readError = appendError(screen.readError, "type"); }
            try { screen.width = (int) HiddenApi.field(info, "logicalWidth"); }
            catch (Exception ignored) { }
            try { screen.height = (int) HiddenApi.field(info, "logicalHeight"); }
            catch (Exception ignored) { }
            try { screen.dpi = (int) HiddenApi.field(info, "logicalDensityDpi"); }
            catch (Exception ignored) { }
            String unique = "";
            try { unique = safeString((String) HiddenApi.field(info, "uniqueId")); }
            catch (Exception ignored) { screen.readError = appendError(screen.readError, "uniqueId"); }
            if (unique.startsWith("virtual:")) {
                screen.type = VIRTUAL;
            }
            if (screen.type == INTERNAL || screen.wired()) {
                try {
                    Object address = HiddenApi.field(info, "address");
                    if (address != null) {
                        String addrClass = address.getClass().getName();
                        if (addrClass.equals("android.view.DisplayAddress$Physical")
                                || addrClass.equals("android.view.DisplayAddress$StablePhysical")) {
                            screen.physical = Long.toUnsignedString((long) HiddenApi.call(address,
                                    addrClass, "getPhysicalDisplayId", new Class<?>[0]));
                            screen.physicalSource = "DisplayInfo.address";
                        }
                    }
                } catch (Exception ignored) {
                    // Some firmware only exposes the physical ID in the local display unique ID.
                }
                if (screen.physical.isEmpty()) {
                    screen.physical = physicalFromUniqueId(unique);
                    if (!screen.physical.isEmpty()) screen.physicalSource = "DisplayInfo.uniqueId (local)";
                }
            }
            if (shouldMarkIdentityVerified(screen.type, unique, screen.pnp, screen.product)) {
                screen.identity = fingerprint(unique + "|" + screen.pnp + "|" + screen.product);
                screen.identityVerified = true;
                screen.identityReason = "OK";
            } else {
                screen.identity = "";
                screen.identityVerified = false;
                if (unique.isEmpty()) screen.identityReason = "Missing uniqueId";
                else if (unique.startsWith("virtual:") || screen.type == VIRTUAL) screen.identityReason = "Virtual display";
                else if (screen.wired()) screen.identityReason = "Missing EDID/PNP/Product ID";
                else screen.identityReason = "Unverified display type";
            }
        } catch (Exception error) {
            // Do not substitute a transient Display ID for a stable identity.
            screen.identity = "";
            screen.identityVerified = false;
            screen.identityReason = "DisplayInfo error: " + error.getClass().getSimpleName();
        }
        return screen;
    }

    private static String safeString(String value) { return value == null ? "" : value; }

    private static String appendError(String existing, String field) {
        return existing == null || existing.isEmpty() ? field : existing + "," + field;
    }

    private static float optionalRate(Object info, String name) {
        try { return (float) HiddenApi.field(info, name); }
        catch (Exception ignored) { return Float.NaN; }
    }

    static String physicalFromUniqueId(String unique) {
        if (unique == null || !unique.startsWith("local:")) return "";
        String value = unique.substring("local:".length());
        if (!value.matches("-?[0-9]{1,20}")) return "";
        try {
            return Long.toUnsignedString(value.startsWith("-") ? Long.parseLong(value) : Long.parseUnsignedLong(value));
        } catch (NumberFormatException ignored) {
            return "";
        }
    }

    static String fingerprint(String raw) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }

    static boolean same(Display.Mode a, Display.Mode b) {
        if (a == null || b == null) return a == b;
        return a.getPhysicalWidth() == b.getPhysicalWidth() && a.getPhysicalHeight() == b.getPhysicalHeight()
                && Math.abs(a.getRefreshRate() - b.getRefreshRate()) < 0.015f;
    }

    static final class Screen {
        int id, type, width, height, dpi, displayState = Display.STATE_UNKNOWN, connectionToSinkType = -1;
        String name = "", identity = "", physical = "", pnp = "", product = "", model = "";
        String physicalSource = "", identityReason = "", readError = "";
        boolean identityVerified;
        float reported = Float.NaN, overrideHz = Float.NaN, renderHz = Float.NaN;
        Display.Mode active;
        Display.Mode[] modes = new Display.Mode[0];

        boolean wired() { return type == EXTERNAL; }
        boolean wireless() { return type == WIFI; }
        boolean virtualDisplay() { return type == VIRTUAL; }
        boolean external() { return id > 0 && (wired() || wireless()); }

        Bundle toBundle() {
            Bundle b = new Bundle();
            b.putInt("id", id);
            b.putInt("type", type);
            b.putString("typeName", fallbackDisplayTypeName(id, name, type));
            b.putString("name", name);
            b.putString("identity", identity);
            b.putBoolean("identityVerified", identityVerified);
            b.putString("identityReason", identityReason);
            b.putBoolean("isVirtual", virtualDisplay());
            b.putString("readError", readError);
            b.putString("source", "SHIZUKU");
            b.putBoolean("controlEligible", identityVerified && external() && !identity.isEmpty());
            b.putString("physical", physical);
            b.putString("physicalSource", physicalSource);
            b.putString("transport", wired() ? DDCController.transport(this) :
                    wireless() ? "Miracast" : type == INTERNAL ? "Màn hình tích hợp" :
                            type == VIRTUAL ? "Màn hình ảo" : "Chưa xác định");
            b.putString("transportKey", wired() ? DDCController.transportKey(this) :
                    wireless() ? "WIFI" : type == INTERNAL ? "INTERNAL" :
                            type == VIRTUAL ? "VIRTUAL" : "UNKNOWN");
            b.putInt("width", width);
            b.putInt("height", height);
            b.putInt("dpi", dpi);
            b.putFloat("reported", reported);
            b.putFloat("overrideHz", overrideHz);
            b.putFloat("renderHz", renderHz);
            b.putInt("displayState", displayState);
            b.putParcelable("active", active);
            b.putParcelableArray("modes", modes);
            return b;
        }

        Display.Mode find(int modeId) {
            if (modes == null) return null;
            for (Display.Mode mode : modes) if (mode != null && mode.getModeId() == modeId) return mode;
            return null;
        }

        Display.Mode match(ModeSpec spec) {
            if (spec == null || modes == null) return null;
            for (Display.Mode mode : modes) if (mode != null && Objects.equals(spec, ModeSpec.of(mode))) return mode;
            for (Display.Mode mode : modes) if (mode != null && spec.near(ModeSpec.of(mode))) return mode;
            return null;
        }
    }
}
