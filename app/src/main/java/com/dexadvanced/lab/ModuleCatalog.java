package com.dexadvanced.lab;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import com.android.apksig.ApkVerifier;
import com.dexadvanced.sdk.CoreContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

final class ModuleCatalog {
    private static final int MAX_JSON = 65536;
    record Requirements(int minSdk, int minCoreApiVersion, Map<String, Integer> requiredCapabilities) {
        Requirements {
            if (minSdk < 31 || minCoreApiVersion < 1) throw new IllegalArgumentException("Invalid module requirements");
            requiredCapabilities = Map.copyOf(requiredCapabilities);
        }

        boolean compatibleWith(CoreContract.Version core, int platformSdk) {
            return minSdk <= platformSdk && core.supports(minCoreApiVersion, requiredCapabilities)
                    && requiredCapabilities.keySet().stream()
                        .allMatch(id -> core.capabilities().get(id).minSdk() <= platformSdk);
        }
    }

    static final class Entry {
        final String id;
        final String title;
        final String description;
        final String filename;
        final String version;
        final int minSdk;
        final int hostVersionCode;
        final int sdkApiVersion;
        final Requirements requirements;
        final String packageName;
        final long size;
        final String sha256;
        final String signingSha256;
        final Set<String> resources;
        final Set<String> permissions;
        final Set<String> capabilities;
        final String category;
        final String entryClass;
        final String activityClass;
        final String iconName;
        final List<String> dependencies;
        final Map<String, String> titleTranslations;
        final Map<String, String> descriptionTranslations;
        final boolean principal;
        final String supportStatus;
        final ModuleReleaseState releaseState;
        final ReleaseNotes releaseNotes;

        Entry(String id, String title, String description, String filename, String version, int minSdk, int hostVersionCode, int sdkApiVersion,
              String packageName, long size, String sha256, String signingSha256,
              Set<String> resources, Set<String> permissions, Set<String> capabilities,
              String supportStatus, String releaseState, Requirements requirements, ReleaseNotes releaseNotes) {
            this(id, title, description, filename, version, minSdk, hostVersionCode, sdkApiVersion,
                    packageName, size, sha256, signingSha256, resources, permissions, capabilities,
                    "", null, null, null, List.of(), Map.of(), Map.of(), false,
                    supportStatus, releaseState, requirements, releaseNotes);
        }

        Entry(String id, String title, String description, String filename, String version, int minSdk, int hostVersionCode, int sdkApiVersion,
              String packageName, long size, String sha256, String signingSha256,
              Set<String> resources, Set<String> permissions, Set<String> capabilities,
              String category, String entryClass, String activityClass, String iconName,
              List<String> dependencies, Map<String, String> titleTranslations, Map<String, String> descriptionTranslations,
              boolean principal,
              String supportStatus, String releaseState, Requirements requirements, ReleaseNotes releaseNotes) {
            this.id = id;
            this.title = title;
            this.description = description;
            this.filename = filename;
            this.version = version;
            this.minSdk = minSdk;
            this.hostVersionCode = hostVersionCode;
            this.sdkApiVersion = sdkApiVersion;
            this.packageName = packageName;
            this.size = size;
            this.sha256 = sha256;
            this.signingSha256 = signingSha256;
            this.resources = resources;
            this.permissions = permissions;
            this.capabilities = capabilities;
            this.category = category == null ? "" : category;
            this.entryClass = entryClass;
            this.activityClass = activityClass;
            this.iconName = iconName;
            this.dependencies = List.copyOf(dependencies);
            this.titleTranslations = Map.copyOf(titleTranslations);
            this.descriptionTranslations = Map.copyOf(descriptionTranslations);
            this.principal = principal;
            this.supportStatus = supportStatus;
            this.releaseState = ModuleReleaseState.parse(releaseState);
            this.requirements = requirements;
            this.releaseNotes = releaseNotes;
        }

        String localizedTitle(Context context) {
            if (context == null || titleTranslations.isEmpty()) return title;
            String lang = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
            String translated = titleTranslations.get(lang);
            return translated != null && !translated.isBlank() ? translated : title;
        }

        String localizedDescription(Context context) {
            if (context == null || descriptionTranslations.isEmpty()) return description;
            String lang = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
            String translated = descriptionTranslations.get(lang);
            return translated != null && !translated.isBlank() ? translated : description;
        }

