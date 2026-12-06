package com.nhb.sda;

import java.util.Comparator;
import java.util.List;

final class DisplayOptions {
    private DisplayOptions() {}

    static List<ModeSpec> compatible(List<ModeSpec> modes, int width, int height) {
        return modes.stream().filter(m -> m.width() == width && m.height() == height)
                .distinct().sorted(Comparator.comparingDouble(ModeSpec::hz)).collect(java.util.stream.Collectors.toList());
    }

    static ModeSpec choose(List<ModeSpec> available, ModeSpec active, ModeSpec saved, boolean allowResolution) {
        if (active == null) return null;
        if (saved != null) {
            if (!allowResolution && (saved.width() != active.width() || saved.height() != active.height())) return active;
            return available.stream().filter(saved::near).findFirst().orElse(active);
        }
        return available.stream().filter(m -> m.width() == active.width() && m.height() == active.height())
                .max(Comparator.comparingDouble(ModeSpec::hz)).orElse(null);
    }

    static String rateLabel(float hz, String defaultLabel) {
        String formatted = RefreshRateMonitor.hz(hz) + " Hz";
        if (defaultLabel != null && !defaultLabel.isEmpty() && Math.abs(hz - 60f) < 0.5f) {
            return formatted + " (" + defaultLabel + ")";
        }
        return formatted;
    }

    static ModeSpec pickerMode(List<ModeSpec> available, ModeSpec active, ModeSpec draft) {
        if (draft != null && available.contains(draft)) return draft;
        if (active == null) return null;
        if (available.contains(active)) return active;
        return available.stream().filter(active::near).findFirst().orElse(null);
    }

}
