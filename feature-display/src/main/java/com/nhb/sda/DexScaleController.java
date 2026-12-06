package com.nhb.sda;

import android.graphics.Point;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Display;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Controls logical DeX display size and DPI scaling through Android's WindowManager service
 * ({@code wm size} / {@code wm density} equivalent) with zero HDMI reconnect flashes.
 */
final class DexScaleController {
    private static final String WMS = "android.view.IWindowManager";

    record Info(int initWidth, int initHeight, int baseWidth, int baseHeight, int initDpi, int baseDpi) {
        boolean customSize() {
            return initWidth > 0 && initHeight > 0 && baseWidth > 0 && baseHeight > 0
                    && (baseWidth != initWidth || baseHeight != initHeight);
        }

        boolean customDpi() {
            return initDpi > 0 && baseDpi > 0 && baseDpi != initDpi;
        }
    }

    record SizeOption(String label, int width, int height) {}
    record DensityOption(String label, int density) {}

    private DexScaleController() {}

    private static Object wm() throws Exception {
        IBinder binder = (IBinder) HiddenApi.call(null, "android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "window");
        if (binder == null) throw new IllegalStateException("Không kết nối được WindowManagerService");
        return HiddenApi.call(null, WMS + "$Stub", "asInterface", new Class<?>[]{IBinder.class}, binder);
    }

    private static int currentUserId() {
        try {
            Object id = HiddenApi.call(null, "android.app.ActivityManager", "getCurrentUser", new Class<?>[0]);
            if (id instanceof Integer user && user >= 0) return user;
        } catch (Exception ignored) {
            // Fall back to primary user 0 when ActivityManager.getCurrentUser is unavailable.
        }
        return 0;
    }

    static Info readForScreen(DisplayDetectionManager.Screen screen) {
        if (screen == null || screen.id <= Display.DEFAULT_DISPLAY) return null;
        Info wmInfo = read(screen.id);
        int fallbackW = screen.active != null && screen.active.getPhysicalWidth() > 0
                ? screen.active.getPhysicalWidth() : Math.max(1280, screen.width);
        int fallbackH = screen.active != null && screen.active.getPhysicalHeight() > 0
                ? screen.active.getPhysicalHeight() : Math.max(720, screen.height);
        if (wmInfo != null && wmInfo.initWidth() > 0 && wmInfo.initHeight() > 0 && wmInfo.initDpi() > 0) {
            return wmInfo;
        }
        int initW = wmInfo != null && wmInfo.initWidth() > 0 ? wmInfo.initWidth() : fallbackW;
        int initH = wmInfo != null && wmInfo.initHeight() > 0 ? wmInfo.initHeight() : fallbackH;
        int baseW = wmInfo != null && wmInfo.baseWidth() > 0 ? wmInfo.baseWidth() : Math.max(screen.width, initW);
        int baseH = wmInfo != null && wmInfo.baseHeight() > 0 ? wmInfo.baseHeight() : Math.max(screen.height, initH);
        int initDpi = wmInfo != null && wmInfo.initDpi() > 0 ? wmInfo.initDpi() : 213;
        int baseDpi = wmInfo != null && wmInfo.baseDpi() > 0 ? wmInfo.baseDpi() : initDpi;
        return new Info(initW, initH, baseW, baseH, initDpi, baseDpi);
    }

    static Info read(int displayId) {
        if (displayId <= Display.DEFAULT_DISPLAY) return null;
        try {
            Object service = wm();
            Point initSize = new Point();
            Point baseSize = new Point();
            try {
                HiddenApi.call(service, WMS, "getInitialDisplaySize", new Class<?>[]{int.class, Point.class}, displayId, initSize);
                HiddenApi.call(service, WMS, "getBaseDisplaySize", new Class<?>[]{int.class, Point.class}, displayId, baseSize);
            } catch (Exception ignored) {
                // Keep zero fallback so caller uses active Display.Mode dimensions.
            }
            int initDpi = 0;
            int baseDpi = 0;
            try {
                initDpi = (int) HiddenApi.call(service, WMS, "getInitialDisplayDensity", new Class<?>[]{int.class}, displayId);
            } catch (Exception ignored) { }
            try {
                baseDpi = (int) HiddenApi.call(service, WMS, "getBaseDisplayDensity", new Class<?>[]{int.class}, displayId);
            } catch (Exception ignored) {
                try {
                    baseDpi = (int) HiddenApi.call(service, WMS, "getInitialDisplayDensity", new Class<?>[]{int.class}, displayId);
                } catch (Exception ignored2) { }
            }
            if (initSize.x <= 0 && initDpi <= 0) return null;
            return new Info(initSize.x, initSize.y,
                    baseSize.x > 0 ? baseSize.x : initSize.x,
                    baseSize.y > 0 ? baseSize.y : initSize.y,
                    initDpi > 0 ? initDpi : 213,
                    baseDpi > 0 ? baseDpi : (initDpi > 0 ? initDpi : 213));
        } catch (Exception ignored) {
            return null;
        }
    }

    static void writeToBundle(Bundle target, Info info) {
        if (target == null || info == null) return;
        target.putInt("initWidth", info.initWidth());
        target.putInt("initHeight", info.initHeight());
        target.putInt("baseWidth", info.baseWidth());
        target.putInt("baseHeight", info.baseHeight());
        target.putInt("initDpi", info.initDpi());
        target.putInt("baseDpi", info.baseDpi());
    }

    static Info fromBundle(Bundle screen) {
        if (screen == null) return null;
        int initW = screen.getInt("initWidth", 0);
        int initH = screen.getInt("initHeight", 0);
        int initDpi = screen.getInt("initDpi", 0);
        if (initW <= 0 || initH <= 0 || initDpi <= 0) return null;
        int baseW = screen.getInt("baseWidth", initW);
        int baseH = screen.getInt("baseHeight", initH);
        int baseDpi = screen.getInt("baseDpi", initDpi);
        return new Info(initW, initH, baseW, baseH, initDpi, baseDpi);
    }

    static Info apply(int displayId, int width, int height, int density) throws Exception {
        if (displayId <= Display.DEFAULT_DISPLAY) {
            throw new IllegalArgumentException("Display đích không hợp lệ");
        }
        Object service = wm();
        int userId = currentUserId();
        if (width > 0 && height > 0) {
            int safeW = Math.max(640, Math.min(width, 7680));
            int safeH = Math.max(480, Math.min(height, 4320));
            HiddenApi.call(service, WMS, "setForcedDisplaySize",
                    new Class<?>[]{int.class, int.class, int.class}, displayId, safeW, safeH);
        } else {
            HiddenApi.call(service, WMS, "clearForcedDisplaySize",
                    new Class<?>[]{int.class}, displayId);
        }
        if (density > 0) {
            int safeDpi = Math.max(96, Math.min(density, 640));
            HiddenApi.call(service, WMS, "setForcedDisplayDensityForUser",
                    new Class<?>[]{int.class, int.class, int.class}, displayId, safeDpi, userId);
        } else {
            HiddenApi.call(service, WMS, "clearForcedDisplayDensityForUser",
                    new Class<?>[]{int.class, int.class}, displayId, userId);
        }
        return read(displayId);
    }

    static void clear(int displayId) {
        if (displayId <= Display.DEFAULT_DISPLAY) return;
        try {
            Object service = wm();
            int userId = currentUserId();
            HiddenApi.call(service, WMS, "clearForcedDisplaySize", new Class<?>[]{int.class}, displayId);
            HiddenApi.call(service, WMS, "clearForcedDisplayDensityForUser", new Class<?>[]{int.class, int.class}, displayId, userId);
        } catch (Exception ignored) {
            // Display may already be detached.
        }
    }

    /**
     * Generates aspect-ratio-matched Samsung DeX logical resolutions (HD+, FHD, WQHD, UHD)
     * plus the monitor's native resolution.
     */
    static List<SizeOption> sizeOptions(int initWidth, int initHeight, String defaultLabel) {
        List<SizeOption> out = new ArrayList<>();
        out.add(new SizeOption(defaultLabel + " (" + initWidth + " × " + initHeight + ")", 0, 0));
        if (initWidth <= 0 || initHeight <= 0) return out;

        double ratio = (double) initWidth / (double) initHeight;
        int[] baseHeights = {900, 1080, 1440, 2160};
        String[] tierNames = {"HD+", "FHD", "WQHD (2K)", "UHD (4K)"};
        Map<String, SizeOption> unique = new LinkedHashMap<>();
        for (int i = 0; i < baseHeights.length; i++) {
            int h = baseHeights[i];
            int w = roundEven((int) Math.round(h * ratio));
            if (w < 1280) continue;
            String key = w + "x" + h;
            String label = tierNames[i] + " · " + w + " × " + h;
            unique.putIfAbsent(key, new SizeOption(label, w, h));
        }
        out.addAll(unique.values());
        return out;
    }

    static List<DensityOption> densityOptions(int initDpi, String defaultLabel) {
        List<DensityOption> out = new ArrayList<>();
        int base = initDpi > 0 ? initDpi : 213;
        out.add(new DensityOption(defaultLabel + " (" + base + " DPI)", 0));
        int[] percents = {75, 85, 100, 115, 130, 150};
        Map<Integer, DensityOption> unique = new LinkedHashMap<>();
        for (int pct : percents) {
            int dpi = Math.max(96, Math.min(640, roundToFour((int) Math.round(base * (pct / 100.0)))));
            unique.putIfAbsent(dpi, new DensityOption(pct + "% (" + dpi + " DPI)", dpi));
        }
        out.addAll(unique.values());
        return out;
    }

    private static int roundEven(int value) {
        return (value + 1) & ~1;
    }

    private static int roundToFour(int value) {
        return ((value + 2) / 4) * 4;
    }
}
