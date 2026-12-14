package com.dexadvanced.lab;
import org.junit.Test;
import com.dexadvanced.sdk.CoreContract;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

public class CatalogPolicyTest {
    @Test public void pairedUpdateOnlyOpensAndPinsANewSplit() {
        assertNull(CatalogPolicy.newSplitToOpen(Set.of("spen"), "spen"));
        assertNull(CatalogPolicy.newSplitToOpen(Set.of("spen"), null));
        assertEquals("dexweb", CatalogPolicy.newSplitToOpen(Set.of("spen"), "dexweb"));
    }
    private static final String BUILD = "a".repeat(40) + "-123-1";
    private static final String DIGEST = "b".repeat(64);
    @Test public void acceptsMatchingCatalog() {
        CatalogPolicy.validate(BUILD, 2, DIGEST, BUILD, 2, DIGEST, DIGEST, 1024);
        assertTrue(CatalogPolicy.location(BUILD, "catalog.json").endsWith(BUILD + "/catalog.json"));
    }
    @Test(expected = IllegalArgumentException.class)
    public void rejectsWrongVersion() {
        CatalogPolicy.validate(BUILD, 2, DIGEST, BUILD, 1, DIGEST, DIGEST, 1024);
    }
    @Test(expected = IllegalArgumentException.class)
    public void rejectsDifferentSigner() {
        CatalogPolicy.validate(BUILD, 2, DIGEST, BUILD, 2, "c".repeat(64), DIGEST, 1024);
    }
    @Test(expected = IllegalArgumentException.class)
    public void rejectsOversizedApk() {
        CatalogPolicy.validate(BUILD, 2, DIGEST, BUILD, 2, DIGEST, DIGEST, CatalogPolicy.MAX_APK + 1);
    }
    @Test(expected = IllegalArgumentException.class)
    public void rejectsArbitraryPath() { CatalogPolicy.location(BUILD, "../other.apk"); }
    @Test public void rejectsInvalidBuildIds() {
        assertTrue(CatalogPolicy.validBuildId(BUILD+"-upgrade"));
        assertFalse(CatalogPolicy.validBuildId(BUILD+"-upgrade-extra"));
        assertFalse(CatalogPolicy.validBuildId("local"));
        assertFalse(CatalogPolicy.validBuildId(BUILD + "/../"));
        assertFalse(CatalogPolicy.validDigest("ABC"));
    }

    @Test public void pairedUpdateAddsTheRequestedModuleAndPreservesExistingSplits() {
        var available = Set.of("old_module", "another_module", "future_module");
        var plan = CatalogPolicy.preserveSplits(Set.of("old_module", "another_module"), "future_module", available::contains);
        assertEquals(available, Set.copyOf(plan.included()));
        assertTrue(plan.missing().isEmpty());
        assertTrue(CatalogPolicy.location(BUILD, "DexAdvanced-future_module.apk")
                .endsWith("/DexAdvanced-future_module.apk"));
    }

    @Test public void lossOfAnInstalledSplitBlocksTheWholeUpdate() {
        var plan = CatalogPolicy.preserveSplits(Set.of("old_module", "unknown_to_old_host"), "future_module",
                Set.of("old_module", "future_module")::contains);
        assertEquals(Set.of("unknown_to_old_host"), Set.copyOf(plan.missing()));
    }

    @Test public void aDowngradeOnAnyRetainedSplitBlocksTheUpdateEvenWithExperimentalMode() {
        var installed = Map.of("spen", rc("1.0.0-rc4"), "dexweb", rc("1.0.0-rc3"));
        var target = Map.of("spen", rc("1.0.0-rc3"), "dexweb", rc("1.0.0-rc4"), "bypass", rc("1.0.0-rc4"));
        assertEquals(new CatalogPolicy.BlockedReplacement("spen", CatalogPolicy.ReplacementProblem.DOWNGRADE),
                CatalogPolicy.blockedReplacement(installed.keySet(), installed::get, target::get, true));
    }

    @Test public void unchangedAndNewerRetainedSplitsCanBeReplacedTogether() {
        var installed = Map.of("spen", rc("1.0.0-rc4"), "dexweb", rc("1.0.0-rc3"));
        var target = Map.of("spen", rc("1.0.0-rc.4+rebuild"), "dexweb",
                new CatalogPolicy.ModuleRevision("1.0.0", ModuleReleaseState.STABLE));
        assertNull(CatalogPolicy.blockedReplacement(installed.keySet(), installed::get, target::get, false));
    }

    @Test public void aNewerPreviewOfAnInstalledStableSplitStillRequiresOptIn() {
        var stable = new CatalogPolicy.ModuleRevision("1.0.0", ModuleReleaseState.STABLE);
        var preview = rc("1.1.0-rc1");
        assertEquals(new CatalogPolicy.BlockedReplacement("spen", CatalogPolicy.ReplacementProblem.STABLE_TO_PREVIEW),
                CatalogPolicy.blockedReplacement(Set.of("spen"), id -> stable, id -> preview, false));
        assertNull(CatalogPolicy.blockedReplacement(Set.of("spen"), id -> stable, id -> preview, true));
    }

    @Test public void cannotReplaceAnInstalledSplitWhoseVersionCannotBeVerified() {
        var blocked = new CatalogPolicy.BlockedReplacement("spen", CatalogPolicy.ReplacementProblem.UNKNOWN_VERSION);
        assertEquals(blocked, CatalogPolicy.blockedReplacement(Set.of("spen"), id -> null, id -> rc("1.0.0-rc4"), false));
        assertEquals(blocked, CatalogPolicy.blockedReplacement(Set.of("spen"), id -> rc("1.0.0-rc4"), id -> rc("unknown"), false));
    }

    private static CatalogPolicy.ModuleRevision rc(String version) {
        return new CatalogPolicy.ModuleRevision(version, ModuleReleaseState.RC);
    }

    @Test public void moduleRequiresBothCoreApiAndCapabilityRevisionButNoDeviceHardware() {
        var requirements = new ModuleCatalog.Requirements(31, 3, Map.of("camera.overlay", 2));
        var firstRevision = new CoreContract.Capability(1, 31, "camera", "runtime");
        var secondRevision = new CoreContract.Capability(2, 31, "camera", "runtime");
        assertFalse(requirements.compatibleWith(new CoreContract.Version("2", 2, Map.of("camera.overlay", secondRevision)), 35));
        assertFalse(requirements.compatibleWith(new CoreContract.Version("3", 3, Map.of()), 35));
        assertFalse(requirements.compatibleWith(new CoreContract.Version("3", 3, Map.of("camera.overlay", firstRevision)), 35));
        var supported = new CoreContract.Version("3", 3, Map.of("camera.overlay", secondRevision));
        assertFalse(requirements.compatibleWith(supported, 30));
        assertTrue(requirements.compatibleWith(supported, 35));
    }
}