        boolean compatibleWith(CatalogSnapshot catalog, int sdk) {
            return hostVersionCode == catalog.hostVersionCode && sdkApiVersion == CoreContract.LEGACY_CATALOG_API
                    && packageName.equals(catalog.hostId) && signingSha256.equals(catalog.hostSigningSha256)
                    && filename.equals("DexAdvanced-" + id + ".apk")
                    && ModuleVersion.valid(version)
                    && CatalogPolicy.validDigest(sha256) && size > 0 && size <= CatalogPolicy.MAX_APK
                    && requirements.compatibleWith(catalog.core, sdk);
        }

        boolean installableOn(CatalogSnapshot catalog, Requirements localRequirements,
                              Set<String> localResources, CoreContract.Version currentCore, int sdk) {
            return localResources.equals(resources) && localRequirements.equals(requirements)
                    && (!catalog.versionedCore || catalog.core.equals(currentCore))
                    && compatibleWith(catalog, sdk)
                    && requirements.compatibleWith(currentCore, sdk);
        }
    }

    static final class CatalogSnapshot {
        final int schemaVersion;
        final String buildId;
        final int hostVersionCode;
        final String hostVersionName;
        final int sdkApiVersion;
        final String hostId;
        final String hostSigningSha256;
        final CoreContract.Version core;
        final boolean versionedCore;
        final Map<String, Entry> modules;
        final ReleaseNotes releaseNotes;

        CatalogSnapshot(int schemaVersion, String buildId, int hostVersionCode, String hostVersionName,
                        int sdkApiVersion, String hostId, String hostSigningSha256, Map<String, Entry> modules,
                        CoreContract.Version core, boolean versionedCore, ReleaseNotes releaseNotes) {
            this.schemaVersion = schemaVersion;
            this.buildId = buildId;
            this.hostVersionCode = hostVersionCode;
            this.hostVersionName = hostVersionName;
            this.sdkApiVersion = sdkApiVersion;
            this.hostId = hostId;
            this.hostSigningSha256 = hostSigningSha256;
            this.modules = Collections.unmodifiableMap(modules);
            this.core = core;
            this.versionedCore = versionedCore;
            this.releaseNotes = releaseNotes;
        }
    }

    interface ProgressListener {
        void onProgress(int percent);
    }

    private ModuleCatalog() {}

    record UpdateIndex(CatalogSnapshot catalog, String baseHash) {}
    record DualUpdateIndex(UpdateIndex stable, UpdateIndex dev) {}
    record InstallOffer(Entry entry, UpdateIndex index) {}

    static UpdateIndex fetchModuleIndex(Context context) throws Exception {
        String build = BuildConfig.LAB_BUILD_ID;
        if (!CatalogPolicy.validBuildId(build)) return null;
        return fetchModuleIndexFrom(context, CatalogPolicy.moduleIndex(build), "index");
    }

    static UpdateIndex fetchDevModuleIndex(Context context) {
        if (!ExperimentalMode.INSTANCE.enabled(context)) return null;
        String build = BuildConfig.LAB_BUILD_ID;
        if (!CatalogPolicy.validBuildId(build)) return null;
        try {
            return fetchModuleIndexFrom(context, CatalogPolicy.devModuleIndex(build), "dev_index");
        } catch (Exception unavailable) {
            return cachedDevModuleIndex(context);
        }
    }

    static DualUpdateIndex fetchDualModuleIndex(Context context) throws Exception {
        UpdateIndex stable = fetchModuleIndex(context);
        UpdateIndex dev = ExperimentalMode.INSTANCE.enabled(context) ? fetchDevModuleIndex(context) : null;
        return new DualUpdateIndex(stable, dev);
    }

    private static UpdateIndex fetchModuleIndexFrom(Context context, String url, String cacheKey) throws Exception {
        var cache = context.getSharedPreferences("verified_module_index", Context.MODE_PRIVATE);
        try {
            String raw = new String(readMetadata(url, true), StandardCharsets.UTF_8);
            var index = parseModuleIndex(context, raw);
            cache.edit().putString(cacheKey, raw).apply();
            ReleaseNotesStore.archive(context, index.catalog(), null);
            return index;
        } catch (FileNotFoundException missing) {
            cache.edit().remove(cacheKey).apply();
            return null;
        } catch (IOException unavailable) {
            var cached = cachedModuleIndexByKey(context, cacheKey);
            if (cached != null) return cached;
            throw unavailable;
        }
    }

