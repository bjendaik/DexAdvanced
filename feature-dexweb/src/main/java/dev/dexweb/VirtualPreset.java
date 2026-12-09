package dev.dexweb;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

record VirtualPreset(VirtualResolution resolution, int dpi) {
    static final int DEFAULT_DPI = 240;

    private static final List<Integer> DENSITIES = List.of(180, 204, DEFAULT_DPI, 276, 312, 360, 420, 480, 540, 600, 640);

    static List<Integer> densities(VirtualResolution size) {
        // Keep the shorter side at least 320 dp, so desktop controls remain usable.
        int limit = Math.min(size.width(), size.height()) / 2;
        return DENSITIES.stream().filter(density -> density <= limit).collect(Collectors.toList());
    }

    static VirtualPreset requireSupported(int width, int height, int density) {
        var size = VirtualResolution.requireSupported(width, height);
        if (!densities(size).contains(density)) throw new IllegalArgumentException("Unsupported virtual display DPI: " + density);
        return new VirtualPreset(size, density);
    }

    static VirtualPreset restore(int width, int height, int density) {
        var size = VirtualResolution.restore(width, height);
        return new VirtualPreset(size, densities(size).contains(density) ? density : DEFAULT_DPI);
    }

    VirtualPreset withResolution(VirtualResolution size) {
        var allowed = densities(size);
        return new VirtualPreset(size, Math.min(dpi, allowed.get(allowed.size() - 1)));
    }

    static List<VirtualResolution> resolutionsAtDpi(VirtualResolution.Ratio ratio, int dpi) {
        return ratio.resolutions.stream().filter(size -> densities(size).contains(dpi)).collect(Collectors.toList());
    }

    static VirtualPreset atFixedDpi(VirtualResolution.Ratio ratio, int height, int dpi) {
        VirtualResolution size = resolutionsAtDpi(ratio, dpi).stream()
                .min(Comparator.comparingInt(option -> Math.abs(option.height() - height)))
                .orElseThrow();
        return new VirtualPreset(size, dpi);
    }

    int width() { return resolution.width(); }
    int height() { return resolution.height(); }
}
