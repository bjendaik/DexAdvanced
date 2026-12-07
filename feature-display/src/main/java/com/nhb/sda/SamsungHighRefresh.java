package com.nhb.sda;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SamsungHighRefresh {
    private static final String MULTITASKING = "com.samsung.android.multiwindow.IMultiTaskingBinder";
    static final String SETTINGS_AUTHORITY = "com.sec.android.desktopmode.uiservice.SettingsProvider";
    static Uri settingsUri() {
        return Uri.parse("content://" + SETTINGS_AUTHORITY + "/settings");
    }
    static final String KEY_HIGH_RESOLUTIONS = "high_resolutions_for_external";
    static final String METHOD_GET_SETTINGS = "getSettings";
    static final String METHOD_SET_SETTINGS = "setSettings";

    private static final String[] BINDER_GETTER_CANDIDATES = {
            "isHighResolutionsForExternalDesktopEnabled",
            "getHighResolutionsForExternalDesktopEnabled",
            "getHighResolutionsForExternalDesktop",
            "isHighResolutionsForExternalEnabled",
            "getEnableHighResolutionsForExternalDesktop",
            "isHighResolutionsForExternal"
    };

    private static final String[] SETTINGS_CANDIDATE_KEYS = {
            KEY_HIGH_RESOLUTIONS,
            "high_resolutions_for_external_desktop",
            "enable_high_resolutions_for_external_desktop",
            "external_desktop_high_resolutions",
            "dex_high_resolution",
            "desktop_mode_high_resolutions"
    };

    private static final Pattern DESKTOP_FLAG = Pattern.compile(
            "(?i)(?:high_resolutions_for_external(?:_desktop)?|m?enableHighResolutions?ForExternal(?:Desktop)?)\\s*[:=]\\s*(true|false|1|0)");
    private static final Pattern MULTIWINDOW_FLAG = Pattern.compile(
            "(?i)(?:m?(?:enable|allow|is)?HighResolutions?(?:For)?External(?:Desktop)?(?:Enabled)?|high_resolutions_for_external(?:_desktop)?|highResolutionsForExternalDesktop)\\s*[:=]\\s*(true|false|1|0)");
    private static final Pattern DISPLAYPORT_LINE = Pattern.compile(
            "(?i)DisplayPortState|mExternalDisplayConnected|mDualModeEnabled|mHdmiDisplayConnected|high_resolutions_for_external|highResolutions?ForExternal");
    private static final Pattern DUMP_INTERESTING_LINE = Pattern.compile(
            "(?i)DisplayPortState|mExternalDisplayConnected|mDualModeEnabled|mHdmiDisplayConnected|high_resolutions_for_external|highResolutions?ForExternal|enableHighResolution|allowAllResolutions|desktop.*high");

    enum SystemState { ON, OFF, UNKNOWN }
    enum Ownership { MANAGED, EXTERNAL, NONE, UNKNOWN }
    enum Backend { SAMSUNG_BINDER, LEGACY_PROVIDER, UNKNOWN }
    enum Capability { SUPPORTED, READ_ONLY, UNSUPPORTED, UNKNOWN }

    record ProviderReading(boolean available, SystemState state, String rawValue, String error) {}

    record Inspection(SystemState systemState, Backend backend, Capability capability,
                      String getterResult, String providerValue, String dumpsysValue,
                      String displayPortState, String multiWindowValue, String unverifiableReason) {}

    static final class ReadOnlyBackendException extends IllegalStateException {
        ReadOnlyBackendException(String message, Throwable cause) { super(message, cause); }
    }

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

    static boolean available() {
        try {
            binder();
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    static void set(boolean enabled) throws Exception {
        set(binder(), enabled);
    }

    static void set(Object samsung, boolean enabled) throws Exception {
        HiddenApi.call(samsung, MULTITASKING, "enableHighResolutionsForExternalDesktop",
                new Class<?>[]{boolean.class}, enabled);
    }

    static boolean setWithBackend(Context context, Backend backend, boolean enabled) throws Exception {
        if (backend == Backend.SAMSUNG_BINDER) {
            set(enabled);
            return true;
        }
        if (backend == Backend.LEGACY_PROVIDER) {
            writeProvider(context, enabled);
            return true;
        }
        throw new IllegalStateException("Firmware không có backend Samsung High Refresh khả dụng");
    }

    static Method findBinderGetter(Class<?> binderClass) {
        if (binderClass == null) return null;
        for (String name : BINDER_GETTER_CANDIDATES) {
            try {
                Method m = binderClass.getMethod(name);
                if (isBooleanOrIntReturn(m.getReturnType())) return m;
            } catch (NoSuchMethodException ignored) { }
        }
        for (Method m : binderClass.getMethods()) {
            if (m.getParameterCount() != 0 || !isBooleanOrIntReturn(m.getReturnType())) continue;
            String lower = m.getName().toLowerCase(Locale.ROOT);
            boolean prefix = lower.startsWith("is") || lower.startsWith("get") || lower.startsWith("has");
            if (prefix && (lower.contains("highresolution") || lower.contains("highres"))
                    && (lower.contains("external") || lower.contains("desktop") || lower.contains("dex"))) {
                return m;
            }
        }
        return null;
    }

    static String summarizeCandidateMethods(Class<?> binderClass) {
        if (binderClass == null) return "";
        var found = new ArrayList<String>();
        for (Method m : binderClass.getMethods()) {
            String lower = m.getName().toLowerCase(Locale.ROOT);
            if ((lower.contains("highres") || lower.contains("externaldesktop") || lower.contains("desktopmode"))
                    && (lower.contains("resolution") || lower.contains("external") || lower.contains("refresh"))) {
                found.add(m.getName() + "(" + m.getParameterCount() + ")");
                if (found.size() >= 6) break;
            }
        }
        return String.join(", ", found);
    }

    private static boolean isBooleanOrIntReturn(Class<?> type) {
        return type == boolean.class || type == Boolean.class || type == int.class || type == Integer.class;
    }

    static SystemState parseGetterResult(Object raw) {
        if (raw instanceof Boolean b) return b ? SystemState.ON : SystemState.OFF;
        if (raw instanceof Integer n) {
            if (n == 1) return SystemState.ON;
            if (n == 0) return SystemState.OFF;
        }
        return SystemState.UNKNOWN;
    }

    static Context resolveShellContext(Context context) {
        if (context == null) return null;
        try {
            if (android.os.Process.myUid() == 2000 && !"com.android.shell".equals(context.getPackageName())) {
                return context.createPackageContext("com.android.shell", 0);
            }
        } catch (Exception ignored) { }
        return context;
    }

    static ProviderReading readProvider(Context context) {
        if (context == null) {
            return new ProviderReading(false, SystemState.UNKNOWN, "", "Thiếu Context");
        }
        try {
            Context shellCtx = resolveShellContext(context);
            Bundle args = new Bundle();
            args.putString("key", KEY_HIGH_RESOLUTIONS);
            args.putString("def", "unset");
            Bundle reply = shellCtx.getContentResolver().call(settingsUri(), METHOD_GET_SETTINGS, null, args);
            return parseProviderBundle(reply);
        } catch (IllegalArgumentException missing) {
            return new ProviderReading(false, SystemState.UNKNOWN, "", "SettingsProvider không tồn tại");
        } catch (SecurityException denied) {
            return new ProviderReading(true, SystemState.UNKNOWN, "", "Không có quyền đọc SettingsProvider");
        } catch (Exception error) {
            return new ProviderReading(false, SystemState.UNKNOWN, "", error.getClass().getSimpleName());
        }
    }

    static ProviderReading parseProviderBundle(Bundle reply) {
        if (reply == null) return new ProviderReading(false, SystemState.UNKNOWN, "", "Provider trả về null");
        Object raw = reply.containsKey(KEY_HIGH_RESOLUTIONS) ? reply.get(KEY_HIGH_RESOLUTIONS)
                : reply.containsKey("val") ? reply.get("val") : reply.get("value");
        if (raw instanceof Boolean b) {
            return new ProviderReading(true, b ? SystemState.ON : SystemState.OFF, Boolean.toString(b), "");
        }
        if (raw instanceof String text) {
            String trimmed = text.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(trimmed) || "1".equals(trimmed)) {
                return new ProviderReading(true, SystemState.ON, trimmed, "");
            }
            if ("false".equals(trimmed) || "0".equals(trimmed)) {
                return new ProviderReading(true, SystemState.OFF, trimmed, "");
            }
            return new ProviderReading(true, SystemState.UNKNOWN, trimmed, "Giá trị provider không xác định");
        }
        return new ProviderReading(true, SystemState.UNKNOWN, "unset", "Chưa có khóa " + KEY_HIGH_RESOLUTIONS);
    }

    static void writeProvider(Context context, boolean enabled) throws Exception {
        if (context == null) throw new IllegalStateException("Thiếu Context");
        try {
            Context shellCtx = resolveShellContext(context);
            Bundle args = new Bundle();
            args.putString("key", KEY_HIGH_RESOLUTIONS);
            args.putString("val", enabled ? "true" : "false");
            shellCtx.getContentResolver().call(settingsUri(), METHOD_SET_SETTINGS, null, args);
        } catch (SecurityException denied) {
            throw new ReadOnlyBackendException("Shizuku UID 2000 chỉ đọc được Legacy SettingsProvider (thiếu quyền ghi setSettings)", denied);
        } catch (IllegalArgumentException missing) {
            throw new IllegalStateException("DesktopMode SettingsProvider không tồn tại", missing);
        }
        ProviderReading verify = readProvider(context);
        if (verify.state() == SystemState.UNKNOWN) {
            throw new IllegalStateException("Legacy SettingsProvider không xác nhận sau khi ghi");
        }
        SystemState expected = enabled ? SystemState.ON : SystemState.OFF;
        if (verify.state() != expected) {
            throw new ReadOnlyBackendException("Legacy SettingsProvider từ chối thay đổi sang " + expected, null);
        }
    }

    static SystemState parseFlag(String dump, Pattern pattern) {
        if (dump == null || dump.isEmpty()) return SystemState.UNKNOWN;
        Matcher m = pattern.matcher(dump);
        SystemState found = SystemState.UNKNOWN;
        while (m.find()) {
            String v = m.group(1).toLowerCase(Locale.ROOT);
            if ("true".equals(v) || "1".equals(v)) found = SystemState.ON;
            else if ("false".equals(v) || "0".equals(v)) found = SystemState.OFF;
        }
        return found;
    }

    static String extractDisplayPortState(String desktopDump) {
        if (desktopDump == null || desktopDump.isEmpty()) return "";
        var lines = new ArrayList<String>();
        for (String line : desktopDump.split("\\r?\\n")) {
            if (DISPLAYPORT_LINE.matcher(line).find()) {
                lines.add(line.trim());
                if (lines.size() >= 6) break;
            }
        }
        return String.join(" | ", lines);
    }

    static SystemState parseSettingFlag(String raw) {
        if (raw == null) return SystemState.UNKNOWN;
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(trimmed) || "1".equals(trimmed) || "on".equals(trimmed)) return SystemState.ON;
        if ("false".equals(trimmed) || "0".equals(trimmed) || "off".equals(trimmed)) return SystemState.OFF;
        return SystemState.UNKNOWN;
    }

    static String[] readAndroidSettings(Context context) {
        if (context == null) return new String[]{"UNKNOWN", ""};
        try {
            ContentResolver cr = resolveShellContext(context).getContentResolver();
            for (String key : SETTINGS_CANDIDATE_KEYS) {
                String g = Settings.Global.getString(cr, key);
                SystemState gs = parseSettingFlag(g);
                if (gs != SystemState.UNKNOWN) return new String[]{gs.name(), "Global:" + key + "=" + g};
                String sec = Settings.Secure.getString(cr, key);
                SystemState ss = parseSettingFlag(sec);
                if (ss != SystemState.UNKNOWN) return new String[]{ss.name(), "Secure:" + key + "=" + sec};
                String sys = Settings.System.getString(cr, key);
                SystemState syss = parseSettingFlag(sys);
                if (syss != SystemState.UNKNOWN) return new String[]{syss.name(), "System:" + key + "=" + sys};
            }
        } catch (Exception ignored) { }
        return new String[]{"UNKNOWN", ""};
    }

    static Inspection inspect(Context context, boolean includeDumps) {
        boolean binderWriteAvailable = false;
        SystemState binderState = SystemState.UNKNOWN;
        String getterSummary = "Không có";
        try {
            Object binder = binder();
            binderWriteAvailable = true;
            Method getter = findBinderGetter(Class.forName(MULTITASKING));
            if (getter == null) getter = findBinderGetter(binder.getClass());
            if (getter != null) {
                Object raw = getter.invoke(binder);
                binderState = parseGetterResult(raw);
                getterSummary = getter.getName() + "=" + raw;
            } else {
                String candidates = summarizeCandidateMethods(Class.forName(MULTITASKING));
                getterSummary = candidates.isEmpty()
                        ? "IMultiTaskingBinder thiếu getter"
                        : "IMultiTaskingBinder thiếu getter [" + candidates + "]";
            }
        } catch (Exception e) {
            getterSummary = "Không khả dụng (" + e.getClass().getSimpleName() + ")";
        }

        if (binderState == SystemState.UNKNOWN) {
            binderState = probeOtherManagerGetter();
        }

        ProviderReading provider = readProvider(context);
        String[] settingsFound = readAndroidSettings(context);
        SystemState settingsState = SystemState.valueOf(settingsFound[0]);
        String settingsMatch = settingsFound[1];

        String desktopDump = includeDumps ? dumpsys("desktopmode") : "";
        String multiWindowDump = includeDumps ? dumpsys("multiwindow") : "";
        SystemState dumpsysDesktop = parseFlag(desktopDump, DESKTOP_FLAG);
        SystemState dumpsysMw = parseFlag(multiWindowDump, MULTIWINDOW_FLAG);
        if (includeDumps && dumpsysDesktop == SystemState.UNKNOWN && dumpsysMw == SystemState.UNKNOWN
                && binderState == SystemState.UNKNOWN && provider.state() == SystemState.UNKNOWN
                && settingsState == SystemState.UNKNOWN) {
            String windowDump = dumpsys("window");
            dumpsysMw = parseFlag(windowDump, MULTIWINDOW_FLAG);
            if (dumpsysMw == SystemState.UNKNOWN) {
                dumpsysMw = parseFlag(dumpsys("display"), MULTIWINDOW_FLAG);
            }
        }
        String dpState = extractDisplayPortState(desktopDump);
        return assembleInspection(
                binderWriteAvailable, binderState, getterSummary,
                provider, dumpsysDesktop, dumpsysMw, dpState, settingsState, settingsMatch);
    }

    private static SystemState probeOtherManagerGetter() {
        String[][] targets = {
                {"window", "android.view.IWindowManager"},
                {"display", "android.hardware.display.IDisplayManager"}
        };
        for (String[] target : targets) {
            try {
                Object service = HiddenApi.service(target[0], target[1]);
                if (service == null) continue;
                Method m = findBinderGetter(Class.forName(target[1]));
                if (m == null) continue;
                SystemState state = parseGetterResult(m.invoke(service));
                if (state != SystemState.UNKNOWN) return state;
            } catch (Exception ignored) { }
        }
        return SystemState.UNKNOWN;
    }

    static Inspection assembleInspection(boolean binderWriteAvailable, SystemState binderState, String getterSummary,
                                           ProviderReading provider, SystemState dumpsysDesktop,
                                           SystemState dumpsysMw, String displayPortState) {
        return assembleInspection(binderWriteAvailable, binderState, getterSummary,
                provider, dumpsysDesktop, dumpsysMw, displayPortState, SystemState.UNKNOWN, "");
    }

    static Inspection assembleInspection(boolean binderWriteAvailable, SystemState binderState, String getterSummary,
                                           ProviderReading provider, SystemState dumpsysDesktop,
                                           SystemState dumpsysMw, String displayPortState,
                                           SystemState settingsState, String settingsMatch) {
        SystemState resolvedState = SystemState.UNKNOWN;
        if (binderState != SystemState.UNKNOWN) resolvedState = binderState;
        else if (provider.state() != SystemState.UNKNOWN) resolvedState = provider.state();
        else if (settingsState != SystemState.UNKNOWN) resolvedState = settingsState;
        else if (dumpsysDesktop != SystemState.UNKNOWN) resolvedState = dumpsysDesktop;
        else if (dumpsysMw != SystemState.UNKNOWN) resolvedState = dumpsysMw;

        Backend backend = binderWriteAvailable ? Backend.SAMSUNG_BINDER
                : provider.available() ? Backend.LEGACY_PROVIDER : Backend.UNKNOWN;

        Capability capability;
        if (binderWriteAvailable) {
            capability = Capability.SUPPORTED;
        } else if (provider.available()) {
            capability = provider.error().contains("Không có quyền") ? Capability.READ_ONLY : Capability.SUPPORTED;
        } else {
            capability = Backend.UNKNOWN == backend ? Capability.UNSUPPORTED : Capability.UNKNOWN;
        }

        var reasons = new ArrayList<String>();
        if (resolvedState == SystemState.UNKNOWN) {
            if (binderWriteAvailable && binderState == SystemState.UNKNOWN) {
                reasons.add("IMultiTaskingBinder không cung cấp getter đọc trạng thái");
            } else if (!binderWriteAvailable) {
                reasons.add("Thiếu IMultiTaskingBinder");
            }
            if (!provider.available()) {
                reasons.add(provider.error().isEmpty() ? "Thiếu DesktopMode SettingsProvider" : provider.error());
            } else if (provider.state() == SystemState.UNKNOWN) {
                reasons.add("SettingsProvider không trả giá trị (" + provider.error() + ")");
            }
            if (settingsState == SystemState.UNKNOWN) {
                reasons.add("Settings Global/Secure/System không có cờ High Refresh");
            }
            if (dumpsysDesktop == SystemState.UNKNOWN && dumpsysMw == SystemState.UNKNOWN) {
                reasons.add("dumpsys không công khai cờ high_resolutions_for_external");
            }
        }
        String providerVal = !settingsMatch.isEmpty()
                ? settingsMatch
                : provider.available()
                        ? (provider.rawValue().isEmpty() ? provider.error() : provider.rawValue())
                        : (provider.error().isEmpty() ? "Không tồn tại" : provider.error());
        return new Inspection(
                resolvedState,
                backend,
                capability,
                getterSummary,
                providerVal,
                dumpsysDesktop.name(),
                displayPortState,
                dumpsysMw.name(),
                String.join("; ", reasons));
    }

    static Ownership resolveOwnership(SystemState systemState, boolean hasManagedSession) {
        if (hasManagedSession) return Ownership.MANAGED;
        if (systemState == SystemState.ON) return Ownership.EXTERNAL;
        if (systemState == SystemState.OFF) return Ownership.NONE;
        return Ownership.UNKNOWN;
    }

    static String probe() {
        try {
            Object b = binder();
            Method getter = findBinderGetter(Class.forName(MULTITASKING));
            if (getter == null) getter = findBinderGetter(b.getClass());
            return "Samsung High Refresh · Binder ghi khả dụng"
                    + (getter != null ? " · getter=" + getter.getName() : " · không có getter đọc trạng thái");
        } catch (Exception error) {
            return "Samsung High Refresh · " + error.getClass().getSimpleName() + " · " + error.getMessage();
        }
    }

    private static String dumpsys(String service) {
        try {
            Process process = new ProcessBuilder("/system/bin/dumpsys", "-t", "2", service)
                    .directory(new File("/data/local/tmp")).redirectErrorStream(true).start();
            FutureTask<String> reader = new FutureTask<>(() -> {
                StringBuilder out = new StringBuilder();
                try (var in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = in.readLine()) != null;) {
                        if (out.length() < 8192 && DUMP_INTERESTING_LINE.matcher(line).find()) {
                            out.append(line).append('\n');
                        }
                    }
                }
                return out.toString();
            });
            Thread t = new Thread(reader, "sf-hr-dump");
            t.setDaemon(true);
            t.start();
            try {
                if (!process.waitFor(1800, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return "";
                return reader.get(150, TimeUnit.MILLISECONDS);
            } finally {
                process.destroyForcibly();
            }
        } catch (Exception ignored) {
            return "";
        }
    }
}
