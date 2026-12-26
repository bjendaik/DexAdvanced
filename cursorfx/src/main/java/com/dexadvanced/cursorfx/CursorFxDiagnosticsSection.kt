package com.dexadvanced.cursorfx

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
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
    isVi: Boolean,
    onToggleCalibrationDebug: (Boolean) -> Unit,
    onSelectCoordinateSpace: (CursorCoordinateMapper.CoordinateSpace) -> Unit,
    onProbeCapabilities: () -> Unit,
    onProbeStatus: () -> Unit,
    onProbeExtended: () -> Unit,
    onTimedHideTest: () -> Unit,
    onEmergencyRestore: () -> Unit,
) {
    val shizukuReady = shizuku == ShizukuStatus.READY
    var telemetry by remember { mutableStateOf(CursorFxEffectOverlay.telemetry()) }
    var checkedPoints by remember { mutableStateOf(emptySet<String>()) }

    // Refresh live performance, calibration, and pointer type telemetry every 250ms while tab is open.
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

    // 2. DEV.4 Coordinate Calibration & 9-Point Debug Tool Card
    Card(modifier = Modifier.fillMaxWidth()) {
        val cal = telemetry.calibration
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_cal_title), style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.cfx_cal_toggle_label),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                Switch(
                    checked = state.settings.calibrationDebugEnabled,
                    onCheckedChange = onToggleCalibrationDebug,
                )
            }
            Text(
                text = stringResource(R.string.cfx_cal_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = state.settings.coordinateSpace == CursorCoordinateMapper.CoordinateSpace.LOGICAL,
                    onClick = { onSelectCoordinateSpace(CursorCoordinateMapper.CoordinateSpace.LOGICAL) },
                    label = { Text(stringResource(R.string.cfx_coord_logical)) },
                )
                FilterChip(
                    selected = state.settings.coordinateSpace == CursorCoordinateMapper.CoordinateSpace.PHYSICAL,
                    onClick = { onSelectCoordinateSpace(CursorCoordinateMapper.CoordinateSpace.PHYSICAL) },
                    label = { Text(stringResource(R.string.cfx_coord_physical)) },
                )
                FilterChip(
                    selected = state.settings.coordinateSpace == CursorCoordinateMapper.CoordinateSpace.TOPOLOGY_DP,
                    onClick = { onSelectCoordinateSpace(CursorCoordinateMapper.CoordinateSpace.TOPOLOGY_DP) },
                    label = { Text(stringResource(R.string.cfx_coord_topology_dp)) },
                )
            }

            HorizontalDivider()
            DiagRow(stringResource(R.string.cfx_cal_raw_logical), formatPair(cal.rawLogicalX, cal.rawLogicalY))
            DiagRow(stringResource(R.string.cfx_cal_raw_physical), formatPair(cal.rawPhysicalX, cal.rawPhysicalY))
            DiagRow(stringResource(R.string.cfx_cal_display_bounds), cal.displayBoundsText.ifBlank { "—" })
            DiagRow(stringResource(R.string.cfx_cal_physical_bounds), cal.physicalBoundsText.ifBlank { "—" })
            DiagRow(stringResource(R.string.cfx_cal_overlay_bounds), "${cal.overlayBoundsText.ifBlank { "—" }} · origin ${cal.overlayOriginText.ifBlank { "—" }}")
            DiagRow(stringResource(R.string.cfx_cal_canvas_bounds), "${cal.canvasBoundsText.ifBlank { "—" }} · usable ${cal.usableBoundsText.ifBlank { "—" }}")
            DiagRow(stringResource(R.string.cfx_cal_scale_xy), String.format(Locale.US, "scaleX=%.4f · scaleY=%.4f", cal.scaleX, cal.scaleY))
            DiagRow(stringResource(R.string.cfx_cal_local_xy), formatPair(cal.localX, cal.localY))
            DiagRow(stringResource(R.string.cfx_cal_bitmap_dims), "src=${cal.sourceBitmapDims.ifBlank { "—" }} · ren=${cal.renderedBitmapDims.ifBlank { "—" }}")
            DiagRow(stringResource(R.string.cfx_cal_hotspots), "orig=${cal.sourceHotspotText.ifBlank { "—" }} · scaled=${cal.scaledHotspotText.ifBlank { "—" }}")
            DiagRow(stringResource(R.string.cfx_cal_final_draw), cal.finalDrawText.ifBlank { "—" })
            DiagRow(stringResource(R.string.cfx_cal_insets), cal.insetsText.ifBlank { "—" })
            DiagRow(stringResource(R.string.cfx_cal_taskbar_region), "${cal.taskbarRectText} · ${telemetry.regionState}")
            DiagRow(stringResource(R.string.cfx_cal_window_info), cal.windowTypeText)

            HorizontalDivider()
            Text(stringResource(R.string.cfx_cal_9pt_title), style = MaterialTheme.typography.labelMedium)
            val ninePoints = remember(isVi) {
                if (isVi) {
                    listOf(
                        "tl" to "Trên-Trái", "tc" to "Trên-Giữa", "tr" to "Trên-Phải",
                        "ml" to "Giữa-Trái", "cc" to "Tâm", "mr" to "Giữa-Phải",
                        "bl" to "Dưới-Trái", "bc" to "Dưới-Giữa", "br" to "Dưới-Phải",
                    )
                } else {
                    listOf(
                        "tl" to "Top-Left", "tc" to "Top-Center", "tr" to "Top-Right",
                        "ml" to "Mid-Left", "cc" to "Center", "mr" to "Mid-Right",
                        "bl" to "Bottom-Left", "bc" to "Bottom-Center", "br" to "Bottom-Right",
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((key, label) in ninePoints) {
                    val checked = key in checkedPoints
                    FilterChip(
                        selected = checked,
                        onClick = { checkedPoints = if (checked) checkedPoints - key else checkedPoints + key },
                        label = { Text(if (checked) "✓ $label" else label) },
                    )
                }
            }
        }
    }

    // 3. DEV.4 Device Compatibility Matrix Card
    Card(modifier = Modifier.fillMaxWidth()) {
        val profile = state.capabilityProfile
        val sel = state.backendSelection
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.cfx_compat_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(R.string.cfx_compat_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DiagRow(
                stringResource(R.string.cfx_compat_device),
                "${profile?.manufacturer?.ifBlank { Build.MANUFACTURER } ?: Build.MANUFACTURER} ${profile?.model?.ifBlank { Build.MODEL } ?: Build.MODEL}",
            )
            DiagRow(
                stringResource(R.string.cfx_compat_os),
                "Android ${profile?.androidVersion?.ifBlank { Build.VERSION.RELEASE } ?: Build.VERSION.RELEASE} (SDK ${profile?.sdkInt?.takeIf { it > 0 } ?: Build.VERSION.SDK_INT}) · One UI ${profile?.oneUiVersion?.ifBlank { "—" } ?: "—"}",
            )
            DiagRow(
                stringResource(R.string.cfx_compat_shizuku),
                if (profile?.shizukuAvailable == true) "UID ${profile.shizukuUid}" else shizuku.name,
            )
            DiagRow(
                stringResource(R.string.cfx_compat_dex),
                if (dexDisplayId > 0) "Display #$dexDisplayId" else stringResource(R.string.cfx_dex_disconnected),
            )
            DiagRow(
                stringResource(R.string.cfx_compat_current_backend),
                sel?.let { if (isVi) it.selected.viLabel else it.selected.enLabel } ?: "Not tested",
            )
            HorizontalDivider()
            CapabilityRow(stringResource(R.string.cfx_compat_cap_native), profile?.nativeBitmap, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_mc), profile?.multiControlService, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_hide), profile?.forceHideCursor, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_logical), profile?.logicalCursorPos, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_physical), profile?.physicalCursorPos, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_contextual), profile?.contextualPointerType, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_listener), profile?.pointerIconListener, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_overlay), profile?.overlayWindow, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_taskbar), profile?.taskbarCoverage, isVi)
            CapabilityRow(stringResource(R.string.cfx_compat_cap_watchdog), profile?.watchdog, isVi)
            DiagRow(stringResource(R.string.cfx_compat_taskbar_live), telemetry.taskbarCoverageSummary)

            if (sel != null && sel.blockedReason.isNotBlank()) {
                Text(sel.blockedReason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            OutlinedButton(onClick = onProbeCapabilities, enabled = !state.busy) {
                Text(stringResource(R.string.cfx_btn_run_compat_test))
            }
        }
    }

    // 4. Live Performance Telemetry Card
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

    // 5. Interactive Contextual Pointer Role Test Pad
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

    // 6. Firmware Probes & Copyable Diagnostic Report Card
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cfx_section_diagnostics), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onProbeCapabilities, enabled = !state.busy) {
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
                        val cal = telemetry.calibration
                        val combined = buildString {
                            appendLine("=== CursorFX 0.1.0-dev.4 Live Telemetry ===")
                            appendLine("display=${telemetry.displayId} ${telemetry.resolutionText} @${telemetry.refreshRateHz}Hz")
                            appendLine("backend=${telemetry.coordinateSpace.key}/${telemetry.renderBackend.key} mode=${state.settings.renderingMode.key} autoFallback=${state.settings.autoSystemRegionFallback}")
                            appendLine("perf=${telemetry.perf.formatCompact()}")
                            appendLine("pointerType=${telemetry.currentPointerType} (${telemetry.currentRoleLabel}) src=${telemetry.pointerSource}")
                            appendLine("forceHide=${telemetry.forceHideActive} watchdog=${telemetry.watchdogStatus} region=${telemetry.regionState}")
                            appendLine("taskbar=${telemetry.taskbarCoverageSummary}")
                            appendLine("=== Calibration & Window Bounds ===")
                            appendLine("displayBounds=${cal.displayBoundsText} physical=${cal.physicalBoundsText} usable=${cal.usableBoundsText}")
                            appendLine("overlayBounds=${cal.overlayBoundsText} origin=${cal.overlayOriginText} canvas=${cal.canvasBoundsText} coversFull=${cal.coversFullDisplay}")
                            appendLine("insets=${cal.insetsText} taskbarRect=${cal.taskbarRectText}")
                            appendLine("window=${cal.windowTypeText} flags=${cal.windowFlagsText}")
                            appendLine(String.format(Locale.US, "scale=(%.4f,%.4f) bitmapSrc=%s ren=%s hsSrc=%s hsScl=%s", cal.scaleX, cal.scaleY, cal.sourceBitmapDims, cal.renderedBitmapDims, cal.sourceHotspotText, cal.scaledHotspotText))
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

private fun formatPair(x: Float, y: Float): String =
    if (x.isFinite() && y.isFinite()) String.format(Locale.US, "(%.1f, %.1f)", x, y) else "—"

@Composable
private fun CapabilityRow(
    label: String,
    status: CursorCompatibilityEngine.CapabilityStatus?,
    isVi: Boolean,
) {
    val st = status ?: CursorCompatibilityEngine.CapabilityStatus.NOT_TESTED
    val text = if (isVi) st.viLabel else st.enLabel
    val color: Color = when (st) {
        CursorCompatibilityEngine.CapabilityStatus.SUPPORTED -> MaterialTheme.colorScheme.primary
        CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED -> MaterialTheme.colorScheme.tertiary
        CursorCompatibilityEngine.CapabilityStatus.UNSUPPORTED,
        CursorCompatibilityEngine.CapabilityStatus.FAILED -> MaterialTheme.colorScheme.error
        CursorCompatibilityEngine.CapabilityStatus.NOT_TESTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 10.dp),
        )
        Text(text = text, style = MaterialTheme.typography.bodySmall, color = color)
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
