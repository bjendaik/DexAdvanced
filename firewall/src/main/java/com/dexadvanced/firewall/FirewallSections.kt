package com.dexadvanced.firewall

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Dedicated full-screen section layout for Firewall Profiles (phone: 1 col, Samsung DeX: 2 cols).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfilesLayout(
    store: FirewallStoreState,
    isWide: Boolean,
    borderColor: Color,
    isBusy: Boolean,
    onCreate: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onEditApps: (FirewallProfile) -> Unit,
    onDuplicate: (String) -> Unit,
    onDelete: (String) -> Unit,
    onApply: (String?) -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    var renamingProfile by remember { mutableStateOf<FirewallProfile?>(null) }

    renamingProfile?.let { target ->
        RenameProfileDialog(
            initialName = target.name,
            onDismiss = { renamingProfile = null },
            onSave = { updatedName ->
                onRename(target.id, updatedName)
                renamingProfile = null
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Create profile card.
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, borderColor),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_fw_profile),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.fw_profile_manager_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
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
                        enabled = !isBusy && newName.trim().isNotEmpty(),
                        onClick = {
                            onCreate(newName.trim())
                            newName = ""
                        },
                    ) {
                        Text(stringResource(R.string.fw_action_create))
                    }
                }
            }
        }

        // Profiles list card (Default + custom profiles).
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, borderColor),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                DefaultProfileItemCard(
                    isActive = store.activeProfileId == null,
                    borderColor = borderColor,
                    enabled = !isBusy,
                    onApply = { onApply(null) },
                )

                if (store.profiles.isEmpty()) {
                    Text(
                        text = stringResource(R.string.fw_profile_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (isWide) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        store.profiles.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(24.dp),
                            ) {
                                pair.forEach { profile ->
                                    Box(Modifier.weight(1f)) {
                                        ProfileItemCard(
                                            profile = profile,
                                            isActive = store.activeProfileId == profile.id,
                                            borderColor = borderColor,
                                            enabled = !isBusy,
                                            onApply = { onApply(profile.id) },
                                            onEditApps = { onEditApps(profile) },
                                            onRename = { renamingProfile = profile },
                                            onDuplicate = { onDuplicate(profile.id) },
                                            onDelete = { onDelete(profile.id) },
                                        )
                                    }
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        store.profiles.forEach { profile ->
                            ProfileItemCard(
                                profile = profile,
                                isActive = store.activeProfileId == profile.id,
                                borderColor = borderColor,
                                enabled = !isBusy,
                                onApply = { onApply(profile.id) },
                                onEditApps = { onEditApps(profile) },
                                onRename = { renamingProfile = profile },
                                onDuplicate = { onDuplicate(profile.id) },
                                onDelete = { onDelete(profile.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DefaultProfileItemCard(
    isActive: Boolean,
    borderColor: Color,
    enabled: Boolean,
    onApply: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isActive) MaterialTheme.colorScheme.primary else borderColor.copy(alpha = 0.8f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.fw_profile_default),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (isActive) {
                ActiveProfileBadge()
            } else {
                OutlinedButton(onClick = onApply, enabled = enabled) {
                    Text(stringResource(R.string.fw_action_apply))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileItemCard(
    profile: FirewallProfile,
    isActive: Boolean,
    borderColor: Color,
    enabled: Boolean,
    onApply: () -> Unit,
    onEditApps: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isActive) MaterialTheme.colorScheme.primary else borderColor.copy(alpha = 0.8f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                    ActiveProfileBadge()
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!isActive) {
                    Button(onClick = onApply, enabled = enabled) {
                        Text(stringResource(R.string.fw_action_apply))
                    }
                }
                OutlinedButton(onClick = onEditApps, enabled = enabled) {
                    Text(stringResource(R.string.fw_action_edit_apps))
                }
                TextButton(onClick = onRename, enabled = enabled) {
                    Text(stringResource(R.string.fw_action_rename))
                }
                TextButton(onClick = onDuplicate, enabled = enabled) {
                    Text(stringResource(R.string.fw_action_duplicate))
                }
                TextButton(onClick = onDelete, enabled = enabled) {
                    Text(
                        text = stringResource(R.string.fw_action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveProfileBadge() {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
    ) {
        Text(
            text = stringResource(R.string.fw_profile_active_tag),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/**
 * Dedicated full-screen section layout for Samsung Modes & Routines integration
 * (phone: stacked cards, Samsung DeX: 2-column layout).
 */
@Composable
internal fun ModesRoutinesLayout(
    state: FirewallUiState,
    isWide: Boolean,
    borderColor: Color,
    onUpdateConfig: ((RoutineIntegrationConfig) -> RoutineIntegrationConfig) -> Unit,
    onGoToProfiles: () -> Unit,
) {
    val cfg = state.store.routineConfig

    val actionsCard: @Composable (Modifier) -> Unit = { mod ->
        Card(
            modifier = mod.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, borderColor),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_fw_routine),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.fw_routines_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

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
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                RoutineSectionToggleRow(
                    label = stringResource(R.string.fw_routines_master_enable),
                    checked = cfg.enabled,
                    enabled = state.shortcutAvailable,
                    onCheckedChange = { enabled -> onUpdateConfig { it.copy(enabled = enabled) } },
                )

                HorizontalDivider(color = borderColor.copy(alpha = 0.6f))

                RoutineSectionToggleRow(
                    label = stringResource(R.string.fw_shortcut_enable_long),
                    checked = cfg.allowEnableResume,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowEnableResume = v) } },
                )
                RoutineSectionToggleRow(
                    label = stringResource(R.string.fw_shortcut_pause_long),
                    checked = cfg.allowPause,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowPause = v) } },
                )
                RoutineSectionToggleRow(
                    label = stringResource(R.string.fw_shortcut_prev_long),
                    checked = cfg.allowRestorePrevious,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowRestorePrevious = v) } },
                )
                RoutineSectionToggleRow(
                    label = stringResource(R.string.fw_shortcut_restore_long),
                    checked = cfg.allowRestoreAll,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowRestoreAll = v) } },
                )
            }
        }
    }

    val profilesGuideCard: @Composable (Modifier) -> Unit = { mod ->
        Card(
            modifier = mod.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, borderColor),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.fw_routines_profiles_header),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )

                if (state.store.profiles.isEmpty()) {
                    Text(
                        text = stringResource(R.string.fw_profile_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = onGoToProfiles) {
                        Icon(
                            painter = painterResource(R.drawable.ic_fw_profile),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.fw_tab_profiles))
                    }
                } else {
                    state.store.profiles.forEach { profile ->
                        val enabledForProfile = profile.id in cfg.enabledProfileIds
                        RoutineSectionToggleRow(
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

                HorizontalDivider(color = borderColor.copy(alpha = 0.6f))
                Text(
                    text = stringResource(R.string.fw_routines_end_guide),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (isWide) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.Top,
        ) {
            actionsCard(Modifier.weight(1f))
            profilesGuideCard(Modifier.weight(1f))
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            actionsCard(Modifier)
            profilesGuideCard(Modifier)
        }
    }
}

@Composable
private fun RoutineSectionToggleRow(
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
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}
