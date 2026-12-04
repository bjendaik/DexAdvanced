package dev.dexweb;

import java.util.List;

record VirtualResolution(int width, int height) {
    static final VirtualResolution DEFAULT = new VirtualResolution(1920, 1080);

    enum Ratio {
        WIDE("16:9",
                new VirtualResolution(1280, 720), new VirtualResolution(1600, 900), DEFAULT,
                new VirtualResolution(2560, 1440), new VirtualResolution(3200, 1800),
                new VirtualResolution(3840, 2160)),
        WIDE_TALL("16:10",
                new VirtualResolution(1280, 800), new VirtualResolution(1440, 900),
                new VirtualResolution(1680, 1050), new VirtualResolution(1920, 1200),
                new VirtualResolution(2560, 1600), new VirtualResolution(2880, 1800),
                new VirtualResolution(3200, 2000), new VirtualResolution(3840, 2400)),
        CLASSIC("4:3",
                new VirtualResolution(960, 720), new VirtualResolution(1024, 768),
                new VirtualResolution(1280, 960), new VirtualResolution(1440, 1080),
                new VirtualResolution(1600, 1200), new VirtualResolution(1920, 1440),
                new VirtualResolution(2048, 1536), new VirtualResolution(2880, 2160)),
        PHOTO("3:2",
                new VirtualResolution(1080, 720), new VirtualResolution(1440, 960),
                new VirtualResolution(1620, 1080), new VirtualResolution(1920, 1280),
                new VirtualResolution(2160, 1440), new VirtualResolution(2880, 1920),
                new VirtualResolution(3240, 2160)),
        NEAR_SQUARE("5:4",
                new VirtualResolution(900, 720), new VirtualResolution(1280, 1024),
                new VirtualResolution(1600, 1280), new VirtualResolution(1800, 1440),
                new VirtualResolution(2700, 2160)),
        SQUARE("1:1",
                new VirtualResolution(720, 720), new VirtualResolution(1080, 1080),
                new VirtualResolution(1440, 1440), new VirtualResolution(2160, 2160)),
        DCI("17:9 (DCI)",
                new VirtualResolution(1360, 720), new VirtualResolution(2048, 1080),
                new VirtualResolution(4096, 2160)),
        DOUBLE_WIDE("2:1",
                new VirtualResolution(1440, 720), new VirtualResolution(1920, 960),
                new VirtualResolution(2160, 1080), new VirtualResolution(2880, 1440),
                new VirtualResolution(3840, 1920)),
        ULTRAWIDE("21:9",
                new VirtualResolution(1680, 720), new VirtualResolution(2560, 1080),
                new VirtualResolution(3440, 1440), new VirtualResolution(3840, 1600)),
        SUPER_WIDE("32:9",
                new VirtualResolution(2560, 720), new VirtualResolution(3840, 1080)),
        SUPER_WIDE_TALL("32:10",
                new VirtualResolution(2560, 800), new VirtualResolution(3840, 1200));

        private final String label;
        final List<VirtualResolution> resolutions;

        Ratio(String label, VirtualResolution... resolutions) {
            this.label = label;
            this.resolutions = List.of(resolutions);
        }

        @Override public String toString() { return label; }
    }

    static VirtualResolution restore(int width, int height) {
        // Releases through 0.4.16 saved only the width of a 16:9 preset.
        if (height == 0) {
            for (VirtualResolution option : Ratio.WIDE.resolutions) {
                if (option.width == width) return option;
            }
            return DEFAULT;
        }
        VirtualResolution saved = new VirtualResolution(width, height);
        return saved.ratio() == null ? DEFAULT : saved;
    }

    static VirtualResolution requireSupported(int width, int height) {
        VirtualResolution selected = new VirtualResolution(width, height);
        if (selected.ratio() == null) {
            throw new IllegalArgumentException("Độ phân giải virtual display không hỗ trợ: " + selected);
        }
        return selected;
    }

    Ratio ratio() {
        for (Ratio ratio : Ratio.values()) {
            if (ratio.resolutions.contains(this)) return ratio;
        }
        return null;
    }

    @Override public String toString() {
        String size = width + " × " + height;
        if (width == 3840 && height == 2160) return size + " (4K UHD)";
        if (width == 3840 && height == 2400) return size + " (4K+)";
        if (width == 4096 && height == 2160) return size + " (4K DCI)";
        return size;
    }
}
