package com.dexadvanced.lab.dexwallpaper

import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.dexwallpaper.DexWallpaperAppProbe
import com.dexadvanced.dexwallpaper.DexWallpaperController
import com.dexadvanced.dexwallpaper.DexWallpaperGuardClient
import com.dexadvanced.dexwallpaper.DexWallpaperPanel
import com.dexadvanced.dexwallpaper.DexWallpaperProbeClient
import com.dexadvanced.dexwallpaper.R
import com.dexadvanced.dexwallpaper.StayAwakeDemoPolicy
import com.dexadvanced.dexwallpaper.StayAwakeJournalStore
import com.dexadvanced.dexwallpaper.WallpaperApplyResult
import com.dexadvanced.dexwallpaper.WallpaperLogic
import com.dexadvanced.dexwallpaper.WallpaperPrefs
import com.dexadvanced.dexwallpaper.WallpaperSettings
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject

class DexWallpaperFeatureEntry : ModularFeature, RecoveryRegistry.Provider {
    override val id: String = MODULE_ID

    override fun moduleId(): String = MODULE_ID

    private var settings by mutableStateOf(WallpaperSettings())
    private var dexDisplayId by mutableIntStateOf(-1)
    private var autoApplyScope: CoroutineScope? = null

    private fun scope(): CoroutineScope {
        val current = autoApplyScope
        if (current != null) return current
        return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { autoApplyScope = it }
    }

