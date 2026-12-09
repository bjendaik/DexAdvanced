package com.dexadvanced.multimonitor;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.Display;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.function.IntConsumer;

final class MiracastPlatform {
    static final int TYPE_WIRED = 2;
    static final int TYPE_WIFI = 3;
    private static final int TYPE_VIRTUAL = 5;
    static final int WFD_OFF = 2;
    static final int WFD_ON = 3;
    static final int WFD_IDLE = 0;
    static final int WFD_CONNECTED = 2;
    static final int WFD_SCANNING = 1;

    record Screen(int id, String uniqueId, String name, int type, int layerStack,
                  int width, int height, int dpi, float hz, int state, int displayGroup, int flags) {
        boolean wired() { return id > Display.DEFAULT_DISPLAY && type == TYPE_WIRED; }
        boolean virtual() { return type == TYPE_VIRTUAL; }
    }
    record Receiver(String address, String name, boolean available, boolean connectable, boolean remembered) {
        Receiver(String address, String name, boolean available, boolean connectable) {
            this(address, name, available, connectable, false);
        }

        String key() { return receiverKey(address); }
    }
    private static final Pattern RECEIVER_ADDRESS = Pattern.compile("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}");

    static String receiverKey(String address) {
        return address != null && RECEIVER_ADDRESS.matcher(address).matches() ? address.toLowerCase(Locale.ROOT) : "";
    }
    record Status(int feature, int scan, int activeState, Receiver active, List<Receiver> receivers) {
        boolean discoveryActive() { return feature == WFD_ON && scan == WFD_SCANNING; }

        Receiver connectableReceiver(String address) {
            if (!discoveryActive()) return null;
            for (var receiver : receivers) {
                if (receiver.available() && receiver.connectable() && address.equals(receiver.key())) return receiver;
            }
            return null;
        }
    }

    private final Class<?> displayInterface = Class.forName("android.hardware.display.IDisplayManager");
    private final Object displayManager;
    private final Object global;
    private boolean systemManagesPointerGeometry;

