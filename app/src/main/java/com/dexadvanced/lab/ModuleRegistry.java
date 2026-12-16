package com.dexadvanced.lab;

import android.content.Context;
import android.content.pm.PackageManager;
import com.dexadvanced.bridge.ModularFeature;
import com.dexadvanced.sdk.CoreContract;
import com.dexadvanced.sdk.ResourceCatalog;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipFile;

public final class ModuleRegistry {
    private static final Set<String> PRINCIPAL = Set.of("displaycontrol", "bypass", "phonemirror", "multimonitor", "dexweb", "spen");

    static boolean isPrincipal(String id) { return PRINCIPAL.contains(id); }

    static boolean isVisibleInCatalog(Spec spec, ModuleReleaseState state, boolean experimental, boolean installed) {
        return isPrincipal(spec.id) || state.visible(experimental, installed);
    }

    public static final String HOST = "com.dexadvanced.app";
    public static final String TEST_ID = "testmodule";
    public static final String TEST_ACTIVITY = "com.dexadvanced.lab.testmodule.TestActivity";

    public enum Kind { MODULAR_FEATURE, FOREGROUND_READONLY, MOCK_REGRESSION }

    public static final class Spec {
        public final String id;
        public final String title;
        public final int titleRes;
        public final int descriptionRes;
        public final int iconRes;
        public final String filename;
        public final String entryClass;
        public final String activityClass;
        public final Set<String> resources;
        public final Set<String> permissions;
        public final Set<String> capabilities;
        public final boolean foregroundOnly;
        public final Kind kind;

        ModuleCatalog.Requirements requirements() {
            if (kind == Kind.MOCK_REGRESSION) {
                return new ModuleCatalog.Requirements(31, CoreContract.LEGACY_CATALOG_API, Map.of());
            }
            try {
                return ModuleCatalog.readRequirements(contract(), true);
            } catch (Exception error) {
                throw new IllegalStateException("Missing bundled module contract: " + id, error);
            }
        }

        private JSONObject contract() throws org.json.JSONException {
            return new JSONObject(BuildConfig.MODULE_CONTRACTS).optJSONObject(id);
        }

        ModuleReleaseState releaseState() {
            try {
                JSONObject json = contract();
                return json == null ? ModuleReleaseState.STABLE : ModuleReleaseState.parse(json.getString("releaseState"));
            } catch (org.json.JSONException error) {
                throw new IllegalStateException("Missing release metadata for " + id, error);
            }
        }

        Spec(String id, String title, int titleRes, int descriptionRes, int iconRes,
             String entryClass, String activityClass,
             Set<String> resources, Set<String> permissions, Set<String> capabilities,
             Kind kind) {
            this.id = id;
            this.title = title;
            this.titleRes = titleRes;
            this.descriptionRes = descriptionRes;
            this.iconRes = iconRes;
            this.filename = "DexAdvanced-" + id + ".apk";
            this.entryClass = entryClass;
            this.activityClass = activityClass;
            this.resources = Set.copyOf(resources);
            this.permissions = Set.copyOf(permissions);
            this.capabilities = Set.copyOf(capabilities);
            this.kind = kind;
            this.foregroundOnly = kind == Kind.FOREGROUND_READONLY;
        }
    }

