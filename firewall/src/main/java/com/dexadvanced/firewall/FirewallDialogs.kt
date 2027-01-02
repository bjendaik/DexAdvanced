package com.dexadvanced.firewall

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Duration picker dialog for temporary per-app blocking (`15m`, `30m`, `1h`, `3h`, custom, or manual).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DurationPickerDialog(
    app: FirewallAppEntry,
    isActiveTempBlock: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onDismiss: () -> Unit,
    onApplyDuration: (Int?) -> Unit,
    onUnblockNow: () -> Unit,
) {
    var customMinutesText by remember { mutableStateOf("") }
    var customError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_temp_dialog_title, app.label), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.fw_temp_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val presetTip = stringResource(R.string.fw_tip_temp_preset)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tooltip(presetTip) {
                        FilterChip(
                            selected = false,
                            onClick = { onApplyDuration(TempBlockDuration.MIN_15.minutes) },
                            label = { Text(stringResource(R.string.fw_dur_15m)) },
                        )
                    }
                    tooltip(presetTip) {
                        FilterChip(
                            selected = false,
                            onClick = { onApplyDuration(TempBlockDuration.MIN_30.minutes) },
                            label = { Text(stringResource(R.string.fw_dur_30m)) },
                        )
                    }
                    tooltip(presetTip) {
                        FilterChip(
                            selected = false,
                            onClick = { onApplyDuration(TempBlockDuration.HOUR_1.minutes) },
                            label = { Text(stringResource(R.string.fw_dur_1h)) },
                        )
                    }
                    tooltip(presetTip) {
                        FilterChip(
                            selected = false,
                            onClick = { onApplyDuration(TempBlockDuration.HOUR_3.minutes) },
                            label = { Text(stringResource(R.string.fw_dur_3h)) },
                        )
                    }
                    tooltip(stringResource(R.string.fw_tip_temp_manual)) {
                        FilterChip(
                            selected = false,
                            onClick = { onApplyDuration(null) },
                            label = { Text(stringResource(R.string.fw_dur_manual)) },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = customMinutesText,
                        onValueChange = { input ->
                            customMinutesText = input.filter { it.isDigit() }.take(5)
                            customError = false
                        },
                        singleLine = true,
                        isError = customError,
                        label = { Text(stringResource(R.string.fw_dur_custom_label)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    tooltip(stringResource(R.string.fw_tip_temp_custom_apply)) {
                        Button(
                            onClick = {
                                val mins = customMinutesText.toIntOrNull()
                                if (mins == null || !FirewallRulePolicy.isValidCustomDuration(mins)) {
                                    customError = true
                                } else {
                                    onApplyDuration(mins)
                                }
                            },
                        ) {
                            Text(stringResource(R.string.fw_action_apply))
                        }
                    }
                }
                if (customError) {
                    Text(
                        text = stringResource(
                            R.string.fw_dur_custom_error,
                            FirewallRulePolicy.MIN_CUSTOM_MINUTES,
                            FirewallRulePolicy.MAX_CUSTOM_MINUTES,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            if (isActiveTempBlock || app.networkState == NetworkAccessState.BLOCKED) {
                tooltip(stringResource(R.string.fw_tip_temp_unblock_now)) {
                    TextButton(onClick = onUnblockNow) {
                        Text(stringResource(R.string.fw_action_unblock_now))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_cancel))
            }
        },
    )
}

/**
 * Rename dialog invoked from the dedicated Firewall Profiles layout.
 */
@Composable
internal fun RenameProfileDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var renameText by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_profile_rename_title)) },
        text = {
            OutlinedTextField(
                value = renameText,
                onValueChange = { renameText = it.take(48) },
                singleLine = true,
                label = { Text(stringResource(R.string.fw_profile_name_hint)) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                enabled = renameText.trim().isNotEmpty(),
                onClick = { onSave(renameText.trim()) },
            ) {
                Text(stringResource(R.string.fw_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_cancel))
            }
        },
    )
}

