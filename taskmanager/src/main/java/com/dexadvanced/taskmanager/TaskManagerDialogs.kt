package com.dexadvanced.taskmanager

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun SingleForceStopDialog(
    app: AppTaskEntry,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tm_dialog_stop_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.tm_dialog_stop_warning),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.tm_action_force_stop))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.tm_action_cancel))
            }
        },
    )
}

@Composable
internal fun BatchForceStopDialog(
    targets: List<AppTaskEntry>,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tm_dialog_batch_title, targets.size)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.tm_dialog_stop_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                for (app in targets) {
                    Text(
                        text = "• ${app.label} (${app.packageName})",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.tm_action_force_stop_count, targets.size))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.tm_action_cancel))
            }
        },
    )
}

@Composable
internal fun BatchStopSummaryDialog(
    summary: BatchStopSummary,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tm_batch_result_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 300.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SummaryLine(stringResource(R.string.tm_result_succeeded), summary.succeededCount)
                SummaryLine(stringResource(R.string.tm_result_failed), summary.failedCount)
                SummaryLine(stringResource(R.string.tm_result_skipped), summary.skippedProtectedCount)
                SummaryLine(stringResource(R.string.tm_result_unverified), summary.unverifiedCount)
                if (summary.items.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    for (item in summary.items) {
                        val label = when (item.result.status) {
                            ForceStopStatus.SUCCESS_VERIFIED -> stringResource(R.string.tm_status_verified)
                            ForceStopStatus.STILL_RUNNING -> stringResource(R.string.tm_status_still_running)
                            ForceStopStatus.UNVERIFIED -> stringResource(R.string.tm_status_unverified)
                            ForceStopStatus.PROTECTED_SKIPPED -> stringResource(R.string.tm_status_protected)
                            ForceStopStatus.SHIZUKU_DISCONNECTED -> stringResource(R.string.tm_status_shizuku_lost)
                            ForceStopStatus.FAILED -> stringResource(R.string.tm_status_failed)
                        }
                        Text(
                            text = "${item.app.label}: $label",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.tm_action_close))
            }
        },
    )
}

@Composable
private fun SummaryLine(label: String, count: Int) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Text(text = count.toString(), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppDetailSheet(
    app: AppTaskEntry,
    shizukuReady: Boolean,
    isOperating: Boolean,
    onForceStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIconAvatar(packageName = app.packageName, userId = app.userId, size = 44.dp)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.label,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (app.isProtected) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tm_lock),
                        contentDescription = stringResource(R.string.tm_protected_app),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            if (app.isProtected) {
                Text(
                    text = protectionReasonLabel(app.protectionReason),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (app.userBadge != UserProfileBadge.PRIMARY) {
                Text(
                    text = "${app.userLabel} (user ${app.userId} · UID ${app.uid})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider()

            val ramLabel = when (app.ramMetricType) {
                MemoryMetricType.PSS -> "${TaskFormat.bytes(app.ramBytes)} (PSS)"
                MemoryMetricType.RSS -> "${TaskFormat.bytes(app.ramBytes)} (RSS)"
                MemoryMetricType.NONE -> TaskFormat.DASH
            }
            DetailRow(stringResource(R.string.tm_metric_cpu), TaskFormat.percent(app.cpuPercent))
            DetailRow(stringResource(R.string.tm_metric_ram), ramLabel)
            DetailRow(
                stringResource(R.string.tm_detail_avg_power),
                app.powerStats?.avgPowerMw?.let { "${TaskFormat.milliwatts(it)} (${stringResource(R.string.tm_estimated_short)})" }
                    ?: TaskFormat.DASH,
            )
            DetailRow(
                stringResource(R.string.tm_detail_energy),
                TaskFormat.milliAmpHours(app.powerStats?.consumedMah),
            )
            DetailRow(
                stringResource(R.string.tm_detail_foreground),
                TaskFormat.duration(app.powerStats?.foregroundMs),
            )
            DetailRow(
                stringResource(R.string.tm_detail_background),
                TaskFormat.duration(app.powerStats?.backgroundMs),
            )
            DetailRow(
                stringResource(R.string.tm_detail_processes),
                if (app.processCount > 0) app.processCount.toString() else "0",
            )
            app.powerStats?.totalNetworkBytes?.let { netBytes ->
                DetailRow(stringResource(R.string.tm_detail_network), TaskFormat.networkBytes(netBytes))
            }
            app.powerStats?.wakeLockMs?.let { wlMs ->
                val countPart = app.powerStats.wakeLockCount?.let { " ($it×)" }.orEmpty()
                DetailRow(stringResource(R.string.tm_detail_wakelock), "${TaskFormat.duration(wlMs)}$countPart")
            }

            if (!app.isProtected) {
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = onForceStop,
                    enabled = shizukuReady && !isOperating,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.tm_action_force_stop))
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun protectionReasonLabel(reason: ProtectionReason): String = when (reason) {
    ProtectionReason.SELF -> stringResource(R.string.tm_protect_self)
    ProtectionReason.SHIZUKU -> stringResource(R.string.tm_protect_shizuku)
    ProtectionReason.SYSTEM_UID -> stringResource(R.string.tm_protect_system_uid)
    ProtectionReason.CRITICAL_PACKAGE -> stringResource(R.string.tm_protect_critical)
    ProtectionReason.LAUNCHER -> stringResource(R.string.tm_protect_launcher)
    ProtectionReason.SAMSUNG_DEX -> stringResource(R.string.tm_protect_dex)
    ProtectionReason.PERSISTENT_APP -> stringResource(R.string.tm_protect_persistent)
    ProtectionReason.SHARED_UID -> stringResource(R.string.tm_protect_shared_uid)
    ProtectionReason.MULTI_USER_UNVERIFIED -> stringResource(R.string.tm_protect_multi_user)
    ProtectionReason.NOT_INSTALLED_FOR_USER -> stringResource(R.string.tm_protect_multi_user)
    ProtectionReason.UID_MISMATCH -> stringResource(R.string.tm_protect_multi_user)
    ProtectionReason.METADATA_UNVERIFIED -> stringResource(R.string.tm_protect_metadata_unverified)
    ProtectionReason.NONE -> ""
}
