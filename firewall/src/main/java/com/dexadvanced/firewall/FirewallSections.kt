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

import com.dexadvanced.bridge.tutorialAnchor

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
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onCreate: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onEditApps: (FirewallProfile) -> Unit,
    onEditDns: (FirewallProfile) -> Unit,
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
                    tooltip(stringResource(R.string.fw_tip_profile_create)) {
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
                    tooltip = tooltip,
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
                        store.profiles.chunked(2).forEachIndexed { rowIdx, pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(24.dp),
                            ) {
                                pair.forEachIndexed { colIdx, profile ->
                                    Box(Modifier.weight(1f)) {
                                        ProfileItemCard(
                                            profile = profile,
                                            isActive = store.activeProfileId == profile.id,
                                            borderColor = borderColor,
                                            enabled = !isBusy,
                                            anchorDnsButton = rowIdx == 0 && colIdx == 0,
                                            tooltip = tooltip,
                                            onApply = { onApply(profile.id) },
                                            onEditApps = { onEditApps(profile) },
                                            onEditDns = { onEditDns(profile) },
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
                        store.profiles.forEachIndexed { idx, profile ->
                            ProfileItemCard(
                                profile = profile,
                                isActive = store.activeProfileId == profile.id,
                                borderColor = borderColor,
                                enabled = !isBusy,
                                anchorDnsButton = idx == 0,
                                tooltip = tooltip,
                                onApply = { onApply(profile.id) },
                                onEditApps = { onEditApps(profile) },
                                onEditDns = { onEditDns(profile) },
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
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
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
                tooltip(stringResource(R.string.fw_tip_profile_active)) {
                    ActiveProfileBadge()
                }
            } else {
                tooltip(stringResource(R.string.fw_tip_profile_apply_default)) {
                    OutlinedButton(onClick = onApply, enabled = enabled) {
                        Text(stringResource(R.string.fw_action_apply))
                    }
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
    anchorDnsButton: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onApply: () -> Unit,
    onEditApps: () -> Unit,
    onEditDns: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val dnsSummary = profile.dnsConfig?.let { dnsPresetDisplayName(it.preset) }
        ?: stringResource(R.string.fw_dns_profile_unchanged)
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
                    val meta = if (profile.dnsConfig != null) {
                        stringResource(R.string.fw_profile_app_count, profile.blockedPackages.size) + " • " + dnsSummary
                    } else {
                        stringResource(R.string.fw_profile_app_count, profile.blockedPackages.size)
                    }
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isActive) {
                    tooltip(stringResource(R.string.fw_tip_profile_active)) {
                        ActiveProfileBadge()
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!isActive) {
                    tooltip(stringResource(R.string.fw_tip_profile_apply)) {
                        Button(onClick = onApply, enabled = enabled) {
                            Text(stringResource(R.string.fw_action_apply))
                        }
                    }
                }
                tooltip(stringResource(R.string.fw_tip_profile_edit_apps)) {
                    OutlinedButton(onClick = onEditApps, enabled = enabled) {
                        Text(stringResource(R.string.fw_action_edit_apps))
                    }
                }
                tooltip(stringResource(R.string.fw_tip_profile_dns)) {
                    OutlinedButton(
                        onClick = onEditDns,
                        enabled = enabled,
                        modifier = if (anchorDnsButton) Modifier.tutorialAnchor(FirewallTutorial.ANCHOR_PROFILE_DNS) else Modifier,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_fw_dns),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.fw_dns_short_label))
                    }
                }
                tooltip(stringResource(R.string.fw_tip_profile_rename)) {
                    TextButton(onClick = onRename, enabled = enabled) {
                        Text(stringResource(R.string.fw_action_rename))
                    }
                }
                tooltip(stringResource(R.string.fw_tip_profile_duplicate)) {
                    TextButton(onClick = onDuplicate, enabled = enabled) {
                        Text(stringResource(R.string.fw_action_duplicate))
                    }
                }
                tooltip(stringResource(R.string.fw_tip_profile_delete)) {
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
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    onUpdateConfig: ((RoutineIntegrationConfig) -> RoutineIntegrationConfig) -> Unit,
    onUpsertDnsShortcut: (PrivateDnsPreset, String, Boolean) -> Unit,
    onGoToProfiles: () -> Unit,
) {
    val cfg = state.store.routineConfig
    val hasActiveRoutine = state.store.firewallRoutineActive ||
        state.store.activeProfileRoutineStack.isNotEmpty() ||
        state.store.routinePendingReconcile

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
                        text = stringResource(R.string.fw_routines_published_count, state.shortcutStatus.publishedCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (state.shortcutStatus.truncatedCount > 0) {
                        Text(
                            text = stringResource(
                                R.string.fw_routines_shortcut_limit_warning,
                                state.shortcutStatus.truncatedCount,
                                state.shortcutStatus.maxPerActivity,
                                state.shortcutStatus.otherModuleCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                if (hasActiveRoutine) {
                    val activeNames = state.store.activeProfileRoutineStack.mapNotNull { pid ->
                        state.store.profiles.firstOrNull { it.id == pid }?.name
                    }
                    val detailParts = buildList {
                        if (state.store.firewallRoutineActive) add(stringResource(R.string.fw_title))
                        if (activeNames.isNotEmpty()) add(activeNames.joinToString(", "))
                        if (state.store.routinePendingReconcile) add(stringResource(R.string.fw_routines_pending_sync))
                    }.joinToString(" • ")
                    Text(
                        text = stringResource(R.string.fw_routines_active_state, detailParts),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        fontWeight = FontWeight.Medium,
                    )
                }

                RoutineSectionToggleRow(
                    label = stringResource(R.string.fw_routines_master_enable),
                    checked = cfg.enabled,
                    enabled = state.shortcutAvailable,
                    tooltipText = stringResource(R.string.fw_tip_routines_master),
                    tooltip = tooltip,
                    onCheckedChange = { enabled -> onUpdateConfig { it.copy(enabled = enabled) } },
                )

                HorizontalDivider(color = borderColor.copy(alpha = 0.6f))

                RoutineSectionToggleRow(
                    label = stringResource(R.string.fw_routines_firewall_toggle),
                    checked = cfg.allowFirewallShortcut,
                    enabled = cfg.enabled && state.shortcutAvailable,
                    tooltipText = stringResource(R.string.fw_tip_routines_firewall),
                    tooltip = tooltip,
                    onCheckedChange = { v -> onUpdateConfig { it.copy(allowFirewallShortcut = v) } },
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
                    tooltip(stringResource(R.string.fw_tip_tab_profiles)) {
                        OutlinedButton(onClick = onGoToProfiles) {
                            Icon(
                                painter = painterResource(R.drawable.ic_fw_profile),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.fw_tab_profiles))
                        }
                    }
                } else {
                    val profileRoutineTip = stringResource(R.string.fw_tip_routines_profile)
                    state.store.profiles.forEach { profile ->
                        val enabledForProfile = profile.id !in cfg.disabledProfileIds
                        RoutineSectionToggleRow(
                            label = profile.name,
                            checked = enabledForProfile,
                            enabled = cfg.enabled && state.shortcutAvailable,
                            tooltipText = profileRoutineTip,
                            tooltip = tooltip,
                            onCheckedChange = { v ->
                                onUpdateConfig { c ->
                                    c.copy(
                                        disabledProfileIds = if (v) c.disabledProfileIds - profile.id
                                        else c.disabledProfileIds + profile.id,
                                    )
                                }
                            },
                        )
                    }
                }

                HorizontalDivider(color = borderColor.copy(alpha = 0.6f))
                Text(
                    text = stringResource(R.string.fw_routines_start_only_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    val dnsShortcutsCard: @Composable (Modifier) -> Unit = { mod ->
        Card(
            modifier = mod
                .fillMaxWidth()
                .tutorialAnchor(FirewallTutorial.ANCHOR_ROUTINES_DNS),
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
                        painter = painterResource(R.drawable.ic_fw_dns),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.fw_routines_dns_header),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                val entriesByKey = cfg.dnsShortcuts.associateBy { it.key }
                val dnsRoutineTip = stringResource(R.string.fw_tip_routines_dns)
                PrivateDnsPolicy.defaultRoutinePresetKeys().forEach { preset ->
                    val entry = entriesByKey[preset.key]
                    RoutineSectionToggleRow(
                        label = dnsPresetDisplayName(preset),
                        checked = entry?.enabled == true,
                        enabled = cfg.enabled && state.shortcutAvailable,
                        tooltipText = dnsRoutineTip,
                        tooltip = tooltip,
                        onCheckedChange = { enabled -> onUpsertDnsShortcut(preset, "", enabled) },
                    )
                }

                val activeCustomHost = state.dnsState.takeIf { it.effectivePreset == PrivateDnsPreset.CUSTOM }?.specifier.orEmpty()
                val activeNextDnsHost = state.dnsState.takeIf { it.effectivePreset == PrivateDnsPreset.NEXTDNS }?.specifier.orEmpty()
                listOf(
                    PrivateDnsPreset.NEXTDNS to (entriesByKey[PrivateDnsPreset.NEXTDNS.key]?.config?.customHostname.orEmpty().ifBlank { activeNextDnsHost }),
                    PrivateDnsPreset.CUSTOM to (entriesByKey[PrivateDnsPreset.CUSTOM.key]?.config?.customHostname.orEmpty().ifBlank { activeCustomHost }),
                ).forEach { (preset, host) ->
                    if (host.isNotBlank()) {
                        val entry = entriesByKey[preset.key]
                        RoutineSectionToggleRow(
                            label = dnsPresetDisplayName(preset),
                            checked = entry?.enabled == true,
                            enabled = cfg.enabled && state.shortcutAvailable,
                            tooltipText = dnsRoutineTip,
                            tooltip = tooltip,
                            onCheckedChange = { enabled -> onUpsertDnsShortcut(preset, host, enabled) },
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.fw_routines_dns_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (isWide) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.Top,
            ) {
                actionsCard(Modifier.weight(1f))
                profilesGuideCard(Modifier.weight(1f))
            }
            dnsShortcutsCard(Modifier)
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            actionsCard(Modifier)
            profilesGuideCard(Modifier)
            dnsShortcutsCard(Modifier)
        }
    }
}

@Composable
private fun RoutineSectionToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    tooltipText: String = "",
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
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
        tooltip(tooltipText) {
            Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
        }
    }
}
