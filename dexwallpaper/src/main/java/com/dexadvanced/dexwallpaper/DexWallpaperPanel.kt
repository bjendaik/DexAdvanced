package com.dexadvanced.dexwallpaper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DexWallpaperPanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dexDisplayId: Int,
    settings: WallpaperSettings,
    onSettingsChanged: (WallpaperSettings) -> Unit,
    heading: @Composable () -> Unit,
) {
    val context = host.activity
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var actionStatus by remember { mutableStateOf<String?>(null) }
    var actionIsError by remember { mutableStateOf(false) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var probeReport by remember { mutableStateOf("") }

    val hasVideo = !settings.videoUri.isNullOrBlank()
    val canApplyNow = !busy && hasVideo && shizuku == ShizukuStatus.READY && dexDisplayId > 0

    fun applyVideo(targetSettings: WallpaperSettings, forceReapply: Boolean) {
        if (busy) return
        busy = true
        actionIsError = false
        actionStatus = context.getString(R.string.dwp_applying)
        scope.launch {
            val result = DexWallpaperController.applySelectedVideo(context, dexDisplayId, targetSettings, forceReapply)
            when (result) {
                is WallpaperApplyResult.Applied -> {
                    onSettingsChanged(WallpaperPrefs.load(context))
                    actionIsError = false
                    actionStatus = if (result.alreadyActive) {
                        context.getString(R.string.dwp_msg_already_active)
                    } else {
                        context.getString(R.string.dwp_msg_applied)
                    }
                }
                is WallpaperApplyResult.Error -> {
                    onSettingsChanged(
                        targetSettings.copy(enabled = false),
                    )
                    actionIsError = true
                    actionStatus = "${context.getString(R.string.dwp_msg_apply_failed)}: ${result.code}"
                }
                else -> {}
            }
            busy = false
        }
    }

    fun disableAndRestore(clearVideoSelection: Boolean = false) {
        if (busy) return
        busy = true
        actionIsError = false
        actionStatus = context.getString(R.string.dwp_restoring)
        scope.launch {
            val result = DexWallpaperController.restoreDefaultDexWallpaper(context, onlyIfOwned = !clearVideoSelection)
            val updated = if (clearVideoSelection) {
                settings.copy(
                    videoUri = null,
                    videoName = "",
                    enabled = false,
                    appliedVideoUri = null,
                    appliedVideoSize = 0L,
                )
            } else {
                settings.copy(
                    enabled = false,
                    appliedVideoUri = null,
                    appliedVideoSize = 0L,
                )
            }
            onSettingsChanged(updated)
            when (result) {
                WallpaperApplyResult.Restored -> {
                    actionIsError = false
                    actionStatus = context.getString(R.string.dwp_msg_restored)
                }
                is WallpaperApplyResult.Error -> {
                    actionIsError = true
                    actionStatus = "${context.getString(R.string.dwp_msg_restore_failed)}: ${result.code}"
                }
                else -> {}
            }
            busy = false
        }
    }

    val pickVideo: () -> Unit = {
        host.launchDocumentPicker(arrayOf("video/*")) { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val name = WallpaperPrefs.resolveDisplayName(context, uri)
            val updated = settings.copy(
                videoUri = uri.toString(),
                videoName = name,
            )
            onSettingsChanged(updated)
            if (updated.enabled && shizuku == ShizukuStatus.READY && dexDisplayId > 0) {
                applyVideo(updated, forceReapply = true)
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        val horizontalPadding = if (maxWidth >= 680.dp) 32.dp else 18.dp
        Column(
            modifier = Modifier
                .widthIn(max = 1050.dp)
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            heading()

            // Status card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                        ) {
                            Text(
                                text = stringResource(R.string.dwp_dev_badge),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.height(14.dp).width(14.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }

                    val statusText = when {
                        settings.enabled && hasVideo && dexDisplayId > 0 -> stringResource(R.string.dwp_status_active)
                        settings.enabled && hasVideo -> stringResource(R.string.dwp_status_waiting_dex)
                        hasVideo -> stringResource(R.string.dwp_status_video_ready)
                        else -> stringResource(R.string.dwp_status_no_video)
                    }
                    Text(
                        text = "${stringResource(R.string.dwp_overview_status)}: $statusText",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = if (dexDisplayId > 0) {
                            "${stringResource(R.string.dwp_overview_dex)}: ${stringResource(R.string.dwp_status_dex_connected, dexDisplayId)}"
                        } else {
                            "${stringResource(R.string.dwp_overview_dex)}: ${stringResource(R.string.dwp_status_dex_disconnected)}"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    if (shizuku != ShizukuStatus.READY) {
                        Text(
                            text = stringResource(R.string.dwp_shizuku_needed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(onClick = { host.manageShizuku() }) {
                            Text(stringResource(R.string.dwp_manage_shizuku))
                        }
                    }
                    if (!actionStatus.isNullOrBlank()) {
                        Text(
                            text = actionStatus!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (actionIsError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                }
            }

            // Main control & preview card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.dwp_enable_label),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.dwp_enable_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = settings.enabled,
                            enabled = !busy && (settings.enabled || hasVideo) && shizuku == ShizukuStatus.READY,
                            onCheckedChange = { enable ->
                                if (enable) {
                                    if (dexDisplayId > 0) {
                                        applyVideo(settings.copy(enabled = true), forceReapply = false)
                                    } else {
                                        onSettingsChanged(settings.copy(enabled = true))
                                        actionIsError = false
                                        actionStatus = context.getString(R.string.dwp_status_waiting_dex)
                                    }
                                } else {
                                    disableAndRestore(clearVideoSelection = false)
                                }
                            },
                        )
                    }

                    VideoWallpaperPreview(
                        videoUri = settings.videoUri,
                        scaleMode = settings.scaleMode,
                        fpsCap = settings.fpsCap,
                        muted = settings.muted,
                    )

                    if (settings.videoName.isNotBlank()) {
                        Text(
                            text = "${stringResource(R.string.dwp_overview_video)}: ${settings.videoName}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            enabled = !busy,
                            onClick = pickVideo,
                        ) {
                            Text(stringResource(R.string.dwp_pick_video))
                        }
                        if (hasVideo) {
                            OutlinedButton(
                                enabled = canApplyNow,
                                onClick = { applyVideo(settings.copy(enabled = true), forceReapply = true) },
                            ) {
                                Text(stringResource(R.string.dwp_reapply))
                            }
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    if (settings.enabled && shizuku == ShizukuStatus.READY) {
                                        disableAndRestore(clearVideoSelection = true)
                                    } else {
                                        DexWallpaperController.deleteLocalCacheFiles(context)
                                        onSettingsChanged(
                                            settings.copy(
                                                videoUri = null,
                                                videoName = "",
                                                enabled = false,
                                                appliedVideoUri = null,
                                                appliedVideoSize = 0L,
                                            ),
                                        )
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.dwp_clear_video))
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.dwp_auto_apply_label),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = stringResource(R.string.dwp_auto_apply_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = settings.autoApply,
                            onCheckedChange = { onSettingsChanged(settings.copy(autoApply = it)) },
                        )
                    }

                    OutlinedButton(
                        enabled = !busy && shizuku == ShizukuStatus.READY,
                        onClick = { disableAndRestore(clearVideoSelection = false) },
                    ) {
                        Text(stringResource(R.string.dwp_restore_dex))
                    }
                }
            }

            // Preview & playback options card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.dwp_section_options),
                        style = MaterialTheme.typography.titleMedium,
                    )

                    Text(
                        text = stringResource(R.string.dwp_scale_mode),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WallpaperScaleMode.entries.forEach { mode ->
                            val label = when (mode) {
                                WallpaperScaleMode.FIT -> stringResource(R.string.dwp_scale_fit)
                                WallpaperScaleMode.FILL -> stringResource(R.string.dwp_scale_fill)
                                WallpaperScaleMode.STRETCH -> stringResource(R.string.dwp_scale_stretch)
                            }
                            FilterChip(
                                selected = settings.scaleMode == mode,
                                onClick = { onSettingsChanged(settings.copy(scaleMode = mode)) },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.dwp_scale_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Text(
                        text = stringResource(R.string.dwp_fps_limit),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WallpaperFpsCap.entries.forEach { cap ->
                            FilterChip(
                                selected = settings.fpsCap == cap,
                                onClick = { onSettingsChanged(settings.copy(fpsCap = cap)) },
                                label = { Text(stringResource(R.string.dwp_fps_format, cap.fps)) },
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.dwp_fps_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.dwp_mute_label),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = stringResource(R.string.dwp_mute_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = settings.muted,
                            onCheckedChange = { onSettingsChanged(settings.copy(muted = it)) },
                        )
                    }

                    Text(
                        text = stringResource(R.string.dwp_safety_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Collapsible diagnostics card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { diagnosticsExpanded = !diagnosticsExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.dwp_section_diagnostics),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(
                                if (diagnosticsExpanded) R.string.dwp_hide else R.string.dwp_show,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    if (diagnosticsExpanded) {
                        Text(
                            text = stringResource(R.string.dwp_diagnostics_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        val report = withContext(Dispatchers.IO) {
                                            val appPart = DexWallpaperAppProbe.buildAppReport(context, dexDisplayId)
                                            val shellPart = if (shizuku == ShizukuStatus.READY) {
                                                DexWallpaperProbeClient.runReadOnlyProbe(context, dexDisplayId)
                                            } else {
                                                "=== Shizuku ===\nskipped ($shizuku)"
                                            }
                                            val combined = "$appPart\n$shellPart"
                                            DiagnosticLog.detail(context, "dexwallpaper", "diag.probe", "WallpaperDiagnostics", combined)
                                            combined
                                        }
                                        probeReport = report
                                        busy = false
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.dwp_run_probe))
                            }
                            if (probeReport.isNotBlank()) {
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("DeX Live Wallpaper Diagnostics", probeReport))
                                        host.showMessage(context.getString(R.string.dwp_copied))
                                    },
                                ) {
                                    Text(stringResource(R.string.dwp_copy_report))
                                }
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp)
                                .verticalScroll(rememberScrollState()),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            SelectionContainer {
                                Text(
                                    text = probeReport.ifBlank { stringResource(R.string.dwp_probe_empty) },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}
