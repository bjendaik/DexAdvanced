package com.nhb.sda;

import android.view.Display;

record ModeSpec(int width, int height, float hz) {
    static ModeSpec of(Display.Mode mode) {
        return mode == null ? null : new ModeSpec(mode.getPhysicalWidth(), mode.getPhysicalHeight(),
                mode.getRefreshRate());
    }

    boolean isValid() {
        return width > 0 && height > 0 && Float.isFinite(hz) && hz > 0;
    }

    boolean isDefaultSentinel() { return width == -1 && height == -1 && hz == 0; }

    boolean near(ModeSpec other) {
        return other != null && width == other.width && height == other.height && Math.abs(hz - other.hz) < 0.025f;
    }

    String encode() { return width + "x" + height + "@" + hz; }

    static ModeSpec parse(String value) {
        if (value == null || value.isEmpty()) return null;
        String[] fields = value.split("[x@]", -1);
        if (fields.length != 3) throw new IllegalArgumentException("Mode không hợp lệ");
        return new ModeSpec(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]), Float.parseFloat(fields[2]));
    }

    static ModeSpec tryParse(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            ModeSpec parsed = parse(value.trim());
            return parsed != null && parsed.isValid() ? parsed : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
