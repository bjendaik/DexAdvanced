package com.dexadvanced.lab

import android.app.Application
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReleaseNotesTest {
    @Test fun oldOrMismatchedMetadataDoesNotInventNotes() {
        assertNull(ReleaseNotes.parse(null, "1.0.0"))
        assertNull(ReleaseNotes.parse(notes("1.0.0"), "1.0.1"))
        assertNull(ReleaseNotes.parse(notes("1.0.0").put("releaseDate", "2026-02-31"), "1.0.0"))
    }

    @Test fun exactLocaleThenLanguageThenEnglish() {
        val release = checkNotNull(ReleaseNotes.parse(notes("1.0.0"), "1.0.0"))
        assertEquals(listOf("Bản Việt"), release.localized(Locale.forLanguageTag("vi-VN")).features)
        assertEquals(listOf("English notes"), release.localized(Locale.JAPAN).features)
        assertEquals(listOf("Regional translation"), release.localized(Locale.UK).features)
    }

    @Test fun savedHistoryStaysScopedAndPreviewOffersNeverBecomeTheCurrentRelease() {
        val app = RuntimeEnvironment.getApplication()
        val first = ReleaseNotesStore(app)
        val stable = checkNotNull(ReleaseNotes.parse(notes("1.0.0"), "1.0.0"))
        val dev = checkNotNull(ReleaseNotes.parse(notes("1.1.0-dev.1"), "1.1.0-dev.1"))
        first.save("camera", "108-stable", ModuleReleaseState.STABLE, stable)
        first.save("camera", "108-preview", ModuleReleaseState.DEV, dev)
        first.save(ReleaseNotesStore.BASE, "108", ModuleReleaseState.STABLE, stable)

        // Reopening after a failed or cancelled update still uses the installed revision.
        val reopened = ReleaseNotesStore(app)
        assertEquals("1.0.0", reopened.find("camera", "1.0.0", "108-stable")?.version)
        assertNull(reopened.find("camera", "1.1.0-dev.1", "108-stable"))
        assertEquals(listOf("1.0.0"), reopened.history("camera", experimental = false).map { it.version })
        assertEquals(setOf("1.0.0", "1.1.0-dev.1"), reopened.history("camera", true).map { it.version }.toSet())
        assertEquals(listOf("1.0.0"), reopened.history(ReleaseNotesStore.BASE, true).map { it.version })
        assertEquals(emptyList<ReleaseNotes>(), reopened.history("dexweb", true))
    }

    @Test fun currentModuleNotesFollowTheActualSplitAfterInstallAndReopen() {
        val app = RuntimeEnvironment.getApplication()
        val pkg = shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName)
        val info = checkNotNull(pkg.applicationInfo)
        val installed = split(app.cacheDir, "1.0.0")
        val staged = split(app.cacheDir, "1.1.0-dev.1")
        pkg.splitNames = arrayOf("camera")
        info.splitSourceDirs = arrayOf(installed.absolutePath)

        val initial = ReleaseNotesStore(app)
        initial.save("camera", ModuleCatalog.hash(staged), ModuleReleaseState.DEV,
            ReleaseNotes.parse(notes("1.1.0-dev.1"), "1.1.0-dev.1"))
        // A cancelled install did not replace the APK, even though its notes were cached.
        assertEquals("1.0.0", initial.installedModule("camera")?.version)
        info.splitSourceDirs = arrayOf(staged.absolutePath)
        // Only a successful replacement makes the new embedded notes current.
        val reopened = ReleaseNotesStore(app)
        assertEquals("1.1.0-dev.1", reopened.installedModule("camera")?.version)
        assertEquals(setOf("1.0.0", "1.1.0-dev.1"), reopened.history("camera", true).map { it.version }.toSet())
    }

    @Test fun catalogParsesBaseAndModuleNotesIndependentlyAndAcceptsOldMetadata() {
        val module = JSONObject(
            """{"id":"camera","filename":"DexAdvanced-camera.apk","version":"1.0.0","minSdk":31,
                "size":1,"sha256":"${"c".repeat(64)}","releaseState":"stable"}""",
        )
        val catalog = JSONObject(
            """{"schemaVersion":2,"sdkApiVersion":1,"hostId":"com.dexadvanced.app",
                "buildId":"${"a".repeat(40)}-42-1","hostVersionCode":109,"hostVersionName":"0.4.34",
                "hostSigningSha256":"${"b".repeat(64)}"}""",
        ).put("modules", JSONArray().put(module))
        val old = ModuleCatalog.parseCatalog(catalog.toString())
        assertNull(old.releaseNotes)
        assertNull(old.modules.getValue("camera").releaseNotes)

        catalog.put("releaseNotes", notes("0.4.34"))
        module.put("releaseNotes", notes("1.0.0"))
        val updated = ModuleCatalog.parseCatalog(catalog.toString())
        assertEquals("0.4.34", updated.releaseNotes?.version)
        assertEquals("1.0.0", updated.modules.getValue("camera").releaseNotes?.version)
    }

    @Test fun baseHistoryKeepsThePreviousBuildAfterTheCurrentBuildChanges() {
        val app = RuntimeEnvironment.getApplication()
        val store = ReleaseNotesStore(app)
        val previous = ReleaseNotes.parse(notes("0.4.33"), "0.4.33")
        store.save(ReleaseNotesStore.BASE, "108-build", ModuleReleaseState.STABLE, previous)
        assertEquals(BuildConfig.VERSION_NAME, store.installedBase()?.version)

        val afterRestart = ReleaseNotesStore(app)
        assertEquals("0.4.33", afterRestart.find(ReleaseNotesStore.BASE, "0.4.33", "108-build")?.version)
        assertEquals(setOf("0.4.33", BuildConfig.VERSION_NAME),
            afterRestart.history(ReleaseNotesStore.BASE, false).map { it.version }.toSet())
    }

    private fun split(folder: File, version: String): File {
        val file = File(folder, "$version.apk")
        val state = if ("-dev" in version) "dev" else "stable"
        val contract = JSONObject().put("id", "camera").put("version", version)
            .put("releaseState", state).put("releaseNotes", notes(version))
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("assets/dexadvanced/modules/camera.json"))
            it.write(contract.toString().toByteArray())
            it.closeEntry()
        }
        return file
    }

    private fun notes(version: String) = JSONObject(
        """{
            "version":"$version", "releaseDate":"2026-12-17",
            "translations":{
              "en":{"features":["English notes"]},
              "en-GB":{"features":["Regional translation"]},
              "vi":{"features":["Bản Việt"]}
            }
        }""",
    )
}
