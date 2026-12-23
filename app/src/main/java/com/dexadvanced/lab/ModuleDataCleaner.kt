package com.dexadvanced.lab

import android.content.Context
import android.content.pm.PackageManager
import com.chargingdisplay.test.BypassRecoveryProvider
import com.dexadvanced.shizuku.DexSessionScale
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.DisplayRecoveryProvider
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Pure mapping of module-owned SharedPreferences so uninstalling a module wipes only that
 * module's data without affecting other modules or Base preferences.
 */
internal object ModuleDataPolicy {
    val SHARED_SCREEN_POWER_PREF = "phonemirror_prefs"
    val SHARED_SCREEN_POWER_KEYS = setOf("dex_always_screen_off", "screen_power_paused_for_removal")

    val KNOWN_EXISTING_PREFS = listOf(
        "lab",
        "settings",
        "display_profiles",
        "charging_preferences",
        "usb_bypass_journal",
        "phonemirror_prefs",
        "dev.dexweb.MainActivity",
        "mouse",
        "camera_viewer_prefs",
        "appearance",
        "language",
        "app_updates",
        "lab_display_recovery",
        "lab_dex_session",
        "lab_multimonitor_recovery",
        "lab_package_session",
    )

    fun ownedPrefsToClear(moduleId: String, installedAfterRemoval: Set<String>): List<String> = when (moduleId) {
        "displaycontrol" -> buildList {
            add("settings")
            add("display_profiles")
            if ("phonemirror" !in installedAfterRemoval) add(SHARED_SCREEN_POWER_PREF)
        }
        "bypass" -> listOf("charging_preferences")
        "phonemirror" -> if ("displaycontrol" !in installedAfterRemoval) listOf(SHARED_SCREEN_POWER_PREF) else emptyList()
        "dexweb" -> listOf("dev.dexweb.MainActivity")
        "spen" -> listOf("mouse")
        "camera" -> listOf("camera_viewer_prefs")
        else -> emptyList()
    }

    fun shouldPreserveSharedScreenPowerKeys(moduleId: String, installedAfterRemoval: Set<String>): Boolean =
        moduleId == "phonemirror" && "displaycontrol" in installedAfterRemoval

    fun isFreshInstall(
        hasInstallMarker: Boolean,
        lastUpdateTime: Long,
        firstInstallTime: Long,
        hasAnyExistingPrefs: Boolean,
    ): Boolean = !hasInstallMarker && lastUpdateTime == firstInstallTime && !hasAnyExistingPrefs
}

/**
 * Deletes a module's persisted preferences/metadata when that module is confirmed uninstalled,
 * and cleans stale Shizuku /data/local/tmp/<pkg>-* journals on a genuinely fresh app install.
 */
internal object ModuleDataCleaner {
    private const val INSTALL_STATE_PREFS = "lab_install_state"
    private const val KEY_INSTALL_TIME = "initialized_install_time"
    private const val KEY_PENDING_TMP_CLEANUP = "pending_fresh_tmp_cleanup"

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanupLock = Any()
    @Volatile private var observingFreshCleanup = false

