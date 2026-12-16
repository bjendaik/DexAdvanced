package com.dexadvanced.lab.camera

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.TutorialStep
import com.dexadvanced.camera.CameraEngine
import com.dexadvanced.camera.CameraOverlayService
import com.dexadvanced.camera.CameraOwnerMode
import com.dexadvanced.camera.CameraPanel
import com.dexadvanced.camera.CameraStreamStatus
import com.dexadvanced.camera.R
import com.dexadvanced.lab.R as AppR
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class CameraFeatureEntry : ModularFeature {
    override val id: String = CameraEngine.MODULE_ID

    private var panel: CameraPanel? = null

    override fun tutorial(context: Context) = TutorialGuide(
        id = id,
        version = 1,
        steps = listOf(
            TutorialStep(
                id = "camera-pip",
                title = AppR.string.nav_camera,
                description = R.string.cam_tour_overlay,
                anchor = "camera:pip",
            ),
        ),
    )

    override suspend fun prepareForPackageChange(context: Context) {
        val engine = CameraEngine.shared(context)
        engine.acquire()
        try {
            CameraOverlayService.stop(context)
            withTimeout(6_000) { CameraOverlayService.activeFlow.first { !it } }
            engine.prepareForPackageChange()
            CoreServices.resources().release(id)
        } finally {
            engine.releaseRef()
        }
    }

    override fun handlesIntent(intent: Intent): Boolean =
        intent.getBooleanExtra(CameraPanel.OPEN_PAGE, false)

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        panel = CameraPanel(host.activity)
    }

    override fun onHostDestroy() {
        panel?.destroy()
        panel = null
    }

    override fun onHostConfigurationChanged() {
        panel?.onHostConfigurationChanged()
    }

    override fun collectDiagnostics(context: Context): List<String> {
        val engineState = CameraEngine.shared(context).state.value
        val overlay = CameraOverlayService.activeFlow.value
        return listOf(
            "camera.status=${engineState.status}",
            "camera.owner=${engineState.owner}",
            "camera.overlay=$overlay",
            "camera.sources=${engineState.sources.size}",
            "camera.backend=${engineState.activeSource?.backend ?: "NONE"}",
            "camera.format=${engineState.activeFormat ?: "NONE"}",
            "camera.fps=${engineState.activeFps?.serialize() ?: "NONE"}",
            "camera.signalLost=${engineState.signalLost}",
        )
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val context = host.activity
        val engine = CameraEngine.shared(context)
        val engineState by engine.state.collectAsState()
        val overlayActive by CameraOverlayService.activeFlow.collectAsState()
        val sourceTitle = (engineState.activeSource ?: engine.resolvePreferredSource(engineState.sources))
            ?.localizedTitle(context)
            ?: stringResource(R.string.cam_source_back)

        val statusValue = when {
            overlayActive -> stringResource(R.string.cam_overview_floating, sourceTitle)
            engineState.owner == CameraOwnerMode.PANEL && engineState.status == CameraStreamStatus.STREAMING ->
                stringResource(R.string.cam_overview_streaming, sourceTitle)
            else -> stringResource(R.string.cam_overview_idle)
        }
        return OverviewCardState(
            title = stringResource(AppR.string.nav_camera),
            lines = listOf(
                OverviewItem(stringResource(R.string.cam_overview_status), statusValue),
                OverviewItem(stringResource(R.string.cam_overview_source), sourceTitle),
            ),
            openPageLabel = stringResource(AppR.string.open_camera),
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
        val currentPanel = panel ?: CameraPanel(host.activity).also { panel = it }
        Column(modifier = Modifier.padding(horizontal = 4.dp)) {
            if (!Settings.canDrawOverlays(host.activity)) {
                Text(
                    text = stringResource(R.string.cam_pip_need_permission),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            currentPanel.Content(
                tooltip = tooltip,
                heading = heading,
            )
        }
    }
}
