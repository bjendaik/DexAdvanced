package dev.dexweb;

enum VirtualResolution {
    HD(1280, 720),
    HD_PLUS(1600, 900),
    FULL_HD(1920, 1080),
    QHD(2560, 1440);

    final int width;
    final int height;

    VirtualResolution(int width, int height) {
        this.width = width;
        this.height = height;
    }

    static VirtualResolution fromWidth(int width) {
        for (VirtualResolution resolution : values()) {
            if (resolution.width == width) return resolution;
        }
        throw new IllegalArgumentException("Độ phân giải virtual display không hỗ trợ: " + width);
    }

    @Override public String toString() {
        return width + " × " + height;
    }
}
