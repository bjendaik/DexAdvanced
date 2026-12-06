package com.nhb.sda;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class SamsungHighRefresh {
    private static final String MULTITASKING = "com.samsung.android.multiwindow.IMultiTaskingBinder";
    private static final String DESKTOP = "com.samsung.android.desktopmode.IDesktopMode";
    private static final String SETTINGS_PROVIDER_URI = "content://com.sec.android.desktopmode.uiservice.SettingsProvider/settings";
    private static final Pattern HIGH_RES_METHOD = Pattern.compile(
            "(?i).*(high.?resolutions?.*external|external.*high.?resolutions?|dex.*high.?res).*");
    private static final String[] PROVIDER_KEYS = {
            "high_resolutions_for_external",
            "high_resolutions_for_external_display"
    };

    private SamsungHighRefresh() {}

    record Session(String identity, ModeSpec baseline) {
        boolean improved(ModeSpec active) {
            if (active == null || active.width() < baseline.width() || active.height() < baseline.height()
                    || !Float.isFinite(active.hz()) || active.hz() <= 0) return false;
            return active.width() > baseline.width() || active.height() > baseline.height()
                    || active.hz() > baseline.hz() + 0.1f;
        }
    }

    private record Target(Object receiver, Method method, String providerKey, String label) {}

    static Object binder() throws Exception {
        Target found = resolveTarget();
        if (found == null || found.receiver == null) {
            throw new IllegalStateException("Không tìm thấy binder Samsung High Resolution");
        }
        return found.receiver;
    }

    static boolean available() {
        return resolveTarget() != null;
    }

    static void set(boolean enabled) throws Exception {
        Target found = resolveTarget();
        if (found == null) {
            throw new IllegalStateException("Firmware không cung cấp API mở khóa giới hạn Samsung DeX");
        }
        applyTarget(found, enabled);
    }

    static void set(Object samsung, boolean enabled) throws Exception {
        Target found = resolveTarget();
        if (found != null && found.receiver != null && samsung != null && found.method != null) {
            found.method.invoke(samsung, enabled);
            return;
        }
        set(enabled);
    }

    private static void applyTarget(Target target, boolean enabled) throws Exception {
        if (target.method != null) {
            target.method.invoke(target.receiver, enabled);
            return;
        }
        if (target.providerKey != null) {
            setProviderSetting(target.providerKey, enabled);
            return;
        }
        throw new IllegalStateException("Không có kênh ghi Samsung High Resolution khả dụng");
    }

    static String probe() {
        Target found = resolveTarget();
        if (found != null) {
            return "Samsung High Refresh · Khả dụng qua " + found.label;
        }
        return "Samsung High Refresh · Không khả dụng (IMultiTaskingBinder/IDesktopMode/DesktopModeSettings không hỗ trợ hoặc bị từ chối)"
                + candidateDiagnostics();
    }

    private static Target resolveTarget() {
        Target mt = resolveMultiTaskingTarget();
        if (mt != null) return mt;
        Target dm = resolveDesktopBinderTarget();
        if (dm != null) return dm;
        return resolveProviderTarget();
    }

    private static Target resolveMultiTaskingTarget() {
        try {
            Object manager = HiddenApi.call(null, "android.app.ActivityTaskManager", "getService", new Class<?>[0]);
            Object mtBinder = HiddenApi.call(manager, "android.app.IActivityTaskManager",
                    "getMultiTaskingBinder", new Class<?>[0]);
            Class<?> mtClass = Class.forName(MULTITASKING);
            if (!mtClass.isInstance(mtBinder)) return null;
            try {
                Method exact = mtClass.getMethod("enableHighResolutionsForExternalDesktop", boolean.class);
                return new Target(mtBinder, exact, null, "IMultiTaskingBinder.enableHighResolutionsForExternalDesktop");
            } catch (NoSuchMethodException ignored) {
                for (Method m : mtClass.getMethods()) {
                    if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class
                            && HIGH_RES_METHOD.matcher(m.getName()).matches()) {
                        return new Target(mtBinder, m, null, "IMultiTaskingBinder." + m.getName());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Target resolveDesktopBinderTarget() {
        try {
            Object desktop = HiddenApi.service("desktopmode", DESKTOP);
            if (desktop == null) return null;
            Class<?> cls = Class.forName(DESKTOP);
            for (Method m : cls.getMethods()) {
                if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class
                        && HIGH_RES_METHOD.matcher(m.getName()).matches()) {
                    return new Target(desktop, m, null, "IDesktopMode." + m.getName());
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Target resolveProviderTarget() {
        for (String key : PROVIDER_KEYS) {
            if (canAccessDesktopProvider(key)) {
                return new Target(null, null, key, "DesktopModeSettingsProvider(" + key + ")");
            }
        }
        return null;
    }

    private static boolean canAccessDesktopProvider(String key) {
        try {
            String out = runContentCommand("call", "--uri", SETTINGS_PROVIDER_URI,
                    "--method", "getSettings", "--extra", "key:s:" + key, "--extra", "def:s:false");
            if (out == null || out.isEmpty()) return false;
            String lower = out.toLowerCase(java.util.Locale.ROOT);
            return lower.contains("result:") && !lower.contains("exception") && !lower.contains("permission denial");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setProviderSetting(String key, boolean enabled) throws Exception {
        String out = runContentCommand("call", "--uri", SETTINGS_PROVIDER_URI,
                "--method", "setSettings", "--extra", "key:s:" + key,
                "--extra", "val:s:" + (enabled ? "true" : "false"));
        if (out == null || out.toLowerCase(java.util.Locale.ROOT).contains("exception")
                || out.toLowerCase(java.util.Locale.ROOT).contains("permission denial")) {
            throw new IllegalStateException("DesktopModeSettingsProvider từ chối ghi " + key
                    + (out == null || out.isEmpty() ? "" : ": " + out.trim()));
        }
    }

    private static String runContentCommand(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/system/bin/content");
        for (String a : args) cmd.add(a);
        Process p = new ProcessBuilder(cmd).directory(new File("/data/local/tmp"))
                .redirectErrorStream(true).start();
        StringBuilder sb = new StringBuilder();
        try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (sb.length() < 4096) sb.append(line).append('\n');
            }
        } finally {
            p.waitFor(2, TimeUnit.SECONDS);
            p.destroyForcibly();
        }
        return p.exitValue() == 0 ? sb.toString() : "";
    }

    private static String candidateDiagnostics() {
        var found = new ArrayList<String>();
        collectMatchingMethods(MULTITASKING, "MT", found);
        collectMatchingMethods(DESKTOP, "DM", found);
        return found.isEmpty() ? "" : " | Ứng viên tìm thấy: " + String.join(", ", found);
    }

    private static void collectMatchingMethods(String className, String prefix, List<String> out) {
        try {
            for (Method m : Class.forName(className).getMethods()) {
                String n = m.getName().toLowerCase(java.util.Locale.ROOT);
                if (n.contains("dex") || n.contains("desktop") || n.contains("resolution") || n.contains("external")) {
                    out.add(prefix + "." + m.getName() + "(" + m.getParameterCount() + ")");
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
