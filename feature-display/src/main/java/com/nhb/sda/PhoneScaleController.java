package com.nhb.sda;

import android.graphics.Point;
import android.view.Display;

import static com.nhb.sda.DexScaleController.WMS;

final class PhoneScaleController {
    record Config(int width, int height, int dpi) {
        boolean matches(DexScaleController.Info info) {
            return info.baseWidth() == (width == 0 ? info.initWidth() : width)
                    && info.baseHeight() == (height == 0 ? info.initHeight() : height)
                    && info.baseDpi() == (dpi == 0 ? info.initDpi() : dpi);
        }
    }

    private PhoneScaleController() {}

    private static int user() throws Exception {
        return (int) HiddenApi.call(null, "android.app.ActivityManager", "getCurrentUser", new Class<?>[0]);
    }

    private static DexScaleController.Info read(Object service) throws Exception {
        int id = Display.DEFAULT_DISPLAY;
        Point initial = new Point(), current = new Point();
        var sizeArgs = new Class<?>[]{int.class, Point.class};
        HiddenApi.call(service, WMS, "getInitialDisplaySize", sizeArgs, id, initial);
        HiddenApi.call(service, WMS, "getBaseDisplaySize", sizeArgs, id, current);
        var densityArgs = new Class<?>[]{int.class};
        int originalDpi = (int) HiddenApi.call(service, WMS, "getInitialDisplayDensity", densityArgs, id);
        int dpi = (int) HiddenApi.call(service, WMS, "getBaseDisplayDensity", densityArgs, id);
        if (initial.x <= 0 || initial.y <= 0 || current.x <= 0 || current.y <= 0 || originalDpi <= 0 || dpi <= 0) {
            throw new IllegalStateException("Chưa đọc được kích thước và DPI của màn hình điện thoại");
        }
        return new DexScaleController.Info(initial.x, initial.y, current.x, current.y, originalDpi, dpi);
    }

    static void apply(Config target, int userId) throws Exception {
        if (user() != userId) throw new IllegalStateException("Người dùng Android hiện tại đã thay đổi");
        Object service = DexScaleController.wm();
        int id = Display.DEFAULT_DISPLAY;
        var before = read(service);
        int targetW = target.width() == 0 ? before.initWidth() : target.width();
        int targetH = target.height() == 0 ? before.initHeight() : target.height();
        if (before.baseWidth() != targetW || before.baseHeight() != targetH) {
            if (target.width() == 0) {
                HiddenApi.call(service, WMS, "clearForcedDisplaySize", new Class<?>[]{int.class}, id);
            } else {
                HiddenApi.call(service, WMS, "setForcedDisplaySize",
                        new Class<?>[]{int.class, int.class, int.class}, id, target.width(), target.height());
            }
        }
        if (before.baseDpi() != (target.dpi() == 0 ? before.initDpi() : target.dpi())) {
            if (target.dpi() == 0) {
                HiddenApi.call(service, WMS, "clearForcedDisplayDensityForUser",
                        new Class<?>[]{int.class, int.class}, id, userId);
            } else {
                HiddenApi.call(service, WMS, "setForcedDisplayDensityForUser",
                        new Class<?>[]{int.class, int.class, int.class}, id, target.dpi(), userId);
            }
        }
        if (!target.matches(read(service))) {
            throw new IllegalStateException("Android chưa áp dụng kích thước hoặc DPI màn hình điện thoại");
        }
    }
}
