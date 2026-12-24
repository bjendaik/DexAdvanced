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
import com.dexadvanced.dexwallpaper.WallpaperApplyResult
import com.dexadvanced.dexwallpaper.WallpaperPrefs
import com.dexadvanced.dexwallpaper.WallpaperSettings
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class DexWallpaperFeatureEntry : ModularFeature {
    override val id: String = MODULE_ID

    private var settings by mutableStateOf(WallpaperSettings())
    private var dexDisplayId by mutableIntStateOf(-1)
    private var autoApplyScope: CoroutineScope? = null

    private fun scope(): CoroutineScope {
        val current = autoApplyScope
        if (current != null) return current
        return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { autoApplyScope = it }
    }

    private fun triggerAutoApplyIfNeeded(context: Context, displayId: Int, forceVerify: Boolean = false) {
        if (displayId <= 0) {
            DexWallpaperController.resetSessionCache()
            DexWallpaperProbeClient.release()
            return
        }
        val app = context.applicationContext ?: context
        scope().launch {
            val result = DexWallpaperController.ensureAppliedIfNeeded(app, displayId, forceVerify = forceVerify)
            if (result is WallpaperApplyResult.Applied) {
                val refreshed = WallpaperPrefs.load(app)
                withContext(Dispatchers.Main) { settings = refreshed }
            }
        }
    }

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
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

    override fun onDisplaysChanged(context: Context) {
        val previous = dexDisplayId
        val current = DexWallpaperAppProbe.activeDexDisplay(context)?.displayId ?: -1
        dexDisplayId = current
        if (current <= 0 && previous > 0) {
            DexWallpaperController.resetSessionCache()
            DexWallpaperProbeClient.release()
            val app = context.applicationContext ?: context
            scope().launch { runCatching { DexWallpaperGuardClient.stop(app) } }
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
        // Preserve active DeX wallpaper, staged video, and preferences across module updates.
        // Stop the old daemon so the updated split starts a fresh guard cleanly.
        runCatching { DexWallpaperGuardClient.stop(context) }
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperController.resetSessionCache()
        DexWallpaperProbeClient.release()
        CoreServices.resources().release(MODULE_ID)
    }

    override suspend fun prepareForRemoval(context: Context) {
        autoApplyScope?.cancel()
        autoApplyScope = null
        DexWallpaperController.cleanupForRemoval(context)
        DexWallpaperProbeClient.release()
        settings = WallpaperSettings()
        CoreServices.resources().release(MODULE_ID)
    }

    override fun exportBackup(context: Context): JSONObject = WallpaperPrefs.exportJson(context)

    override fun prepareRestore(context: Context, data: JSONObject): Runnable = Runnable {
        WallpaperPrefs.applyRestoreJson(context, data)
        settings = WallpaperPrefs.load(context)
    }

    override fun collectDiagnostics(context: Context): List<String> {
        val s = WallpaperPrefs.load(context)
        val dex = DexWallpaperAppProbe.activeDexDisplay(context)?.displayId ?: -1
        val lastErr = DexWallpaperController.lastErrorDetail.orEmpty()
        return buildList {
            add("dexwallpaper.mode=native-video-which9")
            add("dexwallpaper.autoRecover=dwp_guard(no-clear,which=9)")
            add("dexwallpaper.knownLimit=oneui9_300s_video_release")
            add("dexwallpaper.mediaMode=${s.mediaMode.key}")
            add("dexwallpaper.enabled=${s.enabled}")
            add("dexwallpaper.autoApply=${s.autoApply}")
            add("dexwallpaper.dexDisplayId=$dex")
            add("dexwallpaper.hasVideo=${!s.videoUri.isNullOrBlank()}")
            add("dexwallpaper.imageCount=${s.imageUris.size}")
            add("dexwallpaper.intervalSec=${s.slideIntervalSec}")
            add("dexwallpaper.appliedSize=${s.appliedVideoSize}")
            add("dexwallpaper.scale=${s.scaleMode.key}")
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
