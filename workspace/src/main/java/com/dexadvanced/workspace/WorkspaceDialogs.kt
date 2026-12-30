package com.dexadvanced.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfileEditorDialog(
    title: String,
    initialName: String,
    initialIcon: WorkspaceIcon,
    cardBorder: Color,
    onDismiss: () -> Unit,
    onConfirm: (name: String, icon: WorkspaceIcon) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var selectedIcon by remember { mutableStateOf(initialIcon) }
    var showNameError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        if (showNameError && it.isNotBlank()) showNameError = false
                    },
                    label = { Text(stringResource(R.string.ws_profile_name_label)) },
                    singleLine = true,
                    isError = showNameError,
                    supportingText = if (showNameError) {
                        { Text(stringResource(R.string.ws_profile_name_empty_error)) }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.ws_profile_icon_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WorkspaceIcon.entries.forEach { icon ->
                        val selected = icon == selectedIcon
                        Surface(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { selectedIcon = icon },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.primary else cardBorder,
                            ),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(icon.drawableRes()),
                                    contentDescription = stringResource(icon.labelRes()),
                                    modifier = Modifier.size(22.dp),
                                    tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = name.trim()
                    if (trimmed.isEmpty()) {
                        showNameError = true
                    } else {
                        onConfirm(trimmed, selectedIcon)
                    }
                },
            ) {
                Text(stringResource(R.string.ws_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ws_cancel))
            }
        },
    )
}

@Composable
internal fun DeleteProfileConfirmDialog(
    profileName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_delete_confirm_title), fontWeight = FontWeight.SemiBold) },
        text = { Text(stringResource(R.string.ws_delete_confirm_body, profileName)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(R.string.ws_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ws_cancel))
            }
        },
    )
}

@Composable
internal fun AppPickerDialog(
    catalog: List<InstalledAppInfo>,
    loading: Boolean,
    catalogComplete: Boolean,
    existingKeys: Set<String>,
    cardBorder: Color,
    onManageShizuku: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (List<InstalledAppInfo>) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val selectedKeys = remember { mutableStateListOf<String>() }

    val filtered = remember(catalog, query) {
        val q = query.trim()
        if (q.isEmpty()) catalog
        else catalog.filter {
            it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_app_picker_title), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.ws_app_picker_search)) },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_ws_search),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (!catalogComplete && !loading) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                        border = BorderStroke(1.dp, cardBorder),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.ws_app_picker_shizuku_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onManageShizuku) {
                                Text(stringResource(R.string.ws_manage_shizuku))
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 200.dp, max = 360.dp),
                ) {
                    when {
                        loading && catalog.isEmpty() -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 36.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                                Text(
                                    text = stringResource(R.string.ws_app_picker_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        filtered.isEmpty() -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 36.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(R.string.ws_app_picker_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        else -> {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                items(filtered, key = { it.componentKey }) { app ->
                                    val alreadyAdded = app.componentKey in existingKeys
                                    val checked = alreadyAdded || app.componentKey in selectedKeys
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable(enabled = !alreadyAdded) {
                                                if (app.componentKey in selectedKeys) {
                                                    selectedKeys.remove(app.componentKey)
                                                } else {
                                                    selectedKeys.add(app.componentKey)
                                                }
                                            }
                                            .padding(horizontal = 6.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            enabled = !alreadyAdded,
                                            onCheckedChange = { isChecked ->
                                                if (isChecked) {
                                                    if (app.componentKey !in selectedKeys) selectedKeys.add(app.componentKey)
                                                } else {
                                                    selectedKeys.remove(app.componentKey)
                                                }
                                            },
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        AppIconImage(
                                            packageName = app.packageName,
                                            className = app.className,
                                            label = app.label,
                                            size = 30.dp,
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = app.label,
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (alreadyAdded) {
                                                Text(
                                                    text = stringResource(R.string.ws_app_picker_added),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selectedKeys.isNotEmpty(),
                onClick = {
                    val chosen = catalog.filter { it.componentKey in selectedKeys }
                    onConfirm(chosen)
                },
            ) {
                Text(stringResource(R.string.ws_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ws_cancel))
            }
        },
    )
}

@Composable
internal fun SlotAssignmentDialog(
    slotIndex: Int,
    currentAppKey: String?,
    apps: List<WorkspaceAppEntry>,
    onDismiss: () -> Unit,
    onAssign: (componentKey: String?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_assign_slot_title, slotIndex + 1), fontWeight = FontWeight.SemiBold) },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onAssign(null) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = currentAppKey == null, onClick = { onAssign(null) })
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ws_clear_slot), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                items(apps, key = { it.componentKey }) { app ->
                    val selected = app.componentKey == currentAppKey
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onAssign(app.componentKey) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = { onAssign(app.componentKey) })
                        Spacer(Modifier.width(6.dp))
                        AppIconImage(app.packageName, app.className, app.label, size = 26.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = app.label,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ws_close))
            }
        },
    )
}

