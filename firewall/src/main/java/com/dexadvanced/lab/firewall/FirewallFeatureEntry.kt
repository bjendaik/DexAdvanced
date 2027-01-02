package com.dexadvanced.lab.firewall

import android.content.Context
import android.content.Intent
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
import com.dexadvanced.bridge.tutorialAnchor
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.firewall.FirewallController
import com.dexadvanced.firewall.FirewallPanel
import com.dexadvanced.firewall.FirewallSupportState
import com.dexadvanced.firewall.FirewallTutorial
import com.dexadvanced.firewall.R
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.shizuku.ShizukuStatus
import org.json.JSONObject

class FirewallFeatureEntry : ModularFeature {
    override val id: String = FirewallController.MODULE_ID
    @Volatile private var hostAppContext: Context? = null

    override fun tutorial(context: Context): TutorialGuide =
        FirewallTutorial.buildGuide(context)

    override fun handlesIntent(intent: Intent): Boolean {
        val ctx = hostAppContext ?: return false
        return FirewallController.handleIncomingIntent(ctx, intent)
    }

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        hostAppContext = host.activity.applicationContext
        FirewallController.ensureInitialized(host.activity)
        host.activity.intent?.let { FirewallController.handleIncomingIntent(host.activity, it) }
    }

    override fun onHostResume(host: HostContext) {
        hostAppContext = host.activity.applicationContext
        FirewallController.onHostResume(host.activity)
    }

    override fun onHostPause(host: HostContext) {
        FirewallController.onHostPause()
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        FirewallController.refreshAsync(context)
    }

    override suspend fun prepareForPackageChange(context: Context) {
        FirewallController.prepareForPackageChange(context)
    }

    override fun onPackageChangeFinished(host: HostContext) {
        FirewallController.ensureInitialized(host.activity)
        FirewallController.refreshAsync(host.activity)
    }

    override suspend fun prepareForRemoval(context: Context) {
        FirewallController.prepareForRemoval(context)
    }

    override fun exportBackup(context: Context): JSONObject =
        FirewallController.exportBackup(context)

    override fun prepareRestore(context: Context, data: JSONObject): Runnable = Runnable {
        FirewallController.applyBackup(context, data)
    }

    override fun collectDiagnostics(context: Context): List<String> =
        FirewallController.collectDiagnostics(context)

    override fun recentActivityLogs(context: Context): List<String> =
        FirewallController.recentActivityLogs()

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val state by FirewallController.uiState.collectAsStateWithLifecycle()
        val ready = state.probe.supportState == FirewallSupportState.READY
        return OverviewCardState(
            title = stringResource(R.string.fw_title),
            lines = listOf(
                OverviewItem(
                    label = stringResource(R.string.fw_overview_engine),
                    value = stringResource(
                        if (ready) R.string.fw_overview_ready else R.string.fw_overview_unavailable,
                    ),
                    tooltip = stringResource(R.string.fw_tip_status),
                ),
                OverviewItem(
                    label = stringResource(R.string.fw_overview_blocked),
                    value = state.blockedCount.toString(),
                    tooltip = stringResource(R.string.fw_tip_blocked_count),
                ),
            ),
            openPageLabel = stringResource(R.string.fw_overview_open),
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
        val localizedTitle = stringResource(R.string.fw_title)
        val resolvedIcon = if (iconRes != 0) iconRes else R.drawable.ic_firewall
        FirewallPanel(
            host = host,
            shizuku = shizuku,
            dark = dark,
            tooltip = tooltip,
            heading = { FirewallPageHeading(localizedTitle, resolvedIcon) },
        )
    }
}

@Composable
private fun FirewallPageHeading(title: String, @DrawableRes icon: Int) {
    Row(
        modifier = Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_HEADING),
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