    MiracastPlatform() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "display");
        if (binder == null) throw new IllegalStateException("Display service unavailable");
        displayManager = call(Class.forName(displayInterface.getName() + "$Stub"), null,
                "asInterface", new Class<?>[]{IBinder.class}, binder);
        global = call(Class.forName("android.hardware.display.DisplayManagerGlobal"), null, "getInstance", new Class<?>[]{});
    }

    List<Screen> screens() throws Exception {
        List<Screen> screens = new ArrayList<>();
        for (int id : (int[]) call(global, "getDisplayIds", new Class<?>[]{boolean.class}, false)) {
            Object info = call(global, "getDisplayInfo", new Class<?>[]{int.class}, id);
            if (info == null) continue;
            Display.Mode mode = (Display.Mode) call(info, "getMode");
            screens.add(new Screen(id, (String) field(info, "uniqueId"), (String) field(info, "name"),
                    (int) field(info, "type"), (int) field(info, "layerStack"),
                    (int) field(info, "logicalWidth"), (int) field(info, "logicalHeight"),
                    (int) field(info, "logicalDensityDpi"), mode.getRefreshRate(), (int) field(info, "state"), displayGroup(info), (int) field(info, "flags")));
        }
        return screens;
    }

    private static int displayGroup(Object info) {
        try {
            return (int) field(info, "displayGroupId");
        } catch (ReflectiveOperationException | SecurityException unavailable) {
            return -1;
        }
    }

    Object readTopology() throws Exception {
        Object topology = call(displayInterface, displayManager, "getDisplayTopology", new Class<?>[]{});
        if (topology == null) throw new UnsupportedOperationException("Firmware display topology is disabled");
        return topology;
    }

    void rearrangeTopology(Object topology, java.util.Map<Integer, android.graphics.PointF> positions) throws Exception {
        call(topology, "rearrange", new Class<?>[]{java.util.Map.class}, positions);
    }

    boolean systemManagesPointerGeometry() { return systemManagesPointerGeometry; }

    boolean writeTopology(Object topology, boolean geometryChanged) throws Exception {
        try {
            call(displayInterface, displayManager, "setDisplayTopology", new Class<?>[]{topology.getClass()}, topology);
            return true;
        } catch (IllegalArgumentException rejection) {
            if (!geometryChanged || !isGeometryRestriction(rejection)) throw rejection;
            systemManagesPointerGeometry = true;
            return false;
        }
    }

    static boolean isGeometryRestriction(IllegalArgumentException rejection) {
        String message = rejection.getMessage();
        return message != null && (message.contains("Newly set topology cannot add or remove displays")
                || message.contains("Newly set topology cannot change a display's density or size"));
    }

    Status status() throws Exception {
        Object status = call(displayInterface, displayManager, "getWifiDisplayStatus", new Class<?>[]{});
        if (status == null) throw new IllegalStateException("WifiDisplayStatus unavailable");
        List<Receiver> receivers = new ArrayList<>();
        for (Object display : (Object[]) call(status, "getDisplays")) {
            if (display != null) receivers.add(receiver(display));
        }
        return new Status((int) call(status, "getFeatureState"), (int) call(status, "getScanState"),
                (int) call(status, "getActiveDisplayState"), receiver(call(status, "getActiveDisplay")),
                receivers);
    }

    void scan() throws Exception { call(global, "startWifiDisplayScan"); }

    void stopScan() throws Exception { call(global, "stopWifiDisplayScan"); }

    void connect(String address, Runnable success, IntConsumer failure) throws Exception {
        Class<?> builderType = Class.forName("android.hardware.display.SemWifiDisplayConfig$Builder");
        Object builder = builderType.getConstructor().newInstance();
        call(builder, "setP2pConnection", new Class<?>[]{String.class}, address);
        Class<?> configType = Class.forName("android.hardware.display.SemWifiDisplayConfig");
        int dexMode = configType.getField("MODE_WIRELESS_DEX").getInt(null);
        call(builder, "setMode", new Class<?>[]{int.class}, dexMode);
        Object config = call(builder, "build");
        Class<?> callbackType = Class.forName("android.hardware.display.IWifiDisplayConnectionCallback");
        Object callback = connectionCallback(callbackType, success, failure);
        call(displayInterface, displayManager, "connectWifiDisplayWithConfig",
                new Class<?>[]{configType, callbackType}, config, callback);
    }

    void disconnect() throws Exception {
        call(displayInterface, displayManager, "disconnectWifiDisplay", new Class<?>[]{});
    }

    String capabilities() {
        StringBuilder result = new StringBuilder();
        for (String component : List.of(displayInterface.getName(),
                "android.hardware.display.DisplayTopology",
                "android.hardware.display.DisplayTopology$TreeNode",
                "android.hardware.display.SemWifiDisplayConfig$Builder",
                "android.hardware.display.IWifiDisplayConnectionCallback",
                "android.net.wifi.p2p.WifiP2pManager",
                "com.samsung.android.desktopmode.SemDesktopModeManager")) {
            result.append(component).append('\n');
            try {
                for (Method method : Class.forName(component).getDeclaredMethods()) {
                    String name = method.getName();
                    if (name.contains("WifiDisplay") || name.contains("P2p") || name.equals("setApConnection")
                            || name.equals("setMode") || name.equals("discoverPeers") || name.equals("connect")
                            || name.equals("addDisplay") || name.startsWith("getLogical") || name.equals("rearrange")
                            || name.contains("DisplayTopology") || name.contains("DesktopMode") || name.equals("onSuccess") || name.equals("onFailure")) {
                        result.append("  ").append(method.toGenericString()).append('\n');
                    }
                }
            } catch (Exception | LinkageError error) {
                result.append("  ").append(error).append('\n');
            }
        }
        return result.toString();
    }

    private static Object connectionCallback(Class<?> type, Runnable success, IntConsumer failure) throws Exception {
        Class<?> stub = Class.forName(type.getName() + "$Stub");
        var name = stub.getMethod("getDefaultTransactionName", int.class);
        int ok = transactionCode(stub, name, "onSuccess");
        int fail = transactionCode(stub, name, "onFailure");
        if (type.getMethod("onSuccess", List.class).getReturnType() != void.class
                || type.getMethod("onFailure", int.class).getReturnType() != void.class) {
            throw new UnsupportedOperationException("Unknown Samsung Wi-Fi Display callback");
        }
        Binder binder = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) {
                    if (reply != null) reply.writeString(type.getName());
                    return true;
                }
                if (code != ok && code != fail) return super.onTransact(code, data, reply, flags);
                if (Binder.getCallingUid() != 1000) throw new SecurityException("Expected system display service");
                data.enforceInterface(type.getName());
                if (code == ok) success.run();
                else failure.accept(data.readInt());
                if (reply != null) reply.writeNoException();
                return true;
            }
        };
        return call(stub, null, "asInterface", new Class<?>[]{IBinder.class}, binder);
    }

    private static int transactionCode(Class<?> stub, Method transactionName, String expected) throws Exception {
        var field = stub.getDeclaredField("TRANSACTION_" + expected);
        field.setAccessible(true);
        int code = field.getInt(null);
        if (!expected.equals(transactionName.invoke(null, code))) {
            throw new UnsupportedOperationException("Unexpected callback transaction " + expected);
        }
        return code;
    }

    private static Receiver receiver(Object value) throws Exception {
        if (value == null) return null;
        return new Receiver((String) call(value, "getDeviceAddress"), (String) call(value, "getFriendlyDisplayName"),
                (boolean) call(value, "isAvailable"), (boolean) call(value, "canConnect"),
                (boolean) call(value, "isRemembered"));
    }

    private static Object field(Object instance, String name) throws ReflectiveOperationException {
        return instance.getClass().getField(name).get(instance);
    }

    private static Object call(Object receiver, String name, Class<?>[] types, Object... args) throws Exception {
        return call(receiver.getClass(), receiver, name, types, args);
    }

    static Object call(Object receiver, String name) throws Exception {
        return call(receiver, name, new Class<?>[]{});
    }

    private static Object call(Class<?> type, Object receiver, String name, Class<?>[] types, Object... args)
            throws Exception {
        try {
            return type.getMethod(name, types).invoke(receiver, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw e;
        }
    }
}
