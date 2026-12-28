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
    static final int STANDARD_DPI = 160;
    static final int MIN_DPI = 40;
    static final int MAX_DPI = 640;
    static final int[] DPI_PERCENTS = {25, 30, 40, 50, 60, 75, 85, 100, 115, 125, 150, 175, 200};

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

    enum ResolutionTier {
        HD("HD"),
        FHD("Full HD"),
        QHD("2K"),
        UHD("4K"),
        DEFAULT("DEFAULT"),
        CUSTOM("CUSTOM");

        final String label;

        ResolutionTier(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    record SizeOption(String label, int width, int height, ResolutionTier tier) {
        SizeOption(String label, int width, int height) {
            this(label, width, height, ResolutionTier.CUSTOM);
        }
    }

    record DensityOption(String label, int density, boolean isDefault) {
        DensityOption(String label, int density) {
            this(label, density, density == 0);
        }
    }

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

    static int dpiForPercent(int percent) {
        return Math.round(STANDARD_DPI * percent / 100f);
    }

    static float percentForDpi(int actualDpi) {
        return actualDpi * 100f / STANDARD_DPI;
    }

    static int roundedPercentForDpi(int actualDpi) {
        return Math.round(percentForDpi(actualDpi));
    }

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
            // Never silently clamp 40..640 DPI to 96; allow exact original DPI values for safe restore too.
            HiddenApi.call(service, WMS, "setForcedDisplayDensityForUser",
                    new Class<?>[]{int.class, int.class, int.class}, displayId, density, userId);
        } else if (dpi) {
            HiddenApi.call(service, WMS, "clearForcedDisplayDensityForUser",
                    new Class<?>[]{int.class, int.class}, displayId, userId);
        }
        return read(displayId);
    }

    static Info target(Info before, int width, int height, int dpi) {
        boolean size = width > 0 && height > 0;
        int expectedDpi;
        if (dpi <= 0) {
            expectedDpi = before.initDpi;
        } else if (dpi == before.initDpi || dpi == before.baseDpi) {
            expectedDpi = dpi;
        } else {
            expectedDpi = Math.max(MIN_DPI, Math.min(dpi, MAX_DPI));
        }
        return new Info(before.initWidth, before.initHeight,
                size ? Math.max(640, Math.min(width, 7680)) : before.initWidth,
                size ? Math.max(480, Math.min(height, 4320)) : before.initHeight,
                before.initDpi, expectedDpi);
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
        return sizeOptionsForRatio(initWidth, initHeight, AspectRatio.DEFAULT, defaultLabel, 0, 0);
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

    static List<SizeOption> sizeOptionsForRatio(int initWidth, int initHeight, AspectRatio ratio, String defaultLabel) {
        return sizeOptionsForRatio(initWidth, initHeight, ratio, defaultLabel, 0, 0);
    }

    /**
     * Generates the unified four-tier logical resolution presets (HD, Full HD, 2K, 4K) for the
     * selected aspect ratio without filtering by HDMI physical modes. Marks the monitor's native
     * size with {@code (defaultLabel)} and keeps any active custom size visible.
     */
    static List<SizeOption> sizeOptionsForRatio(int initWidth, int initHeight, AspectRatio ratio,
                                                String defaultLabel, int activeCustomW, int activeCustomH) {
        if (initWidth <= 0 || initHeight <= 0) {
            return List.of(new SizeOption(defaultLabel, 0, 0, ResolutionTier.DEFAULT));
        }

        AspectRatio nativeRatio = detectStandardRatio(initWidth, initHeight);
        AspectRatio effective = ratio == AspectRatio.DEFAULT ? nativeRatio : ratio;
        Map<String, SizeOption> unique = new LinkedHashMap<>();
        switch (effective) {
            case RATIO_16_9 -> {
                addTier(unique, ResolutionTier.HD, 1280, 720);
                addTier(unique, ResolutionTier.FHD, 1920, 1080);
                addTier(unique, ResolutionTier.QHD, 2560, 1440);
                addTier(unique, ResolutionTier.UHD, 3840, 2160);
            }
            case RATIO_16_10 -> {
                addTier(unique, ResolutionTier.HD, 1280, 800);
                addTier(unique, ResolutionTier.FHD, 1920, 1200);
                addTier(unique, ResolutionTier.QHD, 2560, 1600);
                addTier(unique, ResolutionTier.UHD, 3840, 2400);
            }
            case RATIO_21_9 -> {
                addTier(unique, ResolutionTier.HD, 1680, 720);
                addTier(unique, ResolutionTier.FHD, 2560, 1080);
                addTier(unique, ResolutionTier.QHD, 3440, 1440);
                addTier(unique, ResolutionTier.UHD, 5120, 2160);
            }
            case RATIO_32_9 -> {
                addTier(unique, ResolutionTier.HD, 2560, 720);
                addTier(unique, ResolutionTier.FHD, 3840, 1080);
                addTier(unique, ResolutionTier.QHD, 5120, 1440);
                addTier(unique, ResolutionTier.UHD, 7680, 2160);
            }
            case RATIO_4_3 -> {
                addTier(unique, ResolutionTier.HD, 960, 720);
                addTier(unique, ResolutionTier.FHD, 1440, 1080);
                addTier(unique, ResolutionTier.QHD, 1920, 1440);
                addTier(unique, ResolutionTier.UHD, 2880, 2160);
            }
            default -> {
                double aspect = (double) initWidth / (double) initHeight;
                int[] baseHeights = {720, 1080, 1440, 2160};
                ResolutionTier[] tiers = {ResolutionTier.HD, ResolutionTier.FHD, ResolutionTier.QHD, ResolutionTier.UHD};
                for (int i = 0; i < baseHeights.length; i++) {
                    int h = baseHeights[i];
                    int w = roundEven((int) Math.round(h * aspect));
                    if (w < 640) continue;
                    addTier(unique, tiers[i], w, h);
                }
            }
        }
        String nativeKey = initWidth + "x" + initHeight;
        List<SizeOption> out = new ArrayList<>();
        boolean markedDefault = false;
        for (Map.Entry<String, SizeOption> entry : unique.entrySet()) {
            SizeOption option = entry.getValue();
            if (entry.getKey().equals(nativeKey)) {
                out.add(new SizeOption(option.label() + " (" + defaultLabel + ")", 0, 0, option.tier()));
                markedDefault = true;
            } else {
                out.add(option);
            }
        }
        if (!markedDefault && effective == nativeRatio) {
            SizeOption nativeOption = new SizeOption(
                    initWidth + " × " + initHeight + " (" + defaultLabel + ")", 0, 0, ResolutionTier.DEFAULT);
            int insertAt = 0;
            while (insertAt < out.size() && out.get(insertAt).width() > 0 && out.get(insertAt).width() < initWidth) {
                insertAt++;
            }
            out.add(insertAt, nativeOption);
        }
        if (activeCustomW > 0 && activeCustomH > 0) {
            String customKey = activeCustomW + "x" + activeCustomH;
            if (!customKey.equals(nativeKey) && !unique.containsKey(customKey)) {
                SizeOption customOption = new SizeOption(
                        activeCustomW + " × " + activeCustomH, activeCustomW, activeCustomH, ResolutionTier.CUSTOM);
                int insertAt = 0;
                while (insertAt < out.size()) {
                    SizeOption existing = out.get(insertAt);
                    int existingH = existing.height() > 0 ? existing.height() : initHeight;
                    if (existingH > activeCustomH) break;
                    insertAt++;
                }
                out.add(insertAt, customOption);
            }
        }
        return out;
    }

    static ResolutionTier detectTier(int width, int height, int initWidth, int initHeight) {
        int w = width > 0 ? width : initWidth;
        int h = height > 0 ? height : initHeight;
        if (w <= 0 || h <= 0) return ResolutionTier.DEFAULT;
        AspectRatio ratio = detectRatio(w, h, initWidth, initHeight);
        for (SizeOption opt : sizeOptionsForRatio(initWidth, initHeight, ratio, "", 0, 0)) {
            int optW = opt.width() > 0 ? opt.width() : initWidth;
            int optH = opt.height() > 0 ? opt.height() : initHeight;
            if (optW == w && optH == h) return opt.tier();
        }
        if (w == initWidth && h == initHeight) return ResolutionTier.DEFAULT;
        return ResolutionTier.CUSTOM;
    }

    static int selectSizeIndex(List<SizeOption> options, ResolutionTier targetTier,
                               int targetW, int targetH, int initW, int initH) {
        if (options == null || options.isEmpty()) return 0;
        if (targetW > 0 && targetH > 0) {
            for (int i = 0; i < options.size(); i++) {
                SizeOption opt = options.get(i);
                if (opt.width() == targetW && opt.height() == targetH) return i;
            }
        }
        if (targetTier != null && targetTier != ResolutionTier.DEFAULT && targetTier != ResolutionTier.CUSTOM) {
            for (int i = 0; i < options.size(); i++) {
                if (options.get(i).tier() == targetTier) return i;
            }
        }
        if (targetW == 0 && targetH == 0) {
            for (int i = 0; i < options.size(); i++) {
                SizeOption opt = options.get(i);
                if (opt.width() == 0 && opt.height() == 0) return i;
            }
        }
        int refH = targetH > 0 ? targetH : (initH > 0 ? initH : 1080);
        int bestIdx = 0;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < options.size(); i++) {
            SizeOption opt = options.get(i);
            int optH = opt.height() > 0 ? opt.height() : initH;
            int diff = Math.abs(optH - refH);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestIdx = i;
            }
        }
        return bestIdx;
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

    private static void addTier(Map<String, SizeOption> unique, ResolutionTier tier, int w, int h) {
        unique.putIfAbsent(w + "x" + h, new SizeOption(tier.label() + " · " + w + " × " + h, w, h, tier));
    }

    static List<DensityOption> densityOptions(int initDpi, String defaultLabel) {
        return densityOptions(initDpi, 0, 0, 0, defaultLabel);
    }

    /**
     * Generates the unified fixed 160-DPI scale list (25%..200%, 40..320 DPI) for every resolution.
     * Distinguishes 100% (160 DPI) from Samsung's native default DPI (sentinel 0 when initDpi != 160),
     * and preserves any active custom DPI outside the preset list without clamping.
     */
    static List<DensityOption> densityOptions(int initDpi, int width, int height, int activeCustomDpi, String defaultLabel) {
        int nativeDpi = initDpi > 0 ? initDpi : STANDARD_DPI;
        Map<Integer, DensityOption> unique = new LinkedHashMap<>();
        for (int pct : DPI_PERCENTS) {
            int dpi = dpiForPercent(pct);
            boolean isNativeDefault = (dpi == nativeDpi);
            String label = isNativeDefault
                    ? pct + "% · " + dpi + " DPI (" + defaultLabel + ")"
                    : pct + "% · " + dpi + " DPI";
            unique.putIfAbsent(dpi, new DensityOption(label, dpi, isNativeDefault));
        }
        if (nativeDpi > 0 && !unique.containsKey(nativeDpi)) {
            int nativePct = Math.max(1, roundedPercentForDpi(nativeDpi));
            unique.put(nativeDpi, new DensityOption(
                    nativePct + "% · " + nativeDpi + " DPI (" + defaultLabel + ")", 0, true));
        }
        if (activeCustomDpi > 0 && !unique.containsKey(activeCustomDpi)) {
            int pct = Math.max(1, roundedPercentForDpi(activeCustomDpi));
            unique.put(activeCustomDpi, new DensityOption(pct + "% · " + activeCustomDpi + " DPI", activeCustomDpi, false));
        }
        List<DensityOption> sorted = new ArrayList<>(unique.values());
        sorted.sort(java.util.Comparator.comparingInt(o -> o.density() == 0 ? nativeDpi : o.density()));
        return sorted;
    }

    static int selectDensityIndex(List<DensityOption> options, int targetDpi) {
        if (options == null || options.isEmpty()) return 0;
        int defaultIndex = 0;
        for (int i = 0; i < options.size(); i++) {
            DensityOption opt = options.get(i);
            if (targetDpi == 0 && (opt.density() == 0 || opt.isDefault())) return i;
            if (targetDpi > 0 && opt.density() == targetDpi) return i;
            if (opt.density() == 0 || opt.isDefault()) defaultIndex = i;
        }
        return defaultIndex;
    }

    private static int roundEven(int value) {
        return (value + 1) & ~1;
    }
}