    @JvmStatic
    fun clearForRemovedModule(context: Context, moduleId: String) {
        val app = context.applicationContext ?: context
        val installedAfter = ModuleRegistry.installedIds(app) - moduleId
        val toClear = ModuleDataPolicy.ownedPrefsToClear(moduleId, installedAfter)
        for (prefName in toClear) {
            wipePrefs(app, prefName)
        }

        if (ModuleDataPolicy.shouldPreserveSharedScreenPowerKeys(moduleId, installedAfter)) {
            val prefs = app.getSharedPreferences(ModuleDataPolicy.SHARED_SCREEN_POWER_PREF, Context.MODE_PRIVATE)
            val edit = prefs.edit()
            for (key in prefs.all.keys) {
                if (key !in ModuleDataPolicy.SHARED_SCREEN_POWER_KEYS) {
                    edit.remove(key)
                }
            }
            edit.commit()
        }

        // Clean module-scoped metadata stored in host preference files.
        app.getSharedPreferences("tutorial_progress", Context.MODE_PRIVATE)
            .edit().remove(moduleId).remove("$moduleId.version").commit()
        app.getSharedPreferences("module_update_notices", Context.MODE_PRIVATE)
            .edit().remove(moduleId).commit()
        val notesPrefs = app.getSharedPreferences("release_notes_history", Context.MODE_PRIVATE)
        val noteEdit = notesPrefs.edit()
        val prefix = "$moduleId/"
        var notesChanged = false
        for (key in notesPrefs.all.keys) {
            if (key.startsWith(prefix)) {
                noteEdit.remove(key)
                notesChanged = true
            }
        }
        if (notesChanged) noteEdit.commit()

        val labPrefs = app.getSharedPreferences("lab", Context.MODE_PRIVATE)
        if (labPrefs.getString("pending_open_module", null) == moduleId) {
            labPrefs.edit().remove("pending_open_module").commit()
        }

        // Clean module recovery markers safely when no unrecovered hardware state remains.
        when (moduleId) {
            "displaycontrol" -> {
                if (ShizukuAccess.status() == ShizukuStatus.READY) {
                    runCatching { DisplayRecoveryProvider.discardDisconnected(app) }
                        .onFailure { DiagnosticLog.record(app, "host", "module.clean.display-recovery", it) }
                    runCatching { DexSessionScale.discardDisconnected(app) }
                        .onFailure { DiagnosticLog.record(app, "host", "module.clean.dex-scale", it) }
                }
                if (!DisplayRecoveryProvider.hasLocalPending(app)) {
                    wipePrefs(app, DisplayRecoveryProvider.PREFS)
                }
                if (!DexSessionScale.pending(app)) {
                    wipePrefs(app, "lab_dex_session")
                }
            }
            "bypass" -> {
                val bypassPending = BypassRecoveryProvider.inspect(app).any { it.pending() || it.corrupted() }
                if (!bypassPending) {
                    wipePrefs(app, "usb_bypass_journal")
                }
            }
            "multimonitor" -> {
                val mm = app.getSharedPreferences("lab_multimonitor_recovery", Context.MODE_PRIVATE)
                if (!mm.getBoolean("wireless_pending", false) && !mm.getBoolean("pointer_pending", false)) {
                    wipePrefs(app, "lab_multimonitor_recovery")
                }
            }
        }

        // Always sync pinned module list so the uninstalled module is gone immediately.
        ModulePins.retainInstalled(app, installedAfter)
    }

    /**
     * Detects a brand-new install (e.g. after uninstalling and reinstalling DeX Advanced) and
     * schedules cleanup of any stale /data/local/tmp/<pkg>-* directories left behind by Shizuku.
     * Upgrades from older Base versions are detected and left completely untouched.
     */
    @JvmStatic
    fun initFreshInstallCleanup(context: Context) {
        val app = context.applicationContext ?: context
        val state = app.getSharedPreferences(INSTALL_STATE_PREFS, Context.MODE_PRIVATE)
        if (!state.contains(KEY_INSTALL_TIME)) {
            val info = try {
                app.packageManager.getPackageInfo(app.packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return
            }
            val hasExisting = ModuleDataPolicy.KNOWN_EXISTING_PREFS.any { name ->
                app.getSharedPreferences(name, Context.MODE_PRIVATE).all.isNotEmpty()
            }
            val fresh = ModuleDataPolicy.isFreshInstall(
                hasInstallMarker = false,
                lastUpdateTime = info.lastUpdateTime,
                firstInstallTime = info.firstInstallTime,
                hasAnyExistingPrefs = hasExisting,
            )
            state.edit()
                .putLong(KEY_INSTALL_TIME, info.firstInstallTime)
                .putBoolean(KEY_PENDING_TMP_CLEANUP, fresh)
                .commit()
        }
        if (state.getBoolean(KEY_PENDING_TMP_CLEANUP, false)) {
            observeAndRunFreshTmpCleanup(app)
        }
    }

    private fun observeAndRunFreshTmpCleanup(app: Context) {
        synchronized(cleanupLock) {
            if (observingFreshCleanup) return
            observingFreshCleanup = true
        }
        ShizukuAccess.observe { status ->
            if (status == ShizukuStatus.READY) {
                runFreshTmpCleanupIfPending(app)
            }
        }
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            runFreshTmpCleanupIfPending(app)
        }
    }

    private fun runFreshTmpCleanupIfPending(app: Context) {
        val state = app.getSharedPreferences(INSTALL_STATE_PREFS, Context.MODE_PRIVATE)
        if (!state.getBoolean(KEY_PENDING_TMP_CLEANUP, false)) return
        background.launch {
            synchronized(cleanupLock) {
                if (!state.getBoolean(KEY_PENDING_TMP_CLEANUP, false)) return@launch
                if (ShizukuAccess.status() != ShizukuStatus.READY) return@launch
                val ok = runCatching { DisplayRecoveryProvider.clearStaleOnFreshInstall(app) }
                    .onFailure { DiagnosticLog.record(app, "host", "fresh-install.tmp-cleanup", it) }
                    .getOrDefault(false)
                if (ok) {
                    state.edit().putBoolean(KEY_PENDING_TMP_CLEANUP, false).commit()
                }
            }
        }
    }

    private fun wipePrefs(context: Context, name: String) {
        context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        runCatching { context.deleteSharedPreferences(name) }
    }
}