    static UpdateIndex cachedModuleIndex(Context context) {
        return cachedModuleIndexByKey(context, "index");
    }

    static UpdateIndex cachedDevModuleIndex(Context context) {
        return cachedModuleIndexByKey(context, "dev_index");
    }

    static DualUpdateIndex cachedDualModuleIndex(Context context) {
        return new DualUpdateIndex(
                cachedModuleIndex(context),
                ExperimentalMode.INSTANCE.enabled(context) ? cachedDevModuleIndex(context) : null);
    }

    private static UpdateIndex cachedModuleIndexByKey(Context context, String cacheKey) {
        try {
            String raw = context.getSharedPreferences("verified_module_index", Context.MODE_PRIVATE)
                    .getString(cacheKey, null);
            return raw == null ? null : parseModuleIndex(context, raw);
        } catch (Exception invalid) {
            return null;
        }
    }

    static UpdateIndex parseModuleIndexForBuild(String raw, String buildId, int versionCode,
                                                String versionName, String signer, CoreContract.Version core) throws Exception {
        var metadata = new JSONObject(raw);
        String baseHash = metadata.getJSONObject("base").getString("sha256");
        var catalog = parseForBuild(raw, buildId, versionCode, signer);
        if (metadata.getInt("moduleUpdateProtocol") != 1 || catalog.schemaVersion != 3 ||
                !"persistent".equals(metadata.getString("signingMode")) ||
                !versionName.equals(catalog.hostVersionName) ||
                !core.equals(catalog.core) || !CatalogPolicy.validDigest(baseHash)) {
            throw new IOException("Module updates do not match this Base");
        }
        return new UpdateIndex(catalog, baseHash);
    }

    private static UpdateIndex parseModuleIndex(Context context, String raw) throws Exception {
        return parseModuleIndexForBuild(raw, BuildConfig.LAB_BUILD_ID, BuildConfig.VERSION_CODE,
                BuildConfig.VERSION_NAME, installedSigner(context), CoreContract.CURRENT);
    }

    static Entry independentEntry(Context context, UpdateIndex index, ModuleRegistry.Spec spec,
                                  CatalogPolicy.ModuleRevision installed) {
        if (index == null) return null;
        var snapshot = index.catalog();
        var entry = snapshot.modules.get(spec.id);
        if (entry == null || !entry.installableOn(snapshot, spec.requirements(), spec.resources,
                CoreContract.CURRENT, Build.VERSION.SDK_INT) ||
                !spec.permissions.equals(entry.permissions) || !spec.capabilities.equals(entry.capabilities)) return null;
        boolean experimental = ExperimentalMode.INSTANCE.enabled(context);
        if (!entry.releaseState.visible(experimental, false)) return null;
        if (installed != null && (!ModuleVersion.newer(entry.version, installed.version()) ||
                !ModuleVersion.permitsReplacement(installed.releaseState(), entry.releaseState, experimental))) return null;
        return entry;
    }

    static InstallOffer stableOffer(Context context, CatalogSnapshot baseline, DualUpdateIndex dual,
                                    ModuleRegistry.Spec spec, CatalogPolicy.ModuleRevision installed) {
        InstallOffer fromIndex = null;
        if (dual != null && dual.stable() != null) {
            Entry e = dual.stable().catalog().modules.get(spec.id);
            if (e != null && e.releaseState == ModuleReleaseState.STABLE &&
                    matchesContract(e, dual.stable().catalog(), spec)) {
                fromIndex = new InstallOffer(e, dual.stable());
            }
        }
        InstallOffer fromBase = null;
        if (baseline != null) {
            Entry e = baseline.modules.get(spec.id);
            if (e != null && e.releaseState == ModuleReleaseState.STABLE &&
                    matchesContract(e, baseline, spec)) {
                fromBase = new InstallOffer(e, null);
            }
        }
        InstallOffer chosen = pickNewerOffer(fromIndex, fromBase);
        if (chosen == null) return null;
        if (installed != null && !ModuleVersion.newer(chosen.entry().version, installed.version())) {
            return null;
        }
        return chosen;
    }

