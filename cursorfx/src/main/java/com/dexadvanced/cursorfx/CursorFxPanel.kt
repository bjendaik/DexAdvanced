package com.dexadvanced.cursorfx

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CursorFxPanel(
    host: HostContext,
    shizuku: ShizukuStatus,
    dexDisplayId: Int,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
    heading: @Composable () -> Unit,
) {
    val context = host.activity
    val scope = rememberCoroutineScope()
    val state by CursorFxController.uiState.collectAsStateWithLifecycle()

    val previewBitmap = remember { CursorBitmapFactory.createNeonArrowBitmap() }
    val previewImage = remember(previewBitmap) { previewBitmap.asImageBitmap() }
    DisposableEffect(previewBitmap) {
        onDispose { previewBitmap.recycle() }
    }

    val shizukuReady = shizuku == ShizukuStatus.READY
    val statusText = when {
        state.busy -> stringResource(R.string.cfx_status_working)
        state.phase == CursorFxPhase.ACTIVE -> stringResource(R.string.cfx_status_active, state.remainingSeconds)
        state.phase == CursorFxPhase.RESTORED -> stringResource(R.string.cfx_status_restored)
        state.phase == CursorFxPhase.BLOCKED -> stringResource(R.string.cfx_status_blocked)
        state.phase == CursorFxPhase.ERROR -> stringResource(R.string.cfx_status_error)
        else -> stringResource(R.string.cfx_status_idle)
    }
    val dexText = if (dexDisplayId > 0) {
        stringResource(R.string.cfx_dex_connected, dexDisplayId)
    } else {
        stringResource(R.string.cfx_dex_disconnected)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        heading()

        Text(
            text = stringResource(R.string.cfx_poc_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 1. Bitmap Preview Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.cfx_preview_heading),
                    style = MaterialTheme.typography.titleMedium,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CursorPreviewSwatch(
                        label = stringResource(R.string.cfx_preview_dark),
                        bgColor = Color(0xFF14181F),
                        labelColor = Color(0xFFE2E8F0),
                        modifier = Modifier.weight(1f),
                    ) {
                        Image(
                            bitmap = previewImage,
                            contentDescription = stringResource(R.string.cfx_preview_cd),
                            filterQuality = FilterQuality.None,
                            modifier = Modifier.size(80.dp),
                        )
                    }
                    CursorPreviewSwatch(
                        label = stringResource(R.string.cfx_preview_light),
                        bgColor = Color(0xFFF1F5F9),
                        labelColor = Color(0xFF1E293B),
                        modifier = Modifier.weight(1f),
                    ) {
                        Image(
                            bitmap = previewImage,
                            contentDescription = stringResource(R.string.cfx_preview_cd),
                            filterQuality = FilterQuality.None,
                            modifier = Modifier.size(80.dp),
                        )
                    }
                }
                Text(
                    text = stringResource(
                        R.string.cfx_preview_meta,
                        CursorBitmapFactory.HOTSPOT_X.toInt(),
                        CursorBitmapFactory.HOTSPOT_Y.toInt(),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 2. Action Controls Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!shizukuReady) {
                    Text(
                        text = stringResource(R.string.cfx_shizuku_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(onClick = { host.manageShizuku() }) {
                        Text(stringResource(R.string.cfx_btn_manage_shizuku))
                    }
                } else {
                    Text(
                        text = stringResource(R.string.cfx_dex_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    tooltip(stringResource(R.string.tip_cfx_test)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    CursorFxController.applyCustomCursor(context, dexDisplayId)
                                }
                            },
                            enabled = shizukuReady && !state.busy,
                        ) {
                            Text(stringResource(R.string.cfx_btn_test))
                        }
                    }

                    tooltip(stringResource(R.string.tip_cfx_restore)) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    CursorFxController.restoreSamsungCursor(
                                        context = context,
                                        reason = "manual_button",
                                        forceRestore = true,
                                    )
                                }
                            },
                            enabled = shizukuReady && !state.busy,
                        ) {
                            Text(stringResource(R.string.cfx_btn_restore))
                        }
                    }
                }

                if (state.phase == CursorFxPhase.ACTIVE && state.remainingSeconds > 0) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.cfx_auto_restore_countdown, state.remainingSeconds),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LinearProgressIndicator(
                            progress = { state.remainingFraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else if (state.busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // 3. Status & Verification Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.cfx_section_status),
                    style = MaterialTheme.typography.titleMedium,
                )
                StatusRow(stringResource(R.string.cfx_label_shizuku), shizuku.name)
                StatusRow(stringResource(R.string.cfx_label_dex), dexText)
                StatusRow(stringResource(R.string.cfx_label_cursor_state), statusText)
                StatusRow(
                    stringResource(R.string.cfx_label_api_used),
                    state.apiUsed.ifBlank { stringResource(R.string.cfx_value_none) },
                )
                StatusRow(
                    stringResource(R.string.cfx_label_binder),
                    state.binderSummary.ifBlank { stringResource(R.string.cfx_value_none) },
                )
                if (state.lastDetail.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (state.lastCode.isNotBlank()) "[${state.lastCode}] ${state.lastDetail}" else state.lastDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.phase == CursorFxPhase.ERROR || state.phase == CursorFxPhase.BLOCKED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }

        // 4. Diagnostic Report Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.cfx_section_diagnostics),
                    style = MaterialTheme.typography.titleMedium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                CursorFxController.probeCurrentState(context, dexDisplayId)
                            }
                        },
                        enabled = shizukuReady && !state.busy,
                    ) {
                        Text(stringResource(R.string.cfx_btn_probe))
                    }
                    OutlinedButton(
                        onClick = {
                            val report = state.diagnosticReport
                            if (report.isNotBlank()) {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("cursorfx_report", report))
                                host.showMessage(context.getString(R.string.cfx_copied))
                            }
                        },
                        enabled = state.diagnosticReport.isNotBlank(),
                    ) {
                        Text(stringResource(R.string.cfx_btn_copy))
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                ) {
                    SelectionContainer {
                        Text(
                            text = state.diagnosticReport.ifBlank { stringResource(R.string.cfx_diagnostics_empty) },
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CursorPreviewSwatch(
    label: String,
    bgColor: Color,
    labelColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier.size(88.dp),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = labelColor,
        )
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
