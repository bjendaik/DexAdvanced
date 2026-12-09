package dev.dexweb;

import android.view.Display;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Locale;

final class PlatformDisplays {
    private static final int BUILT_IN = 1;
    private static final int OVERLAY = 4;
    private static final int VIRTUAL = 5;
    record Info(int id, String name, int type, int width, int height, int dpi, float hz,
                int rotation, int layerStack, String uniqueId, int state) {
        boolean selectable() {
            return id > 0 && type != BUILT_IN && type != OVERLAY && width > 0 && height > 0;
        }

        boolean sameTarget(Info current) {
            return current != null && current.selectable()
                    && current.id == id && current.type == type && current.layerStack == layerStack
                    && current.width == width && current.height == height && current.rotation == rotation
                    && current.uniqueId.equals(uniqueId);
        }

        String label() {
            String kind = switch (type) {
                case BUILT_IN -> "INTERNAL";
                case 2 -> "EXTERNAL";
                case 3 -> "WIFI";
                case OVERLAY -> "OVERLAY";
                case VIRTUAL -> "VIRTUAL";
                default -> "TYPE_" + type;
            };
            return String.format(Locale.ROOT, "#%d %s · %s · %d×%d · %d DPI · %.2f Hz",
                    id, kind, name, width, height, dpi, hz);
        }
    }

    private final Object global;
    private final Method ids;
    private final Method info;

    PlatformDisplays() throws Exception {
        Class<?> type = Class.forName("android.hardware.display.DisplayManagerGlobal");
        global = type.getMethod("getInstance").invoke(null);
        ids = type.getMethod("getDisplayIds", boolean.class);
        info = type.getMethod("getDisplayInfo", int.class);
    }

    ArrayList<Info> list() throws Exception {
        ArrayList<Info> result = new ArrayList<>();
        for (int id : (int[]) ids.invoke(global, true)) {
            Info row = get(id);
            if (row != null) result.add(row);
        }
        return result;
    }

    Info get(int id) throws Exception {
        Object data = info.invoke(global, id);
        if (data == null) return null;
        Display.Mode mode = (Display.Mode) data.getClass().getMethod("getMode").invoke(data);
        return new Info(id, String.valueOf(field(data, "name")), (int) field(data, "type"),
                (int) field(data, "logicalWidth"), (int) field(data, "logicalHeight"),
                (int) field(data, "logicalDensityDpi"), mode.getRefreshRate(), (int) field(data, "rotation"),
                (int) field(data, "layerStack"), String.valueOf(field(data, "uniqueId")), (int) field(data, "state"));
    }

    boolean wirelessDisplayBusy() throws Exception {
        Object status = global.getClass().getMethod("getWifiDisplayStatus").invoke(global);
        return NativeDex.isWirelessDisplayBusy(status);
    }

    private static Object field(Object object, String name) throws Exception {
        Field f = object.getClass().getField(name);
        return f.get(object);
    }

}
