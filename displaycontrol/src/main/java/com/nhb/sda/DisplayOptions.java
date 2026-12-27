package com.nhb.sda;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

final class DisplayOptions {
    private DisplayOptions() {}

    static List<ModeSpec> compatible(List<ModeSpec> modes, int width, int height) {
        return modes.stream().filter(m -> m.width() == width && m.height() == height)
                .distinct().sorted(Comparator.comparingDouble(ModeSpec::hz)).collect(java.util.stream.Collectors.toList());
    }

    /**
     * Filters real phone-panel hardware modes to the panel's active resolution and refresh rates
     * that fit within the connected external monitor's physical signal Hz.
     */
    static List<AppPacingController.PanelMode> compatiblePanelModesForExternal(
            List<AppPacingController.PanelMode> panelModes,
            ModeSpec currentPanelActive,
            ModeSpec externalSignal) {
        if (panelModes == null || panelModes.isEmpty() || currentPanelActive == null || externalSignal == null) {
            return List.of();
        }
        int targetW = currentPanelActive.width();
        int targetH = currentPanelActive.height();
        float ceilingHz = externalSignal.hz() > 0 && Float.isFinite(externalSignal.hz())
                ? externalSignal.hz() + 0.5f : Float.MAX_VALUE;
        var grouped = new LinkedHashMap<Integer, AppPacingController.PanelMode>();
        AppPacingController.PanelMode lowestAtResolution = null;
        for (var pm : panelModes) {
            if (pm == null || pm.timing() == null) continue;
            ModeSpec t = pm.timing();
            if (t.width() != targetW || t.height() != targetH || !Float.isFinite(t.hz()) || t.hz() < 49.5f) {
                continue;
            }
            if (lowestAtResolution == null || t.hz() < lowestAtResolution.timing().hz()) {
                lowestAtResolution = pm;
            }
            if (t.hz() > ceilingHz) continue;
            int bucket = Math.round(t.hz());
            var prev = grouped.get(bucket);
            if (prev == null) {
                grouped.put(bucket, pm);
            } else {
                boolean curIsActive = t.near(currentPanelActive);
                boolean prevIsActive = prev.timing().near(currentPanelActive);
                if (curIsActive && !prevIsActive) {
                    grouped.put(bucket, pm);
                } else if (!prevIsActive) {
                    float prevErr = Math.abs(prev.timing().hz() - bucket);
                    float curErr = Math.abs(t.hz() - bucket);
                    if (curErr + 0.001f < prevErr || (Math.abs(curErr - prevErr) <= 0.001f && t.hz() > prev.timing().hz())) {
                        grouped.put(bucket, pm);
                    }
                }
            }
        }
        if (grouped.isEmpty() && lowestAtResolution != null) {
            grouped.put(Math.round(lowestAtResolution.timing().hz()), lowestAtResolution);
        }
        var out = new ArrayList<>(grouped.values());
        out.sort(Comparator.comparingDouble(pm -> pm.timing().hz()));
        return out;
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
        if (draft != null) {
            if (available.contains(draft)) return draft;
            ModeSpec nearDraft = available.stream().filter(draft::near).findFirst().orElse(null);
            if (nearDraft != null) return nearDraft;
        }
        if (active == null) return null;
        if (available.contains(active)) return active;
        return available.stream().filter(active::near).findFirst().orElse(null);
    }

    static int ratePickerIndex(List<ModeSpec> rates, ModeSpec preferred, ModeSpec active, boolean phone) {
        int index = findModeIndex(rates, preferred);
        if (index < 0 && active != null) index = findModeIndex(rates, active);
        if (index >= 0 || !phone || rates.isEmpty()) return index;

        float hz = preferred != null ? preferred.hz() : active != null ? active.hz() : 60;
        int nearest = 0;
        for (int i = 1; i < rates.size(); i++) {
            if (Math.abs(rates.get(i).hz() - hz) < Math.abs(rates.get(nearest).hz() - hz)) nearest = i;
        }
        return nearest;
    }

    private static int findModeIndex(List<ModeSpec> rates, ModeSpec target) {
        if (target == null || rates == null) return -1;
        int exact = rates.indexOf(target);
        if (exact >= 0) return exact;
        for (int i = 0; i < rates.size(); i++) {
            if (target.near(rates.get(i))) return i;
        }
        return -1;
    }
}
