package com.dexadvanced.shizuku;

import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Restarts the single wired output after an app-owned Wireless DeX session ends. */
public final class WiredDisplayRecovery {
    private static final String TAG = "DeXWiredRecovery";
    private static final int TYPE_EXTERNAL = 2;
    private static final int TYPE_WIFI = 3;
    static final int UNKNOWN = -1;
    static final int NO_WIRED = 0;
    static final int WIRED = 1;
    private static final int POWER_OFF = 0;
    private static final int POWER_NORMAL = 2;
    private static final long DISCONNECT_TIMEOUT_MS = 5_000;
    private static final long RECONNECT_TIMEOUT_MS = 1_500;
    private static final long DISABLED_MS = 300;

    public record Target(int id, String uniqueId) {
        public Target {
            if (id <= Display.DEFAULT_DISPLAY || uniqueId == null || !uniqueId.startsWith("local:")) {
                throw new IllegalArgumentException("Expected a wired display");
            }
            Long.parseUnsignedLong(uniqueId.substring("local:".length()));
        }

        boolean matches(int id, int type, String uniqueId) {
            return this.id == id && type == TYPE_EXTERNAL && this.uniqueId.equals(uniqueId);
        }
    }

    private WiredDisplayRecovery() {}

    // An empty result means SurfaceFlinger could not confirm the physical displays.
    public static Set<String> connectedPhysicalDisplayIds() {
        try {
            long[] ids = (long[]) physicalDisplayMethod("getPhysicalDisplayIds").invoke(null);
            if (ids == null) return Set.of();
            return Arrays.stream(ids).mapToObj(id -> "local:" + Long.toUnsignedString(id))
                    .collect(Collectors.toUnmodifiableSet());
        } catch (Exception | LinkageError unavailable) {
            return Set.of();
        }
    }

    static int classifyWiredTypes(int... types) {
        boolean complete = types.length != 0;
        for (int type : types) {
            if (type == TYPE_EXTERNAL) return WIRED;
            if (type <= 0) complete = false;
        }
        return complete ? NO_WIRED : UNKNOWN;
    }

