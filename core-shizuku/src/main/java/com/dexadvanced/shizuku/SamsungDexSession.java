package com.dexadvanced.shizuku;

import android.os.Build;
import android.os.IBinder;

/** Read by the shell services. A connected monitor alone does not imply Samsung DeX. */
public final class SamsungDexSession {
    public enum State { ACTIVE, ENDED, UNKNOWN }

    private SamsungDexSession() {}

    public static State state() {
        if (!"samsung".equalsIgnoreCase(Build.MANUFACTURER)) return State.ENDED;
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "desktopmode");
            if (binder == null) return State.UNKNOWN;
            String service = "com.samsung.android.desktopmode.IDesktopMode";
            Object manager = Class.forName(service + "$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
            Object value = Class.forName(service).getMethod("getDesktopModeState").invoke(manager);
            if (value == null) return State.UNKNOWN;
            int enabled = (int) value.getClass().getMethod("getEnabled").invoke(value);
            int type = (int) value.getClass().getMethod("getDisplayType").invoke(value);
            return classify(enabled, type);
        } catch (Exception | LinkageError error) {
            return State.UNKNOWN;
        }
    }

    static State classify(int enabled, int displayType) {
        if (enabled == 1) return State.ENDED;
        if (enabled == 4 && displayType == 102) return State.ACTIVE;
        return State.UNKNOWN;
    }
}
