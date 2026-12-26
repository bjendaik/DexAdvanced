package com.dexadvanced.multimonitor

import com.dexadvanced.bridge.tutorialAnchor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.dexadvanced.lab.ResponsiveTwoColumn
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private typealias MonitorTooltip = @Composable (String, @Composable () -> Unit) -> Unit

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MultiMonitorPage(shizuku: ShizukuStatus, tooltip: MonitorTooltip, heading: @Composable () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val remote by MultiMonitorClient.service.collectAsState()
    val bindingError by MultiMonitorClient.bindingError.collectAsState()
    var snapshot by remember { mutableStateOf(Bundle.EMPTY) }
    var operationError by remember { mutableStateOf("") }
    var refreshError by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var startingSearch by remember { mutableStateOf(false) }
    var probeRunning by remember { mutableStateOf(false) }
    var probeReport by remember { mutableStateOf("") }
    var probeError by remember { mutableStateOf("") }
    var probeCopied by remember { mutableStateOf(false) }
    var snapDiagRunning by remember { mutableStateOf(false) }
    var snapDiagReport by remember { mutableStateOf("") }
    var snapDiagError by remember { mutableStateOf("") }
    var snapDiagCopied by remember { mutableStateOf(false) }
    var xferRunning by remember { mutableStateOf(false) }
    var xferTasks by remember { mutableStateOf<List<Bundle>>(emptyList()) }
    var xferDesks by remember { mutableStateOf<List<Bundle>>(emptyList()) }
    var xferDisplays by remember { mutableStateOf<List<Bundle>>(emptyList()) }
    var xferSelectedTaskId by remember { mutableStateOf<Int?>(null) }
    var xferSelectedDisplayId by remember { mutableStateOf<Int?>(null) }
    var xferSelectedDeskId by remember { mutableStateOf<Int?>(null) }
    var xferReport by remember { mutableStateOf("") }
    var xferError by remember { mutableStateOf("") }
    var xferCopied by remember { mutableStateOf(false) }
    LaunchedEffect(shizuku) {
        if (shizuku == ShizukuStatus.READY) MultiMonitorClient.ensureBound(context)
        else MultiMonitorClient.unavailable()
    }
    LaunchedEffect(remote, lifecycle) {
        val service = remote
        snapshot = Bundle.EMPTY
        refreshError = ""
        if (service != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    snapshot = withContext(Dispatchers.IO) {
                        MultiMonitorClient.snapshotWithDragState(service)
                    }
                    refreshError = ""
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (refreshError.isEmpty()) com.dexadvanced.shizuku.DiagnosticLog.report(
                        context, "multimonitor", "binder.snapshot", error, "MultiMonitorPage.snapshot",
                    )
                    refreshError = context.getString(R.string.mm_tour_operation_failed)
                }
                delay(if (snapshot.getLong("scanEndsAt") > 0 || snapshot.getBoolean("preparing")
                    || snapshot.getBoolean("dragBusy") || snapshot.getBoolean("hasHdcpRecovery")) 300 else 1000)
            }
        }
    }

    fun action(
        search: Boolean = false,
        resource: String? = com.dexadvanced.sdk.ResourceCatalog.DISPLAY_WIRELESS_MIRACAST,
        block: (IMultiMonitor) -> Unit,
    ) {
        val service = remote ?: return
        if (working) return
        working = true
        startingSearch = search
        operationError = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { MultiMonitorClient.perform(resource, block) }
                snapshot = withContext(Dispatchers.IO) { service.snapshot() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                com.dexadvanced.shizuku.DiagnosticLog.report(context, "multimonitor", "display.command", error, "MultiMonitorPage.action")
                operationError = context.getString(R.string.mm_tour_operation_failed)
            } finally {
                startingSearch = false
                working = false
            }
        }
    }

    val phase = snapshot.getString("phase").orEmpty()
    val active = snapshot.getInt("activeState", -1)
    val pending = snapshot.getBoolean("pending")
    val preparing = snapshot.getBoolean("preparing")
    val scanStartedAt = snapshot.getLong("scanStartedAt")
    val scanEndsAt = snapshot.getLong("scanEndsAt")
    val feature = snapshot.getInt("feature", -1)
    val canRequest = remote != null && refreshError.isEmpty() && !working && !pending && !preparing && active == 0 &&
        !snapshot.getBoolean("wirelessDisplayBusy")
    val receivers = if (startingSearch) emptyList() else snapshot.rows("receivers")
    val saved = snapshot.rows("savedReceivers")
    val searching = startingSearch || scanEndsAt > 0 || preparing
    val canSearch = snapshot.getBoolean("canSearch")
    val searchNeedsWifi = snapshot.getBoolean("searchNeedsWifi")
    val enablingWifi = (startingSearch && searchNeedsWifi) || phase == "enablingWifi"
    val wirelessAvailable = feature == MiracastPlatform.WFD_ON || feature == MiracastPlatform.WFD_OFF
    val resultsListState = rememberLazyListState()
    val savedListState = rememberLazyListState()
    val connect: (String) -> Unit = { address -> action { it.connect(address) } }
    val disconnect: (String) -> Unit = { address -> action { it.disconnect(address) } }

    val arrangementCard: @Composable () -> Unit = {
        MonitorCard {
            tooltip(stringResource(R.string.tip_mm_arrangement)) {
                Text(stringResource(R.string.mm_arrangement), style = MaterialTheme.typography.titleMedium)
            }
            val layout = snapshot.getBundle("pointerLayout")
            if (layout != null) {
                PointerLayoutPanel(layout, enabled = remote != null && !working) { revision, displayId, x, y ->
                    action(resource = com.dexadvanced.sdk.ResourceCatalog.DISPLAY_POINTER_LAYOUT) {
                        it.applyPointerLayout(revision, displayId, x, y)
                    }
                }
            } else {
                Text(stringResource(if (snapshot.containsKey("pointerLayoutError")) R.string.mm_arrange_unavailable
                    else R.string.mm_arrange_waiting))
            }
            snapshot.getString("pointerSyncError")?.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    val flowPointerState = snapshot.getInt("flowPointerState", -1)
    val flowPointerError = snapshot.getString("flowPointerError").orEmpty()
    val showFlowPointerSwitch = remote != null
    val showDragSwitch = snapshot.getBoolean("dragSupported") && snapshot.getBoolean("dragAvailable")
    val showDragRecovery = snapshot.getBoolean("dragPending") && !snapshot.getBoolean("dragEnabled") && !snapshot.getBoolean("dragBusy")
    val dragErrorText = snapshot.getString("dragError").orEmpty()
    val dragCard: @Composable () -> Unit = {
        MonitorCard {
            val enabled = snapshot.getBoolean("dragEnabled")
            val busyDrag = snapshot.getBoolean("dragBusy")
            val pendingDrag = snapshot.getBoolean("dragPending")
            if (showFlowPointerSwitch) {
                tooltip(stringResource(R.string.zzz_mm_drag_zzzzzzz_flow_pointer_tip)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            stringResource(R.string.zzz_mm_drag_zzzzzz_flow_pointer_title),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Switch(
                            checked = flowPointerState == 1,
                            enabled = !working && flowPointerState in 0..1,
                            onCheckedChange = { next ->
                                action(resource = null) { MultiMonitorClient.setFlowPointerToDeviceScreen(it, next) }
                            },
                        )
                    }
                }
                if (flowPointerError.isNotEmpty()) {
                    Text(flowPointerError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (showFlowPointerSwitch && (showDragSwitch || showDragRecovery || dragErrorText.isNotEmpty())) {
                HorizontalDivider()
            }
            if (showDragSwitch) {
                tooltip(stringResource(R.string.zzz_mm_drag_zzzzzzz_window_drag_tip)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            stringResource(R.string.zz_mm_drag_title),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Switch(
                            checked = enabled,
                            enabled = remote != null && !working && (enabled || (!pendingDrag && !busyDrag)),
                            onCheckedChange = { next -> action(resource = null) { MultiMonitorClient.setDragEnabled(it, next) } },
                        )
                    }
                }
                EdgeDragDelaySelector(
                    selectedMs = snapshot.getInt("dragResetDelayMs", 0),
                    enabled = remote != null && !working,
                    onSelect = { delayMs ->
                        action(resource = null) { MultiMonitorClient.setDragResetDelay(it, delayMs) }
                    },
                )
                HorizontalDivider()
                val legacyEnabled = snapshot.getBoolean("dragLegacyEnabled", false)
                val legacyImmediate = snapshot.getBoolean("dragLegacyImmediate", true)
                val legacyTarget = snapshot.getInt("dragLegacyTarget", LegacyResetExperiment.TARGET_DISPLAY_0)
                val legacyReqTrigger = snapshot.getString("dragLegacyRequestedTrigger").orEmpty().ifEmpty { "edge_triggered" }
                val legacyEffTrigger = snapshot.getString("dragLegacyEffectiveTrigger").orEmpty().ifEmpty { "edge_triggered" }
                val legacyReqTarget = snapshot.getString("dragLegacyRequestedTarget").orEmpty().ifEmpty { "external" }
                val legacyEffTarget = snapshot.getString("dragLegacyEffectiveTarget").orEmpty().ifEmpty { "external" }
                val legacyRouteOk = snapshot.getBoolean("dragLegacyRouteVerified", false)
                val legacyRouteFail = snapshot.getString("dragLegacyRouteFailure").orEmpty()
                val legacyDeferred = snapshot.getBoolean("dragLegacyDeferred", false)
                val legacyPhoneWake = snapshot.getBoolean("dragLegacyPhoneWake", false)
                val flowPointerState = snapshot.getInt("flowPointerState", -1)
                val phonePtrOn = flowPointerState == 1
                val phonePtrOff = flowPointerState == 0
                val phoneExcludedFromTopology = snapshot.getInt("dragPhoneInTopology", -1) == 0
                val display0Eligible = phonePtrOff && phoneExcludedFromTopology
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_legacy_title),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_legacy_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        checked = legacyEnabled,
                        enabled = remote != null && !working,
                        onCheckedChange = { next ->
                            action(resource = null) { it.setLegacyResetExperiment(next, legacyImmediate, legacyTarget) }
                        },
                    )
                }
                if (legacyEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_immediate_title),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(
                                stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_immediate_desc),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(
                            checked = legacyImmediate,
                            enabled = remote != null && !working,
                            onCheckedChange = { next ->
                                action(resource = null) { it.setLegacyResetExperiment(true, next, legacyTarget) }
                            },
                        )
                    }
                    Text(
                        stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_target_label),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilterChip(
                            selected = legacyTarget == LegacyResetExperiment.TARGET_EXTERNAL,
                            enabled = remote != null && !working,
                            onClick = {
                                action(resource = null) {
                                    it.setLegacyResetExperiment(true, legacyImmediate, LegacyResetExperiment.TARGET_EXTERNAL)
                                }
                            },
                            label = { Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_target_external)) },
                        )
                        FilterChip(
                            selected = legacyTarget == LegacyResetExperiment.TARGET_DISPLAY_0 && display0Eligible,
                            enabled = remote != null && !working && display0Eligible,
                            onClick = {
                                action(resource = null) {
                                    it.setLegacyResetExperiment(true, legacyImmediate, LegacyResetExperiment.TARGET_DISPLAY_0)
                                }
                            },
                            label = { Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_target_phone)) },
                        )
                    }
                    Text(
                        stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzzz_dev11_recommended_note),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (phonePtrOn && legacyTarget == LegacyResetExperiment.TARGET_DISPLAY_0) {
                        Text(
                            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_phone_pointer_block),
                            color = MaterialTheme.colorScheme.secondary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_status_trigger, legacyReqTrigger, legacyEffTrigger),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        stringResource(
                            R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_status_target,
                            legacyReqTarget,
                            legacyEffTarget,
                            if (legacyRouteOk) "VERIFIED" else "UNVERIFIED",
                            legacyRouteFail.ifEmpty { "NONE" },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (legacyDeferred) {
                        Text(
                            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_deferred),
                            color = MaterialTheme.colorScheme.secondary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (legacyPhoneWake) {
                        Text(
                            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzzz_dev10_phone_wake),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                HorizontalDivider()
                val transferMode = snapshot.getInt("dragTransferMode", 1)
                val transferStatus = snapshot.getString("dragNativeTransferSupported").orEmpty().ifEmpty { "SUPPORTED_VERIFIED" }
                val continuousStatus = snapshot.getString("dragContinuousDragStatus").orEmpty().ifEmpty { "SUPPORTED_VERIFIED" }
                val slowEdgeStatus = snapshot.getString("dragSlowFirstEdgeStatus").orEmpty().ifEmpty { "UNRESOLVED" }
                val explicitStatus = snapshot.getString("dragExplicitTransferStatus").orEmpty().ifEmpty { "SUPPORTED_VERIFIED" }
                val antiSnapStatus = snapshot.getString("dragAntiSnapCapability").orEmpty().ifEmpty { "UNSUPPORTED_CONFIRMED" }
                val observedCrossings = snapshot.getString("dragObservedCrossings").orEmpty().ifEmpty { "none" }
                val deskMap = snapshot.getString("dragDisplayDeskMap").orEmpty().ifEmpty { "none" }
                val mouseDev = snapshot.getString("dragPhysicalMouseDevice").orEmpty().ifEmpty { "UNKNOWN" }
                val btnAvail = snapshot.getString("dragButtonObserverStatus").orEmpty().ifEmpty { "UNKNOWN" }
                val btnState = snapshot.getString("dragButtonState").orEmpty().ifEmpty { "UNKNOWN" }
                val topoGen = snapshot.getLong("dragTopologyGeneration", 0L)
                val verifiedRoutes = snapshot.getString("dragVerifiedRoutes").orEmpty().ifEmpty { "none" }
                val recoveryState = snapshot.getString("dragRecoveryState").orEmpty().ifEmpty { "IDLE" }
                val lastResult = snapshot.getString("dragLastVerifiedResult").orEmpty().ifEmpty { "NONE" }
                Text(
                    stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzz_dev8_mode_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzz_dev7_recovery_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        0 to R.string.zzz_mm_drag_zzzzzzzzzzzzz_dev8_mode_off,
                        1 to R.string.zzz_mm_drag_zzzzzzzzzzzzz_dev8_mode_exact,
                        2 to R.string.zzz_mm_drag_zzzzzzzzzzzzzz_dev9_mode_antisnap,
                    ).forEach { (code, labelRes) ->
                        FilterChip(
                            selected = transferMode == code,
                            enabled = remote != null && !working,
                            onClick = { action(resource = null) { it.setNativeTransferMode(code) } },
                            label = { Text(stringResource(labelRes)) },
                        )
                    }
                }
                if (transferMode == 2) {
                    Text(
                        stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzz_dev9_stab_unavailable),
                        color = MaterialTheme.colorScheme.secondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzz_dev7_transfer_status, transferStatus), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzz_dev7_continuous_status, continuousStatus), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzz_dev9_slow_edge_status, slowEdgeStatus), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzz_dev9_explicit_status, explicitStatus), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzz_dev9_antisnap_status, antiSnapStatus), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzzz_dev9_observed_crossings, observedCrossings), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzz_dev9_desk_map, deskMap), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzz_dev7_routes, verifiedRoutes), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzz_dev9_mouse_device, mouseDev), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzz_dev8_btn_status, btnAvail, btnState), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzz_dev8_topo_gen, topoGen), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzz_dev7_recovery_state, recoveryState), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzz_dev8_last_result, lastResult), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    enabled = remote != null && !xferRunning,
                    onClick = {
                        val service = remote ?: return@OutlinedButton
                        xferRunning = true
                        xferError = ""
                        xferCopied = false
                        scope.launch {
                            try {
                                xferReport = withContext(Dispatchers.IO) { service.probeDragHandoff() }
                            } catch (err: Exception) {
                                if (err is CancellationException) throw err
                                xferError = err.message ?: err.javaClass.simpleName
                            } finally {
                                xferRunning = false
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzz_dev8_handoff_btn))
                }
            }
            dragErrorText.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (pendingDrag && !enabled && !busyDrag) {
                OutlinedButton(onClick = { action(resource = null) { MultiMonitorClient.setDragEnabled(it, false) } },
                    enabled = remote != null && !working) { Text(stringResource(R.string.zz_mm_drag_retry)) }
            }
            if (remote != null) {
                if (showFlowPointerSwitch || showDragSwitch || showDragRecovery || dragErrorText.isNotEmpty()) {
                    HorizontalDivider()
                }
                SamsungDragApiProbeSection(
                    running = probeRunning,
                    report = probeReport,
                    error = probeError,
                    copied = probeCopied,
                    onProbe = {
                        val service = remote ?: return@SamsungDragApiProbeSection
                        if (probeRunning) return@SamsungDragApiProbeSection
                        probeRunning = true
                        probeError = ""
                        probeCopied = false
                        scope.launch {
                            try {
                                val text = withContext(Dispatchers.IO) { service.probeSamsungDragApis() }
                                probeReport = text
                            } catch (err: Exception) {
                                if (err is CancellationException) throw err
                                probeError = err.message ?: err.javaClass.simpleName
                                com.dexadvanced.shizuku.DiagnosticLog.report(
                                    context, "multimonitor", "drag.api_probe", err, "MultiMonitorPage.probe",
                                )
                            } finally {
                                probeRunning = false
                            }
                        }
                    },
                    onCopy = {
                        if (probeReport.isNotEmpty()) {
                            val clip = ClipData.newPlainText("Samsung Drag API Probe", probeReport)
                            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                            probeCopied = true
                        }
                    },
                )
                HorizontalDivider()
                EdgeSnapDiagnosticSection(
                    running = snapDiagRunning,
                    report = snapDiagReport,
                    error = snapDiagError,
                    copied = snapDiagCopied,
                    onCollect = {
                        val service = remote ?: return@EdgeSnapDiagnosticSection
                        if (snapDiagRunning) return@EdgeSnapDiagnosticSection
                        snapDiagRunning = true
                        snapDiagError = ""
                        snapDiagCopied = false
                        scope.launch {
                            try {
                                val text = withContext(Dispatchers.IO) { service.collectEdgeSnapDiagnostic() }
                                snapDiagReport = text
                            } catch (err: Exception) {
                                if (err is CancellationException) throw err
                                snapDiagError = err.message ?: err.javaClass.simpleName
                                com.dexadvanced.shizuku.DiagnosticLog.report(
                                    context, "multimonitor", "drag.edge_snap_diag", err, "MultiMonitorPage.edgeSnapDiag",
                                )
                            } finally {
                                snapDiagRunning = false
                            }
                        }
                    },
                    onCopy = {
                        if (snapDiagReport.isNotEmpty()) {
                            val clip = ClipData.newPlainText("Edge Snap Diagnostic", snapDiagReport)
                            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                            snapDiagCopied = true
                        }
                    },
                )
                HorizontalDivider()
                NativeTaskTransferSection(
                    running = xferRunning,
                    tasks = xferTasks,
                    desks = xferDesks,
                    displays = xferDisplays,
                    selectedTaskId = xferSelectedTaskId,
                    selectedDisplayId = xferSelectedDisplayId,
                    selectedDeskId = xferSelectedDeskId,
                    report = xferReport,
                    error = xferError,
                    copied = xferCopied,
                    onSelectTask = { xferSelectedTaskId = it },
                    onSelectDisplay = {
                        xferSelectedDisplayId = it
                        xferSelectedDeskId = xferDesks.firstOrNull { d -> d.getInt("displayId") == it }?.getInt("deskId")
                    },
                    onSelectDesk = { xferSelectedDeskId = it },
                    onRefresh = {
                        val service = remote ?: return@NativeTaskTransferSection
                        if (xferRunning) return@NativeTaskTransferSection
                        xferRunning = true
                        xferError = ""
                        xferCopied = false
                        scope.launch {
                            try {
                                val bundle = withContext(Dispatchers.IO) { service.listActiveTasks() }
                                val taskList = bundle.rows("tasks")
                                val deskList = bundle.rows("desks")
                                val displayList = bundle.rows("displays")
                                xferTasks = taskList
                                xferDesks = deskList
                                xferDisplays = displayList
                                if (xferSelectedTaskId == null || taskList.none { it.getInt("taskId") == xferSelectedTaskId }) {
                                    xferSelectedTaskId = taskList.firstOrNull { !it.getBoolean("deskOrContainer") }?.getInt("taskId")
                                        ?: taskList.firstOrNull()?.getInt("taskId")
                                }
                                if (xferSelectedDisplayId == null || displayList.none { it.getInt("id") == xferSelectedDisplayId }) {
                                    val srcDisp = taskList.firstOrNull { it.getInt("taskId") == xferSelectedTaskId }?.getInt("displayId")
                                    xferSelectedDisplayId = displayList.firstOrNull { it.getInt("id") != srcDisp && it.getBoolean("desktopEligible") }?.getInt("id")
                                        ?: displayList.firstOrNull { it.getBoolean("desktopEligible") }?.getInt("id")
                                }
                                xferSelectedDeskId = deskList.firstOrNull { it.getInt("displayId") == xferSelectedDisplayId }?.getInt("deskId")
                            } catch (err: Exception) {
                                if (err is CancellationException) throw err
                                xferError = err.message ?: err.javaClass.simpleName
                                com.dexadvanced.shizuku.DiagnosticLog.report(
                                    context, "multimonitor", "drag.native_transfer_list", err, "MultiMonitorPage.xferList",
                                )
                            } finally {
                                xferRunning = false
                            }
                        }
                    },
                    onProbe = {
                        val service = remote ?: return@NativeTaskTransferSection
                        if (xferRunning) return@NativeTaskTransferSection
                        xferRunning = true
                        xferError = ""
                        xferCopied = false
                        scope.launch {
                            try {
                                xferReport = withContext(Dispatchers.IO) { service.probeNativeTransfer() }
                            } catch (err: Exception) {
                                if (err is CancellationException) throw err
                                xferError = err.message ?: err.javaClass.simpleName
                                com.dexadvanced.shizuku.DiagnosticLog.report(
                                    context, "multimonitor", "drag.native_transfer_probe", err, "MultiMonitorPage.xferProbe",
                                )
                            } finally {
                                xferRunning = false
                            }
                        }
                    },
                    onTest = {
                        val service = remote ?: return@NativeTaskTransferSection
                        val taskId = xferSelectedTaskId ?: return@NativeTaskTransferSection
                        val displayId = xferSelectedDisplayId ?: return@NativeTaskTransferSection
                        if (xferRunning) return@NativeTaskTransferSection
                        xferRunning = true
                        xferError = ""
                        xferCopied = false
                        scope.launch {
                            try {
                                xferReport = withContext(Dispatchers.IO) {
                                    service.testExactDeskTransfer(taskId, displayId, xferSelectedDeskId ?: -1)
                                }
                            } catch (err: Exception) {
                                if (err is CancellationException) throw err
                                xferError = err.message ?: err.javaClass.simpleName
                                com.dexadvanced.shizuku.DiagnosticLog.report(
                                    context, "multimonitor", "drag.native_transfer_test", err, "MultiMonitorPage.xferTest",
                                )
                            } finally {
                                xferRunning = false
                            }
                        }
                    },
                    onCopy = {
                        if (xferReport.isNotEmpty()) {
                            val clip = ClipData.newPlainText("Exact Desk Transfer Report", xferReport)
                            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                            xferCopied = true
                        }
                    },
                )
            }
        }
    }

    val receiverCard: @Composable () -> Unit = {
        MonitorCard {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(stringResource(R.string.mm_receivers), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium)
                tooltip(stringResource(R.string.tip_mm_scan)) {
                    SearchButton(
                        searching = searching,
                        enablingWifi = enablingWifi,
                        startedAt = scanStartedAt,
                        endsAt = scanEndsAt,
                        enabled = canRequest && canSearch,
                        onSearch = {
                            resultsListState.requestScrollToItem(0)
                            action(search = true) { it.scan() }
                        },
                    )
                }
            }
            if (shizuku != ShizukuStatus.READY) Text(shizuku.getLabel(context))
            if (shizuku == ShizukuStatus.READY && remote == null) {
                OutlinedButton(onClick = { MultiMonitorClient.ensureBound(context) }) {
                    Text(stringResource(R.string.mm_bind))
                }
            }
            if (!searching && canSearch && searchNeedsWifi) {
                Text(stringResource(R.string.mm_search_enables_wifi), style = MaterialTheme.typography.bodySmall)
            } else if (!searching && !canSearch && feature in 0..MiracastPlatform.WFD_DISABLED) {
                Text(stringResource(R.string.mm_unavailable))
            }
            if (active > 0 && !pending && (receivers + saved).none {
                    it.getBoolean("canDisconnect") || it.getBoolean("disconnecting")
                }) {
                Text(stringResource(R.string.mm_external_session, snapshot.getString("activeName").orEmpty()))
            }

            ReceiverList(receivers, resultsListState, canRequest && wirelessAvailable, working, tooltip, connect, disconnect)
            if (receivers.isEmpty() && phase == "scan" && !searching) {
                Text(stringResource(R.string.mm_no_receivers), style = MaterialTheme.typography.bodySmall)
            }

            val status = when (phase) {
                "ended" -> R.string.mm_ended
                "wiredDisconnected" -> R.string.mm_wired_disconnected
                else -> connectionProblemMessage(phase)
            }
            if (status != null) Text(stringResource(status))
            if (phase in listOf("failed", "wiredLost", "timeout", "enableTimeout", "wifiEnableFailed")) {
                snapshot.getString("details")?.takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
            listOf(bindingError, refreshError, snapshot.getString("statusError").orEmpty(),
                snapshot.getString("recoveryError").orEmpty(),
                snapshot.getString("hdcpRecoveryError").orEmpty()).filter { it.isNotEmpty() }.forEach {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (snapshot.getString("hdcpState") == "preserved_external") {
                Text(stringResource(R.string.zz_mm_hdcp_preserved_external), style = MaterialTheme.typography.bodySmall)
            }
            if (snapshot.getBoolean("canRetryRestore") && canRequest && !searching) {
                val labelRes = if (snapshot.getBoolean("hasHdcpRecovery")) {
                    R.string.zz_mm_hdcp_recovery_pending
                } else {
                    R.string.mm_restore_failed
                }
                Text(stringResource(labelRes), style = MaterialTheme.typography.bodySmall)
                tooltip(stringResource(R.string.tip_mm_restore)) {
                    OutlinedButton(onClick = { action { it.restoreWirelessDisplay() } }) {
                        Text(stringResource(R.string.mm_restore))
                    }
                }
            }
        }
    }

    val savedCard: @Composable () -> Unit = {
        MonitorCard {
            tooltip(stringResource(R.string.tip_mm_saved)) {
                Text(stringResource(R.string.mm_saved_receivers), style = MaterialTheme.typography.titleMedium)
            }
            if (snapshot.getBoolean("historyUnavailable") || snapshot.getBoolean("historyWriteFailed")) {
                Text(stringResource(R.string.mm_saved_receivers_error), color = MaterialTheme.colorScheme.error)
            } else if (saved.isEmpty()) {
                Text(stringResource(R.string.mm_no_saved_receivers), style = MaterialTheme.typography.bodySmall)
            }
            ReceiverList(saved, savedListState, canRequest && wirelessAvailable, working, tooltip, connect, disconnect,
                onRemove = { address -> action(resource = null) { it.removeSavedReceiver(address) } })
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        heading()
        if (operationError.isNotEmpty()) Text(operationError, color = MaterialTheme.colorScheme.error)

        ResponsiveTwoColumn(
            breakpoint = 740.dp,
            spacing = 14.dp,
            first = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                arrangementCard()
                if (showFlowPointerSwitch || showDragSwitch || showDragRecovery || dragErrorText.isNotEmpty()) {
                    dragCard()
                }
            } },
            second = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    receiverCard()
                    savedCard()
                }
            },
        )
    }
}

