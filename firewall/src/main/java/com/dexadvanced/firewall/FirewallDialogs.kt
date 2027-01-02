package com.dexadvanced.firewall

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
    var customMinutesText by remember { mutableStateOf("45") }
    var customError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_temp_dialog_title, app.label), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.fw_temp_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(15) },
                        label = { Text(stringResource(R.string.fw_dur_15m)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(30) },
                        label = { Text(stringResource(R.string.fw_dur_30m)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(60) },
                        label = { Text(stringResource(R.string.fw_dur_1h)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(180) },
                        label = { Text(stringResource(R.string.fw_dur_3h)) },
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onApplyDuration(null) },
                        label = { Text(stringResource(R.string.fw_dur_manual)) },
                    )
                }

                HorizontalDivider()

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
 * Dialog managing Firewall Profiles (create, rename, edit apps, duplicate, delete, apply, return to default).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfilesManagerDialog(
    store: FirewallStoreState,
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onEditApps: (FirewallProfile) -> Unit,
    onDuplicate: (String) -> Unit,
    onDelete: (String) -> Unit,
    onApply: (String?) -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    var renamingProfile by remember { mutableStateOf<FirewallProfile?>(null) }
    var renameText by remember { mutableStateOf("") }

    if (renamingProfile != null) {
        val target = renamingProfile!!
        AlertDialog(
            onDismissRequest = { renamingProfile = null },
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
                    onClick = {
                        onRename(target.id, renameText.trim())
                        renamingProfile = null
                    },
                ) {
                    Text(stringResource(R.string.fw_action_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingProfile = null }) {
                    Text(stringResource(R.string.fw_action_cancel))
                }
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_profile_manager_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(48) },
                        singleLine = true,
                        label = { Text(stringResource(R.string.fw_profile_name_hint)) },
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        enabled = newName.trim().isNotEmpty(),
                        onClick = {
                            onCreate(newName.trim())
                            newName = ""
                        },
                    ) {
                        Text(stringResource(R.string.fw_action_create))
                    }
                }

                // Default (no active profile) option.
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.fw_profile_default),
                            fontWeight = if (store.activeProfileId == null) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        if (store.activeProfileId == null) {
                            Text(
                                text = stringResource(R.string.fw_profile_active_tag),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        } else {
                            TextButton(onClick = { onApply(null) }) {
                                Text(stringResource(R.string.fw_action_apply))
                            }
                        }
                    }
                }

                if (store.profiles.isEmpty()) {
                    Text(
                        text = stringResource(R.string.fw_profile_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                store.profiles.forEach { profile ->
                    val isActive = store.activeProfileId == profile.id
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = profile.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = stringResource(R.string.fw_profile_app_count, profile.blockedPackages.size),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (isActive) {
                                    Text(
                                        text = stringResource(R.string.fw_profile_active_tag),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (!isActive) {
                                    TextButton(onClick = { onApply(profile.id) }) {
                                        Text(stringResource(R.string.fw_action_apply))
                                    }
                                }
                                TextButton(onClick = { onEditApps(profile) }) {
                                    Text(stringResource(R.string.fw_action_edit_apps))
                                }
                                TextButton(onClick = {
                                    renameText = profile.name
                                    renamingProfile = profile
                                }) {
                                    Text(stringResource(R.string.fw_action_rename))
                                }
                                TextButton(onClick = { onDuplicate(profile.id) }) {
                                    Text(stringResource(R.string.fw_action_duplicate))
                                }
                                TextButton(onClick = { onDelete(profile.id) }) {
                                    Text(
                                        text = stringResource(R.string.fw_action_delete),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_close))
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
                                onCheckedChange = { isChecked ->
                                    selected = if (isChecked) selected + app.packageName else selected - app.packageName
                                },
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    app.packageName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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

/**
 * Samsung Modes and Routines integration dialog managing Android Dynamic Shortcuts.
 */
@Composable
internal fun ModesRoutinesDialog(
    state: FirewallUiState,
    onDismiss: () -> Unit,
    onUpdateConfig: ((RoutineIntegrationConfig) -> RoutineIntegrationConfig) -> Unit,
) {
    val cfg = state.store.routineConfig

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fw_routines_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.fw_routines_compat_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!state.shortcutAvailable) {
                    Text(
                        text = stringResource(R.string.fw_routines_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.fw_routines_published_count, state.publishedShortcutCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                RoutineToggleRow(
                    label = stringResource(R.string.fw_routines_master_enable),
                    checked = cfg.enabled,
                    enabled = state.shortcutAvailable,
                    onCheckedChange = { enabled -> onUpdateConfig { it.copy(enabled = enabled) } },
                )
                HorizontalDivider()

                RoutineToggleRow(
                    label = stringResource(R.string.fw_shortcut_enable_long),
                    checked = cfg.allowEnableResume,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowEnableResume = v) } },
                )
                RoutineToggleRow(
                    label = stringResource(R.string.fw_shortcut_pause_long),
                    checked = cfg.allowPause,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowPause = v) } },
                )
                RoutineToggleRow(
                    label = stringResource(R.string.fw_shortcut_prev_long),
                    checked = cfg.allowRestorePrevious,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowRestorePrevious = v) } },
                )
                RoutineToggleRow(
                    label = stringResource(R.string.fw_shortcut_restore_long),
                    checked = cfg.allowRestoreAll,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowRestoreAll = v) } },
                )

                if (state.store.profiles.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.fw_routines_profiles_header),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    state.store.profiles.forEach { profile ->
                        val enabledForProfile = profile.id in cfg.enabledProfileIds
                        RoutineToggleRow(
                            label = profile.name,
                            checked = enabledForProfile,
                            enabled = cfg.enabled && state.shortcutAvailable,
                            onCheckedChange = { v ->
                                onUpdateConfig { c ->
                                    c.copy(
                                        enabledProfileIds = if (v) c.enabledProfileIds + profile.id
                                        else c.enabledProfileIds - profile.id,
                                    )
                                }
                            },
                        )
                    }
                }

                HorizontalDivider()
                Text(
                    text = stringResource(R.string.fw_routines_end_guide),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.fw_action_close))
            }
        },
    )
}

@Composable
private fun RoutineToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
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
        RoutineActionType.APPLY_PROFILE -> {
            val name = store.profiles.firstOrNull { it.id == pending.profileId }?.name ?: pending.profileId.orEmpty()
            stringResource(R.string.fw_shortcut_profile_long, name)
        }
        RoutineActionType.ENABLE_RESUME -> stringResource(R.string.fw_shortcut_enable_long)
        RoutineActionType.PAUSE -> stringResource(R.string.fw_shortcut_pause_long)
        RoutineActionType.RESTORE_PREVIOUS_PROFILE -> stringResource(R.string.fw_shortcut_prev_long)
        RoutineActionType.RESTORE_ALL -> stringResource(R.string.fw_shortcut_restore_long)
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
