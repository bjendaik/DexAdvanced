package com.dexadvanced.dexwallpaper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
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
    var probeReport by remember { mutableStateOf("") }
    var probeBusy by remember { mutableStateOf(false) }
    var tokenResult by remember { mutableStateOf("") }

    val pickVideo: () -> Unit = {
        host.launchDocumentPicker(arrayOf("video/*")) { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val name = WallpaperPrefs.resolveDisplayName(context, uri)
            onSettingsChanged(
                settings.copy(
                    videoUri = uri.toString(),
                    videoName = name,
                ),
            )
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
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                ) {
                    Text(
                        text = stringResource(R.string.dwp_poc_badge),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.dwp_poc_notice),
                    style = MaterialTheme.typography.bodySmall,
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
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.dwp_section_probe),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.dwp_probe_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !probeBusy,
                        onClick = {
                            probeBusy = true
                            scope.launch {
                                val report = withContext(Dispatchers.IO) {
                                    val appPart = DexWallpaperAppProbe.buildAppReport(context, dexDisplayId)
                                    val shellPart = if (shizuku == ShizukuStatus.READY) {
                                        DexWallpaperProbeClient.runReadOnlyProbe(context, dexDisplayId)
                                    } else {
                                        "=== Shizuku UID 2000 Probe ===\nskipped ($shizuku)"
                                    }
                                    val combined = buildString {
                                        append(appPart)
                                        appendLine()
                                        append(shellPart)
                                        if (tokenResult.isNotBlank()) {
                                            appendLine()
                                            appendLine("=== TYPE_WALLPAPER Token Test ===")
                                            appendLine(tokenResult)
                                        }
                                    }
                                    DiagnosticLog.detail(context, "dexwallpaper", "poc.probe", "PocProbeReport", combined)
                                    combined
                                }
                                probeReport = report
                                probeBusy = false
                            }
                        },
                    ) {
                        Text(
                            stringResource(
                                if (probeBusy) R.string.dwp_running_probe else R.string.dwp_run_probe,
                            ),
                        )
                    }

                    OutlinedButton(
                        enabled = !probeBusy && shizuku == ShizukuStatus.READY && dexDisplayId > 0,
                        onClick = {
                            probeBusy = true
                            scope.launch {
                                val result = DexWallpaperProbeClient.testWallpaperToken(context, dexDisplayId)
                                tokenResult = result
                                DiagnosticLog.detail(context, "dexwallpaper", "poc.token-test", "WallpaperTokenTest", result)
                                probeReport = if (probeReport.isBlank()) {
                                    "=== TYPE_WALLPAPER Token Test ===\n$result"
                                } else {
                                    "$probeReport\n\n=== TYPE_WALLPAPER Token Test ===\n$result"
                                }
                                probeBusy = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.dwp_test_token))
                    }

                    Button(
                        enabled = !probeBusy && shizuku == ShizukuStatus.READY && dexDisplayId > 0,
                        onClick = {
                            probeBusy = true
                            scope.launch {
                                val result = DexWallpaperProbeClient.testLiveComponentOnDex(
                                    context,
                                    dexDisplayId,
                                    "com.google.android.apps.aiwallpapers/.service.AiWallpaperService",
                                )
                                DiagnosticLog.detail(context, "dexwallpaper", "poc.live-test", "DexLiveTest", result)
                                probeReport = if (probeReport.isBlank()) result else "$probeReport\n\n$result"
                                probeBusy = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.dwp_test_live))
                    }

                    OutlinedButton(
                        enabled = !probeBusy && shizuku == ShizukuStatus.READY && dexDisplayId > 0,
                        onClick = {
                            probeBusy = true
                            scope.launch {
                                val result = DexWallpaperProbeClient.testLiveComponentOnDex(
                                    context,
                                    dexDisplayId,
                                    "com.samsung.android.wallpaper.live/.infinity.InfinityWallpaper",
                                )
                                DiagnosticLog.detail(context, "dexwallpaper", "poc.infinity-test", "DexInfinityTest", result)
                                probeReport = if (probeReport.isBlank()) result else "$probeReport\n\n$result"
                                probeBusy = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.dwp_test_infinity))
                    }

                    OutlinedButton(
                        enabled = !probeBusy,
                        onClick = pickVideo,
                    ) {
                        Text(stringResource(R.string.dwp_pick_video))
                    }

                    Button(
                        enabled = !probeBusy && shizuku == ShizukuStatus.READY && dexDisplayId > 0 && !settings.videoUri.isNullOrBlank(),
                        onClick = {
                            probeBusy = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    val cacheDir = context.externalCacheDir ?: context.cacheDir
                                    val dest = File(cacheDir, "dexwp_poc.mp4")
                                    runCatching {
                                        context.contentResolver.openInputStream(Uri.parse(settings.videoUri!!))?.use { input ->
                                            dest.outputStream().use { out -> input.copyTo(out) }
                                        } ?: error("Cannot open selected video URI")
                                    }.onFailure {
                                        return@withContext "FAILED: copy selected video: ${it.javaClass.simpleName}: ${it.message}"
                                    }
                                    DexWallpaperProbeClient.testNativeVideoOnDex(context, dexDisplayId, dest.absolutePath)
                                }
                                DiagnosticLog.detail(context, "dexwallpaper", "poc.video-test", "DexVideoTest", result)
                                probeReport = if (probeReport.isBlank()) result else "$probeReport\n\n$result"
                                probeBusy = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.dwp_test_video))
                    }

                    OutlinedButton(
                        enabled = !probeBusy && shizuku == ShizukuStatus.READY,
                        onClick = {
                            probeBusy = true
                            scope.launch {
                                val result = DexWallpaperProbeClient.restoreDexWallpaper(context, -1)
                                runCatching { File(context.externalCacheDir ?: context.cacheDir, "dexwp_poc.mp4").delete() }
                                DiagnosticLog.detail(context, "dexwallpaper", "poc.restore", "DexRestore", result)
                                probeReport = if (probeReport.isBlank()) result else "$probeReport\n\n$result"
                                probeBusy = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.dwp_restore_dex))
                    }

                    OutlinedButton(
                        enabled = !probeBusy && shizuku == ShizukuStatus.READY,
                        onClick = {
                            probeBusy = true
                            scope.launch {
                                val result = DexWallpaperProbeClient.testDexWallpaperPermissionGate(context, dexDisplayId)
                                DiagnosticLog.detail(context, "dexwallpaper", "poc.api-sigs", "DexWallpaperApiSigs", result)
                                probeReport = if (probeReport.isBlank()) result else "$probeReport\n\n$result"
                                probeBusy = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.dwp_test_gate))
                    }

                    if (probeReport.isNotBlank()) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("DeX Wallpaper POC", probeReport))
                                host.showMessage(context.getString(R.string.dwp_copied))
                            },
                        ) {
                            Text(stringResource(R.string.dwp_copy_report))
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.dwp_test_token_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (settings.videoName.isNotBlank()) {
                    Text(
                        text = "${stringResource(R.string.dwp_overview_video)}: ${settings.videoName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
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

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.dwp_section_video),
                    style = MaterialTheme.typography.titleMedium,
                )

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

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = pickVideo) {
                        Text(stringResource(R.string.dwp_pick_video))
                    }
                    if (!settings.videoUri.isNullOrBlank()) {
                        OutlinedButton(
                            onClick = {
                                onSettingsChanged(
                                    settings.copy(
                                        videoUri = null,
                                        videoName = "",
                                        enabled = false,
                                    ),
                                )
                            },
                        ) {
                            Text(stringResource(R.string.dwp_clear_video))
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
                            onClick = { onSettingsChanged(settings.copy(scaleMode = mode)) },
                            label = { Text(label) },
                        )
                    }
                }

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
                    Text(
                        text = stringResource(R.string.dwp_mute_label),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = settings.muted,
                        onCheckedChange = { onSettingsChanged(settings.copy(muted = it)) },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.dwp_auto_apply_label),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = settings.autoApply,
                        onCheckedChange = { onSettingsChanged(settings.copy(autoApply = it)) },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.dwp_enable_label),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.dwp_enable_blocked),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = false,
                        enabled = false,
                        onCheckedChange = {},
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.dwp_section_limits),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.dwp_limits_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        }
    }
}
