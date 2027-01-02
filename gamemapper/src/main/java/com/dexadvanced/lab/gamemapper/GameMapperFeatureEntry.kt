package com.dexadvanced.lab.gamemapper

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
import com.dexadvanced.gamemapper.GameMapperConstants
import com.dexadvanced.gamemapper.GameMapperController
import com.dexadvanced.gamemapper.GameMapperPanel
import com.dexadvanced.gamemapper.R
import com.dexadvanced.shizuku.ShizukuStatus
import org.json.JSONObject

class GameMapperFeatureEntry : ModularFeature {
    override val id: String = GameMapperConstants.MODULE_ID

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        GameMapperController.ensureInitialized(host.activity)
    }

    override fun onHostResume(host: HostContext) {
        GameMapperController.refreshEnvironment(host.activity)
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        GameMapperController.refreshEnvironment(context)
    }

    override fun onDisplaysChanged(context: Context) {
        GameMapperController.refreshEnvironment(context)
    }

    override suspend fun prepareForPackageChange(context: Context) {
        GameMapperController.teardownForPackageChange(context)
    }

    override fun onPackageChangeFinished(host: HostContext) {
        GameMapperController.ensureInitialized(host.activity)
    }

    override suspend fun prepareForRemoval(context: Context) {
        GameMapperController.teardownForPackageChange(context)
    }

    override fun exportBackup(context: Context): JSONObject =
        GameMapperController.exportBackup(context)

    override fun prepareRestore(context: Context, data: JSONObject): Runnable = Runnable {
        GameMapperController.applyBackup(context, data)
    }

    override fun collectDiagnostics(context: Context): List<String> =
        GameMapperController.collectDiagnostics(context)

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val state by GameMapperController.uiState.collectAsStateWithLifecycle()
        return OverviewCardState(
            title = stringResource(R.string.gm_title),
            lines = listOf(
                OverviewItem(
                    label = stringResource(R.string.gm_profiles),
                    value = state.store.profiles.size.toString(),
                ),
                OverviewItem(
                    label = stringResource(R.string.gm_overview_status),
                    value = stringResource(
                        if (state.isSessionActive) R.string.gm_status_active else R.string.gm_status_idle,
                    ),
                ),
            ),
            openPageLabel = stringResource(R.string.gm_overview_open),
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
        val localizedTitle = stringResource(R.string.gm_title)
        val resolvedIcon = if (iconRes != 0) iconRes else R.drawable.ic_gamemapper
        GameMapperPanel(
            host = host,
            shizuku = shizuku,
            dark = dark,
            tooltip = tooltip,
            heading = { GameMapperPageHeading(localizedTitle, resolvedIcon) },
        )
    }
}

@Composable
private fun GameMapperPageHeading(title: String, @DrawableRes icon: Int) {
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
