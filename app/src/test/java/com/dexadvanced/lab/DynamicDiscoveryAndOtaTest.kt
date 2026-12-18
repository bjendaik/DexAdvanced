package com.dexadvanced.lab

import android.content.Context
import com.dexadvanced.sdk.CoreContract
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DynamicDiscoveryAndOtaTest {
    private fun appContext(): Context = RuntimeEnvironment.getApplication()

    @After
    fun cleanUp() {
        val ctx = appContext()
        ctx.getSharedPreferences("lab", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("verified_module_index", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("verified_current_catalog", Context.MODE_PRIVATE).edit().clear().commit()
        CoreServices.recovery().unregister("poc_dynamic")
        CoreServices.resources().release("poc_dynamic")
        ModulePackageChange.end()
    }

    @Test
    fun dynamicModuleDiscoveredFromIndexSupportsPinsCategoriesDependenciesAndInstallOffer() {
        val ctx = appContext()
        val signer = fakeSignerSha256(ctx)
        val buildId = BuildConfig.LAB_BUILD_ID
        val validBuild = if (CatalogPolicy.validBuildId(buildId)) buildId else "a".repeat(40) + "-110-1"
        // Use matching cached index format if buildId is valid in unit test BuildConfig ("local" is rejected by CatalogPolicy)
        val entryJson = JSONObject()
            .put("id", "poc_dynamic")
            .put("title", "PoC Dynamic")
            .put("description", "Dynamic plugin test")
            .put("category", "display")
            .put("entryClass", "com.dexadvanced.lab.poc.PocFeatureEntry")
            .put("iconName", "ic_display")
            .put("dependencies", JSONArray(listOf("displaycontrol")))
            .put("titleTranslations", JSONObject().put("vi", "PoC Động").put("en", "PoC Dynamic"))
            .put("descriptionTranslations", JSONObject().put("vi", "Thử nghiệm động"))
            .put("principal", false)
            .put("filename", "DexAdvanced-poc_dynamic.apk")
            .put("version", "0.1.0-dev.1")
            .put("releaseState", "dev")
            .put("minSdk", 31)
            .put("minCoreApiVersion", 2)
            .put("requiredCapabilities", JSONObject())
            .put("resources", JSONArray())
            .put("permissions", JSONArray())
            .put("capabilities", JSONArray(listOf("poc.dynamic")))
            .put("size", 123456L)
            .put("sha256", "c".repeat(64))

        val spec = ModuleRegistry.fromSplitContract(entryJson)
        assertEquals("poc_dynamic", spec.id)
        assertEquals("com.dexadvanced.lab.poc.PocFeatureEntry", spec.entryClass)
        assertEquals(listOf("displaycontrol"), spec.dependencies)
        assertEquals(ModuleCategory.DISPLAY, ModuleCategory.of(spec))
        assertEquals(R.drawable.ic_display, spec.iconRes(ctx))
        assertEquals(ModuleReleaseState.DEV, spec.releaseState())
        assertEquals(listOf("displaycontrol"), spec.missingDependencies(emptySet()))
        assertTrue(spec.missingDependencies(setOf("displaycontrol")).isEmpty())

        ModulePins.pinOnInstall(ctx, "poc_dynamic")
        assertTrue("poc_dynamic" in ModulePins.pinned(ctx))
        assertEquals(listOf("poc_dynamic"), ModulePins.retainInstalled(ctx, setOf("poc_dynamic")))

        // Verify ADD_MODULE selection works via ModuleCatalog.chooseInstall even when absent from baseline catalog.
        ExperimentalMode.toggle(ctx)
        val coreCaps = JSONObject().apply {
            for ((k, v) in CoreContract.CURRENT.capabilities()) {
                put(k, JSONObject().put("version", v.version()).put("minSdk", v.minSdk())
                    .put("hardware", v.hardware()).put("access", v.access()))
            }
        }
        val baseCatalogJson = JSONObject()
            .put("schemaVersion", 3)
            .put("buildId", validBuild)
            .put("hostVersionCode", BuildConfig.VERSION_CODE)
            .put("hostVersionName", BuildConfig.VERSION_NAME)
            .put("sdkApiVersion", CoreContract.LEGACY_CATALOG_API)
            .put("hostId", ModuleRegistry.HOST)
            .put("hostSigningSha256", signer)
            .put("core", JSONObject().put("coreVersion", CoreContract.CURRENT.version())
                .put("coreApiVersion", CoreContract.CURRENT.apiVersion())
                .put("capabilities", coreCaps))
            .put("modules", JSONArray())
        val baseline = ModuleCatalog.parseCatalog(baseCatalogJson.toString())

        val indexCatalogJson = JSONObject(baseCatalogJson.toString()).put("modules", JSONArray().put(entryJson))
        val index = ModuleCatalog.UpdateIndex(ModuleCatalog.parseCatalog(indexCatalogJson.toString()), "d".repeat(64))
        val offer = ModuleCatalog.chooseInstall(ctx, baseline, index, signer, spec)
        assertNotNull(offer.index())
        assertEquals("0.1.0-dev.1", offer.entry().version)
        assertFalse(ModuleRegistry.isVisibleInCatalog(spec, ModuleReleaseState.DEV, false, false))
        assertTrue(ModuleRegistry.isVisibleInCatalog(spec, ModuleReleaseState.DEV, true, false))
    }

    @Test
    fun boundedCleanupRetriesTransientResourceBusyThenCompletesAndStopsOnManualRecovery() {
        val ctx = appContext()
        var transientAttempts = 0
        ModulePackageChange.runBoundedCleanup(ctx, "poc_dynamic", retryDelayMs = 0L) {
            transientAttempts++
            if (transientAttempts < 3) {
                throw IllegalStateException("Unreleased resources: display.external.pacing")
            }
        }
        assertEquals(3, transientAttempts)

        var fatalAttempts = 0
        var caughtFatal: IllegalStateException? = null
        CoreServices.recovery().register(object : RecoveryRegistry.Provider {
            override fun moduleId() = "poc_dynamic"
            override fun inspect(context: Any?) = listOf(
                RecoveryRegistry.Item(
                    "poc.manual", "poc_dynamic", "PoC Dynamic",
                    "Pending manual display reconnect", true, false, false, "Reconnect original display"
                )
            )
            override fun recover(context: Any?) = ""
            override fun canRecoverOnPackageChange() = false
        })
        try {
            ModulePackageChange.runBoundedCleanup(ctx, "poc_dynamic", retryDelayMs = 0L) {
                fatalAttempts++
                throw IllegalStateException("Pending recovery")
            }
        } catch (err: IllegalStateException) {
            caughtFatal = err
        } finally {
            CoreServices.recovery().unregister("poc_dynamic")
        }
        assertNotNull(caughtFatal)
        assertEquals(1, fatalAttempts)

        val pkg = Shadows.shadowOf(ctx.packageManager).getInternalMutablePackageInfo(ctx.packageName)
        pkg.splitNames = arrayOf("displaycontrol")
        ModulePackageChange.begin(ModulePackageChange.Action.SPLIT_UPDATE, "displaycontrol", "Display Control")
        var caughtUpdate: ModulePackageChange.UpdateCleanupFailure? = null
        try {
            ModulePackageChange.prepareUpdate(ctx, "displaycontrol")
        } catch (err: ModulePackageChange.UpdateCleanupFailure) {
            caughtUpdate = err
        }
        assertNotNull(caughtUpdate)
        assertEquals("displaycontrol", caughtUpdate!!.moduleId)
        assertEquals(R.string.package_remove_services, caughtUpdate.reason)
    }

    private fun fakeSignerSha256(ctx: Context): String {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val sig = info.signingInfo?.apkContentsSigners?.firstOrNull()
        return if (sig != null) {
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        } else {
            "b".repeat(64)
        }
    }
}
