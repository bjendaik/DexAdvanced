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

    enum AspectRatio {
        DEFAULT(0, 0),
        RATIO_16_9(16, 9),
        RATIO_16_10(16, 10),
        RATIO_21_9(21, 9),
        RATIO_32_9(32, 9),
        RATIO_4_3(4, 3);

        final int w;
        final int h;

        AspectRatio(int w, int h) {
            this.w = w;
            this.h = h;
        }

        String label(String defaultLabel) {
            return this == DEFAULT ? defaultLabel : w + ":" + h;
        }
    }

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

    static List<SizeOption> sizeOptions(int initWidth, int initHeight, String defaultLabel) {
        return sizeOptionsForRatio(initWidth, initHeight, AspectRatio.DEFAULT, defaultLabel);
    }

    static AspectRatio detectRatio(int width, int height, int initWidth, int initHeight) {
        if (width <= 0 || height <= 0) return AspectRatio.DEFAULT;
        if (initWidth > 0 && initHeight > 0 && width == initWidth && height == initHeight) {
            return AspectRatio.DEFAULT;
        }
        double target = (double) width / (double) height;
        AspectRatio best = AspectRatio.DEFAULT;
        double bestDiff = 0.08;
        for (AspectRatio candidate : AspectRatio.values()) {
            if (candidate == AspectRatio.DEFAULT) continue;
            double candidateRatio = candidate == AspectRatio.RATIO_21_9
                    ? (3440.0 / 1440.0)
                    : (double) candidate.w / (double) candidate.h;
            double diff = Math.abs(target - candidateRatio);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = candidate;
            }
        }
        return best;
    }

    /**
     * Generates Samsung DeX logical resolutions matching the selected aspect ratio
     * (or the monitor's native ratio when {@link AspectRatio#DEFAULT} is chosen).
     */
    static List<SizeOption> sizeOptionsForRatio(int initWidth, int initHeight, AspectRatio ratio, String defaultLabel) {
        List<SizeOption> out = new ArrayList<>();
        String defSize = initWidth > 0 && initHeight > 0 ? " (" + initWidth + " × " + initHeight + ")" : "";
        out.add(new SizeOption(defaultLabel + defSize, 0, 0));
        if (initWidth <= 0 || initHeight <= 0) return out;

        AspectRatio effective = ratio == AspectRatio.DEFAULT
                ? detectStandardRatio(initWidth, initHeight) : ratio;
        Map<String, SizeOption> unique = new LinkedHashMap<>();
        switch (effective) {
            case RATIO_16_9 -> {
                addTier(unique, "HD+", 1600, 900);
                addTier(unique, "FHD", 1920, 1080);
                addTier(unique, "WQHD", 2560, 1440);
                addTier(unique, "UHD", 3840, 2160);
            }
            case RATIO_16_10 -> {
                addTier(unique, "WXGA+", 1440, 900);
                addTier(unique, "WSXGA+", 1680, 1050);
                addTier(unique, "WUXGA", 1920, 1200);
                addTier(unique, "WQXGA", 2560, 1600);
            }
            case RATIO_21_9 -> {
                addTier(unique, "WFHD", 2560, 1080);
                addTier(unique, "UWQHD", 3440, 1440);
                addTier(unique, "WUHD", 5120, 2160);
            }
            case RATIO_32_9 -> {
                addTier(unique, "DFHD", 3840, 1080);
                addTier(unique, "DQHD", 5120, 1440);
            }
            case RATIO_4_3 -> {
                addTier(unique, "1440", 1440, 1080);
                addTier(unique, "1920", 1920, 1440);
                addTier(unique, "2560", 2560, 1920);
            }
            default -> {
                double aspect = (double) initWidth / (double) initHeight;
                int[] baseHeights = {900, 1080, 1440, 2160};
                String[] tierNames = {"HD+", "FHD", "WQHD", "UHD"};
                for (int i = 0; i < baseHeights.length; i++) {
                    int h = baseHeights[i];
                    int w = roundEven((int) Math.round(h * aspect));
                    if (w < 1280) continue;
                    addTier(unique, tierNames[i], w, h);
                }
            }
        }
        out.addAll(unique.values());
        return out;
    }

    private static AspectRatio detectStandardRatio(int w, int h) {
        double r = (double) w / (double) h;
        if (Math.abs(r - (16.0 / 9.0)) < 0.04) return AspectRatio.RATIO_16_9;
        if (Math.abs(r - (16.0 / 10.0)) < 0.04) return AspectRatio.RATIO_16_10;
        if (Math.abs(r - (3440.0 / 1440.0)) < 0.08 || Math.abs(r - (21.0 / 9.0)) < 0.08) return AspectRatio.RATIO_21_9;
        if (Math.abs(r - (32.0 / 9.0)) < 0.12) return AspectRatio.RATIO_32_9;
        if (Math.abs(r - (4.0 / 3.0)) < 0.04) return AspectRatio.RATIO_4_3;
        return AspectRatio.DEFAULT;
    }

    private static void addTier(Map<String, SizeOption> unique, String tag, int w, int h) {
        unique.putIfAbsent(w + "x" + h, new SizeOption(tag + " · " + w + " × " + h, w, h));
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