    static InstallOffer devOffer(Context context, CatalogSnapshot baseline, DualUpdateIndex dual,
                                 ModuleRegistry.Spec spec, CatalogPolicy.ModuleRevision installed) {
        if (!ExperimentalMode.INSTANCE.enabled(context)) return null;
        InstallOffer fromDev = null;
        if (dual != null && dual.dev() != null) {
            Entry e = dual.dev().catalog().modules.get(spec.id);
            if (e != null && e.releaseState != ModuleReleaseState.STABLE &&
                    matchesContract(e, dual.dev().catalog(), spec)) {
                fromDev = new InstallOffer(e, dual.dev());
            }
        }
        // Backward compatibility: older catalogs may still carry a DEV entry in index.json or baseline.
        InstallOffer fromLegacyIndex = null;
        if (dual != null && dual.stable() != null) {
            Entry e = dual.stable().catalog().modules.get(spec.id);
            if (e != null && e.releaseState != ModuleReleaseState.STABLE &&
                    matchesContract(e, dual.stable().catalog(), spec)) {
                fromLegacyIndex = new InstallOffer(e, dual.stable());
            }
        }
        InstallOffer fromBase = null;
        if (installed == null && baseline != null) {
            Entry e = baseline.modules.get(spec.id);
            if (e != null && e.releaseState != ModuleReleaseState.STABLE &&
                    matchesContract(e, baseline, spec)) {
                fromBase = new InstallOffer(e, null);
            }
        }
        InstallOffer chosen = pickNewerOffer(fromDev, pickNewerOffer(fromLegacyIndex, fromBase));
        if (chosen == null) return null;
        if (installed != null && (!ModuleVersion.newer(chosen.entry().version, installed.version()) ||
                !ModuleVersion.permitsReplacement(installed.releaseState(), chosen.entry().releaseState, true))) {
            return null;
        }
        return chosen;
    }

    static Entry latestChannelEntry(CatalogSnapshot baseline, UpdateIndex channelIndex,
                                    ModuleRegistry.Spec spec, boolean devChannel) {
        Entry fromIndex = null;
        if (channelIndex != null) {
            Entry e = channelIndex.catalog().modules.get(spec.id);
            if (e != null && (devChannel ? e.releaseState != ModuleReleaseState.STABLE : e.releaseState == ModuleReleaseState.STABLE) &&
                    matchesContract(e, channelIndex.catalog(), spec)) {
                fromIndex = e;
            }
        }
        Entry fromBase = null;
        if (baseline != null) {
            Entry e = baseline.modules.get(spec.id);
            if (e != null && (devChannel ? e.releaseState != ModuleReleaseState.STABLE : e.releaseState == ModuleReleaseState.STABLE) &&
                    matchesContract(e, baseline, spec)) {
                fromBase = e;
            }
        }
        if (fromIndex == null) return fromBase;
        if (fromBase == null) return fromIndex;
        return ModuleVersion.newer(fromIndex.version, fromBase.version) ? fromIndex : fromBase;
    }

    private static boolean matchesContract(Entry entry, CatalogSnapshot snapshot, ModuleRegistry.Spec spec) {
        return entry.installableOn(snapshot, spec.requirements(), spec.resources, CoreContract.CURRENT, Build.VERSION.SDK_INT)
                && spec.permissions.equals(entry.permissions)
                && spec.capabilities.equals(entry.capabilities);
    }

    private static InstallOffer pickNewerOffer(InstallOffer a, InstallOffer b) {
        if (a == null) return b;
        if (b == null) return a;
        return ModuleVersion.newer(a.entry().version, b.entry().version) ? a : b;
    }

    static InstallOffer chooseInstall(Context context, CatalogSnapshot baseline, UpdateIndex index,
                                      String signer, ModuleRegistry.Spec spec) throws Exception {
        Entry updated = independentEntry(context, index, spec, null);
        Entry original = baseline.modules.get(spec.id);
        if (updated != null && (original == null || ModuleVersion.newer(updated.version, original.version))) {
            return new InstallOffer(updated, index);
        }
        return new InstallOffer(verifyInstallableEntry(context, baseline, signer, spec), null);
    }

    static InstallOffer chooseInstallForChannel(Context context, CatalogSnapshot baseline, DualUpdateIndex dual,
                                                String signer, ModuleRegistry.Spec spec,
                                                String expectedVersion, boolean devChannel) throws Exception {
        return chooseInstallForChannel(context, baseline, dual, BuildConfig.LAB_BUILD_ID, BuildConfig.VERSION_CODE,
                signer, spec, expectedVersion, devChannel);
    }

