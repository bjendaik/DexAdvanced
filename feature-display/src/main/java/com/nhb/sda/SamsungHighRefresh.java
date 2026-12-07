package com.nhb.sda;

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

    static boolean available() {
        try {
            binder();
            return true;
        } catch (Exception ignored) {
            return false;
        }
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
