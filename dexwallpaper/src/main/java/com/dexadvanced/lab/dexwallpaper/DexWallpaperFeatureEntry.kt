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
import com.dexadvanced.dexwallpaper.DexWallpaperPanel
import com.dexadvanced.dexwallpaper.DexWallpaperProbeClient
import com.dexadvanced.dexwallpaper.R
import com.dexadvanced.dexwallpaper.WallpaperPrefs
import com.dexadvanced.dexwallpaper.WallpaperSettings
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuStatus
import org.json.JSONObject

class DexWallpaperFeatureEntry : ModularFeature {
    override val id: String = MODULE_ID

    private var settings by mutableStateOf(WallpaperSettings())
    private var dexDisplayId by mutableIntStateOf(-1)

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        val ctx = host.activity
        settings = WallpaperPrefs.load(ctx)
        dexDisplayId = DexWallpaperAppProbe.activeDexDisplay(ctx)?.displayId ?: -1
    }

    override fun onHostResume(host: HostContext) {
        val ctx = host.activity
        settings = WallpaperPrefs.load(ctx)
        dexDisplayId = DexWallpaperAppProbe.activeDexDisplay(ctx)?.displayId ?: -1
    }

    override fun onDisplaysChanged(context: Context) {
        dexDisplayId = DexWallpaperAppProbe.activeDexDisplay(context)?.displayId ?: -1
    }

    override fun onHostDestroy() {
        DexWallpaperProbeClient.release()
    }

    override suspend fun prepareForPackageChange(context: Context) {
        DexWallpaperProbeClient.release()
        CoreServices.resources().release(MODULE_ID)
    }

    override suspend fun prepareForRemoval(context: Context) {
        DexWallpaperProbeClient.release()
        runCatching { java.io.File(context.externalCacheDir ?: context.cacheDir, "dexwp_poc.mp4").delete() }
        WallpaperPrefs.clearAll(context)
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
        return listOf(
            "dexwallpaper.mode=POC",
            "dexwallpaper.dexDisplayId=$dex",
            "dexwallpaper.hasVideo=${!s.videoUri.isNullOrBlank()}",
            "dexwallpaper.scale=${s.scaleMode.key}",
            "dexwallpaper.fps=${s.fpsCap.fps}",
            "dexwallpaper.muted=${s.muted}",
        )
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val status = if (settings.videoUri.isNullOrBlank()) {
            stringResource(R.string.dwp_status_poc)
        } else {
            stringResource(R.string.dwp_status_video_ready)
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
            heading = heading,
        )
    }

    companion object {
        const val MODULE_ID = "dexwallpaper"
    }
}
