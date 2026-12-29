package com.dexadvanced.lab

import android.content.Context
import com.dexadvanced.sdk.CoreContract
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DualChannelOtaTest {
    private val buildId = "a".repeat(40) + "-121-1"
    private val baseHash = "d".repeat(64)
    private val stableApkHash = "1".repeat(64)
    private val devApkHash = "2".repeat(64)

    @After
    fun tearDown() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("lab", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("verified_module_index", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("verified_current_catalog", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun dualIndexUrlsAndAcceptancePointerAreDistinct() {
        assertEquals(
            "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/module-updates/$buildId/index.json",
            CatalogPolicy.moduleIndex(buildId),
        )
        assertEquals(
            "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/module-updates/$buildId/dev-index.json",
            CatalogPolicy.devModuleIndex(buildId),
        )
        assertEquals(
            "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/acceptance.json",
            CatalogPolicy.ACCEPTANCE_URL,
        )
    }

    @Test
    fun stableAndDevCoexistForSameModuleWithSingleInstallIdentityAndChannelNotes() {
        val ctx = RuntimeEnvironment.getApplication()
        val signer = signerSha256(ctx)
        val stableJson = moduleEntryJson(
            id = "dexwallpaper",
            version = "0.2.3",
            releaseState = "stable",
            sha256 = stableApkHash,
            noteEn = "Stable 0.2.3 fix",
            noteVi = "Bản ổn định 0.2.3",
        )
        val devJson = moduleEntryJson(
            id = "dexwallpaper",
            version = "0.2.4-dev.1",
            releaseState = "dev",
            sha256 = devApkHash,
            noteEn = "DEV1 watchdog & compat",
            noteVi = "DEV1 watchdog & tương thích",
        )
        val spec = ModuleRegistry.fromSplitContract(stableJson)
        val baseline = buildCatalog(signer, JSONArray().put(stableJson))
        val stableIndex = ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(stableJson)), baseHash)
        val devIndex = ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(devJson)), baseHash)
        val dual = ModuleCatalog.DualUpdateIndex(stableIndex, devIndex)

        // Developer Mode OFF: strictly Stable only, DEV completely hidden.
        setExperimental(ctx, false)
        val stableWhenOff = ModuleCatalog.stableOffer(ctx, baseline, dual, spec, null)
        assertNotNull(stableWhenOff)
        assertEquals("0.2.3", stableWhenOff.entry().version)
        assertNull(ModuleCatalog.devOffer(ctx, baseline, dual, spec, null))

        val installedStable = CatalogPolicy.ModuleRevision("0.2.3", ModuleReleaseState.STABLE)
        assertNull(ModuleCatalog.stableOffer(ctx, baseline, dual, spec, installedStable))
        assertNull(ModuleCatalog.devOffer(ctx, baseline, dual, spec, installedStable))

        // Developer Mode ON: both channels coexist with independent notes; DEV replaces Stable 0.2.3.
        setExperimental(ctx, true)
        val devUpdate = ModuleCatalog.devOffer(ctx, baseline, dual, spec, installedStable)
        assertNotNull(devUpdate)
        assertEquals("dexwallpaper", devUpdate.entry().id)
        assertEquals("DexAdvanced-dexwallpaper.apk", devUpdate.entry().filename)
        assertEquals("0.2.4-dev.1", devUpdate.entry().version)
        assertEquals(ModuleReleaseState.DEV, devUpdate.entry().releaseState)
        assertEquals(listOf("DEV1 watchdog & compat"), devUpdate.entry().releaseNotes.localized(java.util.Locale.ENGLISH).fixes)

        val stableEntry = ModuleCatalog.latestChannelEntry(baseline, dual.stable(), spec, false)
        val devEntry = ModuleCatalog.latestChannelEntry(baseline, dual.dev(), spec, true)
        assertNotNull(stableEntry)
        assertNotNull(devEntry)
        assertEquals("0.2.3", stableEntry.version)
        assertEquals("0.2.4-dev.1", devEntry.version)
        assertEquals(listOf("Stable 0.2.3 fix"), stableEntry.releaseNotes.localized(java.util.Locale.ENGLISH).fixes)

        // Fresh install can explicitly choose either Stable or DEV without creating two IDs.
        val chosenStable = ModuleCatalog.chooseInstallForChannel(
            ctx, baseline, dual, buildId, BuildConfig.VERSION_CODE, signer, spec, "0.2.3", false,
        )
        val chosenDev = ModuleCatalog.chooseInstallForChannel(
            ctx, baseline, dual, buildId, BuildConfig.VERSION_CODE, signer, spec, "0.2.4-dev.1", true,
        )
        assertEquals("0.2.3", chosenStable.entry().version)
        assertEquals("0.2.4-dev.1", chosenDev.entry().version)
        assertEquals(chosenStable.entry().id, chosenDev.entry().id)
    }

    @Test
    fun disablingDeveloperModeWhileOnDevNeverDowngradesAndAllowsNewerStableUpgrade() {
        val ctx = RuntimeEnvironment.getApplication()
        val signer = signerSha256(ctx)
        val oldStable = moduleEntryJson("dexwallpaper", "0.2.3", "stable", stableApkHash)
        val newerStable = moduleEntryJson("dexwallpaper", "0.2.5", "stable", "3".repeat(64))
        val dev = moduleEntryJson("dexwallpaper", "0.2.4-dev.1", "dev", devApkHash)
        val spec = ModuleRegistry.fromSplitContract(oldStable)
        val installedDev = CatalogPolicy.ModuleRevision("0.2.4-dev.1", ModuleReleaseState.DEV)

        setExperimental(ctx, false)
        val dualOld = ModuleCatalog.DualUpdateIndex(
            ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(oldStable)), baseHash),
            ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(dev)), baseHash),
        )
        // Must NOT downgrade 0.2.4-dev.1 back to 0.2.3 Stable when Developer Mode is OFF.
        assertNull(ModuleCatalog.stableOffer(ctx, buildCatalog(signer, JSONArray().put(oldStable)), dualOld, spec, installedDev))
        assertNull(ModuleCatalog.devOffer(ctx, null, dualOld, spec, installedDev))

        // When a newer Stable 0.2.5 arrives, allow normal upgrade even with Developer Mode OFF.
        val dualNewer = ModuleCatalog.DualUpdateIndex(
            ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(newerStable)), baseHash),
            ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(dev)), baseHash),
        )
        val upgradeToStable = ModuleCatalog.stableOffer(ctx, null, dualNewer, spec, installedDev)
        assertNotNull(upgradeToStable)
        assertEquals("0.2.5", upgradeToStable.entry().version)
        assertEquals(ModuleReleaseState.STABLE, upgradeToStable.entry().releaseState)
    }

    @Test
    fun devOnlyNewModuleAppearsOnlyInDeveloperModeAndMissingDevIndexDoesNotBreakStable() {
        val ctx = RuntimeEnvironment.getApplication()
        val signer = signerSha256(ctx)
        val stableOther = moduleEntryJson("displaycontrol", "1.2.1", "stable", stableApkHash)
        val newDevOnly = moduleEntryJson("future_sensor", "0.1.0-dev.1", "dev", devApkHash)
        val futureSpec = ModuleRegistry.fromSplitContract(newDevOnly)
        val displaySpec = ModuleRegistry.fromSplitContract(stableOther)

        val stableIndex = ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(stableOther)), baseHash)
        val devIndex = ModuleCatalog.UpdateIndex(buildCatalog(signer, JSONArray().put(newDevOnly)), baseHash)

        // Developer Mode OFF: new DEV-only module is hidden; Stable module works even when dev index is null.
        setExperimental(ctx, false)
        val stableOnlyDual = ModuleCatalog.DualUpdateIndex(stableIndex, null)
        assertFalse(ModuleRegistry.isVisibleInCatalog(futureSpec, ModuleReleaseState.DEV, false, false))
        assertNull(ModuleCatalog.stableOffer(ctx, null, ModuleCatalog.DualUpdateIndex(stableIndex, devIndex), futureSpec, null))
        assertNull(ModuleCatalog.devOffer(ctx, null, ModuleCatalog.DualUpdateIndex(stableIndex, devIndex), futureSpec, null))
        val displayOffer = ModuleCatalog.stableOffer(ctx, null, stableOnlyDual, displaySpec, null)
        assertNotNull(displayOffer)
        assertEquals("1.2.1", displayOffer.entry().version)

        // Developer Mode ON: new DEV-only module becomes visible and installable.
        setExperimental(ctx, true)
        assertTrue(ModuleRegistry.isVisibleInCatalog(futureSpec, ModuleReleaseState.DEV, true, false))
        val futureOffer = ModuleCatalog.devOffer(ctx, null, ModuleCatalog.DualUpdateIndex(stableIndex, devIndex), futureSpec, null)
        assertNotNull(futureOffer)
        assertEquals("0.1.0-dev.1", futureOffer.entry().version)
    }

    @Test
    fun parseModuleIndexRejectsWrongSignerOrBuildAndBaseUpgradeBlocksModuleDowngrade() {
        val ctx = RuntimeEnvironment.getApplication()
        val signer = signerSha256(ctx)
        val wrongSigner = "f".repeat(64)
        val validRaw = buildIndexJson(signer, buildId, JSONArray().put(moduleEntryJson("dexwallpaper", "0.2.4-dev.1", "dev", devApkHash)))
        val parsed = ModuleCatalog.parseModuleIndexForBuild(
            validRaw, buildId, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, signer, CoreContract.CURRENT,
        )
        assertEquals(buildId, parsed.catalog().buildId)

        var rejectedSigner = false
        try {
            ModuleCatalog.parseModuleIndexForBuild(
                validRaw, buildId, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, wrongSigner, CoreContract.CURRENT,
            )
        } catch (_: Exception) {
            rejectedSigner = true
        }
        assertTrue("Mismatched signer must be rejected", rejectedSigner)

        var rejectedDigest = false
        try {
            CatalogPolicy.validate(buildId, BuildConfig.VERSION_CODE, signer, buildId, BuildConfig.VERSION_CODE, signer, "not-a-sha256", 1024L)
        } catch (_: Exception) {
            rejectedDigest = true
        }
        assertTrue("Invalid SHA-256 digest must be rejected", rejectedDigest)

        // Base upgrade must not downgrade an installed newer module revision.
        val installed = mapOf("dexwallpaper" to CatalogPolicy.ModuleRevision("0.2.4-dev.1", ModuleReleaseState.DEV))
        val olderBaseModules = mapOf("dexwallpaper" to CatalogPolicy.ModuleRevision("0.2.3", ModuleReleaseState.STABLE))
        val blocked = CatalogPolicy.blockedReplacement(
            installed.keys,
            { installed[it] },
            { olderBaseModules[it] },
            false,
        )
        assertNotNull(blocked)
        assertEquals(CatalogPolicy.ReplacementProblem.DOWNGRADE, blocked!!.problem())

        val newerBaseModules = mapOf("dexwallpaper" to CatalogPolicy.ModuleRevision("0.2.4", ModuleReleaseState.STABLE))
        assertNull(
            CatalogPolicy.blockedReplacement(
                installed.keys,
                { installed[it] },
                { newerBaseModules[it] },
                false,
            ),
        )
    }

    private fun moduleEntryJson(
        id: String,
        version: String,
        releaseState: String,
        sha256: String,
        noteEn: String = "Fix $version",
        noteVi: String = "Sửa lỗi $version",
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("title", id)
        .put("description", "Module $id")
        .put("category", "display")
        .put("filename", "DexAdvanced-$id.apk")
        .put("version", version)
        .put("releaseState", releaseState)
        .put("minSdk", 31)
        .put("minCoreApiVersion", 2)
        .put("requiredCapabilities", JSONObject())
        .put("resources", JSONArray())
        .put("permissions", JSONArray())
        .put("capabilities", JSONArray())
        .put("entryClass", "com.dexadvanced.$id.Entry")
        .put("size", 120_000L)
        .put("sha256", sha256)
        .put(
            "releaseNotes",
            JSONObject()
                .put("version", version)
                .put("releaseDate", "2026-12-29")
                .put(
                    "translations",
                    JSONObject()
                        .put("en", JSONObject().put("features", JSONArray()).put("fixes", JSONArray().put(noteEn)).put("improvements", JSONArray()))
                        .put("vi", JSONObject().put("features", JSONArray()).put("fixes", JSONArray().put(noteVi)).put("improvements", JSONArray())),
                ),
        )

    private fun buildCatalog(signer: String, modules: JSONArray): ModuleCatalog.CatalogSnapshot =
        ModuleCatalog.parseCatalog(buildIndexJson(signer, buildId, modules))

    private fun buildIndexJson(signer: String, id: String, modules: JSONArray): String {
        val coreCaps = JSONObject().apply {
            for ((key, cap) in CoreContract.CURRENT.capabilities()) {
                put(
                    key,
                    JSONObject()
                        .put("version", cap.version())
                        .put("minSdk", cap.minSdk())
                        .put("hardware", cap.hardware())
                        .put("access", cap.access()),
                )
            }
        }
        return JSONObject()
            .put("schemaVersion", 3)
            .put("moduleUpdateProtocol", 1)
            .put("hostId", ModuleRegistry.HOST)
            .put("sdkApiVersion", CoreContract.LEGACY_CATALOG_API)
            .put("buildId", id)
            .put("hostVersionCode", BuildConfig.VERSION_CODE)
            .put("hostVersionName", BuildConfig.VERSION_NAME)
            .put("hostSigningSha256", signer)
            .put("signingMode", "persistent")
            .put("base", JSONObject().put("sha256", baseHash))
            .put(
                "core",
                JSONObject()
                    .put("coreVersion", CoreContract.CURRENT.version())
                    .put("coreApiVersion", CoreContract.CURRENT.apiVersion())
                    .put("capabilities", coreCaps),
            )
            .put("modules", modules)
            .toString()
    }

    private fun setExperimental(context: Context, enabled: Boolean) {
        context.getSharedPreferences("lab", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("experimental_modules", enabled)
            .commit()
    }

    private fun signerSha256(context: Context): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val sigs = info.signingInfo?.apkContentsSigners
        return if (sigs != null && sigs.size == 1) {
            ModuleCatalog.hex(MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray()))
        } else {
            "b".repeat(64)
        }
    }
}