/**
 * Searchable multi-select dialog to edit which unprotected apps belong to a Firewall Profile.
 */
@Composable
internal fun ProfileAppPickerDialog(
    profile: FirewallProfile,
    apps: List<FirewallAppEntry>,
    onDismiss: () -> Unit,
    onSave: (Set<String>) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember(profile.id) { mutableStateOf(profile.blockedPackages) }
    val selectableApps = remember(apps, query) {
        val q = query.trim().lowercase()
        apps.filter { app ->
            !app.isProtected && (q.isEmpty() ||
                app.label.lowercase().contains(q) ||
                app.packageName.lowercase().contains(q))
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_profile_edit_apps_title, profile.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.fw_search_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    selectableApps.forEach { app ->
                        val checked = app.packageName in selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selected = if (checked) selected - app.packageName else selected + app.packageName
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { c ->
                                    selected = if (c) selected + app.packageName else selected - app.packageName
                                },
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = app.packageName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(selected) }) {
                Text(stringResource(R.string.fw_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_cancel))
            }
        },
    )
}

/** Confirmation prompt shown when an external/unverified routine Intent cannot execute silently. */
@Composable
internal fun RoutineConfirmationDialog(
    pending: PendingRoutineConfirmation,
    store: FirewallStoreState,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val actionLabel = when (pending.actionType) {
        RoutineActionType.FIREWALL -> when (pending.phase) {
            RoutineEventPhase.START -> stringResource(R.string.fw_shortcut_firewall_on_long)
            RoutineEventPhase.STOP -> stringResource(R.string.fw_shortcut_firewall_off_long)
        }
        RoutineActionType.PROFILE -> {
            val name = store.profiles.firstOrNull { it.id == pending.profileId }?.name ?: pending.profileId.orEmpty()
            when (pending.phase) {
                RoutineEventPhase.START -> stringResource(R.string.fw_shortcut_profile_on_long, name)
                RoutineEventPhase.STOP -> stringResource(R.string.fw_shortcut_profile_off_long, name)
            }
        }
        RoutineActionType.DNS -> {
            val preset = PrivateDnsPreset.fromKey(pending.dnsKey) ?: PrivateDnsPreset.CUSTOM
            val label = dnsPresetDisplayName(preset)
            when (pending.phase) {
                RoutineEventPhase.START -> stringResource(R.string.fw_shortcut_dns_on_long, label)
                RoutineEventPhase.STOP -> stringResource(R.string.fw_shortcut_dns_off_long, label)
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_routine_confirm_title)) },
        text = { Text(stringResource(R.string.fw_routine_confirm_body, actionLabel, pending.reason)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(R.string.fw_action_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_cancel))
            }
        },
    )
}

@Composable
internal fun dnsPresetDisplayName(preset: PrivateDnsPreset): String = when (preset) {
    PrivateDnsPreset.OFF -> stringResource(R.string.fw_dns_preset_off)
    PrivateDnsPreset.AUTOMATIC -> stringResource(R.string.fw_dns_preset_auto)
    PrivateDnsPreset.CLOUDFLARE -> stringResource(R.string.fw_dns_preset_cloudflare)
    PrivateDnsPreset.GOOGLE -> stringResource(R.string.fw_dns_preset_google)
    PrivateDnsPreset.ADGUARD -> stringResource(R.string.fw_dns_preset_adguard)
    PrivateDnsPreset.QUAD9 -> stringResource(R.string.fw_dns_preset_quad9)
    PrivateDnsPreset.NEXTDNS -> stringResource(R.string.fw_dns_preset_nextdns)
    PrivateDnsPreset.CUSTOM -> stringResource(R.string.fw_dns_preset_custom)
}

/**
 * Material 3 dialog for configuring System Private DNS or per-profile Private DNS.
 * Never mutates settings on selection — requires explicit tap on Apply / Save.
 */
