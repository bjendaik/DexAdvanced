package com.dexadvanced.cursorfx

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PackImportReviewDialog(
    pending: CursorZipImporter.PendingPackImport,
    onDismiss: () -> Unit,
    onConfirm: (profileName: String, roleOverrides: Map<String, CursorRole?>) -> Unit,
) {
    var profileName by remember(pending) { mutableStateOf(pending.suggestedName) }
    val overrides = remember(pending) {
        mutableStateMapOf<String, CursorRole?>().apply {
            pending.items.forEach { put(it.id, it.assignedRole) }
        }
    }
    var pickingRoleForItemId by remember { mutableStateOf<String?>(null) }
    val isVi = Locale.getDefault().language.equals("vi", ignoreCase = true)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.cfx_import_review_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = profileName,
                    onValueChange = { profileName = it },
                    label = { Text(stringResource(R.string.cfx_profile_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = if (pending.isDexAdvancedProfileZip) {
                        stringResource(R.string.cfx_import_dex_profile_detected, pending.items.size)
                    } else {
                        stringResource(R.string.cfx_import_review_subtitle, pending.items.size)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (pending.skippedFiles.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.cfx_import_skipped_count, pending.skippedFiles.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                for (item in pending.items) {
                    val assigned = overrides[item.id]
                    val img = remember(item.id, item.previewBitmap) {
                        item.previewBitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (img != null) {
                                Image(bitmap = img, contentDescription = item.fileName, filterQuality = FilterQuality.None, modifier = Modifier.size(36.dp))
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = item.fileName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            val frameText = if (item.frameCount > 1) " · ${item.frameCount}f" else ""
                            Text(
                                text = "${item.format.uppercase(Locale.ROOT)} · ${item.width}x${item.height}$frameText (${item.mappingSource})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!pending.isDexAdvancedProfileZip) {
                                val roleLabel = assigned?.let { if (isVi) it.viLabel else it.enLabel }
                                    ?: stringResource(R.string.cfx_role_unassigned)
                                TextButton(onClick = { pickingRoleForItemId = item.id }) {
                                    Text(stringResource(R.string.cfx_role_assign_btn, roleLabel))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(profileName, overrides.toMap()) }) {
                Text(stringResource(R.string.cfx_btn_confirm_import))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cfx_btn_cancel)) }
        },
    )

    val activeItemId = pickingRoleForItemId
    if (activeItemId != null) {
        AlertDialog(
            onDismissRequest = { pickingRoleForItemId = null },
            title = {
                Text(
                    text = stringResource(R.string.cfx_pick_role_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    val chipColors = FilterChipDefaults.filterChipColors(
                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = overrides[activeItemId] == null,
                            onClick = { overrides[activeItemId] = null; pickingRoleForItemId = null },
                            label = { Text(stringResource(R.string.cfx_role_unassigned)) },
                            colors = chipColors,
                        )
                        for (role in CursorRole.entries) {
                            FilterChip(
                                selected = overrides[activeItemId] == role,
                                onClick = { overrides[activeItemId] = role; pickingRoleForItemId = null },
                                label = { Text(if (isVi) role.viLabel else role.enLabel) },
                                colors = chipColors,
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickingRoleForItemId = null }) { Text(stringResource(R.string.cfx_btn_cancel)) } },
        )
    }
}

@Composable
fun ProfileNameDialog(
    title: String,
    initialValue: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.cfx_profile_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(text.trim()) }, enabled = text.isNotBlank()) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cfx_btn_cancel)) } },
    )
}

@Composable
fun SlotHotspotEditDialog(
    context: android.content.Context,
    slot: SchemeSlotEntry,
    effectiveSizePx: Int,
    targetDisplayDensityDpi: Int = 160,
    systemDarkTheme: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (hx: Float, hy: Float) -> Unit,
) {
    var hx by remember(slot) { mutableFloatStateOf(slot.hotspotNormX) }
    var hy by remember(slot) { mutableFloatStateOf(slot.hotspotNormY) }
    val isVi = Locale.getDefault().language.equals("vi", ignoreCase = true)
    val previewAppearance = CursorAppearanceConfig(
        sourceKind = if (slot.format == "ani") CursorSourceKind.IMPORTED_ANI else CursorSourceKind.IMPORTED_STATIC,
        assetFile = slot.assetFile,
        sizePx = effectiveSizePx,
        borderEnabled = false,
        hotspotNormX = hx,
        hotspotNormY = hy,
        aniPlaybackMode = AniPlaybackMode.ANIMATED_SYSTEM,
    ).normalizedForDev5(effectiveSizePx)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (isVi) slot.role.viLabel else slot.role.enLabel,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InteractiveCursorPreviewCard(
                    context = context,
                    appearance = previewAppearance,
                    targetDisplayDensityDpi = targetDisplayDensityDpi,
                    systemDarkTheme = systemDarkTheme,
                    onHotspotChanged = { nx, ny -> hx = nx; hy = ny },
                )
                Text(
                    text = slot.displayName.ifBlank { slot.assetFile },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(hx, hy) }) { Text(stringResource(R.string.cfx_btn_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cfx_btn_cancel)) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApplyToMultipleRolesDialog(
    sourceSlot: SchemeSlotEntry,
    onDismiss: () -> Unit,
    onApply: (Set<CursorRole>) -> Unit,
) {
    val selected = remember(sourceSlot) { mutableStateMapOf<CursorRole, Boolean>().apply { put(sourceSlot.role, true) } }
    val isVi = Locale.getDefault().language.equals("vi", ignoreCase = true)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.cfx_dialog_multi_role_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.cfx_dialog_multi_role_desc, sourceSlot.displayName.ifBlank { sourceSlot.assetFile }),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val chipColors = FilterChipDefaults.filterChipColors(
                    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (role in CursorRole.entries) {
                        val isChecked = selected[role] == true
                        FilterChip(
                            selected = isChecked,
                            onClick = { selected[role] = !isChecked },
                            label = { Text(if (isVi) role.viLabel else role.enLabel) },
                            colors = chipColors,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onApply(selected.filterValues { it }.keys) },
                enabled = selected.values.any { it },
            ) {
                Text(stringResource(R.string.cfx_btn_apply))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cfx_btn_cancel)) } },
    )
}

/**
 * First-launch & reopenable Quick Start Guide dialog for CursorFX 0.1.0 Stable.
 * Purely informational: never interrupts runtime or alters any user setting automatically.
 */
@Composable
fun CursorFxQuickStartDialog(
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val steps = listOf(
        R.string.cfx_guide_step1_title to R.string.cfx_guide_step1_desc,
        R.string.cfx_guide_step2_title to R.string.cfx_guide_step2_desc,
        R.string.cfx_guide_step3_title to R.string.cfx_guide_step3_desc,
        R.string.cfx_guide_step4_title to R.string.cfx_guide_step4_desc,
        R.string.cfx_guide_step5_title to R.string.cfx_guide_step5_desc,
        R.string.cfx_guide_step6_title to R.string.cfx_guide_step6_desc,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.cfx_guide_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.cfx_guide_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                steps.forEachIndexed { index, (titleRes, descRes) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${index + 1}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(titleRes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(descRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDone) {
                Text(stringResource(R.string.cfx_guide_done))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cfx_guide_skip))
            }
        },
    )
}
