package com.nhb.sda;

import android.os.Bundle;

final class BrightnessController {
    private final DDCController ddc;
    private final DisplayDetectionManager displays;

    BrightnessController(DDCController ddc, DisplayDetectionManager displays) {
        this.ddc = ddc;
        this.displays = displays;
    }

    static boolean supportsTarget(int id, int type, String physical, String identity) {
        return id > 0 && type == DisplayDetectionManager.EXTERNAL && !physical.isEmpty() && !identity.isEmpty();
    }

    Reading read(DisplayDetectionManager.Screen screen) throws Exception {
        if (!supportsTarget(screen.id, screen.type, screen.physical, screen.identity)) {
            throw new IllegalStateException("Độ sáng yêu cầu màn hình vật lý có định danh đã xác minh");
        }
        String node = ddc.node(screen);
        if (node != null) {
            DDCController.Value value = DDCController.read(node, -1);
            if (value != null) return new Reading(node, value.current(), 0, value.max(), "DDC/CI VCP 0x10");
        }
        Object manager = HiddenApi.service("display", DisplayDetectionManager.DMS);
        Object info = HiddenApi.call(manager, DisplayDetectionManager.DMS, "getBrightnessInfo",
                new Class<?>[]{int.class}, screen.id);
        if (info == null) throw new IllegalStateException("Không có DDC/CI truy cập được hoặc API độ sáng theo màn hình");
        float min = (float) HiddenApi.field(info, "brightnessMinimum");
        float max = (float) HiddenApi.field(info, "brightnessMaximum");
        float value = (float) HiddenApi.call(manager, DisplayDetectionManager.DMS, "getBrightness",
                new Class<?>[]{int.class}, screen.id);
        if (!(Float.isFinite(value) && min >= 0 && max > min && max <= 1 && value >= min && value <= max)) {
            throw new IllegalStateException("API độ sáng không trả về giá trị hợp lệ cho màn hình ngoài");
        }
        return new Reading(null, value, min, max, "API DisplayManager theo Display ID");
    }

    Reading write(DisplayDetectionManager.Screen screen, Reading baseline, float value) throws Exception {
        DisplayDetectionManager.Screen current = displays.external(screen.id, screen.identity);
        if (current == null || !current.physical.equals(screen.physical)) {
            throw new IllegalStateException("Màn hình đích đã thay đổi trước khi ghi độ sáng");
        }
        Reading now = read(current);
        if (!now.source.equals(baseline.source) || !java.util.Objects.equals(now.node, baseline.node)
                || value < now.min || value > now.max) {
            throw new IllegalStateException("Đường điều khiển độ sáng đã thay đổi");
        }
        if (now.node != null) {
            DDCController.Value result = DDCController.read(now.node, Math.round(value));
            if (result == null || Math.abs(result.current() - value) > 1) {
                throw new IllegalStateException("Màn hình không xác nhận giá trị VCP đã yêu cầu");
            }
            return new Reading(now.node, result.current(), 0, result.max(), now.source);
        }
        Object manager = HiddenApi.service("display", DisplayDetectionManager.DMS);
        HiddenApi.call(manager, DisplayDetectionManager.DMS, "setBrightness",
                new Class<?>[]{int.class, float.class}, screen.id, value);
        DisplayDetectionManager.Screen updated = displays.external(screen.id, screen.identity);
        if (updated == null || !updated.physical.equals(screen.physical)) {
            throw new IllegalStateException("Màn hình đích đã ngắt hoặc thay đổi sau khi ghi độ sáng");
        }
        Reading verified = read(updated);
        if (!verified.source.equals(now.source) || Math.abs(verified.value - value) > 0.015f) {
            throw new IllegalStateException("Android không xác nhận độ sáng đã yêu cầu");
        }
        return verified;
    }

    record Reading(String node, float value, float min, float max, String source) {
        float raw(int percent) { return min + (max - min) * percent / 100f; }
        Bundle bundle() {
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putInt("percent", Math.round(100 * (value - min) / (max - min)));
            out.putString("message", source);
            return out;
        }
    }
}