    static InstallOffer chooseInstallForChannel(Context context, CatalogSnapshot baseline, DualUpdateIndex dual,
                                                String expectedBuildId, int expectedVersionCode,
                                                String signer, ModuleRegistry.Spec spec,
                                                String expectedVersion, boolean devChannel) throws Exception {
        InstallOffer offer = devChannel
                ? devOffer(context, baseline, dual, spec, null)
                : stableOffer(context, baseline, dual, spec, null);
        if (offer == null) {
            throw new IOException("Selected module channel is unavailable: " + spec.id);
        }
        if (expectedVersion != null && !expectedVersion.equals(offer.entry().version)) {
            throw new IOException("The selected module version is no longer available: " + expectedVersion);
        }
        CatalogSnapshot source = offer.index() == null ? baseline : offer.index().catalog();
        CatalogPolicy.validate(expectedBuildId, expectedVersionCode, signer,
                source.buildId, source.hostVersionCode,
                offer.entry().signingSha256, offer.entry().sha256, offer.entry().size);
        return offer;
    }

    static void downloadOffer(Context context, InstallOffer offer, File target, ProgressListener progress) throws Exception {
        Entry entry = offer.entry();
        var index = offer.index();
        String location = index == null ? CatalogPolicy.location(BuildConfig.LAB_BUILD_ID, entry.filename)
                : CatalogPolicy.moduleApk(BuildConfig.LAB_BUILD_ID, entry.id, entry.sha256);
        if (index != null) {
            var installed = context.getPackageManager().getApplicationInfo(context.getPackageName(), 0);
            if (!index.baseHash().equals(hash(new File(installed.sourceDir)))) {
                throw new IOException("Installed Base APK does not match the module update catalog");
            }
        }
        downloadAndVerify(location, entry.size, entry.sha256, target, progress);
        ApkIdentity.requireSplit(target, entry.id, BuildConfig.VERSION_CODE);
        if (index != null) {
            var verified = new ApkVerifier.Builder(target)
                    .setMinCheckedPlatformVersion(Build.VERSION.SDK_INT)
                    .setMaxCheckedPlatformVersion(Build.VERSION.SDK_INT).build().verify();
            var signers = verified.getSignerCertificates();
            if (!verified.isVerified() || signers.size() != 1 ||
                    !entry.signingSha256.equals(hex(MessageDigest.getInstance("SHA-256").digest(signers.get(0).getEncoded())))) {
                throw new IOException("Invalid module APK signature");
            }
            var contract = ModuleRegistry.readSplitContract(target, entry.id);
            if (!entry.version.equals(contract.getString("version")) ||
                    entry.releaseState != ModuleReleaseState.parse(contract.getString("releaseState")) ||
                    !entry.requirements.equals(readRequirements(contract, true)) ||
                    !entry.resources.equals(readStringSet(contract.optJSONArray("resources") != null
                            ? contract.getJSONArray("resources") : contract.getJSONArray("resourceRequests"))) ||
                    !entry.permissions.equals(readStringSet(contract.getJSONArray("permissions"))) ||
                    !entry.capabilities.equals(readStringSet(contract.getJSONArray("capabilities"))) ||
                    !entry.dependencies.equals(readStringList(contract.optJSONArray("dependencies"))) ||
                    !Objects.equals(entry.entryClass, blankToNull(contract.optString("entryClass", ""))) ||
                    !Objects.equals(entry.activityClass, blankToNull(contract.optString("activityClass", "")))) {
                throw new IOException("Module APK contract differs from catalog: " + entry.id);
            }
        }
    }

    static boolean matchesInstalled(Context context, String id, String version, String expectedHash) throws Exception {
        File apk = ModuleRegistry.installedApk(context, id);
        return apk != null && CatalogPolicy.validDigest(expectedHash) &&
                version.equals(ModuleRegistry.readSplitContract(apk, id).getString("version")) &&
                expectedHash.equals(hash(apk));
    }

    static String hash(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[32768];
            int count;
            while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }

    interface CatalogSource {
        String read() throws IOException;
    }

    static CatalogSnapshot cachedCurrentBuildCatalog(Context context) {
        String buildId = BuildConfig.LAB_BUILD_ID;
        if (!CatalogPolicy.validBuildId(buildId)) return null;
        try {
            String saved = context.getSharedPreferences("verified_current_catalog", Context.MODE_PRIVATE)
                    .getString("catalog", null);
            return saved == null ? null : parseForBuild(saved, buildId, BuildConfig.VERSION_CODE, installedSigner(context));
        } catch (Exception ignored) {
            return null;
        }
    }

