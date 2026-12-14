package com.dexadvanced.sdk;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Canonical resource identifiers for host-arbitrated system and mock capabilities. */
public final class ResourceCatalog {
    public static final String DISPLAY_EXTERNAL_MODE = "display.external.mode";
    public static final String DISPLAY_EXTERNAL_SCALE = "display.external.scale";
    public static final String DISPLAY_EXTERNAL_PACING = "display.external.pacing";
    public static final String DISPLAY_EXTERNAL_BRIGHTNESS = "display.external.brightness";
    public static final String DISPLAY_PHONE_REFRESH = "display.phone.refresh";
    public static final String DISPLAY_PHONE_SCALE = "display.phone.scale";
    public static final String DISPLAY_PHONE_POWER = "display.phone.power";
    public static final String DISPLAY_WIRELESS_MIRACAST = "display.wireless.miracast";
    public static final String DISPLAY_VIRTUAL_DEXWEB = "display.virtual.dexweb";
    public static final String DISPLAY_VIRTUAL_MIRROR = "display.virtual.mirror";
    public static final String DISPLAY_POINTER_LAYOUT = "display.pointer.layout";
    public static final String INPUT_VIRTUAL_MOUSE = "input.virtual.mouse";
    public static final String INPUT_INJECTION_PHONE = "input.injection.phone";
    public static final String OVERLAY_WINDOW = "overlay.window";
    public static final String POWER_BATTERY_PROTECTION = "power.battery.protection";
    public static final String BLUETOOTH_SPEN = "bluetooth.spen";
    public static final String CAMERA_PREVIEW = "camera.preview";

    public static final String MOCK_DISPLAY = "mock.display";
    public static final String MOCK_CAMERA = "mock.camera";

    private static final Map<String, String> DESCRIPTIONS;

    static {
        Map<String, String> map = new LinkedHashMap<>();
        map.put(DISPLAY_EXTERNAL_MODE, "External display resolution and mode");
        map.put(DISPLAY_EXTERNAL_SCALE, "External display logical size and density");
        map.put(DISPLAY_EXTERNAL_PACING, "External display refresh rate pacing");
        map.put(DISPLAY_EXTERNAL_BRIGHTNESS, "External display DDC/OS brightness");
        map.put(DISPLAY_PHONE_REFRESH, "Phone panel refresh rate policy");
        map.put(DISPLAY_PHONE_SCALE, "Phone display resolution/DPI scale");
        map.put(DISPLAY_PHONE_POWER, "Phone physical screen power state");
        map.put(DISPLAY_WIRELESS_MIRACAST, "Samsung Wireless Display / Miracast session");
        map.put(DISPLAY_VIRTUAL_DEXWEB, "DeX Web virtual display session");
        map.put(DISPLAY_VIRTUAL_MIRROR, "PhoneMirror virtual display capture");
        map.put(DISPLAY_POINTER_LAYOUT, "Multi-monitor pointer topology");
        map.put(INPUT_VIRTUAL_MOUSE, "Virtual UHID/uinput mouse device");
        map.put(INPUT_INJECTION_PHONE, "Phone display input injection");
        map.put(OVERLAY_WINDOW, "System overlay window surface");
        map.put(POWER_BATTERY_PROTECTION, "Samsung battery protection settings");
        map.put(BLUETOOTH_SPEN, "S Pen Bluetooth remote connection");
        map.put(CAMERA_PREVIEW, "Camera overlay preview surface");
        map.put(MOCK_DISPLAY, "Mock display resource (regression test)");
        map.put(MOCK_CAMERA, "Mock camera resource (regression test)");
        DESCRIPTIONS = Collections.unmodifiableMap(map);
    }

    private ResourceCatalog() {}

    public static String describe(String resourceId) {
        return DESCRIPTIONS.getOrDefault(resourceId, resourceId);
    }

    public static boolean isKnown(String resourceId) {
        return DESCRIPTIONS.containsKey(resourceId);
    }

    public static Map<String, String> allDescriptions() {
        return DESCRIPTIONS;
    }
}
