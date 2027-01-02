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
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(TempBlockDuration.MIN_15.minutes) },
                        label = { Text(stringResource(R.string.fw_dur_15m)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(TempBlockDuration.MIN_30.minutes) },
                        label = { Text(stringResource(R.string.fw_dur_30m)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(TempBlockDuration.HOUR_1.minutes) },
                        label = { Text(stringResource(R.string.fw_dur_1h)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(TempBlockDuration.HOUR_3.minutes) },
                        label = { Text(stringResource(R.string.fw_dur_3h)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(null) },
                        label = { Text(stringResource(R.string.fw_dur_manual)) },
                    )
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
                TextButton(onClick = onUnblockNow) {
                    Text(stringResource(R.string.fw_action_unblock_now))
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
