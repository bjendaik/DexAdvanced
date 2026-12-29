package com.dexadvanced.lab.camera

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
                title = R.string.z_cam_module_title,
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
            title = stringResource(R.string.z_cam_module_title),
            lines = listOf(
                OverviewItem(stringResource(R.string.cam_overview_status), statusValue),
                OverviewItem(stringResource(R.string.cam_overview_source), sourceTitle),
            ),
            openPageLabel = stringResource(R.string.z_cam_open_module),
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
        currentPanel.Content(
            dark = dark,
            tooltip = tooltip,
            heading = {
                CameraPageHeading(
                    title = stringResource(R.string.z_cam_module_title),
                    iconRes = iconRes,
                )
            },
        )
    }
}

@Composable
private fun CameraPageHeading(title: String, iconRes: Int) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = MaterialTheme.colorScheme.onPrimary,
            )
        }
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onBackground,
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp),
            fontWeight = FontWeight.Bold,
        )
    }
}