    private fun triggerAutoApplyIfNeeded(context: Context, displayId: Int, forceVerify: Boolean = false) {
        val app = context.applicationContext ?: context
        if (displayId <= 0) {
            DexWallpaperController.resetSessionCache()
            DexWallpaperProbeClient.release()
            scope().launch {
                DexWallpaperController.stopLegacyWatchdogOnce(app)
                DexWallpaperController.reconcileRecoveryIfNeeded(app, displayId, WallpaperPrefs.load(app).enabled)
            }
            return
        }
        scope().launch {
            DexWallpaperController.stopLegacyWatchdogOnce(app)
            val currentSettings = WallpaperPrefs.load(app)
            DexWallpaperController.reconcileRecoveryIfNeeded(app, displayId, currentSettings.enabled)
            val result = DexWallpaperController.ensureAppliedIfNeeded(app, displayId, forceVerify = forceVerify)
            if (result is WallpaperApplyResult.Applied) {
                val refreshed = WallpaperPrefs.load(app)
                withContext(Dispatchers.Main) { settings = refreshed }
            }
        }
    }

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        CoreServices.recovery().register(this)
        val ctx = host.activity
        settings = WallpaperPrefs.load(ctx)
        dexDisplayId = DexWallpaperAppProbe.activeDexDisplay(ctx)?.displayId ?: -1
        triggerAutoApplyIfNeeded(ctx, dexDisplayId, forceVerify = false)
    }

    override fun onHostResume(host: HostContext) {
        val ctx = host.activity
        settings = WallpaperPrefs.load(ctx)
        val newDexId = DexWallpaperAppProbe.activeDexDisplay(ctx)?.displayId ?: -1
        dexDisplayId = newDexId
        triggerAutoApplyIfNeeded(ctx, newDexId, forceVerify = true)
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        val app = context.applicationContext ?: context
        if (status != ShizukuStatus.READY) {
            val currentSettings = WallpaperPrefs.load(app)
            val currentDex = DexWallpaperAppProbe.activeDexDisplay(app)?.displayId ?: -1
            if (!currentSettings.enabled || currentDex <= 0) {
                DexWallpaperController.markPendingRestoreIfOwned(app, "shizuku_lost")
            }
            DexWallpaperProbeClient.release()
            return
        }
        val currentDex = DexWallpaperAppProbe.activeDexDisplay(app)?.displayId ?: -1
        dexDisplayId = currentDex
        triggerAutoApplyIfNeeded(app, currentDex, forceVerify = false)
    }

    override fun onDisplaysChanged(context: Context) {
        val previous = dexDisplayId
        val current = DexWallpaperAppProbe.activeDexDisplay(context)?.displayId ?: -1
        dexDisplayId = current
        if (current <= 0 && previous > 0) {
            DexWallpaperController.resetSessionCache()
            DexWallpaperProbeClient.release()
            val app = context.applicationContext ?: context
            scope().launch { DexWallpaperController.onDexDisconnected(app) }
        } else if (current > 0 && current != previous) {
            triggerAutoApplyIfNeeded(context, current)
        }
    }

    override fun onHostDestroy() {
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperProbeClient.release()
    }

    override suspend fun prepareForPackageChange(context: Context) {
        // Stop any old watchdog daemon and restore owned stay_awake_demo_enabled before APK swap.
        // Preserve active DeX wallpaper, staged video, and user preferences across module updates.
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            runCatching { DexWallpaperGuardClient.stop(context) }
            runCatching { DexWallpaperController.restoreStayAwakeIfOwned(context, reason = "package_change") }
        } else {
            DexWallpaperController.markPendingRestoreIfOwned(context, "package_change_no_shizuku")
        }
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperController.resetSessionCache()
        DexWallpaperController.resetLegacyWatchdogCheck()
        DexWallpaperProbeClient.release()
        CoreServices.resources().release(MODULE_ID)
    }

    override fun onPackageChangeFinished(host: HostContext) {
        val ctx = host.activity
        settings = WallpaperPrefs.load(ctx)
        dexDisplayId = DexWallpaperAppProbe.activeDexDisplay(ctx)?.displayId ?: -1
        DexWallpaperController.resetLegacyWatchdogCheck()
        triggerAutoApplyIfNeeded(ctx, dexDisplayId, forceVerify = false)
    }

    override suspend fun prepareForRemoval(context: Context) {
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperController.cleanupForRemoval(context)
        DexWallpaperProbeClient.release()
        settings = WallpaperSettings()
        CoreServices.resources().release(MODULE_ID)
    }

    override fun canRecoverOnPackageChange(): Boolean = true

    override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
        val ctx = context as? Context ?: return emptyList()
        val journal = StayAwakeJournalStore.load(ctx)
        if (!journal.isPendingRestore) return emptyList()
        val orig = StayAwakeDemoPolicy.normalizeSettingValue(journal.originalValue)
        return listOf(
            RecoveryRegistry.Item(
                "dexwallpaper.stay_awake_demo",
                MODULE_ID,
                "DeX Live Wallpaper (${StayAwakeDemoPolicy.SETTING_KEY})",
                "original=$orig, lastKnown=${journal.lastKnownValue.ifBlank { "unknown" }}, status=${journal.recoveryStatus}, lastWrite=${journal.lastWriteResult}",
                true,
                ShizukuAccess.status() == ShizukuStatus.READY,
                false,
                StayAwakeDemoPolicy.manualRestoreHint(orig),
            ),
        )
    }

    override fun recover(context: Any?): String {
        val ctx = context as? Context ?: error("Context unavailable for DeX Live Wallpaper recovery")
        val res = runBlocking { DexWallpaperController.restoreStayAwakeIfOwned(ctx, reason = "recovery_registry") }
        if (res.startsWith("ERROR:")) {
            error(res)
        }
        return res
    }

    override fun exportBackup(context: Context): JSONObject = WallpaperPrefs.exportJson(context)

    override fun prepareRestore(context: Context, data: JSONObject): Runnable = Runnable {
        WallpaperPrefs.applyRestoreJson(context, data)
        settings = WallpaperPrefs.load(context)
    }

    override fun collectDiagnostics(context: Context): List<String> {
        val s = WallpaperPrefs.load(context)
        val j = StayAwakeJournalStore.load(context)
        val dex = DexWallpaperAppProbe.activeDexDisplay(context)?.displayId ?: -1
        val lastErr = DexWallpaperController.lastErrorDetail.orEmpty()
        val origVal = if (j.originalValue.isBlank()) "none" else j.originalValue
        val currVal = if (j.lastKnownValue.isBlank()) "unknown" else j.lastKnownValue
        return buildList {
            // BugReport retains at most 12 observation lines per module.
            add("dexwallpaper.mode=native-video-which9")
            add("dexwallpaper.watchdog=${if (WallpaperLogic.WATCHDOG_ENABLED) "enabled" else "disabled"}")
            add("dexwallpaper.stayAwake.original=$origVal")
            add("dexwallpaper.stayAwake.current=$currVal")
            add("dexwallpaper.stayAwake.backup=hasBackup=${j.hasBackup},owned=${j.owned},status=${j.recoveryStatus}")
            add("dexwallpaper.stayAwake.writeResult=${j.lastWriteResult}")
            add("dexwallpaper.mediaMode=${s.mediaMode.key}")
            add("dexwallpaper.enabled=${s.enabled}")
            add("dexwallpaper.dexDisplayId=$dex")
            add("dexwallpaper.media=video:${!s.videoUri.isNullOrBlank()},images:${s.imageUris.size},scale:${s.scaleMode.key},size:${s.appliedVideoSize}")
            if (lastErr.isNotBlank()) {
                add("dexwallpaper.lastError=${lastErr.lineSequence().firstOrNull().orEmpty()}")
            }
        }
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val hasMedia = DexWallpaperController.hasSelectedMedia(settings)
        val status = when {
            settings.enabled && hasMedia && dexDisplayId > 0 ->
                stringResource(R.string.dwp_status_active)
            settings.enabled && hasMedia ->
                stringResource(R.string.dwp_status_waiting_dex)
            hasMedia ->
                stringResource(R.string.dwp_status_video_ready)
            else ->
                stringResource(R.string.dwp_status_no_video)
        }
        val dexText = if (dexDisplayId > 0) {
            stringResource(R.string.dwp_status_dex_connected, dexDisplayId)
        } else {
            stringResource(R.string.dwp_status_dex_disconnected)
        }
        return OverviewCardState(
            title = stringResource(R.string.dwp_title),
            lines = listOf(
                OverviewItem(stringResource(R.string.dwp_overview_status), status),
                OverviewItem(stringResource(R.string.dwp_overview_dex), dexText),
            ),
            openPageLabel = stringResource(R.string.dwp_overview_open),
        )
    }

    @Composable
    override fun ComposeContent(
        host: HostContext,
        shizuku: ShizukuStatus,
        dark: Boolean,
        primaryColor: Int,
        onPrimaryColor: Int,
        surfaceColor: Int,
        iconRes: Int,
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
        heading: @Composable () -> Unit,
    ) {
        val ctx = host.activity
        DexWallpaperPanel(
            host = host,
            shizuku = shizuku,
            dexDisplayId = dexDisplayId,
            settings = settings,
            onSettingsChanged = { updated ->
                settings = updated
                WallpaperPrefs.save(ctx, updated)
            },
            tooltip = tooltip,
            heading = heading,
        )
    }

    companion object {
        const val MODULE_ID = "dexwallpaper"
    }
}
