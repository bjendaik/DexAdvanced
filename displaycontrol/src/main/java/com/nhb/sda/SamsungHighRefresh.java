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
    static final String MULTISTAR_JSON_REPO = "multistar_setting_json_repository";
    static final String MULTISTAR_ALL_REPO = "multistar_all_setting_repository";
    static final String MULTISTAR_MASTER_SETTING = "multistar_master_setting";
    static final String MULTISTAR_KEY_DEX_HIGH_RES = "dexHighResolutionExternalDisplay";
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
    private static final Pattern ACTIVITY_HR_FLAG = Pattern.compile(
            "(?i)mHighResolutionsForExternalDesktopEnabled\\s*[:=]\\s*(true|false|1|0)");
    private static final Pattern MULTIWINDOW_FLAG = Pattern.compile(
            "(?i)(?:m?(?:enable|allow|is)?HighResolutions?(?:For)?External(?:Desktop)?(?:Enabled)?|high_resolutions_for_external(?:_desktop)?|highResolutionsForExternalDesktop)\\s*[:=]\\s*(true|false|1|0)");
    private static final Pattern DISPLAYPORT_LINE = Pattern.compile(
            "(?i)DisplayPortState|mExternalDisplayConnected|mDualModeEnabled|mHdmiDisplayConnected|high_resolutions_for_external|highResolutions?ForExternal");
    private static final Pattern DUMP_INTERESTING_LINE = Pattern.compile(
            "(?i)DisplayPortState|mExternalDisplayConnected|mDualModeEnabled|mHdmiDisplayConnected|high_resolutions_for_external|highResolutions?ForExternal|enableHighResolution|allowAllResolutions|desktop.*high");

    enum SystemState { ON, OFF, UNKNOWN }
    enum Ownership { MANAGED, EXTERNAL, NONE, UNKNOWN }
    enum Backend { SAMSUNG_BINDER, LEGACY_PROVIDER, UNKNOWN }
    enum Capability { SUPPORTED, READ_ONLY, DENIED, UNSUPPORTED, UNKNOWN }

    record ProviderReading(boolean available, SystemState state, String rawValue, String error) {}

    record MultiStarReading(boolean present, boolean validSchema, SystemState state,
                            String raw, String detail) {}

    record SplitRepo(String json, String suffix) {}

    record JsonEntry(String key, int valueStart, int valueEnd, char firstChar) {}

    record Inspection(SystemState systemState, Backend backend, Capability capability,
                      String getterResult, String providerValue, String dumpsysValue,
                      String displayPortState, String multiWindowValue, String unverifiableReason,
                      SystemState multiStarState, String multiStarDetail,
                      SystemState runtimeState, SystemState multiStarMasterState) {
        Inspection(SystemState systemState, Backend backend, Capability capability,
                   String getterResult, String providerValue, String dumpsysValue,
                   String displayPortState, String multiWindowValue, String unverifiableReason) {
            this(systemState, backend, capability, getterResult, providerValue, dumpsysValue,
                    displayPortState, multiWindowValue, unverifiableReason,
                    SystemState.UNKNOWN, "", SystemState.UNKNOWN, SystemState.UNKNOWN);
        }

        Inspection(SystemState systemState, Backend backend, Capability capability,
                   String getterResult, String providerValue, String dumpsysValue,
                   String displayPortState, String multiWindowValue, String unverifiableReason,
                   SystemState multiStarState, String multiStarDetail,
                   SystemState runtimeState) {
            this(systemState, backend, capability, getterResult, providerValue, dumpsysValue,
                    displayPortState, multiWindowValue, unverifiableReason,
                    multiStarState, multiStarDetail, runtimeState, SystemState.UNKNOWN);
        }
    }

    record SyncResult(boolean ok, boolean primarySynced, boolean secondarySynced,
                      SystemState runtimeState, Backend usedBackend, Capability capability,
                      String message) {
        SyncResult(boolean ok, boolean primarySynced, boolean secondarySynced,
                   SystemState runtimeState, String message) {
            this(ok, primarySynced, secondarySynced, runtimeState, Backend.UNKNOWN,
                    ok ? Capability.SUPPORTED : Capability.UNKNOWN, message);
        }
    }

    interface SettingsAccess {
        String getSecure(String key);
        boolean putSecure(String key, String value);
    }

    interface BinderAccess {
        void set(boolean enabled) throws Exception;
    }

    interface ProviderAccess {
        void set(boolean enabled) throws Exception;
    }

    interface RuntimeReader {
        SystemState read();
    }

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

    /** Internal Binder-only toggle (used by QualcommModeController.reconnectTo() without touching MultiStar). */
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

    static SettingsAccess secureSettingsAccess(Context context) {
        ContentResolver cr = resolveShellContext(context).getContentResolver();
        return new SettingsAccess() {
            @Override public String getSecure(String key) {
                try { return Settings.Secure.getString(cr, key); }
                catch (Exception ignored) { return null; }
            }
            @Override public boolean putSecure(String key, String value) {
                try { return Settings.Secure.putString(cr, key, value); }
                catch (Exception ignored) { return false; }
            }
        };
    }

    /**
     * One-way MultiStar policy (DEV 2): DexAdvanced toggles the Samsung API / Legacy Provider
     * runtime without writing back to MultiStar repositories.
     */
    static SyncResult setAndSync(Context context, Backend backend, boolean enabled) {
        ProviderAccess legacyProvider = v -> writeProvider(context, v);
        if (backend == Backend.LEGACY_PROVIDER) {
            return applyUnlockToggle(enabled, null, legacyProvider, () -> readRuntimeState(false));
        }
        if (backend != Backend.SAMSUNG_BINDER) {
            return new SyncResult(false, false, false, SystemState.UNKNOWN,
                    Backend.UNKNOWN, Capability.UNSUPPORTED,
                    "Firmware không có backend Samsung High Refresh khả dụng");
        }
        return applyUnlockToggle(enabled, SamsungHighRefresh::set, legacyProvider, () -> readRuntimeState(true));
    }

    static SyncResult applyUnlockToggle(boolean enabled, BinderAccess binderAccess,
                                        ProviderAccess legacyProvider, RuntimeReader runtimeReader) {
        SystemState expected = enabled ? SystemState.ON : SystemState.OFF;
        boolean binderAttempted = false;
        boolean binderDenied = false;
        Exception binderError = null;

        if (binderAccess != null) {
            binderAttempted = true;
            try {
                binderAccess.set(enabled);
                SystemState afterRuntime = runtimeReader != null ? runtimeReader.read() : SystemState.UNKNOWN;
                if (afterRuntime != SystemState.UNKNOWN && afterRuntime != expected) {
                    return new SyncResult(false, false, false, afterRuntime,
                            Backend.SAMSUNG_BINDER, Capability.SUPPORTED,
                            "Trạng thái runtime Samsung không khớp sau khi đổi công tắc");
                }
                String msg = afterRuntime == expected
                        ? (enabled
                                ? "Đã bật Samsung Resolution Unlock (runtime đã xác minh)"
                                : "Đã tắt Samsung Resolution Unlock (runtime đã xác minh)")
                        : (enabled
                                ? "Đã gửi lệnh bật Samsung Resolution Unlock (chưa đọc được runtime)"
                                : "Đã gửi lệnh tắt Samsung Resolution Unlock (chưa đọc được runtime)");
                return new SyncResult(true, false, false, afterRuntime,
                        Backend.SAMSUNG_BINDER, Capability.SUPPORTED, msg);
            } catch (SecurityException denied) {
                binderDenied = true;
                binderError = denied;
            } catch (Exception error) {
                // Only fall back to legacy if the Binder call clearly threw before taking effect.
                return new SyncResult(false, false, false, SystemState.UNKNOWN,
                        Backend.SAMSUNG_BINDER, Capability.DENIED,
                        "Không gọi được IMultiTaskingBinder: " + error.getClass().getSimpleName());
            }
        }

        if (legacyProvider != null) {
            try {
                legacyProvider.set(enabled);
                return new SyncResult(true, false, false, expected,
                        Backend.LEGACY_PROVIDER, Capability.SUPPORTED,
                        enabled ? "Đã bật High Refresh qua Legacy SettingsProvider"
                                : "Đã tắt High Refresh qua Legacy SettingsProvider");
            } catch (ReadOnlyBackendException readOnly) {
                return new SyncResult(false, false, false, SystemState.UNKNOWN,
                        Backend.LEGACY_PROVIDER, Capability.READ_ONLY,
                        "Legacy SettingsProvider chỉ cho phép đọc dưới Shizuku UID 2000; hãy bật trực tiếp trong Good Lock MultiStar");
            } catch (SecurityException denied) {
                return new SyncResult(false, false, false, SystemState.UNKNOWN,
                        Backend.LEGACY_PROVIDER, Capability.READ_ONLY,
                        "Legacy SettingsProvider chỉ cho phép đọc dưới Shizuku UID 2000; hãy bật trực tiếp trong Good Lock MultiStar");
            } catch (Exception missing) {
                if (binderDenied) {
                    return new SyncResult(false, false, false, SystemState.UNKNOWN,
                            Backend.SAMSUNG_BINDER, Capability.DENIED,
                            "IMultiTaskingBinder bị từ chối quyền (" + binderError.getClass().getSimpleName()
                                    + ") và không có Legacy SettingsProvider");
                }
                return new SyncResult(false, false, false, SystemState.UNKNOWN,
                        Backend.UNKNOWN, Capability.UNSUPPORTED,
                        "Firmware không có backend Samsung High Refresh khả dụng");
            }
        }

        if (binderDenied) {
            return new SyncResult(false, false, false, SystemState.UNKNOWN,
                    Backend.SAMSUNG_BINDER, Capability.DENIED,
                    "IMultiTaskingBinder bị từ chối quyền (" + binderError.getClass().getSimpleName() + ")");
        }
        return new SyncResult(false, false, false, SystemState.UNKNOWN,
                Backend.UNKNOWN, Capability.UNSUPPORTED,
                binderAttempted ? "Không gọi được IMultiTaskingBinder"
                        : "Firmware không có backend Samsung High Refresh khả dụng");
    }

    /**
     * Resolves the effective High Refresh switch state while keeping MultiStar configured state,
     * Samsung runtime state, DexAdvanced requested state, and managed session independent.
     * A stale MultiStar value that did not change externally never overrides DexAdvanced's action.
     */
    static SystemState resolveEffectiveState(SystemState multiStarState,
                                             SystemState lastObservedMultiStar,
                                             SystemState runtimeState,
                                             SystemState requestedState,
                                             boolean hasManagedSession) {
        boolean multiStarChanged = multiStarState != SystemState.UNKNOWN
                && lastObservedMultiStar != SystemState.UNKNOWN
                && multiStarState != lastObservedMultiStar;
        if (multiStarChanged) {
            return multiStarState;
        }
        if (runtimeState != SystemState.UNKNOWN) {
            return runtimeState;
        }
        if (hasManagedSession) {
            return SystemState.ON;
        }
        if (requestedState == SystemState.ON || requestedState == SystemState.OFF) {
            return requestedState;
        }
        return multiStarState;
    }

    enum ActionSource {
        NONE,
        MULTISTAR,
        DEX_ADVANCED
    }

    /**
     * Single source of truth for one-way MultiStar -> DexAdvanced state synchronization.
     * Prevents a MultiStar transition from being consumed by whichever caller reads first
     * (watchdog, recovery, status, appPacing) and prevents stale Samsung runtime from
     * overriding the user's latest MultiStar or DexAdvanced toggle.
     */
    static final class SyncState {
        SystemState multiStarConfigured = SystemState.UNKNOWN;
        SystemState multiStarMaster = SystemState.UNKNOWN;
        SystemState runtimeState = SystemState.UNKNOWN;
        SystemState dexRequestedState = SystemState.UNKNOWN;
        ActionSource lastActionSource = ActionSource.NONE;
        long multiStarEventSeq;
        boolean needsVerification;

        boolean observeMultiStar(SystemState current, SystemState master) {
            if (master != null && master != SystemState.UNKNOWN) {
                multiStarMaster = master;
            }
            if (current == null || current == SystemState.UNKNOWN) {
                return false;
            }
            if (multiStarConfigured == SystemState.UNKNOWN) {
                multiStarConfigured = current;
                return false;
            }
            if (current != multiStarConfigured) {
                multiStarConfigured = current;
                lastActionSource = ActionSource.MULTISTAR;
                dexRequestedState = SystemState.UNKNOWN;
                multiStarEventSeq++;
                needsVerification = runtimeState != current;
                return true;
            }
            return false;
        }

        void observeRuntime(SystemState current) {
            if (current == null || current == SystemState.UNKNOWN) {
                return;
            }
            runtimeState = current;
            SystemState target = targetState();
            if (target != SystemState.UNKNOWN) {
                needsVerification = current != target;
            }
        }

        void recordDexAction(SystemState target, SystemState observedRuntime) {
            if (target == SystemState.ON || target == SystemState.OFF) {
                dexRequestedState = target;
                lastActionSource = ActionSource.DEX_ADVANCED;
            }
            if (observedRuntime != null && observedRuntime != SystemState.UNKNOWN) {
                runtimeState = observedRuntime;
            }
            needsVerification = target != SystemState.UNKNOWN && runtimeState != target;
        }

        void resetRuntimeCache() {
            runtimeState = SystemState.UNKNOWN;
            lastActionSource = ActionSource.NONE;
            needsVerification = false;
            dexRequestedState = SystemState.UNKNOWN;
            multiStarConfigured = SystemState.UNKNOWN;
            multiStarMaster = SystemState.UNKNOWN;
        }

        private SystemState targetState() {
            if (lastActionSource == ActionSource.MULTISTAR && multiStarConfigured != SystemState.UNKNOWN) {
                return multiStarConfigured;
            }
            if (lastActionSource == ActionSource.DEX_ADVANCED && dexRequestedState != SystemState.UNKNOWN) {
                return dexRequestedState;
            }
            return SystemState.UNKNOWN;
        }

        SystemState effectiveState(boolean hasManagedSession) {
            if (lastActionSource == ActionSource.MULTISTAR && multiStarConfigured != SystemState.UNKNOWN) {
                return multiStarConfigured;
            }
            if (lastActionSource == ActionSource.DEX_ADVANCED && dexRequestedState != SystemState.UNKNOWN) {
                return dexRequestedState;
            }
            if (runtimeState != SystemState.UNKNOWN) {
                return runtimeState;
            }
            if (hasManagedSession) {
                return SystemState.ON;
            }
            return multiStarConfigured;
        }
    }

    static SystemState parseMultiStarMaster(String raw) {
        if (raw == null) return SystemState.UNKNOWN;
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || "null".equals(trimmed)) return SystemState.UNKNOWN;
        if ("true".equals(trimmed) || "1".equals(trimmed) || "on".equals(trimmed)) return SystemState.ON;
        if ("false".equals(trimmed) || "0".equals(trimmed) || "off".equals(trimmed)) return SystemState.OFF;
        return SystemState.UNKNOWN;
    }

    record MultiStarRawReading(String primary, String secondary, String master,
                               String source, int userId, String error) {}

    private static volatile MultiStarRawReading lastMultiStarRaw =
            new MultiStarRawReading(null, null, null, "none", 0, "");

    static MultiStarRawReading lastMultiStarRaw() {
        return lastMultiStarRaw;
    }

    static int activeUserId() {
        try {
            Method m = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser");
            Object v = m.invoke(null);
            if (v instanceof Integer id && id >= 0) return id;
        } catch (Exception ignored) { }
        try {
            return android.os.Process.myUid() / 100000;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static String readSecureForUser(ContentResolver cr, String key, int userId) throws Exception {
        if (userId > 0) {
            try {
                Method m = Settings.Secure.class.getMethod("getStringForUser",
                        ContentResolver.class, String.class, int.class);
                Object v = m.invoke(null, cr, key, userId);
                return v instanceof String s ? s : null;
            } catch (NoSuchMethodException ignored) { }
        }
        return Settings.Secure.getString(cr, key);
    }

    static MultiStarRawReading readMultiStarRaw(Context context) {
        int userId = activeUserId();
        if (context == null) {
            return new MultiStarRawReading(null, null, null, "none", userId, "Thiếu Context");
        }
        String primary = null, secondary = null, master = null;
        boolean usedShell = false, usedApp = false;
        var errors = new ArrayList<String>();
        Context shellCtx = resolveShellContext(context);
        if (shellCtx != null && shellCtx != context) {
            try {
                ContentResolver cr = shellCtx.getContentResolver();
                primary = readSecureForUser(cr, MULTISTAR_JSON_REPO, userId);
                secondary = readSecureForUser(cr, MULTISTAR_ALL_REPO, userId);
                master = readSecureForUser(cr, MULTISTAR_MASTER_SETTING, userId);
                usedShell = true;
            } catch (Exception e) {
                errors.add("shell:" + e.getClass().getSimpleName());
            }
        }
        if (primary == null && secondary == null && master == null) {
            try {
                ContentResolver cr = context.getContentResolver();
                if (primary == null) primary = readSecureForUser(cr, MULTISTAR_JSON_REPO, userId);
                if (secondary == null) secondary = readSecureForUser(cr, MULTISTAR_ALL_REPO, userId);
                if (master == null) master = readSecureForUser(cr, MULTISTAR_MASTER_SETTING, userId);
                usedApp = true;
            } catch (Exception e) {
                errors.add("app:" + e.getClass().getSimpleName());
            }
        }
        String source = usedShell && usedApp ? "shell+app"
                : usedShell ? "shell"
                : usedApp ? "app"
                : "error";
        MultiStarRawReading result = new MultiStarRawReading(
                primary, secondary, master, source, userId, String.join(",", errors));
        lastMultiStarRaw = result;
        return result;
    }

    static SystemState readMultiStarMaster(Context context) {
        if (context == null) return SystemState.UNKNOWN;
        return parseMultiStarMaster(readMultiStarRaw(context).master());
    }

    /**
     * Reads MultiStar configured state read-only across primary JSON v1 repository, secondary
     * all-setting repository (fallback), and master switch. Never modifies any setting.
     */
    static MultiStarReading readMultiStarConfigured(String primaryRaw, String secondaryRaw, String masterRaw) {
        SystemState master = parseMultiStarMaster(masterRaw);
        MultiStarReading primary = parsePrimaryMultiStar(primaryRaw);
        MultiStarReading secondary = parseSecondaryMultiStar(secondaryRaw);
        if (master == SystemState.OFF) {
            return new MultiStarReading(true, primary.validSchema() || secondary.validSchema(),
                    SystemState.OFF, primaryRaw, "MultiStar master=OFF");
        }
        if (primary.validSchema() && primary.state() != SystemState.UNKNOWN) {
            return primary;
        }
        if (secondary.validSchema() && secondary.state() != SystemState.UNKNOWN) {
            return secondary;
        }
        if (primary.present()) return primary;
        if (secondary.present()) return secondary;
        return new MultiStarReading(false, false, SystemState.UNKNOWN, null, "Chưa cài hoặc không có repository MultiStar");
    }

    static SyncResult syncMultiStarToggle(boolean enabled, BinderAccess binderAccess,
                                          SettingsAccess settings, RuntimeReader runtimeReader) {
        // DEV 2 one-way policy: keep signature compatible while never mutating MultiStar settings.
        return applyUnlockToggle(enabled, binderAccess, null, runtimeReader);
    }

    private static void rollbackBinder(BinderAccess binderAccess, SystemState rollbackState) {
        if (rollbackState == SystemState.UNKNOWN) return;
        try {
            binderAccess.set(rollbackState == SystemState.ON);
        } catch (Exception ignored) { }
    }

    private static boolean suffixEquals(String a, String b) {
        SplitRepo sa = splitJsonAndSuffix(a);
        SplitRepo sb = splitJsonAndSuffix(b);
        return sa != null && sb != null && sa.suffix().equals(sb.suffix());
    }

    static MultiStarReading readPrimaryMultiStar(Context context) {
        if (context == null) return new MultiStarReading(false, false, SystemState.UNKNOWN, null, "Thiếu Context");
        try {
            ContentResolver cr = resolveShellContext(context).getContentResolver();
            return parsePrimaryMultiStar(Settings.Secure.getString(cr, MULTISTAR_JSON_REPO));
        } catch (Exception e) {
            return new MultiStarReading(false, false, SystemState.UNKNOWN, null, e.getClass().getSimpleName());
        }
    }

    static MultiStarReading parsePrimaryMultiStar(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new MultiStarReading(false, false, SystemState.UNKNOWN, raw, "Không có repository MultiStar");
        }
        SplitRepo split = splitJsonAndSuffix(raw);
        if (split == null || !split.suffix().trim().isEmpty()) {
            return new MultiStarReading(true, false, SystemState.UNKNOWN, raw, "JSON MultiStar không hợp lệ");
        }
        String json = split.json();
        JsonEntry versionEntry = findTopLevelEntry(json, "version");
        if (versionEntry == null || !isIntegerLiteral(json, versionEntry, 1)) {
            return new MultiStarReading(true, false, SystemState.UNKNOWN, raw, "Schema MultiStar chưa hỗ trợ");
        }
        JsonEntry settingsEntry = findTopLevelEntry(json, "settings");
        if (settingsEntry == null || settingsEntry.firstChar() != '{') {
            return new MultiStarReading(true, false, SystemState.UNKNOWN, raw, "Thiếu object settings");
        }
        String settingsJson = json.substring(settingsEntry.valueStart(), settingsEntry.valueEnd());
        JsonEntry flag = findTopLevelEntry(settingsJson, MULTISTAR_KEY_DEX_HIGH_RES);
        if (flag == null) {
            return new MultiStarReading(true, true, SystemState.UNKNOWN, raw, "Thiếu khóa dexHighResolutionExternalDisplay");
        }
        String token = settingsJson.substring(flag.valueStart(), flag.valueEnd()).trim();
        if ("true".equals(token)) return new MultiStarReading(true, true, SystemState.ON, raw, "MultiStar JSON v1=true");
        if ("false".equals(token)) return new MultiStarReading(true, true, SystemState.OFF, raw, "MultiStar JSON v1=false");
        return new MultiStarReading(true, false, SystemState.UNKNOWN, raw, "Kiểu dữ liệu dexHighResolutionExternalDisplay không hợp lệ");
    }

    static String updatePrimaryMultiStar(String raw, boolean enabled) {
        if (raw == null || raw.isEmpty()) return null;
        SplitRepo split = splitJsonAndSuffix(raw);
        if (split == null || !split.suffix().trim().isEmpty()) return null;
        String json = split.json();
        JsonEntry versionEntry = findTopLevelEntry(json, "version");
        if (versionEntry == null || !isIntegerLiteral(json, versionEntry, 1)) return null;
        JsonEntry settingsEntry = findTopLevelEntry(json, "settings");
        if (settingsEntry == null || settingsEntry.firstChar() != '{') return null;
        String settingsJson = json.substring(settingsEntry.valueStart(), settingsEntry.valueEnd());
        String updatedSettings;
        JsonEntry flag = findTopLevelEntry(settingsJson, MULTISTAR_KEY_DEX_HIGH_RES);
        String newValue = enabled ? "true" : "false";
        if (flag != null) {
            String token = settingsJson.substring(flag.valueStart(), flag.valueEnd()).trim();
            if (!"true".equals(token) && !"false".equals(token)) return null;
            updatedSettings = settingsJson.substring(0, flag.valueStart()) + newValue + settingsJson.substring(flag.valueEnd());
        } else {
            updatedSettings = insertBooleanInObject(settingsJson, MULTISTAR_KEY_DEX_HIGH_RES, enabled);
            if (updatedSettings == null) return null;
        }
        int leadingLen = raw.indexOf(json);
        return raw.substring(0, leadingLen) + json.substring(0, settingsEntry.valueStart())
                + updatedSettings + json.substring(settingsEntry.valueEnd())
                + raw.substring(leadingLen + json.length());
    }

    static MultiStarReading parseSecondaryMultiStar(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new MultiStarReading(false, false, SystemState.UNKNOWN, raw, "Không có repository phụ");
        }
        SplitRepo split = splitJsonAndSuffix(raw);
        if (split == null || (!split.suffix().isEmpty() && !split.suffix().startsWith("#"))) {
            return new MultiStarReading(true, false, SystemState.UNKNOWN, raw, "Định dạng repository phụ không hợp lệ");
        }
        String json = split.json();
        JsonEntry flag = findTopLevelEntry(json, MULTISTAR_KEY_DEX_HIGH_RES);
        String owner = json;
        if (flag == null) {
            JsonEntry settingsEntry = findTopLevelEntry(json, "settings");
            if (settingsEntry != null && settingsEntry.firstChar() == '{') {
                owner = json.substring(settingsEntry.valueStart(), settingsEntry.valueEnd());
                flag = findTopLevelEntry(owner, MULTISTAR_KEY_DEX_HIGH_RES);
            }
        }
        if (flag == null) {
            return new MultiStarReading(true, false, SystemState.UNKNOWN, raw, "Không có khóa tương ứng");
        }
        SystemState parsed = parseJsonFlagToken(owner.substring(flag.valueStart(), flag.valueEnd()));
        return new MultiStarReading(true, parsed != SystemState.UNKNOWN, parsed, raw, "MultiStar all repo");
    }

    static String updateSecondaryMultiStar(String raw, boolean enabled) {
        if (raw == null || raw.isEmpty()) return null;
        SplitRepo split = splitJsonAndSuffix(raw);
        if (split == null || (!split.suffix().isEmpty() && !split.suffix().startsWith("#"))) return null;
        String json = split.json();
        int baseOffset = 0;
        String owner = json;
        JsonEntry flag = findTopLevelEntry(json, MULTISTAR_KEY_DEX_HIGH_RES);
        if (flag == null) {
            JsonEntry settingsEntry = findTopLevelEntry(json, "settings");
            if (settingsEntry == null || settingsEntry.firstChar() != '{') return null;
            baseOffset = settingsEntry.valueStart();
            owner = json.substring(settingsEntry.valueStart(), settingsEntry.valueEnd());
            flag = findTopLevelEntry(owner, MULTISTAR_KEY_DEX_HIGH_RES);
        }
        if (flag == null) return null;
        String token = owner.substring(flag.valueStart(), flag.valueEnd());
        String replacement = formatPreservingType(token, enabled);
        if (replacement == null) return null;
        int start = baseOffset + flag.valueStart();
        int end = baseOffset + flag.valueEnd();
        int leadingLen = raw.indexOf(json);
        return raw.substring(0, leadingLen) + json.substring(0, start) + replacement
                + json.substring(end) + split.suffix();
    }

    private static SystemState parseJsonFlagToken(String token) {
        String trimmed = token.trim();
        if ("true".equals(trimmed) || "1".equals(trimmed)
                || "\"true\"".equalsIgnoreCase(trimmed) || "\"1\"".equals(trimmed)) return SystemState.ON;
        if ("false".equals(trimmed) || "0".equals(trimmed)
                || "\"false\"".equalsIgnoreCase(trimmed) || "\"0\"".equals(trimmed)) return SystemState.OFF;
        return SystemState.UNKNOWN;
    }

    private static String formatPreservingType(String token, boolean enabled) {
        String trimmed = token.trim();
        if ("true".equals(trimmed) || "false".equals(trimmed)) return enabled ? "true" : "false";
        if ("1".equals(trimmed) || "0".equals(trimmed)) return enabled ? "1" : "0";
        if ("\"true\"".equalsIgnoreCase(trimmed) || "\"false\"".equalsIgnoreCase(trimmed)) {
            return enabled ? "\"true\"" : "\"false\"";
        }
        if ("\"1\"".equals(trimmed) || "\"0\"".equals(trimmed)) return enabled ? "\"1\"" : "\"0\"";
        return null;
    }

    private static String insertBooleanInObject(String objectJson, String key, boolean enabled) {
        if (objectJson.length() < 2 || objectJson.charAt(0) != '{'
                || objectJson.charAt(objectJson.length() - 1) != '}') return null;
        String body = objectJson.substring(1, objectJson.length() - 1).trim();
        String pair = "\"" + key + "\":" + (enabled ? "true" : "false");
        if (body.isEmpty()) return "{" + pair + "}";
        return "{" + pair + "," + objectJson.substring(1);
    }

    private static boolean isIntegerLiteral(String json, JsonEntry entry, int expected) {
        String token = json.substring(entry.valueStart(), entry.valueEnd()).trim();
        return Integer.toString(expected).equals(token);
    }

    static SplitRepo splitJsonAndSuffix(String raw) {
        if (raw == null) return null;
        int start = skipWhitespace(raw, 0, raw.length());
        if (start >= raw.length() || raw.charAt(start) != '{') return null;
        int end = scanJsonValue(raw, start, raw.length());
        if (end < 0) return null;
        return new SplitRepo(raw.substring(start, end), raw.substring(end));
    }

    private static JsonEntry findTopLevelEntry(String objectJson, String targetKey) {
        if (objectJson == null) return null;
        int n = objectJson.length();
        int i = skipWhitespace(objectJson, 0, n);
        if (i >= n || objectJson.charAt(i) != '{') return null;
        i = skipWhitespace(objectJson, i + 1, n);
        if (i < n && objectJson.charAt(i) == '}') return null;
        while (i < n) {
            if (objectJson.charAt(i) != '"') return null;
            int keyEnd = scanJsonString(objectJson, i, n);
            if (keyEnd < 0) return null;
            String key = unescapeJsonString(objectJson.substring(i + 1, keyEnd - 1));
            i = skipWhitespace(objectJson, keyEnd, n);
            if (i >= n || objectJson.charAt(i) != ':') return null;
            int valStart = skipWhitespace(objectJson, i + 1, n);
            int valEnd = scanJsonValue(objectJson, valStart, n);
            if (valEnd < 0) return null;
            if (targetKey.equals(key)) {
                return new JsonEntry(key, valStart, valEnd, objectJson.charAt(valStart));
            }
            i = skipWhitespace(objectJson, valEnd, n);
            if (i >= n) return null;
            if (objectJson.charAt(i) == '}') return null;
            if (objectJson.charAt(i) != ',') return null;
            i = skipWhitespace(objectJson, i + 1, n);
        }
        return null;
    }

    private static int skipWhitespace(String s, int i, int n) {
        while (i < n) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break;
            i++;
        }
        return i;
    }

    private static int scanJsonString(String s, int start, int n) {
        if (start >= n || s.charAt(start) != '"') return -1;
        int i = start + 1;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\') {
                if (i + 1 >= n) return -1;
                char esc = s.charAt(i + 1);
                if (esc == 'u') {
                    if (i + 6 > n) return -1;
                    i += 6;
                } else {
                    i += 2;
                }
            } else if (c == '"') {
                return i + 1;
            } else if (c < 0x20) {
                return -1;
            } else {
                i++;
            }
        }
        return -1;
    }

    private static int scanJsonValue(String s, int start, int n) {
        if (start >= n) return -1;
        char c = s.charAt(start);
        if (c == '"') return scanJsonString(s, start, n);
        if (c == '{') {
            int i = skipWhitespace(s, start + 1, n);
            if (i < n && s.charAt(i) == '}') return i + 1;
            while (i < n) {
                int keyEnd = scanJsonString(s, i, n);
                if (keyEnd < 0) return -1;
                i = skipWhitespace(s, keyEnd, n);
                if (i >= n || s.charAt(i) != ':') return -1;
                i = skipWhitespace(s, i + 1, n);
                int valEnd = scanJsonValue(s, i, n);
                if (valEnd < 0) return -1;
                i = skipWhitespace(s, valEnd, n);
                if (i >= n) return -1;
                if (s.charAt(i) == '}') return i + 1;
                if (s.charAt(i) != ',') return -1;
                i = skipWhitespace(s, i + 1, n);
            }
            return -1;
        }
        if (c == '[') {
            int i = skipWhitespace(s, start + 1, n);
            if (i < n && s.charAt(i) == ']') return i + 1;
            while (i < n) {
                int valEnd = scanJsonValue(s, i, n);
                if (valEnd < 0) return -1;
                i = skipWhitespace(s, valEnd, n);
                if (i >= n) return -1;
                if (s.charAt(i) == ']') return i + 1;
                if (s.charAt(i) != ',') return -1;
                i = skipWhitespace(s, i + 1, n);
            }
            return -1;
        }
        if (s.startsWith("true", start)) return start + 4;
        if (s.startsWith("false", start)) return start + 5;
        if (s.startsWith("null", start)) return start + 4;
        if (c == '-' || (c >= '0' && c <= '9')) {
            int i = start;
            if (s.charAt(i) == '-') i++;
            int digitsStart = i;
            while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            if (i == digitsStart) return -1;
            if (i < n && s.charAt(i) == '.') {
                i++;
                int fracStart = i;
                while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
                if (i == fracStart) return -1;
            }
            if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                int expStart = i;
                while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
                if (i == expStart) return -1;
            }
            return i;
        }
        return -1;
    }

    private static String unescapeJsonString(String raw) {
        if (raw.indexOf('\\') < 0) return raw;
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                switch (next) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (i + 4 < raw.length()) {
                            try {
                                out.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                out.append('u');
                            }
                        }
                    }
                    default -> out.append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    static SystemState readRuntimeState(boolean includeDumps) {
        try {
            Object b = binder();
            Method getter = findBinderGetter(Class.forName(MULTITASKING));
            if (getter == null) getter = findBinderGetter(b.getClass());
            if (getter != null) {
                SystemState state = parseGetterResult(getter.invoke(b));
                if (state != SystemState.UNKNOWN) return state;
            }
        } catch (Exception ignored) { }
        if (!includeDumps) return SystemState.UNKNOWN;
        return parseFlag(dumpsys("activity", ACTIVITY_HR_FLAG), ACTIVITY_HR_FLAG);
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

        MultiStarRawReading rawMs = readMultiStarRaw(context);
        lastMultiStarRaw = rawMs;
        String msPrimary = rawMs.primary(), msSecondary = rawMs.secondary(), msMaster = rawMs.master();
        SystemState multiStarMaster = parseMultiStarMaster(msMaster);
        MultiStarReading multiStar = readMultiStarConfigured(msPrimary, msSecondary, msMaster);
        ProviderReading provider = readProvider(context);
        String[] settingsFound = readAndroidSettings(context);
        SystemState settingsState = SystemState.valueOf(settingsFound[0]);
        String settingsMatch = settingsFound[1];

        SystemState activityRuntime = binderState != SystemState.UNKNOWN
                ? binderState
                : (includeDumps ? parseFlag(dumpsys("activity", ACTIVITY_HR_FLAG), ACTIVITY_HR_FLAG) : SystemState.UNKNOWN);

        String desktopDump = includeDumps ? dumpsys("desktopmode", DUMP_INTERESTING_LINE) : "";
        String multiWindowDump = includeDumps ? dumpsys("multiwindow", DUMP_INTERESTING_LINE) : "";
        SystemState dumpsysDesktop = parseFlag(desktopDump, DESKTOP_FLAG);
        SystemState dumpsysMw = parseFlag(multiWindowDump, MULTIWINDOW_FLAG);
        if (includeDumps && dumpsysDesktop == SystemState.UNKNOWN && dumpsysMw == SystemState.UNKNOWN
                && binderState == SystemState.UNKNOWN && provider.state() == SystemState.UNKNOWN
                && settingsState == SystemState.UNKNOWN && !multiStar.validSchema()
                && activityRuntime == SystemState.UNKNOWN) {
            String windowDump = dumpsys("window", DUMP_INTERESTING_LINE);
            dumpsysMw = parseFlag(windowDump, MULTIWINDOW_FLAG);
            if (dumpsysMw == SystemState.UNKNOWN) {
                dumpsysMw = parseFlag(dumpsys("display", DUMP_INTERESTING_LINE), MULTIWINDOW_FLAG);
            }
        }
        String dpState = extractDisplayPortState(desktopDump);
        return assembleInspection(
                binderWriteAvailable, binderState, getterSummary,
                provider, dumpsysDesktop, dumpsysMw, dpState, settingsState, settingsMatch,
                multiStar.state(), multiStar.detail(), activityRuntime, multiStarMaster);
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
                provider, dumpsysDesktop, dumpsysMw, displayPortState, SystemState.UNKNOWN, "",
                SystemState.UNKNOWN, "", binderState, SystemState.UNKNOWN);
    }

    static Inspection assembleInspection(boolean binderWriteAvailable, SystemState binderState, String getterSummary,
                                           ProviderReading provider, SystemState dumpsysDesktop,
                                           SystemState dumpsysMw, String displayPortState,
                                           SystemState settingsState, String settingsMatch) {
        return assembleInspection(binderWriteAvailable, binderState, getterSummary,
                provider, dumpsysDesktop, dumpsysMw, displayPortState, settingsState, settingsMatch,
                SystemState.UNKNOWN, "", binderState, SystemState.UNKNOWN);
    }

    static Inspection assembleInspection(boolean binderWriteAvailable, SystemState binderState, String getterSummary,
                                           ProviderReading provider, SystemState dumpsysDesktop,
                                           SystemState dumpsysMw, String displayPortState,
                                           SystemState settingsState, String settingsMatch,
                                           SystemState multiStarState, String multiStarDetail,
                                           SystemState runtimeState) {
        return assembleInspection(binderWriteAvailable, binderState, getterSummary,
                provider, dumpsysDesktop, dumpsysMw, displayPortState, settingsState, settingsMatch,
                multiStarState, multiStarDetail, runtimeState, SystemState.UNKNOWN);
    }

    static Inspection assembleInspection(boolean binderWriteAvailable, SystemState binderState, String getterSummary,
                                           ProviderReading provider, SystemState dumpsysDesktop,
                                           SystemState dumpsysMw, String displayPortState,
                                           SystemState settingsState, String settingsMatch,
                                           SystemState multiStarState, String multiStarDetail,
                                           SystemState runtimeState, SystemState multiStarMasterState) {
        SystemState resolvedState = SystemState.UNKNOWN;
        // Prefer live runtime state when readable; otherwise fall back to MultiStar configured state and legacy sources.
        if (binderState != SystemState.UNKNOWN) resolvedState = binderState;
        else if (runtimeState != SystemState.UNKNOWN) resolvedState = runtimeState;
        else if (multiStarState != SystemState.UNKNOWN) resolvedState = multiStarState;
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
            if (multiStarDetail != null && !multiStarDetail.isEmpty()) {
                reasons.add(multiStarDetail);
            }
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
            if (runtimeState == SystemState.UNKNOWN && dumpsysDesktop == SystemState.UNKNOWN && dumpsysMw == SystemState.UNKNOWN) {
                reasons.add("dumpsys không công khai cờ high_resolutions_for_external");
            }
        }
        String providerVal = multiStarState != SystemState.UNKNOWN
                ? "Secure:" + MULTISTAR_JSON_REPO + "=" + (multiStarState == SystemState.ON)
                        + (multiStarMasterState == SystemState.OFF ? " (master=OFF)" : "")
                : !settingsMatch.isEmpty()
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
                String.join("; ", reasons),
                multiStarState,
                multiStarDetail == null ? "" : multiStarDetail,
                runtimeState,
                multiStarMasterState);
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

    private static String dumpsys(String service, Pattern filter) {
        try {
            Process process = new ProcessBuilder("/system/bin/dumpsys", "-t", "2", service)
                    .directory(new File("/data/local/tmp")).redirectErrorStream(true).start();
            FutureTask<String> reader = new FutureTask<>(() -> {
                StringBuilder out = new StringBuilder();
                try (var in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = in.readLine()) != null;) {
                        if (out.length() < 8192 && filter.matcher(line).find()) {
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
