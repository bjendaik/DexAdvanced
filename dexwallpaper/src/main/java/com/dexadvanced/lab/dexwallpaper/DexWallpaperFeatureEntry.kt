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
import kotlinx.coroutines.Job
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
    private var syncJob: Job? = null

    private fun scope(): CoroutineScope {
        val current = autoApplyScope
        if (current != null) return current
        return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { autoApplyScope = it }
    }

    private fun triggerAutoApplyIfNeeded(context: Context, displayId: Int, forceVerify: Boolean = false) {
        val app = context.applicationContext ?: context
        if (displayId <= 0) {
            DexWallpaperController.resetSessionCache()
        }
        // Coalesce overlapping lifecycle callbacks (onHostCreate/onHostResume/onShizukuChanged/onDisplaysChanged)
        // without killing an active Shizuku UserService bind or restore in flight.
        if (syncJob?.isActive == true && !forceVerify) {
            return
        }
        syncJob = scope().launch {
            val currentSettings = WallpaperPrefs.load(app)
            DexWallpaperController.reconcileRecoveryIfNeeded(app, displayId, currentSettings.enabled)
            if (displayId <= 0) return@launch
            val result = DexWallpaperController.ensureAppliedIfNeeded(app, displayId, forceVerify = forceVerify)
            if (result is WallpaperApplyResult.Applied) {
                val refreshed = WallpaperPrefs.load(app)
                withContext(Dispatchers.Main) { settings = refreshed }
            } else if (forceVerify && currentSettings.enabled && ShizukuAccess.status() == ShizukuStatus.READY) {
                DexWallpaperController.refreshWatchdogStatus(app)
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
            DexWallpaperProbeClient.invalidateLocalCache()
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
            val app = context.applicationContext ?: context
            scope().launch { DexWallpaperController.onDexDisconnected(app) }
        } else if (current > 0 && current != previous) {
            triggerAutoApplyIfNeeded(context, current)
        }
    }

    override fun onHostDestroy() {
        syncJob = null
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperProbeClient.releaseAsync()
    }

    override suspend fun prepareForPackageChange(context: Context) {
        syncJob = null
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperController.prepareForPackageChange(context)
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
        syncJob = null
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperController.cleanupForRemoval(context)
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
        val lastErr = DexWallpaperController.lastErrorDetail.orEmpty().lineSequence().firstOrNull().orEmpty().ifBlank { "none" }
        val diag = DexWallpaperController.runtimeDiagnostics
        val guard = DexWallpaperGuardClient.lastStatusSnapshot()
        val origVal = if (j.originalValue.isBlank()) "none" else j.originalValue
        val currVal = if (j.lastKnownValue.isBlank()) "unknown" else j.lastKnownValue
        val apiInfo = diag.apiProfile.takeIf { it.isNotBlank() && it != "unknown" }
            ?: guard?.api?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: "unknown"
        val recoveryReason = guard?.reason?.takeIf { it != "none" } ?: diag.manualRecoveryReason
        val recoveryBefore = guard?.before?.takeIf { it != "none" } ?: diag.manualRecoveryBefore
        val recoveryAfter = guard?.after?.takeIf { it != "none" } ?: diag.manualRecoveryAfter
        val playbackLine = if (guard != null) {
            "status=${guard.playback},vis=${guard.visibility},layer=${guard.layer.ifBlank { "none" }},frames=${guard.frames},ns=${guard.presentNs}"
        } else {
            "status=unobserved"
        }
        val watchdogLine = if (guard != null) {
            "enabled=${WallpaperLogic.WATCHDOG_ENABLED},running=${guard.running},recoveries=${guard.recoveries},confirmed=${guard.confirmed},unconfirmed=${guard.unconfirmed},reason=$recoveryReason,note=${guard.note}"
        } else {
            "enabled=${WallpaperLogic.WATCHDOG_ENABLED},running=false,recoveries=0,reason=$recoveryReason,note=idle"
        }
        return buildList {
            // BugReport retains at most 12 observation lines per module.
            add("dexwallpaper.mode=native-video-which9|enabled=${s.enabled}|dexDisplayId=$dex|media=${s.mediaMode.key}(vid:${!s.videoUri.isNullOrBlank()},img:${s.imageUris.size},scale:${s.scaleMode.key},size:${s.appliedVideoSize})")
            add("dexwallpaper.api=$apiInfo")
            add("dexwallpaper.wallpaper=${diag.wallpaperState}")
            add("dexwallpaper.playback=$playbackLine")
            add("dexwallpaper.watchdog=$watchdogLine")
            add("dexwallpaper.recovery.before=$recoveryBefore")
            add("dexwallpaper.recovery.after=$recoveryAfter")
            add("dexwallpaper.stayAwake.state=orig=$origVal,curr=$currVal,hasBackup=${j.hasBackup},owned=${j.owned},status=${j.recoveryStatus}")
            add("dexwallpaper.stayAwake.write=${j.lastWriteResult}")
            add("dexwallpaper.probeBind=${DexWallpaperProbeClient.lastBindDiagnostic()}")
            add("dexwallpaper.lastAction=${diag.lastAction}")
            add("dexwallpaper.lastError=$lastErr")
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
