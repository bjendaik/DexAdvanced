package com.dexadvanced.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.shizuku.ShizukuStatus
import com.dexadvanced.shizuku.DexSessionScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun OverviewPage(
    host: HostContext,
    displayStatus: DisplayStatus,
    battery: BatteryStatus,
    shizuku: ShizukuStatus,
    installedSpecs: List<ModuleRegistry.Spec>,
    loadedFeatures: Map<String, ModularFeature>,
    onShizuku: () -> Unit,
    onOpenFeature: (String) -> Unit,
    onOpenForegroundModule: (ModuleRegistry.Spec) -> Unit,
    onOpenModuleCenter: () -> Unit,
    onRefresh: () -> Unit,
    withInstallPermission: (() -> Unit) -> Unit,
    refreshNonce: Int,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val unknown = stringResource(R.string.unknown_status)
    var recoveryItems by remember { mutableStateOf<List<RecoveryRegistry.Item>>(emptyList()) }
    var autoAttemptedKey by remember { mutableStateOf("") }
    LaunchedEffect(refreshNonce, shizuku) {
        val attemptKey = "$refreshNonce:$shizuku"
        val (items, changed) = withContext(Dispatchers.IO) {
            var updated = false
            if (shizuku == ShizukuStatus.READY && autoAttemptedKey != attemptKey) {
                if (com.dexadvanced.shizuku.DisplayRecoveryProvider.shouldAutoRecover(context)) {
                    if (com.dexadvanced.shizuku.DisplayRecoveryProvider.recoverIfAutoEligible(context)) {
                        updated = true
                    }
                }
                if (DexSessionScale.pending(context)) {
                    val restored = runCatching { DexSessionScale.restore(context) }.getOrDefault(false)
                    if (restored) updated = true
                }
                val initial = CoreServices.recovery().inspectAll(context)
                for (item in initial) {
                    if (item.pending() && item.recoverableNow() && !item.corrupted()
                        && item.moduleId() != com.dexadvanced.shizuku.DisplayRecoveryProvider.MODULE_ID
                        && item.moduleId() !in loadedFeatures
                    ) {
                        val outcome = CoreServices.recovery().recoverModule(context, item.moduleId())
                        if (outcome.success()) updated = true
                    }
                }
            }
            CoreServices.recovery().inspectAll(context) to updated
        }
        autoAttemptedKey = attemptKey
        recoveryItems = items
        if (changed) onRefresh()
    }
    val operation = ModulePackageChange.operation.collectAsStateWithLifecycle().value
    val busy = operation != null || ModuleInstaller.busy(context)
    var recoveryMessage by remember { mutableStateOf("") }
    var recovering by remember { mutableStateOf(false) }
    var confirmReleaseDisconnected by remember { mutableStateOf(false) }
    val showDisconnectedRelease = shizuku == ShizukuStatus.READY && (
        DexSessionScale.pending(context) ||
            com.dexadvanced.shizuku.DisplayRecoveryProvider.hasDisconnected(context)
        )

    if (confirmReleaseDisconnected) {
        AlertDialog(
            onDismissRequest = { confirmReleaseDisconnected = false },
            title = { Text(stringResource(R.string.recovery_release_disconnected_title)) },
            text = { Text(stringResource(R.string.recovery_release_disconnected_body)) },
            confirmButton = {
                TextButton(
                    enabled = !recovering,
                    onClick = {
                        confirmReleaseDisconnected = false
                        recovering = true
                        scope.launch {
                            val message = withContext(Dispatchers.IO) {
                                val parts = mutableListOf<String>()
                                if (com.dexadvanced.shizuku.DisplayRecoveryProvider.hasLocalPending(context)) {
                                    runCatching { com.dexadvanced.shizuku.DisplayRecoveryProvider.discardDisconnected(context) }
                                        .onSuccess { if (it.isNotBlank()) parts += it }
                                        .onFailure { parts += it.message.orEmpty() }
                                }
                                if (DexSessionScale.pending(context)) {
                                    val cleared = runCatching { DexSessionScale.discardDisconnected(context) }
                                        .getOrDefault(false)
                                    parts += if (cleared) {
                                        context.getString(R.string.recovery_release_disconnected_done)
                                    } else {
                                        context.getString(R.string.dex_session_scale_reconnect)
                                    }
                                }
                                parts.filter(String::isNotBlank).joinToString("\n")
                            }
                            recoveryMessage = message
                            if (message.isNotEmpty()) host.showMessage(message)
                            recovering = false
                            onRefresh()
                        }
                    },
                ) {
                    Text(stringResource(R.string.recovery_release_disconnected_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReleaseDisconnected = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    Page(stringResource(R.string.nav_overview), R.drawable.ic_dashboard) {
        if (shizuku != ShizukuStatus.READY) ShizukuPanel(shizuku, onShizuku)
        if (DexSessionScale.pending(context)) {
            Panel(stringResource(R.string.dex_session_scale_title)) {
                Text(stringResource(R.string.dex_session_scale_recovery))
                ResponsiveActionRow(Modifier.fillMaxWidth()) {
                    OutlinedButton(enabled = !recovering && shizuku == ShizukuStatus.READY, onClick = {
                        scope.launch {
                            recovering = true
                            val restored = withContext(Dispatchers.IO) {
                                runCatching { DexSessionScale.restore(context) }.getOrDefault(false)
                            }
                            recovering = false
                            host.showMessage(context.getString(if (restored) R.string.dex_session_scale_restored
                                else R.string.dex_session_scale_reconnect))
                            onRefresh()
                        }
                    }) { Text(stringResource(R.string.dex_session_scale_stop)) }
                    if (shizuku == ShizukuStatus.READY) {
                        TextButton(enabled = !recovering, onClick = { confirmReleaseDisconnected = true }) {
                            Text(stringResource(R.string.recovery_release_disconnected))
                        }
                    }
                }
            }
        }
        if ("displaycontrol" !in loadedFeatures && "phonemirror" !in loadedFeatures) {
            val screenPower = DexScreenOffService.statusFlow.collectAsStateWithLifecycle().value
            if (screenPower.enabled || DexScreenOffService.isEnabled(context)) {
                Panel(stringResource(R.string.orphan_screen_power_title)) {
                    Text(stringResource(R.string.orphan_screen_power_message))
                    OutlinedButton(onClick = {
                        DexScreenOffService.setEnabled(context, false)
                        onRefresh()
                    }) { Text(stringResource(R.string.orphan_screen_power_disable)) }
                }
            }
        }
        if (recoveryItems.isNotEmpty()) {
            Panel(stringResource(R.string.recovery_center_title)) {
                Text(stringResource(R.string.recovery_pending_warning), color = MaterialTheme.colorScheme.error)
                for (item in recoveryItems) {
                    StatusLine("${item.title()} (${item.moduleId()})", item.detail())
                    Text(item.manualHint(), style = MaterialTheme.typography.bodySmall)
                }
                if (recoveryMessage.isNotEmpty()) {
                    Text(recoveryMessage, style = MaterialTheme.typography.bodySmall)
                }
                ResponsiveActionRow(Modifier.fillMaxWidth()) {
                    Button(
                        enabled = !recovering,
                        onClick = {
                            recovering = true
                            scope.launch {
                                val outcomes = withContext(Dispatchers.IO) { CoreServices.recovery().recoverAll(context) }
                                recoveryMessage = outcomes.joinToString("\n") { "${it.moduleId()}: ${it.message()}" }
                                recovering = false
                                onRefresh()
                            }
                        },
                    ) {
                        Text(stringResource(R.string.recovery_run_all))
                    }
                    if (showDisconnectedRelease && recoveryItems.any { it.moduleId() == com.dexadvanced.shizuku.DisplayRecoveryProvider.MODULE_ID }) {
                        OutlinedButton(
                            enabled = !recovering,
                            onClick = { confirmReleaseDisconnected = true },
                        ) {
                            Text(stringResource(R.string.recovery_release_disconnected))
                        }
                    }
                }
            }
        }

        PairedPanels(
            first = {
                Panel(stringResource(R.string.nav_display)) {
                    StatusLine(
                        stringResource(R.string.phone_display),
                        displayStatus.phone?.refreshLabel ?: unknown,
                        stringResource(R.string.tip_overview_phone),
                    )
                    if (displayStatus.external.isEmpty()) {
                        StatusLine(
                            stringResource(R.string.external_display),
                            unknown,
                            stringResource(R.string.tip_overview_external),
                        )
                    } else {
                        displayStatus.external.forEach { external ->
                            StatusLine(
                                "${external.name} · #${external.id}",
                                "${external.resolution} · ${external.refreshLabel ?: unknown}",
                                stringResource(R.string.tip_overview_external),
                            )
                        }
                    }
                }
            },
            second = {
                Panel(stringResource(R.string.battery_charging)) {
                    StatusLine(
                        stringResource(R.string.battery_level),
                        battery.percentLabel ?: unknown,
                        stringResource(R.string.tip_overview_battery),
                    )
                    StatusLine(
                        stringResource(R.string.charging_status),
                        stringResource(battery.state),
                        stringResource(R.string.tip_overview_battery),
                    )
                }
            },
        )

        if (shizuku == ShizukuStatus.READY) ShizukuPanel(shizuku, onShizuku)

        val experimental = ExperimentalMode.enabled(context)
        val installedIds = remember(installedSpecs, refreshNonce) { installedSpecs.map { it.id }.toSet() }
        val missingMigrationIds = remember(installedIds, refreshNonce) {
            if (LegacyUpgradeMigration.isPending(context, installedIds)) {
                LegacyUpgradeMigration.missingModules(installedIds)
            } else {
                emptyList()
            }
        }
        if (missingMigrationIds.isNotEmpty()) {
            val batchOp = operation?.takeIf { it.action == ModulePackageChange.Action.INSTALL && it.moduleId == null }
            val moduleNames = missingMigrationIds.mapNotNull { ModuleRegistry.find(context, it)?.title(context) }
                .joinToString(stringResource(R.string.module_updates_separator))
            val hasPendingRecovery = recoveryItems.isNotEmpty() || DexSessionScale.pending(context)
            Panel(stringResource(R.string.migration_title), R.drawable.ic_menu) {
                Text(stringResource(R.string.migration_body, missingMigrationIds.size))
                Text(stringResource(R.string.migration_modules_list, moduleNames), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.migration_shizuku_status, shizuku.getLabel(context)), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(if (hasPendingRecovery) R.string.migration_recovery_pending else R.string.migration_recovery_clear),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasPendingRecovery) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ResponsiveActionRow(Modifier.fillMaxWidth()) {
                    Button(
                        enabled = !busy,
                        onClick = {
                            withInstallPermission {
                                ModuleInstaller.installBatch(context, missingMigrationIds)
                                onRefresh()
                            }
                        },
                    ) {
                        val idleText = stringResource(R.string.migration_install_all, missingMigrationIds.size)
                        if (batchOp == null) Text(idleText) else OperationLabel(R.string.module_install, batchOp)
                    }
                    CancelPackageOperation(batchOp)
                    OutlinedButton(enabled = !busy, onClick = onOpenModuleCenter) {
                        Text(stringResource(R.string.migration_choose_individually))
                    }
                    TextButton(enabled = !busy, onClick = {
                        LegacyUpgradeMigration.dismiss(context)
                        onRefresh()
                    }) {
                        Text(stringResource(R.string.migration_dismiss))
                    }
                }
            }
        }
        val visibleSpecs = ModuleRegistry.visibleSpecs(context).filter { spec ->
            ModuleRegistry.isVisibleInCatalog(spec, spec.releaseState(), experimental, spec.id in installedIds)
        }
        Panel(stringResource(R.string.nav_modules)) {
            Text(stringResource(R.string.overview_installed_summary, installedSpecs.size, visibleSpecs.size))
            if (installedSpecs.isEmpty()) {
                Text(stringResource(R.string.overview_no_modules), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onOpenModuleCenter) { Text(stringResource(R.string.overview_open_modules)) }
            }
        }

        // Only installed & supported modules appear in Overview.
        for (spec in installedSpecs) {
            val feature = loadedFeatures[spec.id]
            if (spec.activityClass == null && feature != null && feature.isSupported(context)) {
                val card = feature.buildOverviewCard(host, shizuku)
                if (card != null) {
                    Panel(card.title) {
                        for (line in card.lines) {
                            StatusLine(line.label, line.value, line.tooltip)
                        }
                        card.statusText?.let { Text(it) }
                        ResponsiveActionRow(Modifier.fillMaxWidth()) {
                            val primaryAction = card.onPrimaryAction
                            val primaryLabel = card.primaryActionLabel
                            if (primaryAction != null && primaryLabel != null) {
                                val btn: @Composable () -> Unit = {
                                    OutlinedButton(onClick = primaryAction, enabled = card.primaryActionEnabled) {
                                        Text(primaryLabel)
                                    }
                                }
                                val tip = card.primaryActionTooltip
                                if (tip != null) HoverTooltip(tip) { btn() } else btn()
                            }
                            card.openPageLabel?.let { openLabel ->
                                OutlinedButton(onClick = { onOpenFeature(spec.id) }) {
                                    Text(openLabel)
                                }
                            }
                        }
                    }
                }
            } else if (spec.activityClass != null) {
                Panel(spec.title(context)) {
                    Text(spec.description(context), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { onOpenForegroundModule(spec) }) {
                        Text(stringResource(R.string.module_open))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ShizukuPanel(status: ShizukuStatus, onShizuku: () -> Unit) {
    HoverTooltip(stringResource(R.string.tip_overview_shizuku)) {
        Panel(stringResource(R.string.shizuku_label), modifier = Modifier.tourAnchor("shizuku")) {
            Text(stringResource(status.labelRes))
            val actionLabel = when (status) {
                ShizukuStatus.READY -> null
                ShizukuStatus.PERMISSION_NEEDED -> R.string.grant_shizuku
                else -> R.string.setup_shizuku
            }
            if (actionLabel != null) {
                OutlinedButton(onShizuku) { Text(stringResource(actionLabel)) }
            }
        }
    }
}
