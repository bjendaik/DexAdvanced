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
    static final String WMS = "android.view.IWindowManager";

    record Info(int initWidth, int initHeight, int baseWidth, int baseHeight, int initDpi, int baseDpi) {
        boolean sameSize(Info other) { return baseWidth == other.baseWidth && baseHeight == other.baseHeight; }
        boolean valid() { return initWidth > 0 && initHeight > 0 && baseWidth > 0 && baseHeight > 0 && baseDpi > 0; }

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

        String label(String defaultLabel, int initWidth, int initHeight) {
            if (this == DEFAULT) {
                String ratio = simplifiedRatio(initWidth, initHeight);
                return ratio.isEmpty() ? defaultLabel : ratio + " (" + defaultLabel + ")";
            }
            String base = w + ":" + h;
            return this == detectStandardRatio(initWidth, initHeight)
                    ? base + " (" + defaultLabel + ")"
                    : base;
        }
    }

    private DexScaleController() {}

    static Object wm() throws Exception {
        IBinder binder = (IBinder) HiddenApi.call(null, "android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "window");
        if (binder == null) throw new IllegalStateException("Không kết nối được WindowManagerService");
        return HiddenApi.call(null, WMS + "$Stub", "asInterface", new Class<?>[]{IBinder.class}, binder);
    }

    static int currentUserId() {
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
        return apply(displayId, width, height, density, true, true);
    }

    static Info apply(int displayId, int width, int height, int density, boolean size, boolean dpi) throws Exception {
        if (displayId <= Display.DEFAULT_DISPLAY) {
            throw new IllegalArgumentException("Display đích không hợp lệ");
        }
        Object service = wm();
        int userId = currentUserId();
        if (size && width > 0 && height > 0) {
            int safeW = Math.max(640, Math.min(width, 7680));
            int safeH = Math.max(480, Math.min(height, 4320));
            HiddenApi.call(service, WMS, "setForcedDisplaySize",
                    new Class<?>[]{int.class, int.class, int.class}, displayId, safeW, safeH);
        } else if (size) {
            HiddenApi.call(service, WMS, "clearForcedDisplaySize",
                    new Class<?>[]{int.class}, displayId);
        }
        if (dpi && density > 0) {
            int safeDpi = Math.max(96, Math.min(density, 640));
            HiddenApi.call(service, WMS, "setForcedDisplayDensityForUser",
                    new Class<?>[]{int.class, int.class, int.class}, displayId, safeDpi, userId);
        } else if (dpi) {
            HiddenApi.call(service, WMS, "clearForcedDisplayDensityForUser",
                    new Class<?>[]{int.class, int.class}, displayId, userId);
        }
        return read(displayId);
    }

    static Info target(Info before, int width, int height, int dpi) {
        boolean size = width > 0 && height > 0;
        return new Info(before.initWidth, before.initHeight,
                size ? Math.max(640, Math.min(width, 7680)) : before.initWidth,
                size ? Math.max(480, Math.min(height, 4320)) : before.initHeight,
                before.initDpi, dpi > 0 ? Math.max(96, Math.min(dpi, 640)) : before.initDpi);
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

    static List<AspectRatio> ratioOptions(int initWidth, int initHeight) {
        List<AspectRatio> out = new ArrayList<>();
        if (detectStandardRatio(initWidth, initHeight) == AspectRatio.DEFAULT) {
            out.add(AspectRatio.DEFAULT);
        }
        out.add(AspectRatio.RATIO_16_9);
        out.add(AspectRatio.RATIO_16_10);
        out.add(AspectRatio.RATIO_21_9);
        out.add(AspectRatio.RATIO_32_9);
        out.add(AspectRatio.RATIO_4_3);
        return out;
    }

    static AspectRatio detectRatio(int width, int height, int initWidth, int initHeight) {
        AspectRatio nativeRatio = detectStandardRatio(initWidth, initHeight);
        if (width <= 0 || height <= 0) return nativeRatio;
        if (initWidth > 0 && initHeight > 0 && width == initWidth && height == initHeight) {
            return nativeRatio;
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
     * and appends {@code (defaultLabel)} on the right of the monitor's native size.
     */
    static List<SizeOption> sizeOptionsForRatio(int initWidth, int initHeight, AspectRatio ratio, String defaultLabel) {
        if (initWidth <= 0 || initHeight <= 0) {
            return List.of(new SizeOption(defaultLabel, 0, 0));
        }

        AspectRatio nativeRatio = detectStandardRatio(initWidth, initHeight);
        AspectRatio effective = ratio == AspectRatio.DEFAULT ? nativeRatio : ratio;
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
                    if (w < 640) continue;
                    addTier(unique, tierNames[i], w, h);
                }
            }
        }
        String nativeKey = initWidth + "x" + initHeight;
        List<SizeOption> out = new ArrayList<>();
        boolean markedDefault = false;
        for (Map.Entry<String, SizeOption> entry : unique.entrySet()) {
            SizeOption option = entry.getValue();
            if (entry.getKey().equals(nativeKey)) {
                out.add(new SizeOption(option.label() + " (" + defaultLabel + ")", 0, 0));
                markedDefault = true;
            } else {
                out.add(option);
            }
        }
        if (!markedDefault && effective == nativeRatio) {
            SizeOption nativeOption = new SizeOption(initWidth + " × " + initHeight + " (" + defaultLabel + ")", 0, 0);
            int insertAt = 0;
            while (insertAt < out.size() && out.get(insertAt).width() < initWidth) insertAt++;
            out.add(insertAt, nativeOption);
        }
        return out;
    }

    static AspectRatio detectStandardRatio(int w, int h) {
        if (w <= 0 || h <= 0) return AspectRatio.DEFAULT;
        double r = (double) w / (double) h;
        if (Math.abs(r - (16.0 / 9.0)) < 0.04) return AspectRatio.RATIO_16_9;
        if (Math.abs(r - (16.0 / 10.0)) < 0.04) return AspectRatio.RATIO_16_10;
        if (Math.abs(r - (3440.0 / 1440.0)) < 0.08 || Math.abs(r - (21.0 / 9.0)) < 0.08) return AspectRatio.RATIO_21_9;
        if (Math.abs(r - (32.0 / 9.0)) < 0.12) return AspectRatio.RATIO_32_9;
        if (Math.abs(r - (4.0 / 3.0)) < 0.04) return AspectRatio.RATIO_4_3;
        return AspectRatio.DEFAULT;
    }

    static String simplifiedRatio(int initWidth, int initHeight) {
        if (initWidth <= 0 || initHeight <= 0) return "";
        AspectRatio standard = detectStandardRatio(initWidth, initHeight);
        if (standard != AspectRatio.DEFAULT) {
            return standard.w + ":" + standard.h;
        }
        int g = gcd(initWidth, initHeight);
        int rw = initWidth / g;
        int rh = initHeight / g;
        if (rw <= 40 && rh <= 40) {
            return rw + ":" + rh;
        }
        return String.format(java.util.Locale.US, "%.2f:1", (double) initWidth / initHeight);
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return Math.max(1, a);
    }

    private static void addTier(Map<String, SizeOption> unique, String tag, int w, int h) {
        unique.putIfAbsent(w + "x" + h, new SizeOption(tag + " · " + w + " × " + h, w, h));
    }

    static List<DensityOption> densityOptions(int initDpi, String defaultLabel) {
        return densityOptions(initDpi, 0, 0, 0, defaultLabel);
    }

    static List<DensityOption> densityOptions(int initDpi, int width, int height, int activeCustomDpi, String defaultLabel) {
        int base = initDpi > 0 ? initDpi : 213;
        boolean highRes = Math.max(width, height) >= 2048 || Math.min(width, height) >= 1200;
        int[] percents = highRes
                ? new int[]{75, 85, 100, 115, 130, 150, 175, 200, 225, 250, 300}
                : new int[]{75, 85, 100, 115, 130, 150, 175, 200};
        Map<Integer, DensityOption> unique = new LinkedHashMap<>();
        for (int pct : percents) {
            if (pct == 100) {
                unique.putIfAbsent(base, new DensityOption("100% · " + base + " DPI (" + defaultLabel + ")", 0));
                continue;
            }
            int dpi = Math.max(96, Math.min(640, roundToFour((int) Math.round(base * (pct / 100.0)))));
            if (dpi == base) continue;
            unique.putIfAbsent(dpi, new DensityOption(pct + "% · " + dpi + " DPI", dpi));
        }
        int clampedCustom = activeCustomDpi > 0 ? Math.max(96, Math.min(640, activeCustomDpi)) : 0;
        if (clampedCustom > 0 && clampedCustom != base && !unique.containsKey(clampedCustom)) {
            int pct = Math.max(1, (int) Math.round((clampedCustom * 100.0) / base));
            unique.put(clampedCustom, new DensityOption(pct + "% · " + clampedCustom + " DPI", clampedCustom));
        }
        List<DensityOption> sorted = new ArrayList<>(unique.values());
        sorted.sort(java.util.Comparator.comparingInt(o -> o.density() == 0 ? base : o.density()));
        return sorted;
    }

    static int selectDensityIndex(List<DensityOption> options, int targetDpi) {
        if (options == null || options.isEmpty()) return 0;
        int defaultIndex = 0;
        for (int i = 0; i < options.size(); i++) {
            int d = options.get(i).density();
            if (d == targetDpi) return i;
            if (d == 0) defaultIndex = i;
        }
        return defaultIndex;
    }

    private static int roundEven(int value) {
        return (value + 1) & ~1;
    }

    private static int roundToFour(int value) {
        return ((value + 2) / 4) * 4;
    }
}