    static CatalogSnapshot fetchCurrentBuildCatalog(Context context) throws Exception {
        return fetchCurrentBuildCatalog(context, false);
    }

    static CatalogSnapshot fetchCurrentBuildCatalog(Context context, boolean refresh) throws Exception {
        String buildId = BuildConfig.LAB_BUILD_ID;
        if (!CatalogPolicy.validBuildId(buildId)) {
            throw new IOException(context.getString(R.string.module_no_catalog));
        }
        String location = CatalogPolicy.location(buildId, "catalog.json");
        return fetchBuildCatalog(context, buildId, BuildConfig.VERSION_CODE, installedSigner(context),
                refresh, () -> new String(readMetadata(location, refresh), StandardCharsets.UTF_8));
    }

    /** The immutable catalog can survive process restart; verify its identity again before using it. */
    static synchronized CatalogSnapshot fetchBuildCatalog(Context context, String buildId, int version,
            String signer, boolean refresh, CatalogSource source) throws Exception {
        var cache = context.getSharedPreferences("verified_current_catalog", Context.MODE_PRIVATE);
        if (!refresh) {
            try {
                String saved = cache.getString("catalog", null);
                if (saved != null) return parseForBuild(saved, buildId, version, signer);
            } catch (Exception ignored) {
                // An unreadable or foreign cache cannot satisfy the current build.
            }
        }
        String raw = source.read();
        CatalogSnapshot catalog = parseForBuild(raw, buildId, version, signer);
        cache.edit().putString("catalog", raw).apply();
        ReleaseNotesStore.archive(context, catalog, catalog.releaseNotes);
        return catalog;
    }

    private static CatalogSnapshot parseForBuild(String raw, String buildId, int version, String signer)
            throws Exception {
        CatalogSnapshot catalog = parseCatalog(raw);
        CatalogPolicy.validateIdentity(buildId, version, signer,
                catalog.buildId, catalog.hostVersionCode, catalog.hostSigningSha256);
        return catalog;
    }

