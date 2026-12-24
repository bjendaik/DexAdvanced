package com.dexadvanced.lab;

import android.content.Context;
import com.dexadvanced.sdk.CoreContract;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class OtaUpgrade0430RegressionTest {
    private static final String TEST_BUILD_ID = "a".repeat(40) + "-106-1";
    private static final String TEST_SIGNER = "b".repeat(64);
    private static final Set<String> FOUR_STABLE = Set.of(
            "bypass", "phonemirror", "dexweb", "spen");
    private static final Set<String> SIX_STABLE_0431 = Set.of(
            "bypass", "displaycontrol", "phonemirror", "multimonitor", "dexweb", "spen");
    private static final Map<String, String> VERSIONS_0431 = Map.of(
            "bypass", "1.0.0", "displaycontrol", "1.0.0", "phonemirror", "1.0.0",
            "multimonitor", "1.0.0", "dexweb", "1.0.2", "spen", "1.0.0", "camera", "0.1.0-dev.2");

    @Test
    public void otaHostPreservesCore141AndStableModulesIncludingCamera() {
        assertTrue(BuildConfig.VERSION_CODE >= 107);
        assertEquals("1.4.1", CoreContract.CURRENT.version());
        assertEquals(2, CoreContract.CURRENT.apiVersion());

        for (var id : FOUR_STABLE) {
            var spec = ModuleRegistry.find(id);
            assertNotNull(spec);
            assertTrue(ModuleRegistry.isPrincipal(id));
            assertEquals(ModuleReleaseState.STABLE, spec.releaseState());
            assertTrue(ModuleRegistry.isVisibleInCatalog(spec, ModuleReleaseState.STABLE, false, false));
        }
        // Multi Monitor 1.1.0-dev.1 is DEV on this branch while remaining a principal module.
        var multiMonitor = ModuleRegistry.find("multimonitor");
        assertNotNull(multiMonitor);
        assertTrue(ModuleRegistry.isPrincipal("multimonitor"));
        assertEquals(ModuleReleaseState.DEV, multiMonitor.releaseState());
        assertTrue(ModuleRegistry.isVisibleInCatalog(multiMonitor, ModuleReleaseState.DEV, false, true));
        // Display Control 1.1.0 is promoted to Stable and visible without Developer Mode.
        var display = ModuleRegistry.find("displaycontrol");
        assertNotNull(display);
        assertTrue(ModuleRegistry.isPrincipal("displaycontrol"));
        assertEquals(ModuleReleaseState.STABLE, display.releaseState());
        assertTrue(ModuleRegistry.isVisibleInCatalog(display, ModuleReleaseState.STABLE, false, false));

        var camera = ModuleRegistry.find("camera");
        assertNotNull(camera);
        assertFalse(ModuleRegistry.isPrincipal("camera"));
        assertEquals(ModuleReleaseState.STABLE, camera.releaseState());
        assertTrue(ModuleRegistry.isVisibleInCatalog(camera, ModuleReleaseState.STABLE, false, false));
        assertTrue(ModuleRegistry.isVisibleInCatalog(camera, ModuleReleaseState.STABLE, true, false));
        assertFalse(LegacyUpgradeMigration.INSTANCE.getTARGET_MODULES().contains("camera"));
    }

    @Test
    public void otaFrom0430To0431PreservesSixStableSplitsAndUpdatesInstalledCameraDev2WithoutAutoInstall() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var catalog = ModuleCatalog.parseCatalog(buildCatalog0431Json());

        // Upgrading Base from 0.4.30 with only the 6 stable splits installed preserves only those 6 splits.
        var planWithoutCamera = CatalogPolicy.preserveSplits(SIX_STABLE_0431, null,
                id -> catalog.modules.containsKey(id) && catalog.modules.get(id).compatibleWith(catalog, 35));
        assertEquals(SIX_STABLE_0431, Set.copyOf(planWithoutCamera.included()));
        assertTrue(planWithoutCamera.missing().isEmpty());
        assertFalse(planWithoutCamera.included().contains("camera"));

        // Upgrading from 0.4.30 with Camera 0.1.0-dev.1 already installed preserves & upgrades Camera to 0.1.0-dev.2.
        var sevenInstalled = Set.of(
                "bypass", "displaycontrol", "phonemirror", "multimonitor", "dexweb", "spen", "camera");
        var planWithCamera = CatalogPolicy.preserveSplits(sevenInstalled, null,
                id -> catalog.modules.containsKey(id) && catalog.modules.get(id).compatibleWith(catalog, 35));
        assertEquals(sevenInstalled, Set.copyOf(planWithCamera.included()));
        assertTrue(planWithCamera.missing().isEmpty());
        assertTrue(ModuleVersion.newer("0.1.0-dev.2", "0.1.0-dev.1"));

        var blockedWithCamera = CatalogPolicy.blockedReplacement(
                sevenInstalled,
                id -> {
                    if ("camera".equals(id)) {
                        return new CatalogPolicy.ModuleRevision("0.1.0-dev.1", ModuleReleaseState.DEV);
                    }
                    return new CatalogPolicy.ModuleRevision(VERSIONS_0431.get(id), ModuleReleaseState.STABLE);
                },
                id -> {
                    var entry = catalog.modules.get(id);
                    return new CatalogPolicy.ModuleRevision(entry.version, entry.releaseState);
                },
                false);
        assertNull(blockedWithCamera);

        // None of the 6 stable splits are blocked from replacement on 0.4.29 -> 0.4.30.
        var blocked = CatalogPolicy.blockedReplacement(
                SIX_STABLE_0431,
                id -> new CatalogPolicy.ModuleRevision(VERSIONS_0431.get(id), ModuleReleaseState.STABLE),
                id -> {
                    var entry = catalog.modules.get(id);
                    return new CatalogPolicy.ModuleRevision(entry.version, entry.releaseState);
                },
                false);
        assertNull(blocked);

        // Camera DEV remains gated behind Developer/Experimental mode in catalog verification.
        var cameraSpec = ModuleRegistry.find("camera");
        var cameraEntry = catalog.modules.get("camera");
        assertNotNull(cameraSpec);
        assertNotNull(cameraEntry);
        assertTrue(cameraEntry.installableOn(
                catalog, cameraSpec.requirements(), cameraSpec.resources, CoreContract.CURRENT, 35));

        var prefs = context.getSharedPreferences("lab", Context.MODE_PRIVATE);
        prefs.edit().putBoolean("experimental_modules", false).commit();
        assertFalse(ExperimentalMode.INSTANCE.enabled(context));

        // Verify catalog policy rejects installing DEV camera while experimental mode is disabled.
        assertFalse(ModuleRegistry.isPrincipal(cameraSpec.id));
        assertFalse(cameraEntry.releaseState.visible(ExperimentalMode.INSTANCE.enabled(context), false));

        // Enabling Developer/Experimental mode allows installing Camera Viewer from Module Center.
        assertTrue(ExperimentalMode.INSTANCE.toggle(context));
        assertTrue(cameraEntry.releaseState.visible(ExperimentalMode.INSTANCE.enabled(context), false));
        prefs.edit().clear().commit();
    }

    private static String buildCatalog0431Json() throws Exception {
        var coreCaps = new JSONObject();
        for (var e : CoreContract.CURRENT.capabilities().entrySet()) {
            coreCaps.put(e.getKey(), new JSONObject()
                    .put("version", e.getValue().version())
                    .put("minSdk", e.getValue().minSdk())
                    .put("hardware", e.getValue().hardware())
                    .put("access", e.getValue().access()));
        }
        var modules = new JSONArray();
        for (var spec : ModuleRegistry.REAL_SPECS) {
            var reqCaps = new JSONObject();
            for (var cap : spec.requirements().requiredCapabilities().entrySet()) {
                reqCaps.put(cap.getKey(), cap.getValue());
            }
            modules.put(new JSONObject()
                    .put("id", spec.id)
                    .put("title", spec.title)
                    .put("description", "test")
                    .put("filename", spec.filename)
                    .put("version", VERSIONS_0431.get(spec.id))
                    .put("releaseState", "camera".equals(spec.id) ? "dev"
                            : SIX_STABLE_0431.contains(spec.id) ? "stable" : spec.releaseState().name().toLowerCase())
                    .put("minSdk", spec.requirements().minSdk())
                    .put("minCoreApiVersion", spec.requirements().minCoreApiVersion())
                    .put("requiredCapabilities", reqCaps)
                    .put("resources", new JSONArray(spec.resources))
                    .put("permissions", new JSONArray(spec.permissions))
                    .put("capabilities", new JSONArray(spec.capabilities))
                    .put("size", 250000L)
                    .put("sha256", "c".repeat(64)));
        }
        return new JSONObject()
                .put("schemaVersion", 3)
                .put("hostId", ModuleRegistry.HOST)
                .put("sdkApiVersion", CoreContract.LEGACY_CATALOG_API)
                .put("buildId", TEST_BUILD_ID)
                .put("hostVersionCode", 106)
                .put("hostVersionName", "0.4.31")
                .put("hostSigningSha256", TEST_SIGNER)
                .put("signingMode", "persistent")
                .put("core", new JSONObject()
                        .put("coreVersion", CoreContract.CURRENT.version())
                        .put("coreApiVersion", CoreContract.CURRENT.apiVersion())
                        .put("capabilities", coreCaps))
                .put("modules", modules)
                .toString();
    }
}