    static int wiredState() throws Exception {
        var displays = new DisplayAccess();
        int[] ids = displays.enabledIds();
        int[] types = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            var screen = displays.read(ids[i]);
            types[i] = screen == null ? UNKNOWN : screen.type();
        }
        return classifyWiredTypes(types);
    }

    public static Target capture() {
        if (Process.myUid() != 2000) return null;
        try {
            var displays = new DisplayAccess();
            Target target = null;
            for (int id : displays.enabledIds()) {
                var screen = displays.read(id);
                if (id <= Display.DEFAULT_DISPLAY || screen == null || screen.type() != TYPE_EXTERNAL) continue;
                if (target != null || !screen.uniqueId().startsWith("local:")) return null;
                target = new Target(id, screen.uniqueId());
            }
            return target;
        } catch (Exception | LinkageError error) {
            Log.w(TAG, "Could not identify a single wired display", error);
            return null;
        }
    }

    public static void afterWirelessEnds(Target target, Consumer<String> report) {
        if (target == null || Process.myUid() != 2000) return;
        new Thread(() -> {
            try {
                report.accept(recover(target));
            } catch (Exception | LinkageError error) {
                Log.w(TAG, "Wired display recovery failed", error);
                report.accept("Wired display recovery failed: " + error);
            }
        }, "dex-wired-recovery").start();
    }

    private static String recover(Target target) throws Exception {
        var displays = new DisplayAccess();
        long deadline = SystemClock.elapsedRealtime() + DISCONNECT_TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (displays.wirelessIdle()) {
                SystemClock.sleep(DISABLED_MS);
                if (displays.wirelessIdle()) break;
            }
            SystemClock.sleep(150);
        }
        if (!displays.wirelessIdle() || !displays.matches(target)) {
            return "Skipped wired display recovery: session or wired display changed";
        }

        try {
            if (!displays.enabled(target.id())) {
                Method enable = displays.displayInterface.getMethod("enableConnectedDisplay", int.class);
                enableAgain(displays, target, enable);
                if (displays.matches(target) && displays.enabled(target.id())) {
                    return "Wired display enabled #" + target.id();
                }
                return "Wired display recovery incomplete: could not enable the display";
            }
            if (reconnect(displays, target)) return "Wired display reconnected #" + target.id();
        } catch (Exception | LinkageError error) {
            Log.w(TAG, "Logical wired reconnect unavailable", error);
        }
        if (!displays.wirelessIdle() || !displays.matches(target) || !displays.enabled(target.id())) {
            return "Wired display recovery incomplete: display no longer available for a power cycle";
        }
        cyclePower(target);
        return "Wired display power cycled #" + target.id();
    }

    private static boolean reconnect(DisplayAccess displays, Target target) throws Exception {
        Method disable = displays.displayInterface.getMethod("disableConnectedDisplay", int.class);
        Method enable = displays.displayInterface.getMethod("enableConnectedDisplay", int.class);
        boolean disappeared = false;
        try {
            disable.invoke(displays.manager, target.id());
            SystemClock.sleep(DISABLED_MS);
            disappeared = !displays.enabled(target.id());
        } finally {
            enableAgain(displays, target, enable);
        }
        return disappeared && displays.matches(target) && displays.enabled(target.id());
    }

    private static void enableAgain(DisplayAccess displays, Target target, Method enable) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + RECONNECT_TIMEOUT_MS;
        Exception failure = null;
        do {
            try {
                var screen = displays.read(target.id());
                if (screen != null) {
                    if (!target.matches(target.id(), screen.type(), screen.uniqueId())) return;
                    enable.invoke(displays.manager, target.id());
                    if (displays.enabled(target.id())) return;
                }
            } catch (Exception error) {
                failure = error;
                if (error.getCause() instanceof SecurityException) throw error;
            }
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        if (failure != null) throw failure;
    }

    private static void cyclePower(Target target) throws Exception {
        long physicalId = Long.parseUnsignedLong(target.uniqueId().substring("local:".length()));
        Class<?> surfaceControl = Class.forName("android.view.SurfaceControl");
        Method tokenMethod = physicalDisplayMethod("getPhysicalDisplayToken", long.class);
        IBinder token = (IBinder) tokenMethod.invoke(null, physicalId);
        if (token == null) throw new IllegalStateException("Physical token for the wired display is unavailable");
        Method setPower = surfaceControl.getMethod("setDisplayPowerMode", IBinder.class, int.class);
        try {
            setPower.invoke(null, token, POWER_OFF);
            SystemClock.sleep(DISABLED_MS);
        } finally {
            setPower.invoke(null, token, POWER_NORMAL);
        }
    }

    private static Method physicalDisplayMethod(String name, Class<?>... parameters) throws ReflectiveOperationException {
        try {
            return Class.forName("android.view.DisplayControl").getMethod(name, parameters);
        } catch (ClassNotFoundException | NoSuchMethodException unavailable) {
            return Class.forName("android.view.SurfaceControl").getMethod(name, parameters);
        }
    }

    private record Screen(int type, String uniqueId) {}

    private static final class DisplayAccess {
        final Class<?> displayInterface = Class.forName("android.hardware.display.IDisplayManager");
        final Object manager;
        private final Method displayIds = displayInterface.getMethod("getDisplayIds", boolean.class);
        private final Method displayInfo = displayInterface.getMethod("getDisplayInfo", int.class);
        private final Method wifiStatus = displayInterface.getMethod("getWifiDisplayStatus");

        DisplayAccess() throws Exception {
            Class<?> services = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) services.getMethod("getService", String.class).invoke(null, "display");
            Class<?> stub = Class.forName(displayInterface.getName() + "$Stub");
            manager = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        }

        int[] enabledIds() throws Exception { return (int[]) displayIds.invoke(manager, false); }

        boolean enabled(int id) throws Exception {
            return Arrays.stream(enabledIds()).anyMatch(candidate -> candidate == id);
        }

        Screen read(int id) throws Exception {
            Object info = displayInfo.invoke(manager, id);
            if (info == null) return null;
            return new Screen(info.getClass().getField("type").getInt(info),
                    String.valueOf(info.getClass().getField("uniqueId").get(info)));
        }

        boolean matches(Target target) throws Exception {
            var screen = read(target.id());
            return screen != null && target.matches(target.id(), screen.type(), screen.uniqueId());
        }

        boolean wirelessIdle() throws Exception {
            Object status = wifiStatus.invoke(manager);
            if (status == null || (int) status.getClass().getMethod("getActiveDisplayState").invoke(status) != 0
                    || status.getClass().getMethod("getActiveDisplay").invoke(status) != null) return false;
            for (int id : enabledIds()) {
                var screen = read(id);
                if (screen != null && screen.type() == TYPE_WIFI) return false;
            }
            return true;
        }
    }
}
