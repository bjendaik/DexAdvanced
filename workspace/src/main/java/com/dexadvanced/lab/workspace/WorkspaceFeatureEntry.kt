package com.dexadvanced.lab.workspace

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
import com.dexadvanced.shizuku.ShizukuStatus
import com.dexadvanced.workspace.R
import com.dexadvanced.workspace.WorkspaceAutoLaunchManager
import com.dexadvanced.workspace.WorkspaceClient
import com.dexadvanced.workspace.WorkspaceController
import com.dexadvanced.workspace.WorkspacePanel
import org.json.JSONObject

class WorkspaceFeatureEntry : ModularFeature {
    override val id: String = WorkspaceClient.MODULE_ID

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        WorkspaceAutoLaunchManager.attach(host.activity)
        WorkspaceController.ensureInitialized(host.activity)
    }

    override fun onHostResume(host: HostContext) {
        WorkspaceAutoLaunchManager.attach(host.activity)
        WorkspaceController.refreshEnvironment(host.activity)
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        WorkspaceAutoLaunchManager.onShizukuUpdated(context, status)
        WorkspaceController.refreshEnvironment(context)
    }

    override fun onDisplaysChanged(context: Context) {
        WorkspaceAutoLaunchManager.onDisplaysUpdated(context)
        WorkspaceController.refreshEnvironment(context)
    }

    override suspend fun prepareForPackageChange(context: Context) {
        WorkspaceController.teardownForPackageChange()
    }

    override fun onPackageChangeFinished(host: HostContext) {
        WorkspaceAutoLaunchManager.attach(host.activity)
        WorkspaceController.ensureInitialized(host.activity)
    }

    override suspend fun prepareForRemoval(context: Context) {
        WorkspaceController.teardownForPackageChange()
    }

    override fun exportBackup(context: Context): JSONObject =
        WorkspaceController.exportBackup(context)

    override fun prepareRestore(context: Context, data: JSONObject): Runnable = Runnable {
        WorkspaceController.applyBackup(context, data)
    }

    override fun collectDiagnostics(context: Context): List<String> =
        WorkspaceController.collectDiagnostics(context)

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val state by WorkspaceController.uiState.collectAsStateWithLifecycle()
        val hasDex = state.liveDisplays.any { it.kind.isDexCapable && it.stateOn }
        return OverviewCardState(
            title = stringResource(R.string.ws_title),
            lines = listOf(
                OverviewItem(
                    label = stringResource(R.string.ws_overview_profiles),
                    value = state.store.profiles.size.toString(),
                ),
                OverviewItem(
                    label = stringResource(R.string.ws_overview_dex),
                    value = stringResource(
                        if (hasDex) R.string.ws_overview_dex_connected else R.string.ws_overview_dex_disconnected,
                    ),
                ),
            ),
            openPageLabel = stringResource(R.string.ws_overview_open),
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
        val localizedTitle = stringResource(R.string.ws_title)
        val resolvedIcon = if (iconRes != 0) iconRes else R.drawable.ic_workspace
        WorkspacePanel(
            host = host,
            shizuku = shizuku,
            dark = dark,
            tooltip = tooltip,
            heading = { WorkspacePageHeading(localizedTitle, resolvedIcon) },
        )
    }
}

@Composable
private fun WorkspacePageHeading(title: String, @DrawableRes icon: Int) {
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
