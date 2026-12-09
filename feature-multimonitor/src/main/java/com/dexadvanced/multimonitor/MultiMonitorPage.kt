package com.dexadvanced.multimonitor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.dexadvanced.shizuku.ShizukuStatus
import com.dexadvanced.shizuku.BilingualMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MultiMonitorPage(shizuku: ShizukuStatus, heading: @Composable () -> Unit) {
    val context = LocalContext.current
    fun message(text: String) = BilingualMessages.localize(context, R.raw.multimonitor_messages, text)
    val app = context.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val remote by MultiMonitorClient.service.collectAsState()
    val bindingError by MultiMonitorClient.bindingError.collectAsState()
    var snapshot by remember { mutableStateOf(Bundle.EMPTY) }
    var operationError by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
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
        if (service != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    snapshot = withContext(Dispatchers.IO) { service.snapshot() }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    snapshot = Bundle.EMPTY
                    operationError = error.toString()
                    break
                }
                delay(1000)
            }
        }
    }

    fun action(block: suspend (IMultiMonitor) -> Unit) {
        val service = remote ?: return
        if (working) return
        working = true
        operationError = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block(service) }
                snapshot = withContext(Dispatchers.IO) { service.snapshot() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                operationError = error.toString()
            } finally {
                working = false
            }
        }
    }

    val phase = snapshot.getString("phase").orEmpty()
    val active = snapshot.getInt("activeState", -1)
    val pending = snapshot.getBoolean("pending")
    val preparing = snapshot.getBoolean("preparing")
    val scanning = snapshot.getBoolean("scanning")
    val feature = snapshot.getInt("feature", -1)
    val canRequest = remote != null && !working && !pending && !preparing && active == 0 &&
        !snapshot.getBoolean("wirelessDisplayBusy")
    val receivers = snapshot.rows("receivers")
    val searching = scanning || preparing
    val wirelessAvailable = feature == MiracastPlatform.WFD_ON || feature == MiracastPlatform.WFD_OFF

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        heading()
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
                Text(message(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }

        if (operationError.isNotEmpty()) Text(message(operationError), color = MaterialTheme.colorScheme.error)

        MonitorCard {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(stringResource(R.string.mm_receivers), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = { action { it.scan() } },
                    enabled = canRequest && !searching && wirelessAvailable
                ) {
                    Text(stringResource(if (searching) R.string.mm_scanning else R.string.mm_scan))
                }
            }
            if (shizuku != ShizukuStatus.READY) Text(shizuku.getLabel(context))
            if (shizuku == ShizukuStatus.READY && remote == null) {
                OutlinedButton(onClick = { MultiMonitorClient.ensureBound(context) }) {
                    Text(stringResource(R.string.mm_bind))
                }
            }
            if (feature in 0..1) Text(stringResource(R.string.mm_unavailable))
            if (active > 0 && !pending && receivers.none { it.getBoolean("canDisconnect") || it.getBoolean("disconnecting") }) {
                Text(stringResource(R.string.mm_external_session, snapshot.getString("activeName").orEmpty()))
            }

            receivers.forEachIndexed { index, receiver ->
                val address = receiver.getString("address").orEmpty()
                val disconnect = receiver.getBoolean("canDisconnect")
                val disconnecting = receiver.getBoolean("disconnecting")
                val connecting = receiver.getBoolean("connecting")
                key(address) {
                    if (index > 0) HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(receiver.getString("name").orEmpty().ifEmpty { address },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (disconnect) Text(stringResource(R.string.mm_connected),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                        OutlinedButton(
                            onClick = {
                                if (disconnect) action { it.disconnect(address) }
                                else action { MultiMonitorClient.connect(app, it, address) }
                            },
                            modifier = Modifier.widthIn(min = 116.dp),
                            enabled = !working && !connecting && !disconnecting &&
                                (disconnect || canRequest && receiver.getBoolean("canConnect"))
                        ) {
                            Text(stringResource(when {
                                disconnecting -> R.string.mm_disconnecting
                                disconnect -> R.string.mm_disconnect
                                connecting -> R.string.mm_connecting
                                else -> R.string.mm_connect
                            }))
                        }
                    }
                }
            }
            if (receivers.isEmpty() && phase == "scan" && !searching) {
                Text(stringResource(R.string.mm_no_receivers), style = MaterialTheme.typography.bodySmall)
            } else if (receivers.isNotEmpty() && canRequest && !searching && receivers.none { it.getBoolean("canConnect") }) {
                Text(stringResource(R.string.mm_scan_again), style = MaterialTheme.typography.bodySmall)
            }

            val status = when (phase) {
                "enableTimeout" -> R.string.mm_enable_timeout
                "timeout" -> R.string.mm_timeout
                "wiredLost" -> R.string.mm_wired_lost
                "failed" -> R.string.mm_failed
                "ended" -> R.string.mm_ended
                "wiredDisconnected" -> R.string.mm_wired_disconnected
                else -> null
            }
            if (status != null) Text(stringResource(status))
            if (phase in listOf("failed", "wiredLost", "timeout", "enableTimeout")) {
                snapshot.getString("details")?.takeIf { it.isNotEmpty() }?.let {
                    Text(message(it), style = MaterialTheme.typography.bodySmall)
                }
            }
            listOf(bindingError, snapshot.getString("statusError").orEmpty(),
                snapshot.getString("recoveryError").orEmpty()).filter { it.isNotEmpty() }.forEach {
                Text(message(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (snapshot.getBoolean("canRetryRestore") && canRequest && !searching) {
                Text(stringResource(R.string.mm_restore_failed), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { action { it.restoreWirelessDisplay() } }) {
                    Text(stringResource(R.string.mm_restore))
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
private fun MonitorCard(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            content()
        }
    }
}

@Suppress("DEPRECATION")
internal fun Bundle.rows(key: String): List<Bundle> = getParcelableArrayList<Bundle>(key).orEmpty()