    public static final List<Spec> REAL_SPECS = List.of(
            new Spec(
                    "displaycontrol", "Display Control", R.string.nav_display, R.string.desc_displaycontrol, R.drawable.ic_display,
                    "com.dexadvanced.lab.displaycontrol.DisplayFeatureEntry",
                    null,
                    Set.of(
                            ResourceCatalog.DISPLAY_EXTERNAL_MODE,
                            ResourceCatalog.DISPLAY_EXTERNAL_SCALE,
                            ResourceCatalog.DISPLAY_EXTERNAL_PACING,
                            ResourceCatalog.DISPLAY_EXTERNAL_BRIGHTNESS,
                            ResourceCatalog.DISPLAY_PHONE_REFRESH,
                            ResourceCatalog.DISPLAY_PHONE_SCALE
                    ),
                    Set.of("Shizuku (UID 2000)", "POST_NOTIFICATIONS"),
                    Set.of("display.mode", "display.scale", "display.refresh", "display.ddc", "display.high_refresh"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "bypass", "Battery Protection", R.string.nav_charging, R.string.desc_bypass, R.drawable.ic_battery,
                    "com.dexadvanced.lab.bypass.BypassFeatureEntry",
                    null,
                    Set.of(ResourceCatalog.POWER_BATTERY_PROTECTION),
                    Set.of("Shizuku (UID 2000)", "POST_NOTIFICATIONS"),
                    Set.of("battery.power_monitor", "battery.protection_limit", "battery.wired_dex_auto"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "phonemirror", "PhoneMirror", R.string.nav_phone_mirror, R.string.desc_phonemirror, R.drawable.ic_phone_mirror,
                    "com.dexadvanced.lab.phonemirror.PhoneMirrorFeatureEntry",
                    null,
                    Set.of(
                            ResourceCatalog.DISPLAY_VIRTUAL_MIRROR,
                            ResourceCatalog.INPUT_INJECTION_PHONE,
                            ResourceCatalog.OVERLAY_WINDOW
                    ),
                    Set.of("Shizuku (UID 2000)", "SYSTEM_ALERT_WINDOW"),
                    Set.of("mirror.virtual", "mirror.screencap", "mirror.pip_overlay", "mirror.dex_screen_off"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "multimonitor", "Multi Monitor", R.string.nav_multi_monitor, R.string.desc_multimonitor, R.drawable.ic_multi_monitor,
                    "com.dexadvanced.lab.multimonitor.MultiMonitorFeatureEntry",
                    null,
                    Set.of(
                            ResourceCatalog.DISPLAY_WIRELESS_MIRACAST,
                            ResourceCatalog.DISPLAY_POINTER_LAYOUT
                    ),
                    Set.of("Shizuku (UID 2000)", "ACCESS_WIFI_STATE"),
                    Set.of("multimonitor.miracast", "multimonitor.pointer_layout", "multimonitor.wired_recovery"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "dexweb", "DeX Web", R.string.nav_dex_web, R.string.desc_dexweb, R.drawable.ic_dex_web,
                    "com.dexadvanced.lab.dexweb.DexWebFeatureEntry",
                    null,
                    Set.of(ResourceCatalog.DISPLAY_VIRTUAL_DEXWEB, ResourceCatalog.DISPLAY_WIRELESS_MIRACAST),
                    Set.of("Shizuku (UID 2000)", "INTERNET", "POST_NOTIFICATIONS"),
                    Set.of("dexweb.lan_stream", "dexweb.virtual_display", "dexweb.file_transfer"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "spen", "S Pen Air Mouse", R.string.nav_spen, R.string.desc_spen, R.drawable.ic_pen,
                    "vn.spenairmouse.dex.SpenFeatureEntry", null,
                    Set.of(ResourceCatalog.BLUETOOTH_SPEN, ResourceCatalog.INPUT_VIRTUAL_MOUSE),
                    Set.of("BLUETOOTH_CONNECT", "Shizuku (UID 2000)", "POST_NOTIFICATIONS"),
                    Set.of("spen.air_mouse"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "camera", "Camera Viewer", R.string.nav_camera, R.string.desc_camera, R.drawable.ic_camera,
                    "com.dexadvanced.lab.camera.CameraFeatureEntry", null,
                    Set.of(ResourceCatalog.CAMERA_PREVIEW),
                    Set.of("CAMERA", "SYSTEM_ALERT_WINDOW", "FOREGROUND_SERVICE_CAMERA"),
                    Set.of("camera.front", "camera.back", "camera.floating_overlay"),
                    Kind.MODULAR_FEATURE
            )
    );

    public static final List<Spec> MOCK_SPECS = List.of();

    public static final List<Spec> ALL;
    static {
        List<Spec> combined = new ArrayList<>(REAL_SPECS);
        combined.addAll(MOCK_SPECS);
        ALL = Collections.unmodifiableList(combined);
    }

    public static List<Spec> visibleSpecs() {
        return BuildConfig.INCLUDE_MOCK_MODULES ? ALL : REAL_SPECS;
    }

    public static Spec find(String id) {
        if (id == null) return null;
        for (Spec s : ALL) if (s.id.equals(id)) return s;
        return null;
    }

    static boolean contains(String[] splits, String id) {
        return splits != null && Arrays.asList(splits).contains(id);
    }

    public static boolean installed(Context c) { return installed(c, find(TEST_ID)); }

    public static boolean installed(Context c, Spec s) {
        return s != null && installedIds(c).contains(s.id);
    }

    static Set<String> installedIds(Context c) {
        try {
            String[] splitNames = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).splitNames;
            return splitNames == null ? Set.of() : Set.copyOf(Arrays.asList(splitNames));
        } catch (PackageManager.NameNotFoundException e) {
            return Set.of();
        }
    }

    static File installedApk(Context c, String id) throws PackageManager.NameNotFoundException {
        var info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
        if (info.splitNames == null || info.applicationInfo == null) return null;
        String[] paths = info.applicationInfo.splitSourceDirs;
        if (paths == null || paths.length != info.splitNames.length) return null;
        for (int i = 0; i < paths.length; i++) {
            if (id.equals(info.splitNames[i])) return new File(paths[i]);
        }
        return null;
    }

    static JSONObject readSplitContract(File apk, String id) throws Exception {
        try (var zip = new ZipFile(apk)) {
            var entry = zip.getEntry("assets/dexadvanced/modules/" + id + ".json");
            if (entry == null) throw new IOException("Missing module metadata: " + id);
            try (var input = zip.getInputStream(entry); var bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > 16384) throw new IOException("Module metadata exceeds its size limit");
                    bytes.write(buffer, 0, count);
                }
                var json = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                if (!id.equals(json.optString("id", json.optString("moduleId"))) ||
                        !ModuleVersion.valid(json.getString("version"))) {
                    throw new IOException("Invalid module metadata: " + id);
                }
                return json;
            }
        }
    }

    static CatalogPolicy.ModuleRevision installedRevision(Context c, String id) {
        try {
            File apk = installedApk(c, id);
            if (apk == null) return null;
            var contract = readSplitContract(apk, id);
            return new CatalogPolicy.ModuleRevision(contract.getString("version"),
                    ModuleReleaseState.parse(contract.getString("releaseState")));
        } catch (Exception error) {
            return null;
        }
    }

    public static ModularFeature loadFeature(Context c, Spec s) {
        return loadFeature(c, s, installedIds(c));
    }

    static ModularFeature loadFeature(Context c, Spec s, Set<String> installed) {
        if (s == null || s.entryClass == null || !installed.contains(s.id) ||
                !s.requirements().compatibleWith(CoreContract.CURRENT, android.os.Build.VERSION.SDK_INT)) return null;
        try {
            Class<?> clazz = Class.forName(s.entryClass, true, c.getClassLoader());
            return clazz.asSubclass(ModularFeature.class).getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            com.dexadvanced.shizuku.DiagnosticLog.report(c, s.id, "entry.load", error);
            return null;
        }
    }
}
