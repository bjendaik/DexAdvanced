package com.dexadvanced.multimonitor

import com.dexadvanced.bridge.tutorialAnchor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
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

    val dragCard: @Composable () -> Unit = {
        MonitorCard {
            val enabled = snapshot.getBoolean("dragEnabled")
            val activeDrag = snapshot.getBoolean("dragActive")
            val busyDrag = snapshot.getBoolean("dragBusy")
            val pendingDrag = snapshot.getBoolean("dragPending")
            val available = snapshot.getBoolean("dragAvailable")
            val dragMode = snapshot.getInt("dragMode", WindowDragAssist.MODE_FULL)
            val resetTarget = snapshot.getInt("dragResetTarget", WindowDragAssist.TARGET_AUTO)
            val resetDelayMs = snapshot.getInt("dragResetDelayMs", 0)
            val phoneTopoState = snapshot.getInt("dragPhoneInTopology", -1)
            val startEvents = snapshot.getLong("dragStartEvents")
            val resetEvents = snapshot.getLong("dragResets")
            val suppressedEvents = snapshot.getLong("dragSuppressed")
            val endEvents = snapshot.getLong("dragEndEvents")
            val cancelEvents = snapshot.getLong("dragCancelEvents")
            val dragDiagnostics = snapshot.getString("dragDiagnostics").orEmpty()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.zz_mm_drag_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.zz_mm_drag_description), style = MaterialTheme.typography.bodySmall)
                }
                Switch(
                    checked = enabled,
                    enabled = remote != null && !working && (enabled || (available && !pendingDrag && !busyDrag)),
                    onCheckedChange = { next -> action(resource = null) { MultiMonitorClient.setDragEnabled(it, next) } },
                )
            }
            val status = when {
                remote == null -> R.string.zz_mm_drag_wait_shizuku
                !snapshot.getBoolean("dragSupported") -> R.string.zz_mm_drag_unsupported
                busyDrag -> R.string.zz_mm_drag_busy
                activeDrag -> R.string.zz_mm_drag_active
                pendingDrag && !enabled -> R.string.zz_mm_drag_recovery
                enabled -> R.string.zz_mm_drag_busy
                !available -> R.string.zz_mm_drag_wait_displays
                else -> R.string.zz_mm_drag_off
            }
            Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
            if (snapshot.getBoolean("dragSupported")) {
                val phoneRes = when (phoneTopoState) {
                    1 -> R.string.zzz_mm_drag_z_phone_on
                    0 -> R.string.zzz_mm_drag_z_phone_off
                    else -> R.string.zzz_mm_drag_z_phone_unknown
                }
                Text(stringResource(phoneRes), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.zzz_mm_drag_mode_label), style = MaterialTheme.typography.labelMedium)
                DragModeSelector(
                    selectedMode = dragMode,
                    enabled = remote != null && !working && !busyDrag && (!pendingDrag || enabled),
                    onSelect = { next -> action(resource = null) { MultiMonitorClient.setDragMode(it, next) } },
                )
                if (dragMode == WindowDragAssist.MODE_FULL || dragMode == WindowDragAssist.MODE_RESET_ONLY
                    || dragMode == WindowDragAssist.MODE_EDGE_TRIGGERED) {
                    Text(stringResource(R.string.zzz_mm_drag_zz_target_label), style = MaterialTheme.typography.labelMedium)
                    DragTargetSelector(
                        selectedTarget = resetTarget,
                        enabled = remote != null && !working && !busyDrag,
                        onSelect = { next -> action(resource = null) { MultiMonitorClient.setDragResetTarget(it, next) } },
                    )
                    Text(stringResource(R.string.zzz_mm_drag_zz_target_hint), style = MaterialTheme.typography.bodySmall)
                    if (dragMode != WindowDragAssist.MODE_EDGE_TRIGGERED) {
                        Text(stringResource(R.string.zzz_mm_drag_z_delay_label), style = MaterialTheme.typography.labelMedium)
                        DragDelaySelector(
                            selectedDelayMs = resetDelayMs,
                            enabled = remote != null && !working && !busyDrag,
                            onSelect = { next -> action(resource = null) { MultiMonitorClient.setDragResetDelay(it, next) } },
                        )
                    }
                }
                Text(stringResource(R.string.zzz_mm_drag_z_observer_hint), style = MaterialTheme.typography.bodySmall)
            }
            if (enabled || activeDrag) {
                if (dragMode == WindowDragAssist.MODE_FULL || dragMode == WindowDragAssist.MODE_COMPAT_ONLY
                    || dragMode == WindowDragAssist.MODE_EDGE_TRIGGERED) {
                    Text(stringResource(R.string.zz_mm_drag_counts, snapshot.getInt("dragApplied"),
                        snapshot.getInt("dragExisting"), snapshot.getInt("dragFailed"), resetEvents),
                        style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.zz_mm_drag_reopen), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (enabled || activeDrag || startEvents > 0L || resetEvents > 0L || suppressedEvents > 0L || endEvents > 0L || cancelEvents > 0L) {
                Text(stringResource(R.string.zzz_mm_drag_events, startEvents, resetEvents,
                    suppressedEvents, endEvents, cancelEvents), style = MaterialTheme.typography.bodySmall)
            }
            if (dragDiagnostics.isNotEmpty() && (enabled || activeDrag || startEvents > 0L || resetEvents > 0L || suppressedEvents > 0L)) {
                Text(dragDiagnostics, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                TextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("DexAdvanced drag log", dragDiagnostics))
                }) {
                    Text(stringResource(R.string.zzz_mm_drag_copy_diag))
                }
            }
            snapshot.getString("dragError")?.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (pendingDrag && !enabled && !busyDrag) {
                OutlinedButton(onClick = { action(resource = null) { MultiMonitorClient.setDragEnabled(it, false) } },
                    enabled = remote != null && !working) { Text(stringResource(R.string.zz_mm_drag_retry)) }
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
                dragCard()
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DragModeSelector(
    selectedMode: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val options = listOf(
            WindowDragAssist.MODE_EDGE_TRIGGERED to R.string.zzz_mm_drag_zzzzz_mode_edge,
            WindowDragAssist.MODE_FULL to R.string.zzz_mm_drag_mode_full,
            WindowDragAssist.MODE_COMPAT_ONLY to R.string.zzz_mm_drag_mode_compat,
            WindowDragAssist.MODE_RESET_ONLY to R.string.zzz_mm_drag_mode_reset,
            WindowDragAssist.MODE_ROUTE_ONLY to R.string.zzz_mm_drag_z_mode_route,
        )
        options.forEach { (code, labelRes) ->
            FilterChip(
                selected = selectedMode == code,
                enabled = enabled,
                onClick = { if (selectedMode != code) onSelect(code) },
                label = { Text(stringResource(labelRes)) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DragDelaySelector(
    selectedDelayMs: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf(0, 30, 60, 100).forEach { delayMs ->
            FilterChip(
                selected = selectedDelayMs == delayMs,
                enabled = enabled,
                onClick = { if (selectedDelayMs != delayMs) onSelect(delayMs) },
                label = { Text(stringResource(R.string.zzz_mm_drag_z_delay_ms, delayMs)) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DragTargetSelector(
    selectedTarget: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val options = listOf(
            WindowDragAssist.TARGET_ISOLATED_VIRTUAL to R.string.zzz_mm_drag_zzzz_target_virtual,
            WindowDragAssist.TARGET_AUTO to R.string.zzz_mm_drag_zzz_target_auto,
            WindowDragAssist.TARGET_UNASSOCIATED to R.string.zzz_mm_drag_zz_target_unassoc,
            WindowDragAssist.TARGET_EXTERNAL to R.string.zzz_mm_drag_zz_target_external,
            WindowDragAssist.TARGET_PHONE to R.string.zzz_mm_drag_zz_target_phone,
        )
        options.forEach { (code, labelRes) ->
            FilterChip(
                selected = selectedTarget == code,
                enabled = enabled,
                onClick = { if (selectedTarget != code) onSelect(code) },
                label = { Text(stringResource(labelRes)) },
            )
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

@Suppress("DEPRECATION")
internal fun Bundle.rows(key: String): List<Bundle> = getParcelableArrayList<Bundle>(key).orEmpty()
