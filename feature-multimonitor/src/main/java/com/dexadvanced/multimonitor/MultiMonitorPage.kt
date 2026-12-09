package com.dexadvanced.multimonitor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MultiMonitorPage(shizuku: ShizukuStatus, heading: @Composable () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val remote by MultiMonitorClient.service.collectAsState()
    val bindingError by MultiMonitorClient.bindingError.collectAsState()
    var snapshot by remember { mutableStateOf(Bundle.EMPTY) }
    var operationError by remember { mutableStateOf("") }
    var refreshError by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var startingSearch by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf("") }
    val writer = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && report.isNotEmpty()) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(app.contentResolver.openOutputStream(uri)).bufferedWriter(Charsets.UTF_8).use {
                        it.write(report)
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                operationError = error.toString()
            }
        }
    }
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
                    snapshot = withContext(Dispatchers.IO) { service.snapshot() }
                    refreshError = ""
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    refreshError = error.toString()
                }
                delay(if (snapshot.getLong("scanEndsAt") > 0 || snapshot.getBoolean("preparing")) 300 else 1000)
            }
        }
    }

    fun action(search: Boolean = false, block: suspend (IMultiMonitor) -> Unit) {
        val service = remote ?: return
        if (working) return
        working = true
        startingSearch = search
        operationError = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block(service) }
                snapshot = withContext(Dispatchers.IO) { service.snapshot() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                operationError = error.toString()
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
    val wirelessAvailable = feature == MiracastPlatform.WFD_ON || feature == MiracastPlatform.WFD_OFF
    val resultsListState = rememberLazyListState()
    val savedListState = rememberLazyListState()
    val connect: (String) -> Unit = { address -> action { MultiMonitorClient.connect(app, it, address) } }
    val disconnect: (String) -> Unit = { address -> action { it.disconnect(address) } }

    val arrangementCard: @Composable () -> Unit = {
        MonitorCard {
            val layout = snapshot.getBundle("pointerLayout")
            if (layout != null) {
                PointerLayoutPanel(layout, enabled = remote != null && !working) { revision, displayId, x, y ->
                    action { it.applyPointerLayout(revision, displayId, x, y) }
                }
            } else {
                Text(stringResource(R.string.mm_arrangement), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (snapshot.containsKey("pointerLayoutError")) R.string.mm_arrange_unavailable
                    else R.string.mm_arrange_waiting))
            }
            snapshot.getString("pointerSyncError")?.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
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
                SearchButton(
                    searching = searching,
                    startedAt = scanStartedAt,
                    endsAt = scanEndsAt,
                    enabled = canRequest && wirelessAvailable,
                    onSearch = {
                        resultsListState.requestScrollToItem(0)
                        action(search = true) { it.scan() }
                    },
                )
            }
            if (shizuku != ShizukuStatus.READY) Text(shizuku.getLabel(context))
            if (shizuku == ShizukuStatus.READY && remote == null) {
                OutlinedButton(onClick = { MultiMonitorClient.ensureBound(context) }) {
                    Text(stringResource(R.string.mm_bind))
                }
            }
            if (feature in 0..1) Text(stringResource(R.string.mm_unavailable))
            if (active > 0 && !pending && (receivers + saved).none {
                    it.getBoolean("canDisconnect") || it.getBoolean("disconnecting")
                }) {
                Text(stringResource(R.string.mm_external_session, snapshot.getString("activeName").orEmpty()))
            }

            ReceiverList(receivers, resultsListState, canRequest && wirelessAvailable, working, connect, disconnect)
            if (receivers.isEmpty() && phase == "scan" && !searching) {
                Text(stringResource(R.string.mm_no_receivers), style = MaterialTheme.typography.bodySmall)
            }

            val status = when (phase) {
                "enableTimeout" -> R.string.mm_enable_timeout
                "timeout" -> R.string.mm_timeout
                "receiverNotFound" -> R.string.mm_receiver_not_found
                "wiredLost" -> R.string.mm_wired_lost
                "failed" -> R.string.mm_failed
                "ended" -> R.string.mm_ended
                "wiredDisconnected" -> R.string.mm_wired_disconnected
                else -> null
            }
            if (status != null) Text(stringResource(status))
            if (phase in listOf("failed", "wiredLost", "timeout", "enableTimeout")) {
                snapshot.getString("details")?.takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
            listOf(bindingError, refreshError, snapshot.getString("statusError").orEmpty(),
                snapshot.getString("recoveryError").orEmpty()).filter { it.isNotEmpty() }.forEach {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (snapshot.getBoolean("canRetryRestore") && canRequest && !searching) {
                Text(stringResource(R.string.mm_restore_failed), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { action { it.restoreWirelessDisplay() } }) {
                    Text(stringResource(R.string.mm_restore))
                }
            }
        }
    }

    val savedCard: @Composable () -> Unit = {
        MonitorCard {
            Text(stringResource(R.string.mm_saved_receivers), style = MaterialTheme.typography.titleMedium)
            if (snapshot.getBoolean("historyUnavailable") || snapshot.getBoolean("historyWriteFailed")) {
                Text(stringResource(R.string.mm_saved_receivers_error), color = MaterialTheme.colorScheme.error)
            } else if (saved.isEmpty()) {
                Text(stringResource(R.string.mm_no_saved_receivers), style = MaterialTheme.typography.bodySmall)
            }
            ReceiverList(saved, savedListState, canRequest && wirelessAvailable, working, connect, disconnect,
                onRemove = { address -> action { it.removeSavedReceiver(address) } })
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        heading()
        if (operationError.isNotEmpty()) Text(operationError, color = MaterialTheme.colorScheme.error)

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 740.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.weight(1f)) { arrangementCard() }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        receiverCard()
                        savedCard()
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    arrangementCard()
                    receiverCard()
                    savedCard()
                }
            }
        }

        MonitorCard {
            Text(stringResource(R.string.mm_report_note))
            OutlinedButton(
                onClick = {
                    val service = remote ?: return@OutlinedButton
                    working = true
                    operationError = ""
                    scope.launch {
                        try {
                            report = withContext(Dispatchers.IO) { MultiMonitorClient.report(app, service) }
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            operationError = error.toString()
                        } finally {
                            working = false
                        }
                    }
                },
                enabled = remote != null && !working
            ) { Text(stringResource(if (working) R.string.mm_working else R.string.mm_report)) }
            if (report.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("DeX Multi Monitor", report))
                }) { Text(stringResource(R.string.mm_copy)) }
                OutlinedButton(onClick = { writer.launch("DeXAdvanced-MultiMonitor.txt") }) {
                    Text(stringResource(R.string.mm_export))
                }
            }
        }
    }
}

