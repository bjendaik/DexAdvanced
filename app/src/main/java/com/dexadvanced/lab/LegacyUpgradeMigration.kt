package com.dexadvanced.lab

import android.app.job.JobScheduler
import android.content.Context
import android.content.pm.PackageManager
import java.io.File
import org.json.JSONObject

/**
 * Tracks one-time upgrade state from monolithic DeX Advanced (<= 0.4.28 / versionCode <= 102)
 * so existing user settings and journals are preserved and the 6 Stable splits can be restored
 * in a single PackageInstaller session, even across retries, cancellations, or restarts.
 */
internal object LegacyUpgradeMigration {
    private const val PREFS = "modular_migration"
    private const val KEY_INITIALIZED = "initialized"
    private const val KEY_PENDING = "pending"
    private const val LEGACY_UPDATE_JOB_ID = 0x44554A

    val TARGET_MODULES = listOf("displaycontrol", "bypass", "phonemirror", "multimonitor", "dexweb", "spen")

    private val LEGACY_PREFS = listOf(
        "appearance",
        "settings",
        "display_profiles",
        "charging_preferences",
        "usb_bypass_journal",
        "phonemirror_prefs",
        "dev.dexweb.MainActivity",
        "mouse",
        "language",
        "app_updates",
    )

    @Synchronized
    fun initialize(context: Context) {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_INITIALIZED, false)) return

        val packageInfo = try {
            app.packageManager.getPackageInfo(app.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return
        }
        val installed = ModuleRegistry.installedIds(app)
        val isAppUpdate = packageInfo.lastUpdateTime > packageInfo.firstInstallTime
        val legacyUpgrade = shouldPromptBatchRestore(
            isAppUpdate = isAppUpdate,
            installedSplits = installed,
            hasLegacyPrefs = hasLegacyData(app),
        )
        if (legacyUpgrade) {
            cleanupLegacyUpdater(app)
        }
        prefs.edit()
            .putBoolean(KEY_INITIALIZED, true)
            .putBoolean(KEY_PENDING, legacyUpgrade)
            .commit()
    }

    internal fun shouldPromptBatchRestore(
        isAppUpdate: Boolean,
        installedSplits: Set<String>,
        hasLegacyPrefs: Boolean,
    ): Boolean = installedSplits.isEmpty() && (isAppUpdate || hasLegacyPrefs)

    private fun hasLegacyData(context: Context): Boolean =
        LEGACY_PREFS.any { name -> context.getSharedPreferences(name, Context.MODE_PRIVATE).all.isNotEmpty() }

    private fun cleanupLegacyUpdater(context: Context) {
        runCatching {
            context.getSystemService(JobScheduler::class.java)?.cancel(LEGACY_UPDATE_JOB_ID)
        }
        runCatching {
            File(context.cacheDir, "updates").deleteRecursively()
        }
        runCatching {
            context.getSharedPreferences("app_updates", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    fun missingModules(installedIds: Set<String>): List<String> =
        TARGET_MODULES.filter { it !in installedIds }

    fun isPending(context: Context, installedIds: Set<String>): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_PENDING, false)) return false
        if (missingModules(installedIds).isEmpty()) {
            prefs.edit().putBoolean(KEY_PENDING, false).commit()
            return false
        }
        return true
    }

    fun dismiss(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PENDING, false)
            .commit()
    }

    fun backupPayloadFor(backup: JSONObject, moduleId: String): JSONObject? = when {
        backup.has(moduleId) -> backup.getJSONObject(moduleId)
        moduleId == "displaycontrol" && backup.has("display") -> backup.getJSONObject("display")
        else -> null
    }
}
