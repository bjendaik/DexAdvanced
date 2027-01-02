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
            val runStateLabel = when (app.runState) {
                AppRunState.FOREGROUND -> stringResource(R.string.tm_state_foreground)
                AppRunState.BACKGROUND -> stringResource(R.string.tm_state_background)
                AppRunState.UNKNOWN -> TaskFormat.DASH
            }
            if (app.processCount > 0) {
                DetailRow(stringResource(R.string.tm_detail_run_state), runStateLabel)
            }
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
            app.networkStats?.let { ns ->
                DetailRow(
                    stringResource(R.string.tm_detail_net_rate),
                    "↓ ${TaskFormat.speedBytesPerSec(ns.rxBytesPerSec)} · ↑ ${TaskFormat.speedBytesPerSec(ns.txBytesPerSec)}",
                )
                DetailRow(
                    stringResource(R.string.tm_detail_net_session),
                    "↓ ${TaskFormat.networkBytes(ns.sessionRxBytes)} · ↑ ${TaskFormat.networkBytes(ns.sessionTxBytes)}",
                )
                ns.totalWifiBytes?.let { w ->
                    DetailRow("Wi-Fi", TaskFormat.networkBytes(w))
                }
                ns.totalMobileBytes?.let { m ->
                    DetailRow(stringResource(R.string.tm_net_cellular), TaskFormat.networkBytes(m))
                }
                if (app.isSharedUid) {
                    Text(
                        text = stringResource(R.string.tm_shared_uid_net_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } ?: app.powerStats?.totalNetworkBytes?.let { netBytes ->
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
internal fun OverlayPermissionDialog(
    onGrant: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tm_overlay_perm_title)) },
        text = { Text(stringResource(R.string.tm_overlay_perm_desc)) },
        confirmButton = {
            Button(onClick = onGrant) {
                Text(stringResource(R.string.tm_overlay_perm_action))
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
internal fun OverlaySettingsDialog(
    prefs: OverlayPreferences,
    overlayVisible: Boolean,
    onToggleVisible: () -> Unit,
    onUpdatePrefs: (OverlayPreferences) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tm_overlay_settings_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.tm_overlay_compact), style = MaterialTheme.typography.bodyMedium)
                    androidx.compose.material3.Switch(
                        checked = prefs.compactMode,
                        onCheckedChange = { onUpdatePrefs(prefs.copy(compactMode = it)) },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.tm_overlay_pin), style = MaterialTheme.typography.bodyMedium)
                    androidx.compose.material3.Switch(
                        checked = prefs.pinned,
                        onCheckedChange = { onUpdatePrefs(prefs.copy(pinned = it)) },
                    )
                }
                Text(
                    text = "${stringResource(R.string.tm_overlay_opacity)}: ${(prefs.opacity * 100).toInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.Slider(
                    value = prefs.opacity,
                    onValueChange = { onUpdatePrefs(prefs.copy(opacity = it)) },
                    valueRange = 0.45f..1.0f,
                )
                Text(
                    text = "${stringResource(R.string.tm_overlay_width)}: ${prefs.widthDp} dp",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.Slider(
                    value = prefs.widthDp.toFloat(),
                    onValueChange = { onUpdatePrefs(prefs.copy(widthDp = it.toInt())) },
                    valueRange = 180f..420f,
                )
                if (!prefs.compactMode) {
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.tm_overlay_metrics_header),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OverlayMetric.entries.forEach { m ->
                        val checked = m in prefs.metrics
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(overlayMetricTitle(m), style = MaterialTheme.typography.bodySmall)
                            androidx.compose.material3.Checkbox(
                                checked = checked,
                                onCheckedChange = { on ->
                                    val next = if (on) prefs.metrics + m else (prefs.metrics - m).ifEmpty { prefs.metrics }
                                    onUpdatePrefs(prefs.copy(metrics = next))
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onToggleVisible()
                onDismiss()
            }) {
                Text(if (overlayVisible) stringResource(R.string.tm_overlay_hide) else stringResource(R.string.tm_overlay_show))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.tm_action_close))
            }
        },
    )
}