@Composable
internal fun CustomBoundsDialog(
    app: WorkspaceAppEntry,
    initialRect: NormalizedRect,
    onDismiss: () -> Unit,
    onApply: (NormalizedRect) -> Unit,
) {
    val safe = initialRect.clamped()
    var leftPct by remember { mutableIntStateOf((safe.left * 100f).roundToInt().coerceIn(0, 82)) }
    var topPct by remember { mutableIntStateOf((safe.top * 100f).roundToInt().coerceIn(0, 82)) }
    var widthPct by remember { mutableIntStateOf((safe.width * 100f).roundToInt().coerceIn(18, 100 - leftPct)) }
    var heightPct by remember { mutableIntStateOf((safe.height * 100f).roundToInt().coerceIn(18, 100 - topPct)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.ws_edit_region_title, app.label),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.ws_bounds_left, leftPct), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = leftPct.toFloat(),
                    onValueChange = {
                        leftPct = it.roundToInt().coerceIn(0, 82)
                        widthPct = widthPct.coerceAtMost(100 - leftPct).coerceAtLeast(18)
                    },
                    valueRange = 0f..82f,
                )
                Text(stringResource(R.string.ws_bounds_top, topPct), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = topPct.toFloat(),
                    onValueChange = {
                        topPct = it.roundToInt().coerceIn(0, 82)
                        heightPct = heightPct.coerceAtMost(100 - topPct).coerceAtLeast(18)
                    },
                    valueRange = 0f..82f,
                )
                Text(stringResource(R.string.ws_bounds_width, widthPct), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = widthPct.toFloat(),
                    onValueChange = { widthPct = it.roundToInt().coerceIn(18, 100 - leftPct) },
                    valueRange = 18f..(100 - leftPct).coerceAtLeast(18).toFloat(),
                )
                Text(stringResource(R.string.ws_bounds_height, heightPct), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = heightPct.toFloat(),
                    onValueChange = { heightPct = it.roundToInt().coerceIn(18, 100 - topPct) },
                    valueRange = 18f..(100 - topPct).coerceAtLeast(18).toFloat(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onApply(WorkspaceLayoutEngine.fromPercentages(leftPct, topPct, widthPct, heightPct))
                },
            ) {
                Text(stringResource(R.string.ws_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ws_cancel))
            }
        },
    )
}

@Composable
internal fun DisconnectedDisplayDialog(
    status: WorkspaceDisplayResolver.ResolveStatus,
    availableDisplays: List<LiveDisplayInfo>,
    cardBorder: Color,
    onDismiss: () -> Unit,
    onSelectDisplay: (LiveDisplayInfo) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_display_disconnected_title), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (status == WorkspaceDisplayResolver.ResolveStatus.NO_ACTIVE_DEX) {
                        stringResource(R.string.ws_display_no_dex_body)
                    } else {
                        stringResource(R.string.ws_display_disconnected_body)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                availableDisplays.forEach { display ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectDisplay(display) },
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, cardBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ws_display),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = display.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${stringResource(display.kind.labelRes())} · ${display.widthPx}×${display.heightPx}",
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
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ws_close))
            }
        },
    )
}

@Composable
internal fun LayoutOverflowDialog(
    appCount: Int,
    slotCount: Int,
    recommendedLayout: WindowLayoutType,
    onDismiss: () -> Unit,
    onSwitchToRecommended: () -> Unit,
    onSwitchToCustom: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_overflow_dialog_title), fontWeight = FontWeight.SemiBold) },
        text = { Text(stringResource(R.string.ws_overflow_dialog_body, appCount, slotCount)) },
        confirmButton = {
            Button(onClick = onSwitchToRecommended) {
                Text(stringResource(recommendedLayout.labelRes()))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (recommendedLayout != WindowLayoutType.CUSTOM) {
                    OutlinedButton(onClick = onSwitchToCustom) {
                        Text(stringResource(R.string.ws_layout_custom))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.ws_cancel))
                }
            }
        },
    )
}

@Composable
internal fun ShizukuRequiredDialog(
    onDismiss: () -> Unit,
    onOpenShizuku: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_shizuku_required_title), fontWeight = FontWeight.SemiBold) },
        text = { Text(stringResource(R.string.ws_shizuku_required_body)) },
        confirmButton = {
            Button(onClick = onOpenShizuku) {
                Text(stringResource(R.string.ws_manage_shizuku))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ws_close))
            }
        },
    )
}

@Composable
internal fun LaunchSummaryDialog(
    report: WorkspaceLaunchReport,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ws_launch_report_title), fontWeight = FontWeight.SemiBold) },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(report.results, key = { it.app.componentKey }) { res ->
                    val statusText = when (res.outcome) {
                        AppLaunchOutcome.LAUNCHED_AND_PLACED -> stringResource(R.string.ws_outcome_placed)
                        AppLaunchOutcome.LAUNCHED_BOUNDS_ADJUSTED -> stringResource(R.string.ws_outcome_bounds_adjusted)
                        AppLaunchOutcome.LAUNCHED_FREEFORM_UNSUPPORTED -> stringResource(R.string.ws_outcome_freeform_unsupported)
                        AppLaunchOutcome.LAUNCHED_WRONG_DISPLAY -> stringResource(R.string.ws_outcome_wrong_display)
                        AppLaunchOutcome.NOT_INSTALLED -> stringResource(R.string.ws_outcome_not_installed)
                        AppLaunchOutcome.LAUNCH_FAILED -> stringResource(R.string.ws_outcome_failed)
                    }
                    val statusColor = when (res.outcome) {
                        AppLaunchOutcome.LAUNCHED_AND_PLACED -> MaterialTheme.colorScheme.primary
                        AppLaunchOutcome.LAUNCHED_BOUNDS_ADJUSTED,
                        AppLaunchOutcome.LAUNCHED_FREEFORM_UNSUPPORTED -> MaterialTheme.colorScheme.tertiary
                        AppLaunchOutcome.LAUNCHED_WRONG_DISPLAY,
                        AppLaunchOutcome.NOT_INSTALLED,
                        AppLaunchOutcome.LAUNCH_FAILED -> MaterialTheme.colorScheme.error
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        AppIconImage(
                            packageName = res.app.packageName,
                            className = res.app.className,
                            label = res.app.label,
                            size = 26.dp,
                            unavailable = res.outcome == AppLaunchOutcome.NOT_INSTALLED,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = res.app.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = statusColor,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.ws_close))
            }
        },
    )
}