@Composable
internal fun PrivateDnsPickerDialog(
    title: String,
    initialConfig: PrivateDnsConfig?,
    allowUnchanged: Boolean,
    statusText: String?,
    statusIsError: Boolean,
    showRestoreButton: Boolean,
    isBusy: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onDismiss: () -> Unit,
    onApply: (PrivateDnsConfig?) -> Unit,
    onRestorePrevious: (() -> Unit)? = null,
    excludeOff: Boolean = false,
) {
    // null represents "Do not change DNS" (profile mode only).
    var selectedPreset by remember(initialConfig, allowUnchanged) {
        mutableStateOf(
            if (allowUnchanged) initialConfig?.preset
            else (initialConfig?.preset ?: PrivateDnsPreset.AUTOMATIC),
        )
    }
    var customHost by remember(initialConfig) {
        mutableStateOf(initialConfig?.customHostname.orEmpty())
    }
    var validationError by remember { mutableStateOf(false) }

    val allPresets = remember(excludeOff) {
        if (excludeOff) PrivateDnsPreset.entries.filterNot { it == PrivateDnsPreset.OFF }
        else PrivateDnsPreset.entries
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.fw_dns_scope_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!statusText.isNullOrBlank()) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }

                if (allowUnchanged) {
                    DnsRadioRow(
                        label = stringResource(R.string.fw_dns_profile_unchanged),
                        subtitle = null,
                        selected = selectedPreset == null,
                        onClick = {
                            selectedPreset = null
                            validationError = false
                        },
                    )
                }

                allPresets.forEach { preset ->
                    DnsRadioRow(
                        label = dnsPresetDisplayName(preset),
                        subtitle = preset.fixedHostname,
                        selected = selectedPreset == preset,
                        onClick = {
                            selectedPreset = preset
                            validationError = false
                        },
                    )
                }

                val activePreset = selectedPreset
                if (activePreset != null && activePreset.requiresCustomHost) {
                    val isNextDns = activePreset == PrivateDnsPreset.NEXTDNS
                    OutlinedTextField(
                        value = customHost,
                        onValueChange = {
                            customHost = it.take(253)
                            validationError = false
                        },
                        singleLine = true,
                        isError = validationError,
                        label = {
                            Text(
                                stringResource(
                                    if (isNextDns) R.string.fw_dns_nextdns_hint
                                    else R.string.fw_dns_custom_hint,
                                ),
                            )
                        },
                        supportingText = {
                            if (validationError) {
                                Text(
                                    stringResource(
                                        if (isNextDns) R.string.fw_dns_nextdns_error
                                        else R.string.fw_dns_custom_error,
                                    ),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            } else {
                                Text(
                                    stringResource(
                                        if (isNextDns) R.string.fw_dns_nextdns_helper
                                        else R.string.fw_dns_custom_helper,
                                    ),
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    )
                }

                if (showRestoreButton && onRestorePrevious != null) {
                    tooltip(stringResource(R.string.fw_tip_dns_restore)) {
                        TextButton(
                            enabled = !isBusy,
                            onClick = onRestorePrevious,
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            Text(stringResource(R.string.fw_dns_action_restore_previous))
                        }
                    }
                }
            }
        },
        confirmButton = {
            tooltip(stringResource(if (allowUnchanged) R.string.fw_tip_dns_save_profile else R.string.fw_tip_dns_apply)) {
                Button(
                    enabled = !isBusy,
                    onClick = {
                        val preset = selectedPreset
                        if (preset == null) {
                            onApply(null)
                            return@Button
                        }
                        val cfg = PrivateDnsConfig(preset, customHost.trim().lowercase())
                        if (PrivateDnsPolicy.resolveConfig(cfg) == null) {
                            validationError = true
                        } else {
                            onApply(cfg)
                        }
                    },
                ) {
                    Text(stringResource(if (allowUnchanged) R.string.fw_action_save else R.string.fw_action_apply))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_cancel))
            }
        },
    )
}