@Composable
internal fun AlertSettingsDialog(
    config: AlertThresholdConfig,
    onUpdate: (AlertThresholdConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tm_alerts_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.tm_alerts_master), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    androidx.compose.material3.Switch(
                        checked = config.enabled,
                        onCheckedChange = { onUpdate(config.copy(enabled = it)) },
                    )
                }
                Text(
                    text = stringResource(R.string.tm_alerts_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                AlertThresholdRow("CPU (%)", config.cpuEnabled, config.cpuPercent, 50f..98f,
                    { onUpdate(config.copy(cpuEnabled = it)) }, { onUpdate(config.copy(cpuPercent = it.toDouble())) }, config.enabled)
                AlertThresholdRow("RAM (%)", config.ramEnabled, config.ramPercent, 60f..98f,
                    { onUpdate(config.copy(ramEnabled = it)) }, { onUpdate(config.copy(ramPercent = it.toDouble())) }, config.enabled)
                AlertThresholdRow("GPU (%)", config.gpuEnabled, config.gpuPercent, 50f..98f,
                    { onUpdate(config.copy(gpuEnabled = it)) }, { onUpdate(config.copy(gpuPercent = it.toDouble())) }, config.enabled)
                AlertThresholdRow(stringResource(R.string.tm_alert_cpu_temp) + " (°C)", config.cpuTempEnabled, config.cpuTempC, 55f..100f,
                    { onUpdate(config.copy(cpuTempEnabled = it)) }, { onUpdate(config.copy(cpuTempC = it.toDouble())) }, config.enabled)
                AlertThresholdRow(stringResource(R.string.tm_alert_gpu_temp) + " (°C)", config.gpuTempEnabled, config.gpuTempC, 55f..100f,
                    { onUpdate(config.copy(gpuTempEnabled = it)) }, { onUpdate(config.copy(gpuTempC = it.toDouble())) }, config.enabled)
                AlertThresholdRow(stringResource(R.string.tm_alert_bat_temp) + " (°C)", config.batteryTempEnabled, config.batteryTempC, 36f..52f,
                    { onUpdate(config.copy(batteryTempEnabled = it)) }, { onUpdate(config.copy(batteryTempC = it.toDouble())) }, config.enabled)
                AlertThresholdRow(stringResource(R.string.tm_alert_discharge) + " (W)", config.dischargeEnabled, config.dischargeWatts, 3f..25f,
                    { onUpdate(config.copy(dischargeEnabled = it)) }, { onUpdate(config.copy(dischargeWatts = it.toDouble())) }, config.enabled)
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
private fun AlertThresholdRow(
    label: String,
    checked: Boolean,
    value: Double,
    range: ClosedFloatingPointRange<Float>,
    onCheckedChange: (Boolean) -> Unit,
    onValueChange: (Float) -> Unit,
    masterEnabled: Boolean,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("$label · ${String.format(java.util.Locale.US, "%.0f", value)}", style = MaterialTheme.typography.bodySmall)
            androidx.compose.material3.Checkbox(checked = checked, enabled = masterEnabled, onCheckedChange = onCheckedChange)
        }
        if (checked && masterEnabled) {
            androidx.compose.material3.Slider(
                value = value.toFloat().coerceIn(range.start, range.endInclusive),
                onValueChange = onValueChange,
                valueRange = range,
            )
        }
    }
}

@Composable
private fun overlayMetricTitle(metric: OverlayMetric): String = when (metric) {
    OverlayMetric.CPU -> "CPU"
    OverlayMetric.CPU_FREQ -> stringResource(R.string.tm_overlay_m_cpu_freq)
    OverlayMetric.RAM -> "RAM"
    OverlayMetric.ZRAM -> "ZRAM"
    OverlayMetric.GPU -> "GPU"
    OverlayMetric.STORAGE_IO -> stringResource(R.string.tm_perf_storage_title)
    OverlayMetric.NETWORK_RATE -> stringResource(R.string.tm_perf_network_title)
    OverlayMetric.BATTERY_POWER -> stringResource(R.string.tm_overlay_m_power)
    OverlayMetric.CPU_TEMP -> stringResource(R.string.tm_alert_cpu_temp)
    OverlayMetric.GPU_TEMP -> stringResource(R.string.tm_alert_gpu_temp)
    OverlayMetric.BATTERY_TEMP -> stringResource(R.string.tm_alert_bat_temp)
    OverlayMetric.BATTERY_LEVEL -> stringResource(R.string.tm_overlay_m_bat_level)
    OverlayMetric.UPTIME -> stringResource(R.string.tm_uptime_label)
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