@Composable
private fun ReceiverList(
    receivers: List<Bundle>,
    state: LazyListState,
    canConnect: Boolean,
    working: Boolean,
    tooltip: MonitorTooltip,
    onConnect: (String) -> Unit,
    onDisconnect: (String) -> Unit,
    onRemove: ((String) -> Unit)? = null,
) {
    if (receivers.isEmpty()) return
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
        state = state,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(receivers, key = { _, receiver -> receiver.getString("address").orEmpty() }) { index, receiver ->
            val address = receiver.getString("address").orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (index > 0) HorizontalDivider()
                ReceiverRow(
                    receiver = receiver,
                    canConnect = canConnect,
                    working = working,
                    tooltip = tooltip,
                    onConnect = { onConnect(address) },
                    onDisconnect = { onDisconnect(address) },
                    onRemove = onRemove?.let { remove -> { remove(address) } },
                )
            }
        }
    }
}

@Composable
private fun SearchButton(
    searching: Boolean,
    enablingWifi: Boolean,
    startedAt: Long,
    endsAt: Long,
    enabled: Boolean,
    onSearch: () -> Unit,
) {
    if (!searching) {
        Button(onClick = onSearch, enabled = enabled, modifier = Modifier.tutorialAnchor("monitors:scan")) {
            Text(stringResource(R.string.mm_scan))
        }
        return
    }

    var now by remember(startedAt, endsAt) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(startedAt, endsAt) {
        while (startedAt > 0 && now < endsAt) {
            delay(40)
            now = SystemClock.elapsedRealtime()
        }
    }
    val duration = endsAt - startedAt
    val progress = if (startedAt > 0 && duration > 0) ((now - startedAt).toFloat() / duration).coerceIn(0f, 1f) else 0f
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = onSearch,
        enabled = false,
        colors = ButtonDefaults.buttonColors(disabledContainerColor = Color.Transparent, disabledContentColor = colors.onPrimary),
        modifier = Modifier.progressSemantics(progress).clip(ButtonDefaults.shape).drawBehind {
            drawRect(lerp(colors.primary, colors.surface, .18f))
            drawRect(colors.primary, size = Size(size.width * progress, size.height))
        },
    ) {
        Text(stringResource(if (enablingWifi) R.string.mm_enabling_wifi else R.string.mm_scanning))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReceiverRow(
    receiver: Bundle,
    canConnect: Boolean,
    working: Boolean,
    tooltip: MonitorTooltip,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRemove: (() -> Unit)? = null,
) {
    val connected = receiver.getBoolean("canDisconnect")
    val disconnecting = receiver.getBoolean("disconnecting")
    val connecting = receiver.getBoolean("connecting")
    val address = receiver.getString("address").orEmpty()
    val label: @Composable () -> Unit = {
        Text(receiver.getString("name").orEmpty().ifEmpty { address },
            style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (connected) Text(stringResource(R.string.mm_connected),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
    val actions: @Composable () -> Unit = {
        val connectionTip = if (connected || disconnecting) R.string.tip_mm_disconnect else R.string.tip_mm_connect
        tooltip(stringResource(connectionTip)) {
            OutlinedButton(
                onClick = if (connected) onDisconnect else onConnect,
                enabled = !working && !connecting && !disconnecting && (connected || canConnect),
            ) {
                Text(stringResource(when {
                    disconnecting -> R.string.mm_disconnecting
                    connected -> R.string.mm_disconnect
                    connecting -> R.string.mm_connecting
                    else -> R.string.mm_connect
                }))
            }
        }
        if (onRemove != null) {
            tooltip(stringResource(R.string.tip_mm_remove)) {
                TextButton(onClick = onRemove, enabled = !working && !connecting && !disconnecting) {
                    Text(stringResource(R.string.mm_remove_receiver))
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < if (onRemove != null) 410.dp else 330.dp
        if (narrow) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                label()
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) { actions() }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) { label() }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) { actions() }
            }
        }
    }
}

@Composable
private fun MonitorCard(content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface, contentColor = colors.onSurface),
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EdgeDragDelaySelector(
    selectedMs: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.zzz_mm_drag_zzzzzzzz_edge_delay_label),
            style = MaterialTheme.typography.bodyMedium,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            WindowDragAssist.ALLOWED_RESET_DELAYS_MS.forEach { delayMs ->
                FilterChip(
                    selected = selectedMs == delayMs,
                    enabled = enabled,
                    onClick = { if (selectedMs != delayMs) onSelect(delayMs) },
                    label = { Text(stringResource(R.string.zzz_mm_drag_z_delay_ms, delayMs)) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SamsungDragApiProbeSection(
    running: Boolean,
    report: String,
    error: String,
    copied: Boolean,
    onProbe: () -> Unit,
    onCopy: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(onClick = onProbe, enabled = !running) {
                Text(stringResource(if (running) R.string.zzz_mm_drag_zzzzzzzzz_probe_running else R.string.zzz_mm_drag_zzzzzzzzz_probe_button))
            }
            OutlinedButton(onClick = onCopy, enabled = !running && report.isNotEmpty()) {
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzz_probe_copy))
            }
        }
        if (error.isNotEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzz_probe_failed, error),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (report.isNotEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzz_probe_summary, report.length),
                style = MaterialTheme.typography.bodySmall,
            )
            if (copied) {
                Text(
                    stringResource(R.string.zzz_mm_drag_zzzzzzzzz_probe_copied),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val preview = remember(report) {
                if (report.length > 12_000) report.take(12_000) + "\n… (preview truncated; Copy report includes all ${report.length} chars)"
                else report
            }
            SelectionContainer {
                Text(
                    text = preview,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState()),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EdgeSnapDiagnosticSection(
    running: Boolean,
    report: String,
    error: String,
    copied: Boolean,
    onCollect: () -> Unit,
    onCopy: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.zzz_mm_drag_zzzzzzzzzz_snap_guard_note),
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(onClick = onCollect, enabled = !running) {
                Text(stringResource(if (running) R.string.zzz_mm_drag_zzzzzzzzzz_snap_running else R.string.zzz_mm_drag_zzzzzzzzzz_snap_button))
            }
            OutlinedButton(onClick = onCopy, enabled = !running && report.isNotEmpty()) {
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzz_dev7_copy_diag))
            }
        }
        if (error.isNotEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzzz_snap_failed, error),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (report.isNotEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzzz_snap_summary, report.length),
                style = MaterialTheme.typography.bodySmall,
            )
            if (copied) {
                Text(
                    stringResource(R.string.zzz_mm_drag_zzzzzzzzzz_snap_copied),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val preview = remember(report) {
                if (report.length > 12_000) report.take(12_000) + "\n… (preview truncated; Copy diagnostic includes all ${report.length} chars)"
                else report
            }
            SelectionContainer {
                Text(
                    text = preview,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState()),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NativeTaskTransferSection(
    running: Boolean,
    tasks: List<Bundle>,
    desks: List<Bundle>,
    displays: List<Bundle>,
    selectedTaskId: Int?,
    selectedDisplayId: Int?,
    selectedDeskId: Int?,
    report: String,
    error: String,
    copied: Boolean,
    onSelectTask: (Int) -> Unit,
    onSelectDisplay: (Int) -> Unit,
    onSelectDesk: (Int?) -> Unit,
    onRefresh: () -> Unit,
    onProbe: () -> Unit,
    onTest: () -> Unit,
    onCopy: () -> Unit,
) {
    val displayDesks = remember(desks, selectedDisplayId) {
        desks.filter { selectedDisplayId == null || it.getInt("displayId") == selectedDisplayId }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_title),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_note),
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(onClick = onProbe, enabled = !running) {
                Text(stringResource(if (running) R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_running else R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_probe_button))
            }
            OutlinedButton(onClick = onRefresh, enabled = !running) {
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_refresh_button))
            }
            OutlinedButton(
                onClick = onTest,
                enabled = !running && selectedTaskId != null && selectedDisplayId != null,
            ) {
                Text(stringResource(if (running) R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_running else R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_button))
            }
            OutlinedButton(onClick = onCopy, enabled = !running && report.isNotEmpty()) {
                Text(stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_copy))
            }
        }
        Text(
            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_task_label),
            style = MaterialTheme.typography.labelMedium,
        )
        if (tasks.isEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_empty_tasks),
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                tasks.forEach { task ->
                    val tid = task.getInt("taskId")
                    val disp = task.getInt("displayId")
                    val mode = task.getString("windowingMode").orEmpty()
                    val bounds = task.getString("bounds").orEmpty()
                    val isDesk = task.getBoolean("deskOrContainer")
                    val comp = task.getString("component").orEmpty().substringBefore('/').takeLast(24)
                    val label = "#$tid $comp (d$disp $mode $bounds)" + if (isDesk) " [DESK]" else ""
                    FilterChip(
                        selected = selectedTaskId == tid,
                        onClick = { onSelectTask(tid) },
                        enabled = !running,
                        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        }
        Text(
            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_display_label),
            style = MaterialTheme.typography.labelMedium,
        )
        if (displays.isEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_empty_displays),
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                displays.forEach { d ->
                    val id = d.getInt("id")
                    val kind = d.getString("kind").orEmpty()
                    val w = d.getInt("width")
                    val h = d.getInt("height")
                    FilterChip(
                        selected = selectedDisplayId == id,
                        onClick = { onSelectDisplay(id) },
                        enabled = !running,
                        label = { Text("d$id ($kind ${w}x$h)") },
                    )
                }
            }
        }
        Text(
            stringResource(R.string.zzz_mm_drag_zzzzzzzzzzzzzz_dev9_desk_label),
            style = MaterialTheme.typography.labelMedium,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilterChip(
                selected = selectedDeskId == null,
                onClick = { onSelectDesk(null) },
                enabled = !running,
                label = { Text("Auto") },
            )
            displayDesks.forEach { dk ->
                val deskId = dk.getInt("deskId")
                val dispId = dk.getInt("displayId")
                val vis = dk.getBoolean("visible")
                val sz = dk.getInt("childCount")
                FilterChip(
                    selected = selectedDeskId == deskId,
                    onClick = { onSelectDesk(deskId) },
                    enabled = !running,
                    label = { Text("d$dispId -> #$deskId (${if (vis) "vis" else "hid"}, sz=$sz)") },
                )
            }
        }
        if (error.isNotEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_failed, error),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (report.isNotEmpty()) {
            Text(
                stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_summary, report.length),
                style = MaterialTheme.typography.bodySmall,
            )
            if (copied) {
                Text(
                    stringResource(R.string.zzz_mm_drag_zzzzzzzzzzz_xfer_copied),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val preview = remember(report) {
                if (report.length > 12_000) report.take(12_000) + "\n… (preview truncated; Copy report includes all ${report.length} chars)"
                else report
            }
            SelectionContainer {
                Text(
                    text = preview,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState()),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Suppress("DEPRECATION")
internal fun Bundle.rows(key: String): List<Bundle> = getParcelableArrayList<Bundle>(key).orEmpty()