@Composable
private fun DnsRadioRow(
    label: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(
            selected = selected,
            onClick = onClick,
        )
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Extended System Private DNS dialog (DEV11):
 * - Default DNS row (opens DEV10 8-option picker)
 * - Automatic by foreground app toggle + short description
 * - App rules section with "+ Add" button, app icon/label/DNS/delete icon
 * - Footer restore hint + explicit Restore previous DNS action
 */
@Composable
internal fun SystemPrivateDnsDialog(
    state: FirewallUiState,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onDismiss: () -> Unit,
    onSelectDefaultDns: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onAddRuleClick: () -> Unit,
    onEditRuleDns: (AutoDnsRule) -> Unit,
    onDeleteRule: (AutoDnsRule) -> Unit,
    onResumeExternal: () -> Unit,
    onRestorePrevious: () -> Unit,
) {
    val autoCfg = state.store.autoDnsConfig
    val monitor = state.autoDnsMonitor
    val dns = state.dnsState
    val defaultDnsLabel = autoCfg.defaultDnsConfig?.let { dnsPresetDisplayName(it.preset) }
        ?: if (dns.mode != null) dnsPresetDisplayName(dns.effectivePreset)
        else stringResource(R.string.fw_state_unverified)

    val statusText = when (dns.verificationState) {
        PrivateDnsVerificationState.VERIFIED_ACTIVE -> stringResource(R.string.fw_dns_status_verified)
        PrivateDnsVerificationState.WRITTEN_UNVERIFIED -> stringResource(R.string.fw_dns_status_written_unverified)
        PrivateDnsVerificationState.FAILED_CONNECTIVITY -> stringResource(R.string.fw_dns_status_failed)
        PrivateDnsVerificationState.PERMISSION_DENIED -> stringResource(R.string.fw_dns_status_permission_denied)
        PrivateDnsVerificationState.UNKNOWN -> null
    }
    val statusIsError = dns.verificationState == PrivateDnsVerificationState.FAILED_CONNECTIVITY ||
        dns.verificationState == PrivateDnsVerificationState.PERMISSION_DENIED

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_dns_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.fw_auto_dns_scope_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (!statusText.isNullOrBlank()) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }

                // Default DNS row.
                tooltip(stringResource(R.string.fw_tip_dns_default)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.dnsBusy, onClick = onSelectDefaultDns)
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.fw_auto_dns_default_label),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = defaultDnsLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        androidx.compose.material3.Icon(
                            painter = androidx.compose.ui.res.painterResource(R.drawable.ic_fw_chevron),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                androidx.compose.material3.HorizontalDivider()

                // Auto-by-app toggle.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.fw_auto_dns_toggle_label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = stringResource(R.string.fw_auto_dns_toggle_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    tooltip(stringResource(R.string.fw_tip_auto_dns_toggle)) {
                        androidx.compose.material3.Switch(
                            checked = autoCfg.enabled,
                            enabled = !state.dnsBusy && dns.verificationState != PrivateDnsVerificationState.PERMISSION_DENIED,
                            onCheckedChange = onToggleAuto,
                        )
                    }
                }

                if (autoCfg.enabled && monitor.pausedByExternalChange) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.fw_auto_dns_paused_external),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        tooltip(stringResource(R.string.fw_tip_auto_dns_resume)) {
                            TextButton(onClick = onResumeExternal, enabled = !state.dnsBusy) {
                                Text(stringResource(R.string.fw_auto_dns_action_resume))
                            }
                        }
                    }
                } else if (autoCfg.enabled && monitor.backend == AutoDnsMonitorState.BACKEND_UNSUPPORTED) {
                    Text(
                        text = stringResource(R.string.fw_auto_dns_unsupported, monitor.lastError.ifBlank { "atm_unavailable" }),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (autoCfg.enabled) {
                    androidx.compose.material3.HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.fw_auto_dns_rules_header),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        tooltip(stringResource(R.string.fw_tip_auto_dns_add)) {
                            TextButton(
                                onClick = onAddRuleClick,
                                enabled = !state.dnsBusy && autoCfg.rules.size < AutoDnsConfig.MAX_RULES,
                            ) {
                                Text(stringResource(R.string.fw_auto_dns_action_add))
                            }
                        }
                    }

                    if (autoCfg.rules.isEmpty()) {
                        Text(
                            text = stringResource(R.string.fw_auto_dns_rules_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        autoCfg.rules.forEach { rule ->
                            AutoDnsRuleRow(
                                rule = rule,
                                enabled = !state.dnsBusy,
                                tooltip = tooltip,
                                onEditDns = { onEditRuleDns(rule) },
                                onDelete = { onDeleteRule(rule) },
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.fw_auto_dns_exit_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (state.store.dnsJournal.canRestorePrevious) {
                    tooltip(stringResource(R.string.fw_tip_dns_restore)) {
                        TextButton(
                            enabled = !state.dnsBusy,
                            onClick = onRestorePrevious,
                        ) {
                            Text(stringResource(R.string.fw_dns_action_restore_previous))
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_close))
            }
        },
    )
}

@Composable
private fun AutoDnsRuleRow(
    rule: AutoDnsRule,
    enabled: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onEditDns: () -> Unit,
    onDelete: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var icon by remember(rule.packageName, rule.userId) {
        mutableStateOf(FirewallController.cachedIcon(rule.packageName))
    }
    androidx.compose.runtime.LaunchedEffect(rule.packageName, rule.userId) {
        if (icon == null) {
            icon = FirewallController.loadIconIfNeeded(ctx, rule.packageName, rule.userId)
        }
    }
    val dnsName = dnsPresetDisplayName(rule.dnsConfig.preset)

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
            tooltip(stringResource(R.string.fw_tip_auto_dns_edit_rule)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled, onClick = onEditDns)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val loaded = icon
                    if (loaded != null) {
                        androidx.compose.foundation.Image(
                            bitmap = loaded,
                            contentDescription = null,
                            modifier = androidx.compose.ui.Modifier
                                .padding(end = 10.dp)
                                .then(androidx.compose.ui.Modifier.heightIn(min = 28.dp, max = 28.dp).width(28.dp)),
                        )
                    } else {
                        androidx.compose.foundation.layout.Box(
                            modifier = Modifier
                                .padding(end = 10.dp)
                                .width(28.dp)
                                .heightIn(min = 28.dp, max = 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = rule.label.firstOrNull()?.uppercase() ?: "?",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        val title = if (rule.userId != 0) "${rule.label} (User ${rule.userId})" else rule.label
                        Text(
                            text = title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = dnsName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        tooltip(stringResource(R.string.fw_tip_auto_dns_delete_rule)) {
            androidx.compose.material3.IconButton(onClick = onDelete, enabled = enabled) {
                androidx.compose.material3.Icon(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_fw_close),
                    contentDescription = stringResource(R.string.fw_action_delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Searchable app picker invoked from "+ Add" inside the System Private DNS dialog.
 */
@Composable
internal fun AutoDnsAppPickerDialog(
    apps: List<FirewallAppEntry>,
    onDismiss: () -> Unit,
    onPickApp: (FirewallAppEntry) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        apps.filter { app ->
            app.holdsInternetPermission && (q.isEmpty() ||
                app.label.lowercase().contains(q) ||
                app.packageName.lowercase().contains(q))
        }.sortedBy { it.label.lowercase() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_auto_dns_pick_app_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.fw_search_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (filtered.isEmpty()) {
                        Text(
                            text = stringResource(R.string.fw_apps_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        filtered.forEach { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPickApp(app) }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    val labelText = when (app.userBadge) {
                                        UserProfileBadge.SECURE_FOLDER -> "${app.label} (Secure Folder)"
                                        UserProfileBadge.WORK_PROFILE -> "${app.label} (Work)"
                                        UserProfileBadge.CLONE_OR_SECONDARY -> "${app.label} (User ${app.userId})"
                                        UserProfileBadge.PRIMARY -> app.label
                                    }
                                    Text(
                                        text = labelText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = app.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_cancel))
            }
        },
    )
}
