package com.dexadvanced.acceptancebridge

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcceptanceBridgeLogicTest {
    private val buildId = "68e6c95d14b6dc44ceb02bc9de18a2cc413ff26c-52433832630-1"
    private val signer = "a4be9f70d0deb65f9c732b2811a3e56a21d9eab29085e72c3fa3c146f04ad461"
    private val baseSha = "1".repeat(64)

    @Test
    fun excludesBridgeAndConfigSplitsWhilePreservingAllInstalledFeatureSplits() {
        val raw = arrayOf(
            "acceptancebridge",
            "dexwallpaper",
            "cursorfx",
            "displaycontrol",
            "config.arm64_v8a",
            "displaycontrol.config.vi",
            "",
        )
        assertEquals(
            listOf("cursorfx", "dexwallpaper", "displaycontrol"),
            AcceptanceBridgeLogic.filterPreservedFeatureSplits(raw),
        )
    }

    @Test
    fun evaluatesValidBase0437AcceptanceWithPreservedModulesIncludingCursorFx() {
        val (pointer, catalog) = samplePointerAndCatalog()
        val eval = AcceptanceBridgeLogic.evaluateAcceptanceCandidate(
            pointerJson = pointer,
            catalogJson = catalog,
            currentVersionCode = 120,
            currentCoreApi = 2,
            installedSignerSha256 = signer,
            deviceSdk = 37,
            installedFeatureSplits = listOf("cursorfx", "dexwallpaper", "displaycontrol"),
            installedSplitVersions = mapOf(
                "cursorfx" to "0.1.2",
                "dexwallpaper" to "0.2.3",
                "displaycontrol" to "1.2.0",
            ),
        )
        assertTrue(eval.available)
        assertNull(eval.blockReasonEn)
        assertEquals("0.4.37", eval.targetVersionName)
        assertEquals(121, eval.targetVersionCode)
        assertEquals(listOf("cursorfx", "dexwallpaper", "displaycontrol"), eval.matchedSplits.map { it.id })
        assertEquals(5_000_000L + 3 * 500_000L, eval.totalDownloadBytes)
        assertNotNull(eval.releaseNotes)
        assertEquals(listOf("Dual-channel OTA"), eval.releaseNotes!!.featuresEn)
        assertEquals(listOf("OTA hai kênh"), eval.releaseNotes!!.featuresVi)
    }

    @Test
    fun blocksUpgradeOnSignerMismatchMissingSplitOrModuleDowngrade() {
        val (pointer, catalog) = samplePointerAndCatalog()

        val wrongSigner = AcceptanceBridgeLogic.evaluateAcceptanceCandidate(
            pointerJson = pointer,
            catalogJson = catalog,
            currentVersionCode = 120,
            currentCoreApi = 2,
            installedSignerSha256 = "f".repeat(64),
            deviceSdk = 37,
            installedFeatureSplits = listOf("dexwallpaper"),
            installedSplitVersions = mapOf("dexwallpaper" to "0.2.3"),
        )
        assertFalse(wrongSigner.available)
        assertNotNull(wrongSigner.blockReasonEn)

        val missingSplit = AcceptanceBridgeLogic.evaluateAcceptanceCandidate(
            pointerJson = pointer,
            catalogJson = catalog,
            currentVersionCode = 120,
            currentCoreApi = 2,
            installedSignerSha256 = signer,
            deviceSdk = 37,
            installedFeatureSplits = listOf("dexwallpaper", "unknown_split"),
            installedSplitVersions = mapOf("dexwallpaper" to "0.2.3", "unknown_split" to "1.0.0"),
        )
        assertFalse(missingSplit.available)
        assertEquals(listOf("unknown_split"), missingSplit.missingSplits)

        val downgrade = AcceptanceBridgeLogic.evaluateAcceptanceCandidate(
            pointerJson = pointer,
            catalogJson = catalog,
            currentVersionCode = 120,
            currentCoreApi = 2,
            installedSignerSha256 = signer,
            deviceSdk = 37,
            installedFeatureSplits = listOf("dexwallpaper"),
            installedSplitVersions = mapOf("dexwallpaper" to "0.2.4-dev.1"),
        )
        assertFalse(downgrade.available)
        assertTrue(downgrade.downgradedSplits.any { it.contains("dexwallpaper") })
    }

    @Test
    fun semverComparisonMatchesModuleVersionOrdering() {
        assertTrue(AcceptanceBridgeLogic.compareVersions("0.2.4-dev.1", "0.2.3")!! > 0)
        assertTrue(AcceptanceBridgeLogic.compareVersions("0.2.4", "0.2.4-dev.1")!! > 0)
        assertEquals(0, AcceptanceBridgeLogic.compareVersions("1.2.0", "1.2.0"))
        assertTrue(AcceptanceBridgeLogic.compareVersions("0.2.3", "0.2.4-dev.1")!! < 0)
        assertNull(AcceptanceBridgeLogic.compareVersions("bad", "1.0.0"))
    }

    private fun samplePointerAndCatalog(): Pair<JSONObject, JSONObject> {
        val base = JSONObject()
            .put("filename", "DexAdvanced-base.apk")
            .put("size", 5_000_000L)
            .put("sha256", baseSha)
        val notes = JSONObject()
            .put("version", "0.4.37")
            .put("releaseDate", "2026-12-29")
            .put(
                "translations",
                JSONObject()
                    .put("en", JSONObject().put("features", JSONArray().put("Dual-channel OTA")))
                    .put("vi", JSONObject().put("features", JSONArray().put("OTA hai kênh"))),
            )
        val pointer = JSONObject()
            .put("buildId", buildId)
            .put("hostVersionName", "0.4.37")
            .put("hostVersionCode", 121)
            .put("hostSigningSha256", signer)
            .put("signingMode", "persistent")
            .put("base", base)
            .put("releaseNotes", notes)
        val coreCaps = JSONObject()
            .put("shizuku", JSONObject().put("version", 1))
            .put("recovery", JSONObject().put("version", 2))
        val modules = JSONArray()
            .put(moduleEntry("cursorfx", "Cursor Effects", "0.1.2"))
            .put(moduleEntry("dexwallpaper", "DeX Live Wallpaper", "0.2.3"))
            .put(moduleEntry("displaycontrol", "Display Control", "1.2.0"))
        val catalog = JSONObject()
            .put("schemaVersion", 3)
            .put("hostId", "com.dexadvanced.app")
            .put("buildId", buildId)
            .put("hostVersionName", "0.4.37")
            .put("hostVersionCode", 121)
            .put("hostSigningSha256", signer)
            .put("signingMode", "persistent")
            .put("base", base)
            .put("core", JSONObject().put("coreVersion", "1.4.1").put("coreApiVersion", 2).put("capabilities", coreCaps))
            .put("modules", modules)
            .put("releaseNotes", notes)
        return pointer to catalog
    }

    private fun moduleEntry(id: String, title: String, version: String): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("filename", "DexAdvanced-$id.apk")
        .put("version", version)
        .put("releaseState", "stable")
        .put("minSdk", 31)
        .put("minCoreApiVersion", 2)
        .put("requiredCapabilities", JSONObject().put("recovery", 2))
        .put("size", 500_000L)
        .put("sha256", "2".repeat(64))
}
