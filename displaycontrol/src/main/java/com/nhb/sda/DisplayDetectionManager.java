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
                for (int id : ids) {
                    Display display = (Display) HiddenApi.call(global, GLOBAL, "getRealDisplay",
                            new Class<?>[]{int.class}, id);
                    if (display != null && display.isValid()) result.add(read(display, true));
                }
            } catch (Exception ignored) {
                // An empty inventory disables privileged writes.
            }
        } else {
            for (Display display : manager.getDisplays()) result.add(read(display, false));
        }
        return result;
    }

    Screen external(int id, String identity) {
        if (identity == null || identity.isEmpty()) return null;
        List<Screen> screens = list();
        long count = screens.stream().filter(screen -> identity.equals(screen.identity)).count();
        if (count != 1) return null;
        for (Screen screen : screens) {
            if (screen.external() && screen.id == id && identity.equals(screen.identity)) return screen;
        }
        return null;
    }

    private static Screen read(Display display, boolean privileged) {
        Screen screen = new Screen();
        screen.id = display.getDisplayId();
        screen.name = display.getName();
        screen.active = display.getMode();
        screen.modes = display.getSupportedModes();
        screen.reported = display.getRefreshRate();
        screen.displayState = display.getState();
        android.graphics.Point size = new android.graphics.Point();
        display.getSize(size);
        screen.width = size.x;
        screen.height = size.y;
        android.hardware.display.DeviceProductInfo product = display.getDeviceProductInfo();
        if (product != null) {
            screen.pnp = product.getManufacturerPnpId();
            screen.product = product.getProductId();
            screen.model = product.getName();
            screen.connectionToSinkType = product.getConnectionToSinkType();
        }
        if (screen.id == Display.DEFAULT_DISPLAY) screen.type = INTERNAL;
        if (!privileged) return screen;
        try {
            Object global = HiddenApi.call(null, GLOBAL, "getInstance", new Class<?>[0]);
            Object info = HiddenApi.call(global, GLOBAL, "getDisplayInfo", new Class<?>[]{int.class}, screen.id);
            screen.overrideHz = optionalRate(info, "refreshRateOverride");
            screen.renderHz = optionalRate(info, "renderFrameRate");
            screen.type = (int) HiddenApi.field(info, "type");
            screen.width = (int) HiddenApi.field(info, "logicalWidth");
            screen.height = (int) HiddenApi.field(info, "logicalHeight");
            try { screen.dpi = (int) HiddenApi.field(info, "logicalDensityDpi"); }
            catch (Exception ignored) { }
            String unique = (String) HiddenApi.field(info, "uniqueId");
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
            if (unique != null && !unique.trim().isEmpty() && !unique.startsWith("virtual:")) {
                // A local physical ID can be port-only. Require product data for external profiles.
                if (!screen.wired() || (!screen.pnp.isEmpty() && !screen.product.isEmpty())) {
                    screen.identity = fingerprint(unique + "|" + screen.pnp + "|" + screen.product);
                }
            }
        } catch (Exception ignored) {
            // Do not substitute a transient Display ID for a stable identity.
        }
        return screen;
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
        String name, identity = "", physical = "", pnp = "", product = "", model = "";
        String physicalSource = "";
        float reported, overrideHz = Float.NaN, renderHz = Float.NaN;
        Display.Mode active;
        Display.Mode[] modes;

        boolean wired() { return type == EXTERNAL; }
        boolean wireless() { return type == WIFI; }
        boolean external() { return id > 0 && (wired() || wireless()); }

        Bundle toBundle() {
            Bundle b = new Bundle();
            b.putInt("id", id);
            b.putInt("type", type);
            b.putString("name", name);
            b.putString("identity", identity);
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
            for (Display.Mode mode : modes) if (mode.getModeId() == modeId) return mode;
            return null;
        }

        Display.Mode match(ModeSpec spec) {
            if (spec == null || modes == null) return null;
            for (Display.Mode mode : modes) if (Objects.equals(spec, ModeSpec.of(mode))) return mode;
            for (Display.Mode mode : modes) if (spec.near(ModeSpec.of(mode))) return mode;
            return null;
        }
    }
}
