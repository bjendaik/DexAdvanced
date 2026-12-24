package com.dexadvanced.lab

import android.content.Context
import com.dexadvanced.sdk.CoreContract
import java.io.File
import java.nio.charset.StandardCharsets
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
class ModuleOtaContractRegressionTest {
    private val buildId = "a".repeat(40) + "-117-1"
    private val baseHash = "d".repeat(64)
    private val apkHash = "e".repeat(64)

    @After
    fun tearDown() {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("lab", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun allBuiltInModuleSpecsMatchModuleJsonContracts() {
        for (spec in ModuleRegistry.REAL_SPECS) {
            val manifest = loadModuleJson(spec.id)
            assertEquals("${spec.id}: id mismatch", spec.id, manifest.optString("id", manifest.optString("moduleId")))
            assertTrue("${spec.id}: missing explicit capabilities array", manifest.has("capabilities"))
            val resources = manifest.optJSONArray("resources") ?: manifest.getJSONArray("resourceRequests")
            assertEquals("${spec.id}: resources mismatch", ModuleCatalog.readStringSet(resources), spec.resources)
            assertEquals(
                "${spec.id}: permissions mismatch",
                ModuleCatalog.readStringSet(manifest.getJSONArray("permissions")),
                spec.permissions,
            )
            assertEquals(
                "${spec.id}: capabilities mismatch",
                ModuleCatalog.readStringSet(manifest.getJSONArray("capabilities")),
                spec.capabilities,
            )
            val entryClass = manifest.optString("entryClass", "").ifBlank { null }
            assertEquals("${spec.id}: entryClass mismatch", entryClass, spec.entryClass)
        }
    }

    @Test
    fun multimonitorDevUpdateVisibleOnlyWhenExperimentalModeEnabled() {
        val context = RuntimeEnvironment.getApplication()
        val signer = signerSha256(context)
        val manifest = loadModuleJson("multimonitor")
        val spec = ModuleRegistry.find("multimonitor")!!

        val entryJson = moduleEntryJson("multimonitor", manifest, "1.1.0-dev.1", "dev")
        val index = buildUpdateIndex(signer, JSONArray().put(entryJson))
        val installed = CatalogPolicy.ModuleRevision("1.0.0", ModuleReleaseState.STABLE)

        // Experimental Mode OFF: DEV update must remain hidden.
        setExperimental(context, false)
        assertFalse(ExperimentalMode.enabled(context))
        assertNull(ModuleCatalog.independentEntry(context, index, spec, installed))
        assertTrue(LabUpdateManager.moduleUpdates(context, index, mapOf("multimonitor" to installed)).isEmpty())

        // Experimental Mode ON: DEV update must be offered cleanly.
        setExperimental(context, true)
        assertTrue(ExperimentalMode.enabled(context))
        val offered = ModuleCatalog.independentEntry(context, index, spec, installed)
        assertNotNull(offered)
        assertEquals("1.1.0-dev.1", offered.version)
        assertEquals(ModuleReleaseState.DEV, offered.releaseState)
        assertEquals(
            mapOf("multimonitor" to "1.1.0-dev.1"),
            LabUpdateManager.moduleUpdates(context, index, mapOf("multimonitor" to installed)),
        )
    }

    @Test
    fun independentEntryStillRejectsMismatchedPermissionsOrCapabilities() {
        val context = RuntimeEnvironment.getApplication()
        val signer = signerSha256(context)
        setExperimental(context, true)
        val spec = ModuleRegistry.find("multimonitor")!!
        val installed = CatalogPolicy.ModuleRevision("1.0.0", ModuleReleaseState.STABLE)

        val wrongPermissions = moduleEntryJson("multimonitor", loadModuleJson("multimonitor"), "1.1.0-dev.1", "dev")
            .put("permissions", JSONArray(setOf("Shizuku (UID 2000)", "ACCESS_WIFI_STATE")))
        assertNull(
            ModuleCatalog.independentEntry(
                context,
                buildUpdateIndex(signer, JSONArray().put(wrongPermissions)),
                spec,
                installed,
            ),
        )

        val wrongCapabilities = moduleEntryJson("multimonitor", loadModuleJson("multimonitor"), "1.1.0-dev.1", "dev")
            .put("capabilities", JSONArray(setOf("multimonitor.miracast")))
        assertNull(
            ModuleCatalog.independentEntry(
                context,
                buildUpdateIndex(signer, JSONArray().put(wrongCapabilities)),
                spec,
                installed,
            ),
        )
    }

    @Test
    fun syncedPhoneMirrorDexWebAndSpenAcceptCompatibleModuleOtaUpdates() {
        val context = RuntimeEnvironment.getApplication()
        val signer = signerSha256(context)
        setExperimental(context, false)
        val candidates = mapOf(
            "phonemirror" to ("1.0.0" to "1.0.1"),
            "dexweb" to ("1.0.2" to "1.0.3"),
            "spen" to ("1.0.0" to "1.0.1"),
        )
        for ((id, versions) in candidates) {
            val (oldVersion, newVersion) = versions
            val spec = ModuleRegistry.find(id)!!
            val entry = moduleEntryJson(id, loadModuleJson(id), newVersion, "stable")
            val index = buildUpdateIndex(signer, JSONArray().put(entry))
            val installed = CatalogPolicy.ModuleRevision(oldVersion, ModuleReleaseState.STABLE)
            val offered = ModuleCatalog.independentEntry(context, index, spec, installed)
            assertNotNull("$id should accept matching OTA update", offered)
            assertEquals(newVersion, offered.version)
        }
    }

    @Test
    fun dexWallpaperDeclaresItsOwnLiveIconDistinctFromDisplay() {
        val context = RuntimeEnvironment.getApplication()
        val manifest = loadModuleJson("dexwallpaper")
        assertEquals("ic_dex_live_wallpaper", manifest.getString("iconName"))
        val spec = ModuleRegistry.fromSplitContract(manifest)
        val icon = spec.iconRes(context)
        assertEquals(R.drawable.ic_dex_live_wallpaper, icon)
        assertTrue(icon != R.drawable.ic_display)
    }

    private fun loadModuleJson(id: String): JSONObject {
        val direct = File("$id/module.json")
        val file = if (direct.isFile) direct else File("../$id/module.json")
        assertTrue("Cannot locate module.json for $id", file.isFile)
        return JSONObject(file.readText(StandardCharsets.UTF_8))
    }

    private fun moduleEntryJson(
        id: String,
        manifest: JSONObject,
        version: String,
        releaseState: String,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("title", manifest.getString("title"))
        .put("description", manifest.getString("description"))
        .put("filename", "DexAdvanced-$id.apk")
        .put("version", version)
        .put("releaseState", releaseState)
        .put("minSdk", manifest.getInt("minSdk"))
        .put("minCoreApiVersion", manifest.getInt("minCoreApiVersion"))
        .put("requiredCapabilities", manifest.getJSONObject("requiredCapabilities"))
        .put("resources", manifest.getJSONArray("resources"))
        .put("permissions", manifest.getJSONArray("permissions"))
        .put("capabilities", manifest.getJSONArray("capabilities"))
        .put("entryClass", manifest.getString("entryClass"))
        .put("size", 250_000L)
        .put("sha256", apkHash)

    private fun buildUpdateIndex(signer: String, modules: JSONArray): ModuleCatalog.UpdateIndex {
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
        val json = JSONObject()
            .put("schemaVersion", 3)
            .put("hostId", ModuleRegistry.HOST)
            .put("sdkApiVersion", CoreContract.LEGACY_CATALOG_API)
            .put("buildId", buildId)
            .put("hostVersionCode", BuildConfig.VERSION_CODE)
            .put("hostVersionName", BuildConfig.VERSION_NAME)
            .put("hostSigningSha256", signer)
            .put("signingMode", "persistent")
            .put(
                "core",
                JSONObject()
                    .put("coreVersion", CoreContract.CURRENT.version())
                    .put("coreApiVersion", CoreContract.CURRENT.apiVersion())
                    .put("capabilities", coreCaps),
            )
            .put("modules", modules)
        return ModuleCatalog.UpdateIndex(ModuleCatalog.parseCatalog(json.toString()), baseHash)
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
