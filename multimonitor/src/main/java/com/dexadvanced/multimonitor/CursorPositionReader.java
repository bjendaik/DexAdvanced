package com.dexadvanced.multimonitor;

import android.graphics.PointF;
import android.os.IBinder;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Probes and reads cursor position via hidden InputManager APIs under Shizuku UID 2000. */
final class CursorPositionReader {
    record Position(float x, float y, boolean physical) {}

    private static final String[] CANDIDATE_METHODS = {
            "getCursorPositionInLogicalDisplay",
            "getCursorPositionInPhysicalDisplay",
            "getMouseCursorPosition",
            "getCursorPosition"
    };

    private final Object target;
    private final Method method;
    private final boolean takesDisplayId;
    private final boolean physical;
    private final String status;
    private final String discoveredMethods;

    private CursorPositionReader(Object target, Method method, boolean takesDisplayId,
                                 boolean physical, String status, String discoveredMethods) {
        this.target = target;
        this.method = method;
        this.takesDisplayId = takesDisplayId;
        this.physical = physical;
        this.status = status;
        this.discoveredMethods = discoveredMethods;
    }

    boolean available() {
        return target != null && method != null;
    }

    boolean physical() {
        return physical;
    }

    String status() {
        return status;
    }

    String discoveredMethods() {
        return discoveredMethods;
    }

    Position read(int displayId) {
        if (!available()) return null;
        try {
            Object raw = takesDisplayId ? method.invoke(target, displayId) : method.invoke(target);
            if (raw instanceof PointF p) {
                if (!Float.isFinite(p.x) || !Float.isFinite(p.y)) return null;
                if (p.x < 0f && p.y < 0f) return null;
                return new Position(p.x, p.y, physical);
            }
            if (raw instanceof float[] arr && arr.length >= 2) {
                if (!Float.isFinite(arr[0]) || !Float.isFinite(arr[1])) return null;
                if (arr[0] < 0f && arr[1] < 0f) return null;
                return new Position(arr[0], arr[1], physical);
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static CursorPositionReader probe(int testDisplayId) {
        StringBuilder errors = new StringBuilder();
        String discovered = "";
        Object inputBinderObj = null;
        Class<?> inputInterface = null;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "input");
            if (binder != null) {
                inputInterface = Class.forName("android.hardware.input.IInputManager");
                inputBinderObj = Class.forName(inputInterface.getName() + "$Stub")
                        .getMethod("asInterface", IBinder.class).invoke(null, binder);
                discovered = listCursorMethods(inputInterface);
            }
        } catch (Throwable ex) {
            errors.append("IInputManager:").append(simpleError(ex));
        }
        if (inputBinderObj != null && inputInterface != null) {
            CursorPositionReader found = tryOwner(inputInterface, inputBinderObj, "IInputManager", testDisplayId, discovered, errors);
            if (found != null) return found;
        }
        try {
            Class<?> globalClass = Class.forName("android.hardware.input.InputManagerGlobal");
            Object global = globalClass.getMethod("getInstance").invoke(null);
            if (discovered.isEmpty()) {
                discovered = listCursorMethods(globalClass);
            }
            if (global != null) {
                CursorPositionReader found = tryOwner(globalClass, global, "InputManagerGlobal", testDisplayId, discovered, errors);
                if (found != null) return found;
            }
        } catch (Throwable ex) {
            appendError(errors, "InputManagerGlobal:" + simpleError(ex));
        }
        String err = errors.length() == 0 ? "no_matching_method" : errors.toString();
        return new CursorPositionReader(null, null, false, false, "unavailable:" + err, discovered);
    }

    private static CursorPositionReader tryOwner(Class<?> ownerClass, Object instance, String ownerName,
                                                 int testDisplayId, String discovered, StringBuilder errors) {
        for (String name : CANDIDATE_METHODS) {
            boolean isPhysical = name.toLowerCase(Locale.ROOT).contains("physical");
            Method oneArg = findMethod(ownerClass, name, int.class);
            if (oneArg != null) {
                String check = verifyCallable(instance, oneArg, true, testDisplayId);
                if (check == null) {
                    return new CursorPositionReader(instance, oneArg, true, isPhysical,
                            "ok:" + ownerName + "." + name + "(int)", discovered);
                }
                appendError(errors, ownerName + "." + name + "(int)=" + check);
            }
            Method zeroArg = findMethod(ownerClass, name);
            if (zeroArg != null) {
                String check = verifyCallable(instance, zeroArg, false, testDisplayId);
                if (check == null) {
                    return new CursorPositionReader(instance, zeroArg, false, isPhysical,
                            "ok:" + ownerName + "." + name + "()", discovered);
                }
                appendError(errors, ownerName + "." + name + "()=" + check);
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) {
        try {
            Method m = type.getMethod(name, params);
            Class<?> ret = m.getReturnType();
            if (ret == PointF.class || ret == float[].class) return m;
            return null;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static String verifyCallable(Object instance, Method method, boolean takesDisplayId, int testDisplayId) {
        try {
            if (takesDisplayId) method.invoke(instance, testDisplayId);
            else method.invoke(instance);
            return null;
        } catch (Throwable ex) {
            return simpleError(ex);
        }
    }

    private static String listCursorMethods(Class<?> type) {
        List<String> names = new ArrayList<>();
        try {
            for (Method m : type.getMethods()) {
                String lower = m.getName().toLowerCase(Locale.ROOT);
                if (lower.contains("cursor") || lower.contains("mouseposition")) {
                    names.add(m.getName() + "(" + m.getParameterCount() + ")");
                    if (names.size() >= 8) break;
                }
            }
        } catch (Throwable ignored) {}
        return String.join(",", names);
    }

    private static void appendError(StringBuilder sb, String text) {
        if (sb.length() > 180) return;
        if (sb.length() > 0) sb.append(';');
        sb.append(text);
    }

    private static String simpleError(Throwable ex) {
        Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
        String msg = cause.getClass().getSimpleName();
        if (cause.getMessage() != null && !cause.getMessage().isEmpty()) {
            String clean = cause.getMessage().replaceAll("\\s+", " ").trim();
            if (clean.length() > 48) clean = clean.substring(0, 47) + "…";
            msg += ":" + clean;
        }
        return msg;
    }
}
