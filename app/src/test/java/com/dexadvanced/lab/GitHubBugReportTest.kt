package com.dexadvanced.lab

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GitHubBugReportTest {

    @Test
    fun discoversHostDynamicInitFailedAndOtaFailedModulesWithoutHardcoding() {
        val descriptors = listOf(
            BugReportModuleDescriptor("dexwallpaper", "DeX Live Wallpaper", expectsFeatureEntry = true),
            BugReportModuleDescriptor("future_audio", "Future Audio", expectsFeatureEntry = true),
        )
        val installed = setOf("dexwallpaper", "broken_future_split")
        val revisions = mapOf(
            "dexwallpaper" to CatalogPolicy.ModuleRevision("0.2.4-dev.1", ModuleReleaseState.DEV),
            "broken_future_split" to CatalogPolicy.ModuleRevision("0.1.0", ModuleReleaseState.STABLE),
        )
        val loaded = setOf("dexwallpaper")
        val errorModules = listOf("broken_future_split", "ota_failed_mod")
        val otaRecords = listOf(
            BugReportOtaRecord(
                id = "tok-1",
                moduleId = "ota_failed_mod",
                action = "INSTALL",
                outcome = "FAILED",
                title = "OTA Failed Module",
                diagnosticId = "diag-9",
                time = 1735430400000L,
                summary = "SHA-256 mismatch",
            ),
        )

        val targets = GitHubBugReport.discoverTargetsFromInputs(
            hostDisplayName = "Base / Core",
            hostVersion = "0.4.37",
            descriptors = descriptors,
            installedIds = installed,
            installedRevisions = revisions,
            loadedFeatureIds = loaded,
            errorModuleIds = errorModules,
            otaRecords = otaRecords,
        )

        val byId = targets.associateBy { it.id }
        assertEquals("host", targets.first().id)
        assertEquals("0.4.37", byId.getValue("host").installedVersion)

        val dwp = byId.getValue("dexwallpaper")
        assertTrue(dwp.installed)
        assertEquals("0.2.4-dev.1", dwp.installedVersion)
        assertEquals("DEV", dwp.channel)
        assertFalse(dwp.initFailed)

        val broken = byId.getValue("broken_future_split")
        assertTrue(broken.installed)
        assertTrue("Installed module missing from loadedFeatures must be flagged initFailed", broken.initFailed)
        assertEquals("Stable", broken.channel)

        val otaFailed = byId.getValue("ota_failed_mod")
        assertFalse(otaFailed.installed)
        assertEquals("Not installed", otaFailed.channel)
        assertTrue(otaFailed.otaTasks.any { "SHA-256 mismatch" in it })

        // Auto-select target from requestedError matching OTA record or diagnostic ID.
        val errors = listOf(JSONObject().put("id", "diag-9").put("moduleId", "ota_failed_mod"))
        assertEquals(
            "ota_failed_mod",
            GitHubBugReport.resolveInitialTargetId("tok-1", errors, otaRecords, targets),
        )
        assertEquals(
            "ota_failed_mod",
            GitHubBugReport.resolveInitialTargetId("diag-9", errors, otaRecords, targets),
        )
    }

    @Test
    fun buildsReadableRedactedTxtReportAndPredictableFilename() {
        val target = BugReportTarget(
            id = "dexwallpaper",
            displayName = "DeX Live Wallpaper",
            installed = true,
            installedVersion = "0.2.4-dev.1",
            channel = "DEV",
            initFailed = false,
            otaTasks = listOf("2026-12-29T00:00:00Z | SPLIT_UPDATE | SUCCESS"),
        )
        val filename = GitHubBugReport.buildReportFilename(
            target = target,
            hostVersion = "0.4.37",
            exportedAt = Instant.parse("2026-12-29T01:23:45Z"),
        )
        assertEquals("DexAdvanced-dexwallpaper-0.2.4-dev.1-report-20261229-012345.txt", filename)

        val env = JSONObject()
            .put("manufacturer", "samsung")
            .put("model", "SM-S928B")
            .put("androidVersion", "17")
            .put("androidApi", 37)
            .put("oneUiPlatformVersion", 180000)
            .put("hostVersion", "0.4.37")
            .put("versionCode", 121)
            .put("buildId", "a".repeat(40) + "-121-1")
            .put("coreVersion", "1.4.1")
            .put("coreApi", 2)
            .put("shizuku", "READY")
            .put("samsungDexMode", 1)
            .put("displayCount", 2)
            .put("recovery", JSONArray())
        val err = JSONObject()
            .put("id", "err-1")
            .put("moduleId", "dexwallpaper")
            .put("feature", "apply")
            .put("detail", "Authorization: Bearer secret_token_12345 user@example.com /storage/emulated/0/Download/private.mp4")
        val report = JSONObject()
            .put("exportedAt", "2026-12-29T01:23:45Z")
            .put("environmentAtExport", env)
            .put("errors", JSONArray().put(err))
            .put("moduleObservations", JSONObject().put("dexwallpaper", JSONArray().put("watch=active")))

        val txt = GitHubBugReport.buildTextReport(
            target = target,
            report = report,
            allOtaTasks = emptyList(),
            titleHeading = "Bug report",
            environmentHeading = "Environment",
            observationsHeading = "Module diagnostics",
        )

        assertTrue(txt.contains("SM-S928B"))
        assertTrue(txt.contains("One UI Platform: 180000"))
        assertTrue(txt.contains("Base: 0.4.37"))
        assertTrue(txt.contains("Core: 1.4.1 (API 2)"))
        assertTrue(txt.contains("Module ID: dexwallpaper"))
        assertTrue(txt.contains("Installed Version: 0.2.4-dev.1"))
        assertTrue(txt.contains("Channel: DEV"))
        assertTrue(txt.contains("Shizuku: READY"))
        assertTrue(txt.contains("Samsung DeX Mode: 1"))
        assertTrue(txt.contains("watch=active"))
        assertFalse("Sensitive bearer token must be redacted", txt.contains("secret_token_12345"))
        assertFalse("Email address must be redacted", txt.contains("user@example.com"))
    }

    @Test
    fun buildsCompactManualGitHubIssueUrlWithoutTitleOrFullLogOrAuth() {
        val target = BugReportTarget(
            id = "dexwallpaper",
            displayName = "DeX Live Wallpaper",
            installed = true,
            installedVersion = "0.2.4-dev.1",
            channel = "DEV",
            initFailed = false,
        )
        val filename = "DexAdvanced-dexwallpaper-0.2.4-dev.1-report-20261229-012345.txt"
        val urlVi = GitHubBugReport.buildGitHubIssueUrl(
            target = target,
            baseVersion = "0.4.37",
            baseBuildId = "a".repeat(40) + "-121-1",
            coreVersion = "1.4.1",
            coreApi = 2,
            deviceSummary = "samsung SM-S928B, Android 17 (API 37)",
            filename = filename,
            vietnamese = true,
        )
        assertTrue(urlVi.startsWith("https://github.com/bjendaik/DexAdvanced/issues/new?body="))
        assertFalse("User must write the title manually", urlVi.contains("title="))
        assertTrue("URL must stay compact and never embed long logs", urlVi.length < 1800)
        val decodedVi = URLDecoder.decode(urlVi.substringAfter("body="), StandardCharsets.UTF_8.name())
        assertTrue(decodedVi.contains("dexwallpaper"))
        assertTrue(decodedVi.contains("0.2.4-dev.1"))
        assertTrue(decodedVi.contains(filename))
        assertFalse(decodedVi.contains("api.github.com"))

        val urlEn = GitHubBugReport.buildGitHubIssueUrl(
            target = target,
            baseVersion = "0.4.37",
            baseBuildId = "a".repeat(40) + "-121-1",
            coreVersion = "1.4.1",
            coreApi = 2,
            deviceSummary = "samsung SM-S928B, Android 17 (API 37)",
            filename = filename,
            vietnamese = false,
        )
        val decodedEn = URLDecoder.decode(urlEn.substringAfter("body="), StandardCharsets.UTF_8.name())
        assertTrue(decodedEn.contains("Please attach the saved TXT report file: $filename"))
    }
}
