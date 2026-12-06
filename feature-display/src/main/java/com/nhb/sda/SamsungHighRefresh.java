package com.nhb.sda;

import android.view.Display;
import java.util.ArrayList;
import java.util.List;

final class SamsungHighRefresh {
    private static final String MULTITASKING = "com.samsung.android.multiwindow.IMultiTaskingBinder";
    private SamsungHighRefresh() {}

    record Session(String identity, ModeSpec baseline) {
        boolean improved(ModeSpec active) {
            if (active == null || active.width() < baseline.width() || active.height() < baseline.height()
                    || !Float.isFinite(active.hz()) || active.hz() <= 0) return false;
            return active.width() > baseline.width() || active.height() > baseline.height()
                    || active.hz() > baseline.hz() + 0.1f;
        }
    }

    static Object binder() throws Exception {
        Object manager = HiddenApi.call(null, "android.app.ActivityTaskManager", "getService", new Class<?>[0]);
        Object binder = HiddenApi.call(manager, "android.app.IActivityTaskManager",
                "getMultiTaskingBinder", new Class<?>[0]);
        if (!Class.forName(MULTITASKING).isInstance(binder)) {
            throw new IllegalStateException("Không nhận được IMultiTaskingBinder");
        }
        Class.forName(MULTITASKING).getMethod("enableHighResolutionsForExternalDesktop", boolean.class);
        return binder;
    }

    static void set(boolean enabled) throws Exception {
        set(binder(), enabled);
    }

    static void set(Object samsung, boolean enabled) throws Exception {
        HiddenApi.call(samsung, MULTITASKING, "enableHighResolutionsForExternalDesktop",
                new Class<?>[]{boolean.class}, enabled);
    }

    static Boolean queryBinderState() {
        try {
            Object instance = binder();
            for (String name : new String[]{
                    "isHighResolutionsForExternalDesktopEnabled",
                    "getHighResolutionsForExternalDesktopEnabled",
                    "isEnableHighResolutionsForExternalDesktop",
            }) {
                try {
                    Object res = instance.getClass().getMethod(name).invoke(instance);
                    if (res instanceof Boolean enabled) return enabled;
                } catch (NoSuchMethodException ignored) { }
            }
        } catch (Exception ignored) { }
        return null;
    }

    static boolean hasHighRefreshEvidence(DisplayDetectionManager.Screen target) {
        if (target == null || !target.wired()) return false;
        List<ModeSpec> specs = new ArrayList<>();
        if (target.modes != null) {
            for (Display.Mode mode : target.modes) {
                ModeSpec spec = ModeSpec.of(mode);
                if (spec != null) specs.add(spec);
            }
        }
        return hasHighRefreshRate(specs, ModeSpec.of(target.active));
    }

    static boolean hasHighRefreshRate(List<ModeSpec> supportedModes, ModeSpec activeMode) {
        if (activeMode != null && activeMode.hz() > 60.5f) return true;
        if (supportedModes != null) {
            for (ModeSpec mode : supportedModes) {
                if (mode != null && mode.hz() > 60.5f) return true;
            }
        }
        return false;
    }

    static String probe() {
        try {
            binder();
            return "Samsung High Refresh · Binder và API ghi khả dụng";
        } catch (Exception error) {
            return "Samsung High Refresh · " + error.getClass().getSimpleName() + " · " + error.getMessage();
        }
    }
}
