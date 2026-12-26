package com.dexadvanced.cursorfx

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.delay
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CursorFxDiagnosticsSection(
    context: Context,
    host: HostContext,
    shizuku: ShizukuStatus,
    dexDisplayId: Int,
    state: CursorFxUiState,
    onProbeCapabilities: () -> Unit,
    onProbeStatus: () -> Unit,
    onProbeExtended: () -> Unit,
    onTimedHideTest: () -> Unit,
    onEmergencyRestore: () -> Unit,
) {
    val shizukuReady = shizuku == ShizukuStatus.READY
    var telemetry by remember { mutableStateOf(CursorFxEffectOverlay.telemetry()) }

    // Refresh live performance telemetry + real-time pointer type every 250ms while Diagnostics tab is open.
    LaunchedEffect(Unit) {
        while (true) {
            telemetry = CursorFxEffectOverlay.telemetry()
            delay(250L)
        }
    }

    // 1. Emergency Recovery & Timed Native Hide/Show Test Card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.cfx_diag_safety_title), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onEmergencyRestore,
                    enabled = shizukuReady && !state.busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.cfx_btn_emergency_restore))
                }
                OutlinedButton(
                    onClick = onTimedHideTest,
                    enabled = shizukuReady && !state.busy,
                ) {
                    Text(stringResource(R.string.cfx_btn_test_hide_5s))
                }
            }
            Text(
                text = stringResource(R.string.cfx_diag_emergency_cmd_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // 2. Live Performance Telemetry Card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.cfx_diag_perf_title), style = MaterialTheme.typography.titleMedium)
            DiagRow(
                stringResource(R.string.cfx_diag_display),
                if (telemetry.displayId > 0) "#${telemetry.displayId} · ${telemetry.resolutionText}" else "DeX #$dexDisplayId",
            )
            DiagRow(
                stringResource(R.string.cfx_diag_refresh_rate),
                if (telemetry.refreshRateHz > 0f) String.format(Locale.US, "%.1f Hz", telemetry.refreshRateHz) else "—",
            )
            DiagRow(
                stringResource(R.string.cfx_diag_coord_backend),
                "${telemetry.coordinateSpace.key} · ${telemetry.renderBackend.key}",
            )
            DiagRow(
                stringResource(R.string.cfx_diag_sampling_rate),
                String.format(Locale.US, "%.1f Hz (target: %s)", telemetry.perf.sampleRateHz, if (state.settings.samplingTargetHz == 0) "Auto" else "${state.settings.samplingTargetHz} Hz"),
            )
            DiagRow(
                stringResource(R.string.cfx_diag_render_fps),
                String.format(Locale.US, "%.1f FPS · dropped=%d · effSkip=%d", telemetry.perf.renderFps, telemetry.perf.droppedFrames, telemetry.perf.effectFramesSkipped),
            )
            DiagRow(
                stringResource(R.string.cfx_diag_binder_rtt),
                String.format(Locale.US, "p50=%.2f ms · p95=%.2f ms", telemetry.perf.binderRttP50Ms, telemetry.perf.binderRttP95Ms),
            )
            DiagRow(
                stringResource(R.string.cfx_diag_sample_age),
                String.format(Locale.US, "p50=%.2f ms · p95=%.2f ms", telemetry.perf.sampleAgeP50Ms, telemetry.perf.sampleAgeP95Ms),
            )
            DiagRow(stringResource(R.string.cfx_diag_particles), telemetry.perf.particleCount.toString())
            DiagRow(
                stringResource(R.string.cfx_diag_pointer_type),
                "${telemetry.currentPointerType} (${telemetry.currentRoleLabel}) · ${telemetry.pointerSource}",
            )
            DiagRow(stringResource(R.string.cfx_diag_force_hide), telemetry.forceHideActive.toString())
            DiagRow(stringResource(R.string.cfx_diag_watchdog), telemetry.watchdogStatus)
            Text(
                text = stringResource(R.string.cfx_diag_latency_disclaimer),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // 3. Interactive Contextual Pointer Role Test Pad
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_diag_testpad_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(R.string.cfx_diag_testpad_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val testZones = remember {
                listOf(
                    "Arrow (1000)" to android.view.PointerIcon.TYPE_ARROW,
                    "Text / I-Beam (1008)" to android.view.PointerIcon.TYPE_TEXT,
                    "Hand / Link (1002)" to android.view.PointerIcon.TYPE_HAND,
                    "Move (1013)" to android.view.PointerIcon.TYPE_ALL_SCROLL,
                    "Resize EW (1014)" to android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW,
                    "Resize NS (1015)" to android.view.PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW,
                    "Diag NWSE (1017)" to android.view.PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW,
                    "Diag NESW (1016)" to android.view.PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW,
                    "Crosshair (1007)" to android.view.PointerIcon.TYPE_CROSSHAIR,
                    "Grab (1020)" to android.view.PointerIcon.TYPE_GRAB,
                    "No Drop (1012)" to android.view.PointerIcon.TYPE_NO_DROP,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, androidType) in testZones) {
                    val composeIcon = remember(androidType) {
                        PointerIcon(android.view.PointerIcon.getSystemIcon(context, androidType))
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                            .pointerHoverIcon(composeIcon)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }

    // 4. Firmware Probes & Copyable Diagnostic Report Card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_section_diagnostics), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onProbeCapabilities, enabled = shizukuReady && !state.busy) {
                    Text(stringResource(R.string.cfx_btn_probe_caps))
                }
                OutlinedButton(onClick = onProbeStatus, enabled = shizukuReady && !state.busy) {
                    Text(stringResource(R.string.cfx_btn_probe))
                }
                OutlinedButton(onClick = onProbeExtended, enabled = shizukuReady && !state.busy) {
                    Text(stringResource(R.string.cfx_btn_probe_extended))
                }
                OutlinedButton(
                    onClick = {
                        val combined = buildString {
                            appendLine("=== Live Overlay Telemetry ===")
                            appendLine("display=${telemetry.displayId} ${telemetry.resolutionText} @${telemetry.refreshRateHz}Hz")
                            appendLine("backend=${telemetry.coordinateSpace.key}/${telemetry.renderBackend.key} mode=${state.settings.renderingMode.key}")
                            appendLine("perf=${telemetry.perf.formatCompact()}")
                            appendLine("pointerType=${telemetry.currentPointerType} (${telemetry.currentRoleLabel}) src=${telemetry.pointerSource}")
                            appendLine("forceHide=${telemetry.forceHideActive} watchdog=${telemetry.watchdogStatus}")
                            if (state.diagnosticReport.isNotBlank()) {
                                appendLine()
                                append(state.diagnosticReport)
                            }
                        }
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("cursorfx_diag", combined))
                        host.showMessage(context.getString(R.string.cfx_copied))
                    },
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

@Composable
private fun DiagRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 10.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
