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
        return parsePanelModes(dynamicDisplayInfo(physical));
    }

    static List<PanelMode> parsePanelModes(Object info) throws Exception {
        if (info == null) throw new IllegalStateException("SurfaceControl không trả về thông tin panel");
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

    private static Object dynamicDisplayInfo(String physical) throws Exception {
        long id = Long.parseUnsignedLong(physical);
        try {
            return HiddenApi.call(null, SURFACE, "getDynamicDisplayInfo", new Class<?>[]{long.class}, id);
        } catch (NoSuchMethodException fallback) {
            IBinder token = token(physical);
            return HiddenApi.call(null, SURFACE, "getDynamicDisplayInfo", new Class<?>[]{IBinder.class}, token);
        }
    }

    static Policy forPanelMode(PanelMode mode) {
        return forPanelMode(mode, false);
    }

    static Policy forPanelMode(PanelMode mode, boolean legacy) {
        return forPanelModeAndRenderRate(mode, mode.timing().hz(), legacy);
    }

    static Policy forPanelModeAndRenderRate(PanelMode mode, float renderHz, boolean legacy) {
        return forPanelModeAndRenderRange(mode, renderHz - .5f, renderHz + .5f, legacy);
    }

    static Policy forPanelModeAndRenderRange(PanelMode mode, float renderMinHz, float renderMaxHz, boolean legacy) {
        int physMin = Float.floatToIntBits(mode.timing().hz() - .5f);
        int physMax = Float.floatToIntBits(mode.timing().hz() + .5f);
        int rendMin = Float.floatToIntBits(Math.max(0f, renderMinHz));
        int rendMax = Float.floatToIntBits(Math.max(Math.max(0f, renderMinHz), renderMaxHz));
        return legacy
                ? new Policy(mode.id(), List.of(physMin, physMax, physMin, physMax), true)
                : new Policy(mode.id(), List.of(
                        physMin, physMax, rendMin, rendMax,
                        physMin, physMax, rendMin, rendMax), false);
    }

    static String formatSummary(Policy policy) {
        if (policy == null) return "null";
        if (policy.legacy() && policy.bounds().size() >= 4) {
            return String.format(java.util.Locale.US, "L mode=%d p=%.1f..%.1f a=%.1f..%.1f",
                    policy.mode(),
                    Float.intBitsToFloat(policy.bounds().get(0)),
                    Float.intBitsToFloat(policy.bounds().get(1)),
                    Float.intBitsToFloat(policy.bounds().get(2)),
                    Float.intBitsToFloat(policy.bounds().get(3)));
        }
        if (policy.bounds().size() >= 8) {
            return String.format(java.util.Locale.US, "M mode=%d p=%.1f..%.1f r=%.1f..%.1f ap=%.1f..%.1f ar=%.1f..%.1f",
                    policy.mode(),
                    Float.intBitsToFloat(policy.bounds().get(0)),
                    Float.intBitsToFloat(policy.bounds().get(1)),
                    Float.intBitsToFloat(policy.bounds().get(2)),
                    Float.intBitsToFloat(policy.bounds().get(3)),
                    Float.intBitsToFloat(policy.bounds().get(4)),
                    Float.intBitsToFloat(policy.bounds().get(5)),
                    Float.intBitsToFloat(policy.bounds().get(6)),
                    Float.intBitsToFloat(policy.bounds().get(7)));
        }
        return "mode=" + policy.mode() + " len=" + policy.bounds().size();
    }

    static boolean matchesPolicyOrRenderRate(Policy actual, Policy expected, int targetHz) {
        if (actual == null || expected == null) return false;
        if (actual.equals(expected)) return true;
        if (actual.mode() != expected.mode() || actual.legacy() != expected.legacy()) return false;
        int minIdx = actual.legacy() ? 2 : 6;
        int maxIdx = actual.legacy() ? 3 : 7;
        if (actual.bounds().size() <= maxIdx) return false;
        float actualMin = Float.intBitsToFloat(actual.bounds().get(minIdx));
        float actualMax = Float.intBitsToFloat(actual.bounds().get(maxIdx));
        return Math.abs(actualMax - targetHz) <= 0.6f && actualMin <= targetHz + 0.6f;
    }

    static boolean matchesPhysicalRange(Policy actual, float expectedPhysicalHz) {
        if (actual == null || actual.legacy() || actual.bounds().size() < 2) return false;
        float physMin = Float.intBitsToFloat(actual.bounds().get(0));
        float physMax = Float.intBitsToFloat(actual.bounds().get(1));
        return Math.abs(physMin - expectedPhysicalHz) <= 0.6f
                && Math.abs(physMax - expectedPhysicalHz) <= 0.6f;
    }

    static boolean supportsRenderRateRanges(String physical) {
        try {
            Object specs = specs(token(physical));
            return hasModernRanges(specs);
        } catch (Exception ignored) {
            return false;
        }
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
    record Policy(int mode, List<Integer> bounds, boolean legacy) {
        Policy(int mode, List<Integer> bounds) {
            this(mode, bounds, bounds.size() == 4);
        }

        Policy {
            bounds = List.copyOf(bounds);
        }

        String encode() {
            String raw = bounds.stream().map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(","));
            return (legacy ? "L:" : "") + mode + ":" + raw;
        }

        static Policy decode(String text) {
            if (text == null || text.isEmpty()) throw new IllegalArgumentException("Chính sách Hz trống");
            boolean explicitLegacy = false;
            boolean explicitModern = false;
            String body = text;
            if (body.startsWith("L:")) {
                explicitLegacy = true;
                body = body.substring(2);
            } else if (body.startsWith("M:")) {
                explicitModern = true;
                body = body.substring(2);
            }
            String[] fields = body.split(":", 2);
            if (fields.length != 2) throw new IllegalArgumentException("Chính sách Hz không hợp lệ");
            var bounds = new ArrayList<Integer>();
            for (String number : fields[1].split(",")) bounds.add(Integer.parseInt(number));
            boolean isLegacy = explicitLegacy || (!explicitModern && bounds.size() == 4);
            int expected = isLegacy ? 4 : 8;
            if (bounds.size() != expected) throw new IllegalArgumentException("Chính sách Hz không hợp lệ");
            return new Policy(Integer.parseInt(fields[0]), bounds, isLegacy);
        }
    }

    static Policy read(String physical) throws Exception {
        return readFromSpecs(specs(token(physical)));
    }

    static Policy readFromSpecs(Object specs) throws Exception {
        int mode = readDefaultMode(specs);
        if (hasModernRanges(specs)) {
            var bounds = new ArrayList<Integer>(8);
            for (String group : GROUPS) {
                for (String kind : KINDS) {
                    Object range = HiddenApi.field(HiddenApi.field(specs, group), kind);
                    for (String bound : BOUNDS) bounds.add(Float.floatToIntBits((float) HiddenApi.field(range, bound)));
                }
            }
            return new Policy(mode, bounds, false);
        }
        if (hasLegacyRanges(specs)) {
            var bounds = new ArrayList<Integer>(4);
            bounds.add(Float.floatToIntBits((float) HiddenApi.field(specs, "primaryRefreshRateMin")));
            bounds.add(Float.floatToIntBits((float) HiddenApi.field(specs, "primaryRefreshRateMax")));
            bounds.add(Float.floatToIntBits((float) HiddenApi.field(specs, "appRequestRefreshRateMin")));
            bounds.add(Float.floatToIntBits((float) HiddenApi.field(specs, "appRequestRefreshRateMax")));
            return new Policy(mode, bounds, true);
        }
        throw new IllegalStateException("Firmware dùng cấu trúc DesiredDisplayModeSpecs không hỗ trợ");
    }

    static void applyToSpecs(Object specs, Policy policy) throws Exception {
        writeDefaultMode(specs, policy.mode());
        if (hasModernRanges(specs)) {
            List<Integer> b = policy.legacy()
                    ? List.of(policy.bounds().get(0), policy.bounds().get(1),
                              policy.bounds().get(0), policy.bounds().get(1),
                              policy.bounds().get(2), policy.bounds().get(3),
                              policy.bounds().get(2), policy.bounds().get(3))
                    : policy.bounds();
            int i = 0;
            for (String group : GROUPS) {
                for (String kind : KINDS) {
                    Object range = HiddenApi.field(HiddenApi.field(specs, group), kind);
                    for (String bound : BOUNDS) {
                        range.getClass().getField(bound).setFloat(range, Float.intBitsToFloat(b.get(i++)));
                    }
                }
            }
            return;
        }
        if (hasLegacyRanges(specs)) {
            List<Integer> b = policy.legacy()
                    ? policy.bounds()
                    : List.of(policy.bounds().get(0), policy.bounds().get(1),
                              policy.bounds().get(4), policy.bounds().get(5));
            specs.getClass().getField("primaryRefreshRateMin").setFloat(specs, Float.intBitsToFloat(b.get(0)));
            specs.getClass().getField("primaryRefreshRateMax").setFloat(specs, Float.intBitsToFloat(b.get(1)));
            specs.getClass().getField("appRequestRefreshRateMin").setFloat(specs, Float.intBitsToFloat(b.get(2)));
            specs.getClass().getField("appRequestRefreshRateMax").setFloat(specs, Float.intBitsToFloat(b.get(3)));
            return;
        }
        throw new IllegalStateException("Firmware dùng cấu trúc DesiredDisplayModeSpecs không hỗ trợ");
    }

    private static boolean hasField(Object target, String name) {
        try {
            target.getClass().getField(name);
            return true;
        } catch (NoSuchFieldException ignored) {
            return false;
        }
    }

    static boolean hasModernRanges(Object specs) {
        return specs != null && hasField(specs, "primaryRanges") && hasField(specs, "appRequestRanges");
    }

    static boolean hasLegacyRanges(Object specs) {
        return specs != null
                && hasField(specs, "primaryRefreshRateMin")
                && hasField(specs, "primaryRefreshRateMax")
                && hasField(specs, "appRequestRefreshRateMin")
                && hasField(specs, "appRequestRefreshRateMax");
    }

    private static int readDefaultMode(Object specs) throws Exception {
        try { return (int) HiddenApi.field(specs, "defaultMode"); }
        catch (NoSuchFieldException fallback) { return (int) HiddenApi.field(specs, "defaultConfig"); }
    }

    private static void writeDefaultMode(Object specs, int mode) throws Exception {
        try { specs.getClass().getField("defaultMode").setInt(specs, mode); }
        catch (NoSuchFieldException fallback) { specs.getClass().getField("defaultConfig").setInt(specs, mode); }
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
