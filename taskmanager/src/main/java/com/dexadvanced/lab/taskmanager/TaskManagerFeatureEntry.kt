package com.dexadvanced.lab.taskmanager

import android.content.Context
import android.os.Bundle
import androidx.annotation.DrawableRes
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.tutorialAnchor
import com.dexadvanced.shizuku.ShizukuStatus
import com.dexadvanced.taskmanager.R
import com.dexadvanced.taskmanager.TaskFormat
import com.dexadvanced.taskmanager.TaskManagerController
import com.dexadvanced.taskmanager.TaskManagerPanel
import com.dexadvanced.taskmanager.TaskManagerTutorial

class TaskManagerFeatureEntry : ModularFeature {
    override val id: String = TaskManagerController.MODULE_ID

    override fun tutorial(context: Context): TutorialGuide =
        TaskManagerTutorial.buildGuide(context)

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        // Do not start background polling here; polling starts only when TaskManagerPanel is visible.
    }

    override fun onHostPause(host: HostContext) {
        TaskManagerController.onMainUiVisible(false)
    }

    override fun onHostStop(host: HostContext) {
        TaskManagerController.onMainUiVisible(false)
    }

    override fun onHostDestroy() {
        TaskManagerController.onMainUiVisible(false)
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        TaskManagerController.onShizukuChanged(context, status)
    }

    override suspend fun prepareForPackageChange(context: Context) {
        TaskManagerController.prepareForPackageChange(context)
    }

    override suspend fun prepareForRemoval(context: Context) {
        TaskManagerController.prepareForRemoval(context)
    }

    override fun collectDiagnostics(context: Context): List<String> =
        TaskManagerController.collectDiagnostics(context)

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val state by TaskManagerController.uiState.collectAsStateWithLifecycle()
        return OverviewCardState(
            title = stringResource(R.string.tm_title),
            lines = listOf(
                OverviewItem(
                    label = stringResource(R.string.tm_metric_cpu),
                    value = TaskFormat.percent(state.cpu.usagePercent),
                ),
                OverviewItem(
                    label = stringResource(R.string.tm_metric_ram),
                    value = TaskFormat.percent(state.ram.usagePercent),
                ),
                OverviewItem(
                    label = stringResource(R.string.tm_metric_power),
                    value = TaskFormat.watts(state.battery.signedPowerWatts, showSign = true),
                ),
            ),
            openPageLabel = stringResource(R.string.tm_overview_open),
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
        val localizedTitle = stringResource(R.string.tm_title)
        val resolvedIcon = if (iconRes != 0) iconRes else R.drawable.ic_taskmanager
        TaskManagerPanel(
            host = host,
            shizuku = shizuku,
            dark = dark,
            heading = { TaskManagerPageHeading(localizedTitle, resolvedIcon) },
        )
    }
}

@Composable
private fun TaskManagerPageHeading(title: String, @DrawableRes icon: Int) {
    Row(
        modifier = Modifier.tutorialAnchor(TaskManagerTutorial.ANCHOR_HEADING),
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
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = MaterialTheme.colorScheme.onPrimary,
            )
        }
        Text(
            title,
            color = MaterialTheme.colorScheme.onBackground,
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp),
            fontWeight = FontWeight.Bold,
        )
    }
}
