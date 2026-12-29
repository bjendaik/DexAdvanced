package com.dexadvanced.lab;

import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/** Shared validation rules for the Lab-only, build-bound catalog. */
final class CatalogPolicy {
    static final long MAX_APK = 64L * 1024 * 1024;
    static final String FILE = "DexAdvanced-testmodule.apk";
    static final String ROOT = "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/catalog/";
    static final String LATEST_URL = "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/latest.json";
    static final String ACCEPTANCE_URL = "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/acceptance.json";
    private static final String MODULE_ROOT =
            "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/module-updates/";

    private CatalogPolicy() {}

    static boolean validBuildId(String value) {
        return value != null && value.matches("[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}(-upgrade)?");
    }

    static boolean validDigest(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    static boolean validSplitId(String id) {
        return id != null && !id.equals("base") && id.matches("[a-z][a-z0-9_]{0,39}");
    }

    static String location(String buildId, String filename) {
        if (!validBuildId(buildId) || filename == null ||
                (!filename.equals("catalog.json") && !filename.matches("DexAdvanced-[a-z][a-z0-9_]{0,39}\\.apk")))
            throw new IllegalArgumentException("Invalid Lab catalog location: " + filename);
        return ROOT + buildId + "/" + filename;
    }

    static String moduleIndex(String buildId) {
        if (!validBuildId(buildId)) throw new IllegalArgumentException("Invalid module OTA Base");
        return MODULE_ROOT + buildId + "/index.json";
    }

    static String devModuleIndex(String buildId) {
        if (!validBuildId(buildId)) throw new IllegalArgumentException("Invalid module OTA Base");
        return MODULE_ROOT + buildId + "/dev-index.json";
    }

    static String moduleApk(String buildId, String id, String hash) {
        if (!validBuildId(buildId) || !validSplitId(id) || !validDigest(hash)) {
            throw new IllegalArgumentException("Invalid module OTA location");
        }
        return MODULE_ROOT + buildId + "/" + hash + "/DexAdvanced-" + id + ".apk";
    }

    record SplitPlan(List<String> included, List<String> missing) {}
    record ModuleRevision(String version, ModuleReleaseState releaseState) {}
    enum ReplacementProblem { UNKNOWN_VERSION, DOWNGRADE, STABLE_TO_PREVIEW }
    record BlockedReplacement(String id, ReplacementProblem problem) {}

    /** Missing targets are reported by the split plan. Check the versions of all retained splits. */
    static BlockedReplacement blockedReplacement(Set<String> installed,
            Function<String, ModuleRevision> current, Function<String, ModuleRevision> target, boolean experimental) {
        for (String id : installed) {
            ModuleRevision next = target.apply(id);
            if (next == null) continue;
            ModuleRevision old = current.apply(id);
            if (old == null) return new BlockedReplacement(id, ReplacementProblem.UNKNOWN_VERSION);
            switch (ModuleVersion.compare(next.version(), old.version())) {
                case INVALID: return new BlockedReplacement(id, ReplacementProblem.UNKNOWN_VERSION);
                case OLDER: return new BlockedReplacement(id, ReplacementProblem.DOWNGRADE);
                default: break;
            }
            if (!ModuleVersion.permitsReplacement(old.releaseState(), next.releaseState(), experimental)) {
                return new BlockedReplacement(id, ReplacementProblem.STABLE_TO_PREVIEW);
            }
        }
        return null;
    }

    static String newSplitToOpen(Set<String> installed, String requested) {
        return requested == null || installed.contains(requested) ? null : requested;
    }

    static SplitPlan preserveSplits(Set<String> installed, String requested, Predicate<String> compatible) {
        var required = new LinkedHashSet<>(installed);
        if (requested != null) required.add(requested);
        var included = new ArrayList<String>();
        var missing = new ArrayList<String>();
        for (String id : required) {
            (compatible.test(id) ? included : missing).add(id);
        }
        return new SplitPlan(List.copyOf(included), List.copyOf(missing));
    }

    static void validate(String expectedBuild, int expectedVersion, String expectedSigner,
                         String build, int version, String signer, String hash, long bytes) {
        validateIdentity(expectedBuild, expectedVersion, expectedSigner, build, version, signer);
        if (!validDigest(hash) || bytes <= 0 || bytes > MAX_APK)
            throw new IllegalArgumentException("Kích thước hoặc SHA-256 của APK không hợp lệ.");
    }

    static void validateIdentity(String expectedBuild, int expectedVersion, String expectedSigner,
                                 String build, int version, String signer) {
        if (!validBuildId(expectedBuild) || !expectedBuild.equals(build) ||
                expectedVersion <= 0 || version != expectedVersion ||
                !validDigest(expectedSigner) || !expectedSigner.equals(signer))
            throw new IllegalArgumentException("Danh mục không tương thích với bản Lab đang cài.");
    }
}
