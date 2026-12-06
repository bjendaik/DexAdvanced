package com.nhb.sda;

import android.os.IBinder;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;

final class AppPacingController {
    private static final String SURFACE = "android.view.SurfaceControl";
    private static final String[] GROUPS = {"primaryRanges", "appRequestRanges"};
    private static final String[] KINDS = {"physical", "render"};
    private static final String[] BOUNDS = {"min", "max"};

    record PanelMode(int id, ModeSpec timing) {}

    static List<PanelMode> panelModes(String physical) throws Exception {
        long id = Long.parseUnsignedLong(physical);
        Object info;
        try {
            info = HiddenApi.call(null, SURFACE, "getDynamicDisplayInfo", new Class<?>[]{long.class}, id);
        } catch (NoSuchMethodException e) {
            info = HiddenApi.call(null, SURFACE, "getDynamicDisplayInfo", new Class<?>[]{IBinder.class}, token(physical));
        }
        Object modes = HiddenApi.field(info, "supportedDisplayModes");
        var result = new ArrayList<PanelMode>();
        for (int i = 0; i < Array.getLength(modes); i++) {
            Object m = Array.get(modes, i);
            float hz;
            try { hz = (float) HiddenApi.field(m, "peakRefreshRate"); }
            catch (NoSuchFieldException ignored) { hz = (float) HiddenApi.field(m, "refreshRate"); }
            result.add(new PanelMode((int) HiddenApi.field(m, "id"), new ModeSpec(
                    (int) HiddenApi.field(m, "width"), (int) HiddenApi.field(m, "height"), hz)));
        }
        return result;
    }

    static Policy forPanelMode(PanelMode mode) {
        int min = Float.floatToIntBits(mode.timing().hz() - .5f);
        int max = Float.floatToIntBits(mode.timing().hz() + .5f);
        return new Policy(mode.id(), List.of(min, max, min, max, min, max, min, max));
    }

    record Backup(String externalIdentity, String panelPhysical, Policy original, Policy applied, int appHz,
                  String wiredDisplay, Backup beforeWired) {}

    static Backup phoneChange(Backup previous, String identity, String panelPhysical, Policy original,
                              Policy applied, int appHz, String wiredDisplay) {
        Backup beforeWired = previous == null || wiredDisplay.isEmpty() ? null
                : previous.wiredDisplay().isEmpty() ? previous : previous.beforeWired();
        return new Backup(identity, panelPhysical, previous == null ? original : previous.original(),
                applied, appHz, wiredDisplay, beforeWired);
    }

    // Encode float bounds as raw bits so unbounded ranges survive the recovery journal.
    record Policy(int mode, List<Integer> bounds) {
        String encode() {
            return mode + ":" + bounds.stream().map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(","));
        }

        static Policy decode(String text) {
            String[] fields = text.split(":", 2);
            var bounds = new ArrayList<Integer>();
            for (String number : fields[1].split(",")) bounds.add(Integer.parseInt(number));
            if (bounds.size() != 8) throw new IllegalArgumentException("Chính sách Hz không hợp lệ");
            return new Policy(Integer.parseInt(fields[0]), bounds);
        }

    }

    static Policy read(String physical) throws Exception {
        return readFromSpecs(specs(token(physical)));
    }

    static Policy readFromSpecs(Object specs) throws Exception {
        var bounds = new ArrayList<Integer>(8);
        try {
            for (String group : GROUPS) {
                for (String kind : KINDS) {
                    Object range = HiddenApi.field(HiddenApi.field(specs, group), kind);
                    for (String bound : BOUNDS) bounds.add(Float.floatToIntBits((float) HiddenApi.field(range, bound)));
                }
            }
        } catch (NoSuchFieldException legacyLayout) {
            // Android 12/13 (API 31-33) uses flat primaryRefreshRateMin/Max and appRequestRefreshRateMin/Max fields.
            int pMin = Float.floatToIntBits((float) HiddenApi.field(specs, "primaryRefreshRateMin"));
            int pMax = Float.floatToIntBits((float) HiddenApi.field(specs, "primaryRefreshRateMax"));
            int aMin = Float.floatToIntBits((float) HiddenApi.field(specs, "appRequestRefreshRateMin"));
            int aMax = Float.floatToIntBits((float) HiddenApi.field(specs, "appRequestRefreshRateMax"));
            bounds.clear();
            bounds.add(pMin); bounds.add(pMax); bounds.add(pMin); bounds.add(pMax);
            bounds.add(aMin); bounds.add(aMax); bounds.add(aMin); bounds.add(aMax);
        }
        return new Policy((int) HiddenApi.field(specs, "defaultMode"), bounds);
    }

    static void applyToSpecs(Object specs, Policy policy) throws Exception {
        specs.getClass().getField("defaultMode").setInt(specs, policy.mode);
        try {
            HiddenApi.field(specs, GROUPS[0]);
            int i = 0;
            for (String group : GROUPS) {
                for (String kind : KINDS) {
                    Object range = HiddenApi.field(HiddenApi.field(specs, group), kind);
                    for (String bound : BOUNDS) {
                        range.getClass().getField(bound).setFloat(range, Float.intBitsToFloat(policy.bounds.get(i++)));
                    }
                }
            }
        } catch (NoSuchFieldException legacyLayout) {
            specs.getClass().getField("primaryRefreshRateMin").setFloat(specs, Float.intBitsToFloat(policy.bounds.get(0)));
            specs.getClass().getField("primaryRefreshRateMax").setFloat(specs, Float.intBitsToFloat(policy.bounds.get(1)));
            specs.getClass().getField("appRequestRefreshRateMin").setFloat(specs, Float.intBitsToFloat(policy.bounds.get(4)));
            specs.getClass().getField("appRequestRefreshRateMax").setFloat(specs, Float.intBitsToFloat(policy.bounds.get(5)));
        }
    }

    static void write(String physical, Policy policy) throws Exception {
        IBinder token = token(physical);
        Object specs = specs(token);
        applyToSpecs(specs, policy);
        var surface = Class.forName(SURFACE);
        for (var method : surface.getMethods()) {
            if (!method.getName().equals("setDesiredDisplayModeSpecs") || method.getParameterCount() != 2
                    || method.getParameterTypes()[0] != IBinder.class) continue;
            Class<?> type = method.getParameterTypes()[1];
            Object arg = specs;
            if (type.isArray() && type.getComponentType() == specs.getClass()) {
                arg = Array.newInstance(specs.getClass(), 1);
                Array.set(arg, 0, specs);
            } else if (type != specs.getClass()) continue;
            if (Boolean.FALSE.equals(method.invoke(null, token, arg))) {
                throw new IllegalStateException("SurfaceFlinger từ chối chính sách nhịp vẽ");
            }
            return;
        }
        throw new IllegalStateException("Firmware thiếu API ghi chính sách nhịp vẽ");
    }

    private static Object specs(IBinder token) throws Exception {
        Object specs = HiddenApi.call(null, SURFACE, "getDesiredDisplayModeSpecs", new Class<?>[]{IBinder.class}, token);
        if (specs == null) throw new IllegalStateException("SurfaceFlinger không trả về chính sách");
        return specs;
    }

    private static IBinder token(String physical) throws Exception {
        IBinder token = (IBinder) HiddenApi.call(null, SURFACE, "getPhysicalDisplayToken",
                new Class<?>[]{long.class}, Long.parseUnsignedLong(physical));
        if (token == null) throw new IllegalStateException("Màn hình điện thoại không còn khả dụng");
        return token;
    }
}
