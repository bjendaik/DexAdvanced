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
        return spec.explicitPrincipal || isPrincipal(spec.id) || state.visible(experimental, installed);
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
        public final String rawDescription;
        public final String category;
        public final String iconName;
        public final String filename;
        public final String entryClass;
        public final String activityClass;
        public final Set<String> resources;
        public final Set<String> permissions;
        public final Set<String> capabilities;
        public final List<String> dependencies;
        public final Map<String, String> titleTranslations;
        public final Map<String, String> descriptionTranslations;
        public final ModuleCatalog.Requirements explicitRequirements;
        public final ModuleReleaseState explicitReleaseState;
        public final boolean explicitPrincipal;
        public final boolean foregroundOnly;
        public final Kind kind;

        ModuleCatalog.Requirements requirements() {
            if (kind == Kind.MOCK_REGRESSION) {
                return new ModuleCatalog.Requirements(31, CoreContract.LEGACY_CATALOG_API, Map.of());
            }
            if (explicitRequirements != null) {
                return explicitRequirements;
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
            if (explicitReleaseState != null) {
                return explicitReleaseState;
            }
            try {
                JSONObject json = contract();
                return json == null ? ModuleReleaseState.STABLE : ModuleReleaseState.parse(json.getString("releaseState"));
            } catch (org.json.JSONException error) {
                throw new IllegalStateException("Missing release metadata for " + id, error);
            }
        }

        public String title(Context context) {
            if (titleRes != 0 && context != null) return context.getString(titleRes);
            if (context != null && !titleTranslations.isEmpty()) {
                String lang = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
                String translated = titleTranslations.get(lang);
                if (translated != null && !translated.isBlank()) return translated;
            }
            return title;
        }

        public String description(Context context) {
            if (descriptionRes != 0 && context != null) return context.getString(descriptionRes);
            if (context != null && !descriptionTranslations.isEmpty()) {
                String lang = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
                String translated = descriptionTranslations.get(lang);
                if (translated != null && !translated.isBlank()) return translated;
            }
            return rawDescription != null ? rawDescription : "";
        }

        public int iconRes(Context context) {
            if (iconRes != 0) return iconRes;
            if (iconName != null && !iconName.isBlank()) {
                if (context != null) {
                    var res = context.getResources();
                    String basePkg = context.getPackageName();
                    int id = res.getIdentifier(iconName, "drawable", basePkg + "." + this.id);
                    if (id == 0) id = res.getIdentifier(iconName, "drawable", "com.dexadvanced." + this.id);
                    if (id == 0 && entryClass != null && !entryClass.isBlank()) {
                        int dot = entryClass.lastIndexOf('.');
                        if (dot > 0) id = res.getIdentifier(iconName, "drawable", entryClass.substring(0, dot));
                    }
                    if (id == 0) id = res.getIdentifier(iconName, "drawable", basePkg);
                    if (id != 0) return id;
                }
                return switch (iconName) {
                    case "ic_display", "display" -> R.drawable.ic_display;
                    case "ic_battery", "battery", "bypass" -> R.drawable.ic_battery;
                    case "ic_phone_mirror", "phone_mirror", "mirror" -> R.drawable.ic_phone_mirror;
                    case "ic_multi_monitor", "multi_monitor", "monitors" -> R.drawable.ic_multi_monitor;
                    case "ic_dex_web", "dex_web", "web" -> R.drawable.ic_dex_web;
                    case "ic_pen", "pen", "spen" -> R.drawable.ic_pen;
                    case "ic_camera", "camera" -> R.drawable.ic_camera;
                    case "ic_dex_live_wallpaper", "dex_live_wallpaper", "live_wallpaper" -> R.drawable.ic_dex_live_wallpaper;
                    default -> R.drawable.ic_menu;
                };
            }
            return switch (category) {
                case "display" -> R.drawable.ic_display;
                case "battery" -> R.drawable.ic_battery;
                case "pen" -> R.drawable.ic_pen;
                default -> R.drawable.ic_menu;
            };
        }

        public List<String> missingDependencies(Set<String> installedIds) {
            if (dependencies.isEmpty()) return List.of();
            List<String> missing = new ArrayList<>();
            for (String dep : dependencies) {
                if (!installedIds.contains(dep)) missing.add(dep);
            }
            return missing;
        }

        Spec(String id, String title, int titleRes, int descriptionRes, int iconRes,
             String entryClass, String activityClass,
             Set<String> resources, Set<String> permissions, Set<String> capabilities,
             Kind kind) {
            this(id, title, titleRes, descriptionRes, iconRes, "", "", null,
                    entryClass, activityClass, resources, permissions, capabilities,
                    List.of(), Map.of(), Map.of(), null, null, false, kind);
        }

        Spec(String id, String title, int titleRes, int descriptionRes, int iconRes,
             String rawDescription, String category, String iconName,
             String entryClass, String activityClass,
             Set<String> resources, Set<String> permissions, Set<String> capabilities,
             List<String> dependencies, Map<String, String> titleTranslations, Map<String, String> descriptionTranslations,
             ModuleCatalog.Requirements explicitRequirements, ModuleReleaseState explicitReleaseState,
             boolean explicitPrincipal, Kind kind) {
            this.id = id;
            this.title = title;
            this.titleRes = titleRes;
            this.descriptionRes = descriptionRes;
            this.iconRes = iconRes;
            this.rawDescription = rawDescription == null ? "" : rawDescription;
            this.category = category == null ? "" : category;
            this.iconName = iconName;
            this.filename = "DexAdvanced-" + id + ".apk";
            this.entryClass = entryClass;
            this.activityClass = activityClass;
            this.resources = Set.copyOf(resources);
            this.permissions = Set.copyOf(permissions);
            this.capabilities = Set.copyOf(capabilities);
            this.dependencies = List.copyOf(dependencies);
            this.titleTranslations = Map.copyOf(titleTranslations);
            this.descriptionTranslations = Map.copyOf(descriptionTranslations);
            this.explicitRequirements = explicitRequirements;
            this.explicitReleaseState = explicitReleaseState;
            this.explicitPrincipal = explicitPrincipal;
            this.kind = kind;
            this.foregroundOnly = kind == Kind.FOREGROUND_READONLY;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec other)) return false;
            return titleRes == other.titleRes && descriptionRes == other.descriptionRes && iconRes == other.iconRes &&
                    foregroundOnly == other.foregroundOnly && explicitPrincipal == other.explicitPrincipal &&
                    kind == other.kind && id.equals(other.id) && Objects.equals(title, other.title) &&
                    Objects.equals(rawDescription, other.rawDescription) && Objects.equals(category, other.category) &&
                    Objects.equals(iconName, other.iconName) && Objects.equals(entryClass, other.entryClass) &&
                    Objects.equals(activityClass, other.activityClass) && resources.equals(other.resources) &&
                    permissions.equals(other.permissions) && capabilities.equals(other.capabilities) &&
                    dependencies.equals(other.dependencies) && titleTranslations.equals(other.titleTranslations) &&
                    descriptionTranslations.equals(other.descriptionTranslations) &&
                    Objects.equals(explicitRequirements, other.explicitRequirements) &&
                    explicitReleaseState == other.explicitReleaseState;
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, title, titleRes, descriptionRes, iconRes, rawDescription, category, iconName,
                    entryClass, activityClass, resources, permissions, capabilities, dependencies,
                    explicitRequirements, explicitReleaseState, explicitPrincipal, kind);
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
                    Set.of("SHIZUKU", "SYSTEM_ALERT_WINDOW", "FOREGROUND_SERVICE_SPECIAL_USE"),
                    Set.of("virtual_display_mirror", "frame_capture_fallback", "input_injection", "pip_overlay", "dex_screen_off_biometric_wake"),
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
                    Set.of("SHIZUKU", "ACCESS_WIFI_STATE"),
                    Set.of("miracast_discovery", "wireless_dex_multi_display", "pointer_layout_arrangement", "wired_display_recovery"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "dexweb", "DeX Web", R.string.nav_dex_web, R.string.desc_dexweb, R.drawable.ic_dex_web,
                    "com.dexadvanced.lab.dexweb.DexWebFeatureEntry",
                    null,
                    Set.of(ResourceCatalog.DISPLAY_VIRTUAL_DEXWEB, ResourceCatalog.DISPLAY_WIRELESS_MIRACAST),
                    Set.of("SHIZUKU", "INTERNET", "POST_NOTIFICATIONS", "FOREGROUND_SERVICE_SPECIAL_USE"),
                    Set.of("dexweb.lan_stream", "dexweb.virtual_display", "dexweb.file_transfer"),
                    Kind.MODULAR_FEATURE
            ),
            new Spec(
                    "spen", "S Pen Air Mouse", R.string.nav_spen, R.string.desc_spen, R.drawable.ic_pen,
                    "vn.spenairmouse.dex.SpenFeatureEntry", null,
                    Set.of(ResourceCatalog.BLUETOOTH_SPEN, ResourceCatalog.INPUT_VIRTUAL_MOUSE),
                    Set.of("BLUETOOTH_CONNECT", "Shizuku (UID 2000)", "POST_NOTIFICATIONS"),
                    Set.of(),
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

    public static List<Spec> visibleSpecs(Context context) {
        return specs(context);
    }

    public static List<Spec> specs(Context context) {
        Map<String, Spec> merged = new LinkedHashMap<>();
        for (Spec s : visibleSpecs()) {
            merged.put(s.id, s);
        }
        if (context == null) {
            return List.copyOf(merged.values());
        }
        Set<String> installed = installedIds(context);
        for (String id : installed) {
            if (merged.containsKey(id)) continue;
            try {
                File apk = installedApk(context, id);
                if (apk != null) {
                    merged.put(id, fromSplitContract(readSplitContract(apk, id)));
                }
            } catch (Exception ignored) {
            }
        }
        ModuleCatalog.CatalogSnapshot current = ModuleCatalog.cachedCurrentBuildCatalog(context);
        if (current != null) {
            for (ModuleCatalog.Entry entry : current.modules.values()) {
                if (!merged.containsKey(entry.id)) {
                    merged.put(entry.id, fromCatalogEntry(entry));
                }
            }
        }
        ModuleCatalog.UpdateIndex index = ModuleCatalog.cachedModuleIndex(context);
        if (index != null) {
            for (ModuleCatalog.Entry entry : index.catalog().modules.values()) {
                if (!merged.containsKey(entry.id)) {
                    merged.put(entry.id, fromCatalogEntry(entry));
                }
            }
        }
        if (ExperimentalMode.INSTANCE.enabled(context)) {
            ModuleCatalog.UpdateIndex devIndex = ModuleCatalog.cachedDevModuleIndex(context);
            if (devIndex != null) {
                for (ModuleCatalog.Entry entry : devIndex.catalog().modules.values()) {
                    if (!merged.containsKey(entry.id)) {
                        merged.put(entry.id, fromCatalogEntry(entry));
                    }
                }
            }
        }
        return List.copyOf(merged.values());
    }

    public static Spec find(String id) {
        if (id == null) return null;
        for (Spec s : ALL) if (s.id.equals(id)) return s;
        return null;
    }

    public static Spec find(Context context, String id) {
        if (id == null) return null;
        for (Spec s : specs(context)) if (s.id.equals(id)) return s;
        return null;
    }

    static Spec fromCatalogEntry(ModuleCatalog.Entry entry) {
        Kind kind = (entry.activityClass != null && entry.entryClass == null)
                ? Kind.FOREGROUND_READONLY : Kind.MODULAR_FEATURE;
        return new Spec(
                entry.id,
                entry.title,
                0,
                0,
                0,
                entry.description,
                entry.category,
                entry.iconName,
                entry.entryClass,
                entry.activityClass,
                entry.resources,
                entry.permissions,
                entry.capabilities,
                entry.dependencies,
                entry.titleTranslations,
                entry.descriptionTranslations,
                entry.requirements,
                entry.releaseState,
                entry.principal,
                kind
        );
    }

    static Spec fromSplitContract(JSONObject json) throws Exception {
        String id = json.optString("id", json.optString("moduleId"));
        String entryClass = json.optString("entryClass", "");
        String activityClass = json.optString("activityClass", "");
        if (entryClass.isBlank()) entryClass = null;
        if (activityClass.isBlank()) activityClass = null;
        String iconName = json.optString("iconName", "");
        if (iconName.isBlank()) iconName = null;
        Set<String> resources = ModuleCatalog.readStringSet(json.optJSONArray("resources") != null
                ? json.getJSONArray("resources") : json.optJSONArray("resourceRequests"));
        Set<String> permissions = ModuleCatalog.readStringSet(json.optJSONArray("permissions"));
        Set<String> capabilities = ModuleCatalog.readStringSet(json.optJSONArray("capabilities"));
        List<String> dependencies = ModuleCatalog.readStringList(json.optJSONArray("dependencies"));
        Kind kind = (activityClass != null && entryClass == null)
                ? Kind.FOREGROUND_READONLY : Kind.MODULAR_FEATURE;
        return new Spec(
                id,
                json.optString("title", id),
                0,
                0,
                0,
                json.optString("description", ""),
                json.optString("category", ""),
                iconName,
                entryClass,
                activityClass,
                resources,
                permissions,
                capabilities,
                dependencies,
                ModuleCatalog.readTranslations(json.optJSONObject("titleTranslations")),
                ModuleCatalog.readTranslations(json.optJSONObject("descriptionTranslations")),
                ModuleCatalog.readRequirements(json, true),
                ModuleReleaseState.parse(json.optString("releaseState", "stable")),
                json.optBoolean("principal", false),
                kind
        );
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
        for (String dep : s.dependencies) {
            if (!installed.contains(dep)) return null;
        }
        try {
            Class<?> clazz = Class.forName(s.entryClass, true, c.getClassLoader());
            return clazz.asSubclass(ModularFeature.class).getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            com.dexadvanced.shizuku.DiagnosticLog.report(c, s.id, "entry.load", error);
            return null;
        }
    }
}