@Composable
private fun ReceiverList(
    receivers: List<Bundle>,
    state: LazyListState,
    canConnect: Boolean,
    working: Boolean,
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
    startedAt: Long,
    endsAt: Long,
    enabled: Boolean,
    onSearch: () -> Unit,
) {
    if (!searching) {
        Button(onClick = onSearch, enabled = enabled) { Text(stringResource(R.string.mm_scan)) }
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
        Text(stringResource(R.string.mm_scanning))
    }
}

@Composable
private fun ReceiverRow(
    receiver: Bundle,
    canConnect: Boolean,
    working: Boolean,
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
        OutlinedButton(
            onClick = if (connected) onDisconnect else onConnect,
            modifier = Modifier.widthIn(min = 116.dp),
            enabled = !working && !connecting && !disconnecting && (connected || canConnect),
        ) {
            Text(stringResource(when {
                disconnecting -> R.string.mm_disconnecting
                connected -> R.string.mm_disconnect
                connecting -> R.string.mm_connecting
                else -> R.string.mm_connect
            }))
        }
        if (onRemove != null) {
            TextButton(onClick = onRemove, enabled = !working && !connecting && !disconnecting) {
                Text(stringResource(R.string.mm_remove_receiver))
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (onRemove != null && maxWidth < 350.dp) {
            Column {
                label()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically) { actions() }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) { label() }
                actions()
            }
        }
    }
}

@Composable
private fun MonitorCard(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            content()
        }
    }
}

@Suppress("DEPRECATION")
internal fun Bundle.rows(key: String): List<Bundle> = getParcelableArrayList<Bundle>(key).orEmpty()
