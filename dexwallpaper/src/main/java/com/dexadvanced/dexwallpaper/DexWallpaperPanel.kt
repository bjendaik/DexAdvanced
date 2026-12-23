package com.dexadvanced.dexwallpaper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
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
    var renderProgress by remember { mutableStateOf<Float?>(null) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    var actionIsError by remember { mutableStateOf(false) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var probeReport by remember { mutableStateOf("") }
    var appendImagesNext by remember { mutableStateOf(false) }

    val hasMedia = DexWallpaperController.hasSelectedMedia(settings)

    fun applyMedia(targetSettings: WallpaperSettings, forceReapply: Boolean) {
        if (busy) return
        busy = true
        renderProgress = null
        actionIsError = false
        actionMessage = context.getString(R.string.dwp_applying)
        val progressRes = if (targetSettings.mediaMode == WallpaperMediaMode.IMAGES) {
            R.string.dwp_rendering_slideshow
        } else {
            R.string.dwp_rendering_scale
        }
        scope.launch {
            val result = DexWallpaperController.applySelectedVideo(
                context = context,
                dexDisplayId = dexDisplayId,
                settings = targetSettings,
                forceReapply = forceReapply,
                onProgress = { frac ->
                    scope.launch(Dispatchers.Main) {
                        renderProgress = frac
                        if (frac != null) {
                            actionMessage = context.getString(progressRes, (frac * 100f).toInt())
                        } else if (busy) {
                            actionMessage = context.getString(R.string.dwp_applying)
                        }
                    }
                },
            )
            when (result) {
                is WallpaperApplyResult.Applied -> {
                    onSettingsChanged(WallpaperPrefs.load(context))
                    actionIsError = false
                    actionMessage = null
                }
                is WallpaperApplyResult.Error -> {
                    val rollback = if (targetSettings.enabled && forceReapply) settings else targetSettings.copy(enabled = false)
                    onSettingsChanged(rollback)
                    actionIsError = true
                    actionMessage = "${context.getString(R.string.dwp_msg_apply_failed)}: ${result.code}\n${result.detail}"
                }
                else -> {}
            }
            renderProgress = null
            busy = false
        }
    }

    fun disableAndRestore(clearVideo: Boolean = false, clearImages: Boolean = false) {
        if (busy) return
        busy = true
        renderProgress = null
        actionIsError = false
        actionMessage = context.getString(R.string.dwp_restoring)
        scope.launch {
            val result = DexWallpaperController.restoreDefaultDexWallpaper(context, onlyIfOwned = !(clearVideo || clearImages))
            val updated = settings.copy(
                videoUri = if (clearVideo) null else settings.videoUri,
                videoName = if (clearVideo) "" else settings.videoName,
                imageUris = if (clearImages) emptyList() else settings.imageUris,
                enabled = false,
                appliedVideoUri = null,
                appliedVideoSize = 0L,
                appliedScaleMode = null,
                appliedAspectKey = null,
                appliedSignature = null,
            )
            onSettingsChanged(updated)
            when (result) {
                WallpaperApplyResult.Restored -> {
                    actionIsError = false
                    actionMessage = null
                }
                is WallpaperApplyResult.Error -> {
                    actionIsError = true
                    actionMessage = "${context.getString(R.string.dwp_msg_restore_failed)}: ${result.code}"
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
                mediaMode = WallpaperMediaMode.VIDEO,
                videoUri = uri.toString(),
                videoName = name,
            )
            onSettingsChanged(updated)
            if (updated.enabled && shizuku == ShizukuStatus.READY && dexDisplayId > 0) {
                applyMedia(updated, forceReapply = true)
            }
        }
    }

    val multiImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        uris.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        val picked = uris.map { it.toString() }
        val merged = if (appendImagesNext) {
            (settings.imageUris + picked).distinct().take(WallpaperLogic.MAX_SLIDESHOW_IMAGES)
        } else {
            picked.distinct().take(WallpaperLogic.MAX_SLIDESHOW_IMAGES)
        }
        val updated = settings.copy(
            mediaMode = WallpaperMediaMode.IMAGES,
            imageUris = merged,
        )
        onSettingsChanged(updated)
        if (shizuku == ShizukuStatus.READY && dexDisplayId > 0) {
            applyMedia(updated.copy(enabled = true), forceReapply = true)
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
                            enabled = !busy && (settings.enabled || hasMedia) && shizuku == ShizukuStatus.READY,
                            onCheckedChange = { enable ->
                                if (enable) {
                                    if (dexDisplayId > 0) {
                                        applyMedia(settings.copy(enabled = true), forceReapply = false)
                                    } else {
                                        onSettingsChanged(settings.copy(enabled = true))
                                        actionIsError = false
                                        actionMessage = context.getString(R.string.dwp_status_waiting_dex)
                                    }
                                } else {
                                    disableAndRestore()
                                }
                            },
                        )
                    }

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

                    if (busy) {
                        val prog = renderProgress
                        if (prog != null) {
                            LinearProgressIndicator(
                                progress = { prog.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }

                    if (!actionMessage.isNullOrBlank()) {
                        SelectionContainer {
                            Text(
                                text = actionMessage!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (actionIsError) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                    }

                    // Source mode switch: Video vs Images slideshow
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WallpaperMediaMode.entries.forEach { m ->
                            val label = when (m) {
                                WallpaperMediaMode.VIDEO -> stringResource(R.string.dwp_mode_video)
                                WallpaperMediaMode.IMAGES -> stringResource(R.string.dwp_mode_images)
                            }
                            FilterChip(
                                selected = settings.mediaMode == m,
                                enabled = !busy,
                                onClick = {
                                    if (settings.mediaMode == m) return@FilterChip
                                    val updated = settings.copy(mediaMode = m)
                                    onSettingsChanged(updated)
                                    if (settings.enabled && DexWallpaperController.hasSelectedMedia(updated) &&
                                        shizuku == ShizukuStatus.READY && dexDisplayId > 0
                                    ) {
                                        applyMedia(updated, forceReapply = true)
                                    }
                                },
                                label = { Text(label) },
                            )
                        }
                    }

                    when (settings.mediaMode) {
                        WallpaperMediaMode.VIDEO -> {
                            VideoWallpaperPreview(
                                videoUri = settings.videoUri,
                                scaleMode = settings.scaleMode,
                                fpsCap = settings.fpsCap,
                                muted = true,
                            )

                            if (settings.videoName.isNotBlank()) {
                                Text(
                                    text = settings.videoName,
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
                                if (!settings.videoUri.isNullOrBlank()) {
                                    OutlinedButton(
                                        enabled = !busy,
                                        onClick = {
                                            if (settings.enabled && shizuku == ShizukuStatus.READY) {
                                                disableAndRestore(clearVideo = true)
                                            } else {
                                                DexWallpaperController.deleteLocalCacheFiles(context)
                                                onSettingsChanged(
                                                    settings.copy(
                                                        videoUri = null,
                                                        videoName = "",
                                                        enabled = false,
                                                        appliedVideoUri = null,
                                                        appliedVideoSize = 0L,
                                                        appliedScaleMode = null,
                                                        appliedAspectKey = null,
                                                        appliedSignature = null,
                                                    ),
                                                )
                                            }
                                        },
                                    ) {
                                        Text(stringResource(R.string.dwp_clear_video))
                                    }
                                }
                            }
                        }

                        WallpaperMediaMode.IMAGES -> {
                            ImageSlideshowPreview(
                                imageUris = settings.imageUris,
                                scaleMode = settings.scaleMode,
                                intervalSec = settings.slideIntervalSec,
                            )

                            if (settings.imageUris.isNotEmpty()) {
                                SelectedImagesStrip(
                                    imageUris = settings.imageUris,
                                    enabled = !busy,
                                    onRemove = { idx ->
                                        val remaining = settings.imageUris.toMutableList().apply {
                                            if (idx in indices) removeAt(idx)
                                        }
                                        if (remaining.isEmpty()) {
                                            if (settings.enabled && shizuku == ShizukuStatus.READY) {
                                                disableAndRestore(clearImages = true)
                                            } else {
                                                DexWallpaperController.deleteLocalCacheFiles(context)
                                                onSettingsChanged(
                                                    settings.copy(
                                                        imageUris = emptyList(),
                                                        enabled = false,
                                                        appliedSignature = null,
                                                    ),
                                                )
                                            }
                                        } else {
                                            val updated = settings.copy(imageUris = remaining)
                                            onSettingsChanged(updated)
                                            if (updated.enabled && shizuku == ShizukuStatus.READY && dexDisplayId > 0) {
                                                applyMedia(updated, forceReapply = true)
                                            }
                                        }
                                    },
                                )
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    enabled = !busy,
                                    onClick = {
                                        appendImagesNext = false
                                        runCatching { multiImagePicker.launch(arrayOf("image/*")) }.onFailure { t ->
                                            val msg = "PICKER_FAILED: ${t.javaClass.simpleName}: ${t.message}"
                                            DexWallpaperController.lastErrorDetail = msg
                                            actionIsError = true
                                            actionMessage = msg
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.dwp_pick_images))
                                }
                                if (settings.imageUris.isNotEmpty() && settings.imageUris.size < WallpaperLogic.MAX_SLIDESHOW_IMAGES) {
                                    OutlinedButton(
                                        enabled = !busy,
                                        onClick = {
                                            appendImagesNext = true
                                            runCatching { multiImagePicker.launch(arrayOf("image/*")) }.onFailure { t ->
                                                val msg = "PICKER_FAILED: ${t.javaClass.simpleName}: ${t.message}"
                                                DexWallpaperController.lastErrorDetail = msg
                                                actionIsError = true
                                                actionMessage = msg
                                            }
                                        },
                                    ) {
                                        Text(stringResource(R.string.dwp_add_images))
                                    }
                                }
                                if (settings.imageUris.isNotEmpty()) {
                                    OutlinedButton(
                                        enabled = !busy,
                                        onClick = {
                                            if (settings.enabled && shizuku == ShizukuStatus.READY) {
                                                disableAndRestore(clearImages = true)
                                            } else {
                                                DexWallpaperController.deleteLocalCacheFiles(context)
                                                onSettingsChanged(
                                                    settings.copy(
                                                        imageUris = emptyList(),
                                                        enabled = false,
                                                        appliedSignature = null,
                                                    ),
                                                )
                                            }
                                        },
                                    ) {
                                        Text(stringResource(R.string.dwp_clear_video))
                                    }
                                }
                            }

                            Text(
                                text = stringResource(R.string.dwp_slide_interval),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                WallpaperLogic.SLIDESHOW_INTERVALS.forEach { sec ->
                                    FilterChip(
                                        selected = settings.slideIntervalSec == sec,
                                        enabled = !busy,
                                        onClick = {
                                            val changed = settings.slideIntervalSec != sec
                                            val updated = settings.copy(slideIntervalSec = sec)
                                            onSettingsChanged(updated)
                                            if (changed && updated.imageUris.isNotEmpty() &&
                                                shizuku == ShizukuStatus.READY && dexDisplayId > 0 && updated.enabled
                                            ) {
                                                applyMedia(updated, forceReapply = true)
                                            }
                                        },
                                        label = { Text(stringResource(R.string.dwp_seconds_format, sec)) },
                                    )
                                }
                            }
                        }
                    }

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
                                enabled = !busy,
                                onClick = {
                                    val changed = settings.scaleMode != mode
                                    val updated = settings.copy(scaleMode = mode)
                                    onSettingsChanged(updated)
                                    if (hasMedia && shizuku == ShizukuStatus.READY && dexDisplayId > 0 && (changed || !settings.enabled)) {
                                        applyMedia(updated.copy(enabled = true), forceReapply = true)
                                    }
                                },
                                label = { Text(label) },
                            )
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
                }
            }

            // Quiet collapsible diagnostics card at the bottom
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
                            style = MaterialTheme.typography.bodyMedium,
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
                        var baselineTime by remember {
                            mutableStateOf(DexWallpaperController.loadBaseline(context)?.timestamp.orEmpty())
                        }

                        fun runDiagnostics(saveAsBaseline: Boolean) {
                            if (busy) return
                            busy = true
                            scope.launch {
                                val (report, savedTs) = withContext(Dispatchers.IO) {
                                    val appPart = DexWallpaperAppProbe.buildAppReport(context, dexDisplayId)
                                    val shellPart = if (shizuku == ShizukuStatus.READY) {
                                        val guardStatus = if (settings.enabled && hasMedia && dexDisplayId > 0) {
                                            runCatching { DexWallpaperGuardClient.readStatus(context) }
                                                .getOrElse { "ERR(${it.javaClass.simpleName})" }
                                        } else {
                                            "inactive (enabled=${settings.enabled} dexDisplayId=$dexDisplayId)"
                                        }
                                        "=== Guard Daemon Status ===\n$guardStatus\n\n" +
                                            DexWallpaperProbeClient.runReadOnlyProbe(context, dexDisplayId)
                                    } else {
                                        "=== Shizuku ===\nskipped ($shizuku)"
                                    }
                                    val lastErr = DexWallpaperController.lastErrorDetail
                                    val errBlock = if (!lastErr.isNullOrBlank()) "\n=== Last Error ===\n$lastErr\n" else ""
                                    val rawCombined = "$appPart$errBlock\n$shellPart"
                                    val currentSnap = FreezeDiagnostics.parseSnapshotFromReport(shellPart)
                                    val header = if (saveAsBaseline && currentSnap != null) {
                                        DexWallpaperController.saveBaseline(context, currentSnap)
                                        "=== Baseline Saved (${currentSnap.timestamp}) ===\n\n"
                                    } else {
                                        val prev = DexWallpaperController.loadBaseline(context)
                                        if (prev != null && currentSnap != null) {
                                            "${FreezeDiagnostics.formatDiff(prev, currentSnap)}\n\n"
                                        } else {
                                            ""
                                        }
                                    }
                                    val finalReport = "$header$rawCombined"
                                    val tag = if (saveAsBaseline) "diag.baseline" else "diag.probe"
                                    DiagnosticLog.detail(context, "dexwallpaper", tag, "WallpaperDiagnostics", finalReport)
                                    finalReport to (if (saveAsBaseline && currentSnap != null) currentSnap.timestamp else null)
                                }
                                if (savedTs != null) {
                                    baselineTime = savedTs
                                    host.showMessage(context.getString(R.string.dwp_baseline_saved_toast))
                                }
                                probeReport = report
                                busy = false
                            }
                        }

                        Text(
                            text = stringResource(R.string.dwp_safety_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (baselineTime.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.dwp_baseline_active, baselineTime),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                enabled = !busy,
                                onClick = { runDiagnostics(saveAsBaseline = true) },
                            ) {
                                Text(stringResource(R.string.dwp_save_baseline))
                            }
                            OutlinedButton(
                                enabled = !busy,
                                onClick = { runDiagnostics(saveAsBaseline = false) },
                            ) {
                                Text(stringResource(R.string.dwp_run_probe))
                            }
                            if (settings.enabled && hasMedia && shizuku == ShizukuStatus.READY && dexDisplayId > 0) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        busy = true
                                        actionIsError = false
                                        actionMessage = context.getString(R.string.dwp_resuming)
                                        scope.launch {
                                            val result = DexWallpaperController.recoverActiveVideo(
                                                context = context,
                                                dexDisplayId = dexDisplayId,
                                                preferNoClear = true,
                                            )
                                            actionIsError = !result.startsWith("OK:")
                                            actionMessage = if (result.startsWith("OK:")) {
                                                context.getString(R.string.dwp_resume_ok)
                                            } else {
                                                "${context.getString(R.string.dwp_msg_apply_failed)}: $result"
                                            }
                                            probeReport = "=== Recovery Attempt ===\n$result\n\n$probeReport"
                                            busy = false
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.dwp_resume_playback))
                                }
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
