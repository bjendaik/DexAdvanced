package com.dexadvanced.lab.dexwallpaper

import android.content.Context
import android.os.Build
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
import com.dexadvanced.dexwallpaper.OneUiPlaybackPolicy
import com.dexadvanced.dexwallpaper.R
import com.dexadvanced.dexwallpaper.StaticPreviewCache
import com.dexadvanced.dexwallpaper.StayAwakeDemoPolicy
import com.dexadvanced.dexwallpaper.StayAwakeJournalStore
import com.dexadvanced.dexwallpaper.WallpaperApplyResult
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
        DexWallpaperController.recordLifecycleEvent("create", dexDisplayId)
        triggerAutoApplyIfNeeded(ctx, dexDisplayId, forceVerify = false)
    }

    override fun onHostResume(host: HostContext) {
        val ctx = host.activity
        settings = WallpaperPrefs.load(ctx)
        val newDexId = DexWallpaperAppProbe.activeDexDisplay(ctx)?.displayId ?: -1
        dexDisplayId = newDexId
        DexWallpaperController.recordLifecycleEvent("resume", newDexId, isResume = true)
        triggerAutoApplyIfNeeded(ctx, newDexId, forceVerify = true)
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        val app = context.applicationContext ?: context
        if (status != ShizukuStatus.READY) {
            val currentSettings = WallpaperPrefs.load(app)
            val currentDex = DexWallpaperAppProbe.activeDexDisplay(app)?.displayId ?: -1
            DexWallpaperController.recordLifecycleEvent("shizuku_${status.name.lowercase()}", currentDex)
            DexWallpaperController.onShizukuLost()
            if (!currentSettings.enabled || currentDex <= 0) {
                DexWallpaperController.markPendingRestoreIfOwned(app, "shizuku_lost")
            }
            DexWallpaperProbeClient.invalidateLocalCache()
            return
        }
        val currentDex = DexWallpaperAppProbe.activeDexDisplay(app)?.displayId ?: -1
        dexDisplayId = currentDex
        DexWallpaperController.recordLifecycleEvent("shizuku_ready", currentDex)
        triggerAutoApplyIfNeeded(app, currentDex, forceVerify = false)
    }

    override fun onDisplaysChanged(context: Context) {
        val previous = dexDisplayId
        val current = DexWallpaperAppProbe.activeDexDisplay(context)?.displayId ?: -1
        dexDisplayId = current
        DexWallpaperController.recordLifecycleEvent("display_${previous}to${current}", current)
        if (current <= 0 && previous > 0) {
            DexWallpaperController.resetSessionCache()
            val app = context.applicationContext ?: context
            scope().launch { DexWallpaperController.onDexDisconnected(app) }
        } else if (current > 0 && current != previous) {
            triggerAutoApplyIfNeeded(context, current)
        }
    }

    override fun onHostDestroy() {
        DexWallpaperController.recordLifecycleEvent("destroy", dexDisplayId)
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
        DexWallpaperController.recordLifecycleEvent("pkg_changed", dexDisplayId)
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
        val platformVersion = OneUiPlaybackPolicy.readPlatformVersion()
        val policy = OneUiPlaybackPolicy.resolve(platformVersion)
        val liveStayAwake = DexWallpaperController.readLiveStayAwakeGlobal(context)
        val origVal = if (j.originalValue.isBlank()) "none" else j.originalValue
        val journalLastKnown = if (j.lastKnownValue.isBlank()) "unknown" else j.lastKnownValue
        val apiInfo = diag.apiProfile.takeIf { it.isNotBlank() && it != "unknown" }
            ?: guard?.api?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: "unknown"
        val recoveryReason = guard?.reason?.takeIf { it != "none" } ?: diag.manualRecoveryReason
        val recoveryBefore = guard?.before?.takeIf { it != "none" } ?: diag.manualRecoveryBefore
        val recoveryAfter = guard?.after?.takeIf { it != "none" } ?: diag.manualRecoveryAfter
        val failReason = guard?.failReason?.takeIf { it != "none" } ?: diag.lastFailureReason
        val videoMeta = StaticPreviewCache.lastVideoMetadata?.toCompactSummary() ?: "none"

        val playbackLine = if (guard != null) {
            "status=${guard.playback},vis=${guard.visibility},layer=${guard.layer.ifBlank { "none" }},frames=${guard.frames},ns=${guard.presentNs},prevNs=${guard.prevPresentNs}"
        } else {
            "status=unobserved(policy=${policy.mode.wire})"
        }
        val timerLine = if (guard != null) {
            "enabled=${guard.resetEnabled},intervalSec=${OneUiPlaybackPolicy.PERIODIC_RESET_INTERVAL_MS / 1000L},remainingSec=${guard.resetRemainingSec},resets=${guard.periodicResets},ok=${guard.periodicResetSuccess},fail=${guard.periodicResetFail},lastReason=${guard.lastResetReason},lastResult=${guard.lastResetResult}"
        } else {
            "enabled=${policy.periodicResetEnabled},intervalSec=${policy.periodicResetIntervalMs / 1000L},remainingSec=-1,resets=0,ok=0,fail=0,reason=${policy.reason}"
        }
        val watchdogLine = if (guard != null) {
            "enabled=${policy.watchdogEnabled},running=${guard.running},recoveries=${guard.recoveries},confirmed=${guard.confirmed},unconfirmed=${guard.unconfirmed},failed=${guard.failedRecoveries},reason=$recoveryReason,note=${guard.note}"
        } else {
            "enabled=${policy.watchdogEnabled},running=false,recoveries=0,confirmed=0,unconfirmed=0,failed=0,reason=$recoveryReason,note=${policy.reason}"
        }
        return buildList {
            // BugReport retains at most 12 observation lines per module (each up to 500 chars).
            add("dexwallpaper.device=${Build.MANUFACTURER} ${Build.MODEL},fw=${Build.DISPLAY},sdk=${Build.VERSION.SDK_INT},oneUiPlatform=$platformVersion|policy=${policy.toCompactSummary()}")
            add("dexwallpaper.mode=native-video-which9|enabled=${s.enabled}|dexDisplayId=$dex|media=${s.mediaMode.key}(vid:${!s.videoUri.isNullOrBlank()},img:${s.imageUris.size},scale:${s.scaleMode.key},size:${s.appliedVideoSize})|lifecycle=${diag.lastLifecycleEvent},resumes=${diag.hostResumeCount}")
            add("dexwallpaper.preview=${StaticPreviewCache.diagnosticSummary()}")
            add("dexwallpaper.videoMeta=$videoMeta")
            add("dexwallpaper.api=$apiInfo")
            add("dexwallpaper.wallpaper=${diag.wallpaperState}")
            add("dexwallpaper.playback=$playbackLine")
            add("dexwallpaper.timer=$timerLine")
            add("dexwallpaper.watchdog=$watchdogLine")
            add("dexwallpaper.recovery=before=$recoveryBefore|after=$recoveryAfter|fail=$failReason")
            add("dexwallpaper.stayAwake=live=$liveStayAwake,orig=$origVal,journalLastKnown=$journalLastKnown,hasBackup=${j.hasBackup},owned=${j.owned},status=${j.recoveryStatus},write=${j.lastWriteResult}")
            add("dexwallpaper.events=probeBind=${DexWallpaperProbeClient.lastBindDiagnostic()}|lastAction=${diag.lastAction}|lastError=$lastErr|bqLogcat=${guard?.logcatEvidence ?: "none"}")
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