    static CatalogSnapshot parseCatalog(String raw) throws Exception {
        JSONObject json = new JSONObject(raw);
        int schema = json.getInt("schemaVersion");
        if ((schema != 2 && schema != 3) || json.getInt("sdkApiVersion") != CoreContract.LEGACY_CATALOG_API ||
                !ModuleRegistry.HOST.equals(json.getString("hostId"))) {
            throw new IOException("Danh mục Lab không hợp lệ.");
        }
        String buildId = json.getString("buildId");
        int hostCode = json.getInt("hostVersionCode");
        String hostVersion = json.optString("hostVersionName", "");
        int sdkApi = json.getInt("sdkApiVersion");
        String hostId = json.getString("hostId");
        String hostSigner = json.getString("hostSigningSha256");
        if (!CatalogPolicy.validBuildId(buildId) || hostCode < 1 || !CatalogPolicy.validDigest(hostSigner)) {
            throw new IOException("Build hoặc chữ ký Lab không hợp lệ.");
        }
        boolean versionedCore = json.has("core");
        JSONObject coreMetadata = versionedCore ? json.getJSONObject("core") : null;
        var core = new CoreContract.Version(coreMetadata == null ? "legacy" : coreMetadata.getString("coreVersion"),
                coreMetadata == null ? sdkApi : coreMetadata.getInt("coreApiVersion"),
                coreMetadata == null ? Map.of() : readCapabilities(coreMetadata.getJSONObject("capabilities")));

        JSONArray list = json.getJSONArray("modules");
        Map<String, Entry> modules = new LinkedHashMap<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject m = list.getJSONObject(i);
            String id = m.getString("id");
            if (!CatalogPolicy.validSplitId(id) || modules.containsKey(id)) throw new IOException("Invalid module ID: " + id);
            Set<String> resources = readStringSet(m.optJSONArray("resources"));
            Set<String> permissions = readStringSet(m.optJSONArray("permissions"));
            Set<String> capabilities = readStringSet(m.optJSONArray("capabilities"));
            modules.put(id, new Entry(
                    id,
                    m.optString("title", id),
                    m.optString("description", ""),
                    m.getString("filename"),
                    m.getString("version"),
                    m.getInt("minSdk"),
                    m.optInt("hostVersionCode", hostCode),
                    m.optInt("sdkApiVersion", sdkApi),
                    m.optString("packageName", hostId),
                    m.getLong("size"),
                    m.getString("sha256"),
                    m.optString("signingSha256", hostSigner),
                    resources,
                    permissions,
                    capabilities,
                    m.optString("category", ""),
                    blankToNull(m.optString("entryClass", "")),
                    blankToNull(m.optString("activityClass", "")),
                    blankToNull(m.optString("iconName", "")),
                    readStringList(m.optJSONArray("dependencies")),
                    readTranslations(m.optJSONObject("titleTranslations")),
                    readTranslations(m.optJSONObject("descriptionTranslations")),
                    m.optBoolean("principal", false),
                    m.optString("supportStatus", "supported"),
                    m.optString("releaseState", "stable"),
                    readRequirements(m, versionedCore),
                    ReleaseNotes.parse(m.optJSONObject("releaseNotes"), m.getString("version"))
            ));
        }
        return new CatalogSnapshot(schema, buildId, hostCode, hostVersion, sdkApi, hostId, hostSigner,
                modules, core, versionedCore, ReleaseNotes.parse(json.optJSONObject("releaseNotes"), hostVersion));
    }

    static Requirements readRequirements(JSONObject json, boolean required) throws Exception {
        var versions = new LinkedHashMap<String, Integer>();
        var capabilities = required ? json.getJSONObject("requiredCapabilities") : json.optJSONObject("requiredCapabilities");
        if (capabilities != null) {
            for (var keys = capabilities.keys(); keys.hasNext();) {
                String key = keys.next();
                int version = capabilities.getInt(key);
                if (version < 1 || !validCapabilityId(key)) throw new IOException("Invalid required capability: " + key);
                versions.put(key, version);
            }
        }
        return new Requirements(json.getInt("minSdk"),
                required ? json.getInt("minCoreApiVersion") : json.optInt("minCoreApiVersion", CoreContract.LEGACY_CATALOG_API),
                versions);
    }

    private static Map<String, CoreContract.Capability> readCapabilities(JSONObject json) throws Exception {
        var values = new LinkedHashMap<String, CoreContract.Capability>();
        for (var keys = json.keys(); keys.hasNext();) {
            String key = keys.next();
            JSONObject value = json.getJSONObject(key);
            int version = value.getInt("version");
            int minSdk = value.getInt("minSdk");
            if (version < 1 || minSdk < 31 || !validCapabilityId(key)) throw new IOException("Invalid Core capability: " + key);
            values.put(key, new CoreContract.Capability(version, minSdk, value.getString("hardware"), value.getString("access")));
        }
        return values;
    }

    private static boolean validCapabilityId(String id) {
        return id.matches("[a-z][a-z0-9_.]{0,63}");
    }

    static Set<String> readStringSet(JSONArray arr) throws Exception {
        if (arr == null) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.getString(i);
            if (!out.add(v)) throw new IOException("Duplicate entry: " + v);
        }
        return Collections.unmodifiableSet(out);
    }

    static List<String> readStringList(JSONArray arr) throws Exception {
        if (arr == null) return List.of();
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.getString(i);
            if (!CatalogPolicy.validSplitId(v) || !seen.add(v)) {
                throw new IOException("Invalid dependency entry: " + v);
            }
            out.add(v);
        }
        return Collections.unmodifiableList(out);
    }

    static Map<String, String> readTranslations(JSONObject json) {
        if (json == null) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (var keys = json.keys(); keys.hasNext();) {
            String lang = keys.next();
            String value = json.optString(lang, "");
            if (!lang.isBlank() && !value.isBlank()) out.put(lang.toLowerCase(Locale.ROOT), value);
        }
        return Collections.unmodifiableMap(out);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    static Entry verifyInstallableEntry(Context context, CatalogSnapshot snapshot, String signer, ModuleRegistry.Spec spec)
            throws Exception {
        String buildId = BuildConfig.LAB_BUILD_ID;
        Entry module = snapshot.modules.get(spec.id);
        if (module == null) throw new IOException("Module missing from catalog: " + spec.id);
        if (!spec.explicitPrincipal && !ModuleRegistry.isPrincipal(spec.id) &&
                !module.releaseState.visible(ExperimentalMode.INSTANCE.enabled(context), false)) {
            throw new IOException("Experimental mode is disabled");
        }
        if (!spec.id.equals(module.id) ||
                !spec.filename.equals(module.filename) ||
                !ModuleRegistry.HOST.equals(module.packageName) ||
                module.hostVersionCode != BuildConfig.VERSION_CODE ||
                !module.installableOn(snapshot, spec.requirements(), spec.resources, CoreContract.CURRENT, Build.VERSION.SDK_INT)) {
            throw new IOException("Module không tương thích với phiên bản host hiện tại.");
        }
        CatalogPolicy.validate(buildId, BuildConfig.VERSION_CODE, signer,
                snapshot.buildId, snapshot.hostVersionCode,
                module.signingSha256, module.sha256, module.size);
        return module;
    }

    static void downloadAndVerify(String url, long expectedBytes, String expectedSha256, File target, ProgressListener progress) throws Exception {
        if (expectedBytes <= 0 || expectedBytes > CatalogPolicy.MAX_APK || !CatalogPolicy.validDigest(expectedSha256)) {
            throw new IOException("Metadata tải xuống không hợp lệ.");
        }
        HttpsURLConnection connection = connect(url);
        try (InputStream in = connection.getInputStream();
             FileOutputStream out = new FileOutputStream(target)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[32768];
            long total = 0;
            int lastPercent = -1;
            int n;
            while ((n = in.read(buffer)) != -1) {
                total += n;
                if (total > expectedBytes || total > CatalogPolicy.MAX_APK) {
                    throw new IOException("Kích thước APK sai.");
                }
                digest.update(buffer, 0, n);
                out.write(buffer, 0, n);
                if (progress != null) {
                    int pct = (int) ((total * 100L) / expectedBytes);
                    if (pct != lastPercent) {
                        lastPercent = pct;
                        progress.onProgress(pct);
                    }
                }
            }
            if (total != expectedBytes || !expectedSha256.equals(hex(digest.digest()))) {
                throw new IOException("SHA-256 hoặc kích thước APK không khớp danh mục.");
            }
        } finally {
            connection.disconnect();
        }
    }

    static byte[] readMetadata(String location, boolean refresh) throws IOException {
        // A retry must get past a cached GitHub Raw pointer or a pre-publication 404.
        HttpsURLConnection connection = connect(refresh ? location + "?refresh=" + System.currentTimeMillis() : location);
        try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() + n > MAX_JSON) throw new IOException("Danh mục quá lớn.");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            connection.disconnect();
        }
    }

    private static HttpsURLConnection connect(String location) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL(location).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setUseCaches(false);
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("User-Agent", "DexAdvanced/" + BuildConfig.VERSION_NAME);
        try {
            int status = c.getResponseCode();
            if (status == 404) throw new FileNotFoundException(location);
            if (status != 200) throw new IOException("GitHub HTTP " + status);
            return c;
        } catch (IOException | RuntimeException e) {
            c.disconnect();
            throw e;
        }
    }

    @SuppressWarnings("deprecation")
    static String installedSigner(Context c) throws Exception {
        PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        return signer(info);
    }

    @SuppressWarnings("deprecation")
    static int verifiedBaseVersion(Context c, File apk) throws Exception {
        PackageInfo info = c.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (info == null || !ModuleRegistry.HOST.equals(info.packageName)
                || info.getLongVersionCode() < BuildConfig.VERSION_CODE || info.getLongVersionCode() > Integer.MAX_VALUE
                || info.applicationInfo == null || info.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT
                || !installedSigner(c).equals(signer(info))) {
            throw new IOException("Chữ ký, gói hoặc phiên bản APK Base không khớp.");
        }
        return (int) info.getLongVersionCode();
    }

    private static String signer(PackageInfo info) throws Exception {
        if (info.signingInfo == null) throw new IOException("Không đọc được chữ ký Lab.");
        Signature[] signatures = info.signingInfo.getApkContentsSigners();
        if (signatures == null || signatures.length != 1) throw new IOException("Chữ ký Lab không được hỗ trợ.");
        return hex(MessageDigest.getInstance("SHA-256").digest(signatures[0].toByteArray()));
    }

    static String hex(byte[] bytes) {
        char[] chars = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int n = bytes[i] & 255;
            result[i * 2] = chars[n >>> 4];
            result[i * 2 + 1] = chars[n & 15];
        }
        return new String(result);
    }
}
