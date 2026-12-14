package com.nhb.sda;

final class WiredDexController {
    private static final String DESKTOP = "com.samsung.android.desktopmode.IDesktopMode";
    private static final String STATE = "com.samsung.android.desktopmode.SemDesktopModeState";
    private WiredDexController() {}

    record Status(int enabled, int displayType, String problem) {
        boolean dual() { return enabled == 4 && displayType == 102; }

        String label() {
            if (!problem.isEmpty()) return problem;
            return dual() ? "Đã xác nhận Samsung DeX hai màn hình"
                    : "Chưa xác nhận DeX hai màn hình (enabled=" + enabled + ", displayType=" + displayType + ")";
        }
    }

    static Status status() {
        try {
            Object manager = HiddenApi.service("desktopmode", DESKTOP);
            Object state = HiddenApi.call(manager, DESKTOP, "getDesktopModeState", new Class<?>[0]);
            if (state == null) return new Status(-1, -1, "Samsung desktopmode không trả về trạng thái");
            return new Status((int) HiddenApi.call(state, STATE, "getEnabled", new Class<?>[0]),
                    (int) HiddenApi.call(state, STATE, "getDisplayType", new Class<?>[0]), "");
        } catch (Exception error) {
            return new Status(-1, -1, "Không đọc được Samsung desktopmode · "
                    + error.getClass().getSimpleName() + (error.getMessage() == null ? "" : " · " + error.getMessage()));
        }
    }

    static String displayConfiguration(android.content.Context context, int id) {
        var display = RefreshRateMonitor.display(context, id);
        if (display == null) return "";
        try {
            var config = context.createDisplayContext(display).getResources().getConfiguration();
            int reported = (int) HiddenApi.field(config, "dexMode");
            return switch (reported) {
                case 0 -> "0 (none)";
                case 1 -> "1 (standalone)";
                case 2 -> "2 (dual)";
                case 3 -> "3 (next gen)";
                default -> Integer.toString(reported);
            };
        } catch (Exception ignored) {
            return "";
        }
    }

    static boolean desktopActive() { return status().dual(); }
}
