package com.dexadvanced.multimonitor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.Display
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
    var experimental by rememberSaveable { mutableStateOf(false) }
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

    val screens = snapshot.rows("screens")
    val wired = screens.filter { it.getInt("type") == MiracastPlatform.TYPE_WIRED }
    val wireless = screens.filter { it.getInt("type") == MiracastPlatform.TYPE_WIFI }
    val phase = snapshot.getString("phase").orEmpty()
    val active = snapshot.getInt("activeState", -1)
    val pending = snapshot.getBoolean("pending")
    val preparing = snapshot.getBoolean("preparing")
    val scanning = snapshot.getBoolean("scanning")
    val feature = snapshot.getInt("feature", -1)
    val featureOff = feature == MiracastPlatform.WFD_OFF
    val canRequest = remote != null && !working && !pending && !preparing && active == 0
    val statusError = snapshot.getString("statusError").orEmpty()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        heading()
        if (screens.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                screens.filter { it.getInt("type") in 1..3 }.forEach { screen ->
                    Card {
                        Column(Modifier.padding(12.dp)) {
                            Text(stringResource(screenKind(screen.getInt("type"))),
                                style = MaterialTheme.typography.titleSmall)
                            Text("#" + screen.getInt("id"))
                        }
                    }
                }
            }
        }
        MonitorCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.mm_experimental), Modifier.weight(1f))
                Switch(checked = experimental, enabled = !working && !pending && !preparing, onCheckedChange = { experimental = it })
            }
            Text(stringResource(R.string.mm_experiment_note))
            if (shizuku != ShizukuStatus.READY) Text(shizuku.getLabel(context))
            if (shizuku == ShizukuStatus.READY && remote == null) {
                OutlinedButton(onClick = { MultiMonitorClient.ensureBound(context) }) {
                    Text(stringResource(R.string.mm_bind))
                }
            }
            if (feature in 0..1) Text(stringResource(R.string.mm_unavailable))
            if (featureOff && !experimental) Text(stringResource(R.string.mm_enable_hint))
            val status = when (phase) {
                "enabling" -> R.string.mm_enabling
                "enableTimeout" -> R.string.mm_enable_timeout
                "connecting" -> R.string.mm_connecting
                "connected" -> R.string.mm_connected
                "timeout" -> R.string.mm_timeout
                "wiredLost" -> R.string.mm_wired_lost
                "failed" -> R.string.mm_failed
                "ended" -> R.string.mm_ended
                "disconnecting" -> R.string.mm_disconnecting
                "wiredDisconnected" -> R.string.mm_wired_disconnected
                else -> null
            }
            if (status != null) Text(stringResource(status))
            if (snapshot.getBoolean("canDisconnect")) {
                OutlinedButton(onClick = { action { it.disconnect() } }, enabled = !working) {
                    Text(stringResource(R.string.mm_disconnect))
                }
            }
            if (active > 0 && !snapshot.getBoolean("canDisconnect") && !pending) {
                Text(stringResource(R.string.mm_external_session, snapshot.getString("activeName").orEmpty()))
            }
            if (wired.isNotEmpty() && wireless.isNotEmpty()) {
                val sharedStack = wired.any { cable ->
                    wireless.any { it.getInt("stack") == cable.getInt("stack") }
                }
                Text(stringResource(if (sharedStack) R.string.mm_shared_layer else R.string.mm_topology_note))
            }
            listOf(bindingError, statusError, operationError, snapshot.getString("recoveryError").orEmpty()).filter { it.isNotEmpty() }.forEach {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            if (phase in listOf("failed", "wiredLost", "timeout", "enableTimeout")) Text(snapshot.getString("details").orEmpty())
        }

        MonitorCard {
            Text(stringResource(R.string.mm_receivers), style = MaterialTheme.typography.titleMedium)
            Button(
                onClick = { action { it.scan(experimental) } },
                enabled = canRequest && !scanning && (feature == MiracastPlatform.WFD_ON || featureOff && experimental)
            ) {
                Text(stringResource(when {
                    preparing -> R.string.mm_enabling
                    scanning -> R.string.mm_scanning
                    featureOff -> R.string.mm_enable_scan
                    else -> R.string.mm_scan
                }))
            }
            if (snapshot.getBoolean("canRestore")) {
                OutlinedButton(
                    onClick = { action { it.restoreWirelessDisplay() } },
                    enabled = canRequest && !scanning
                ) { Text(stringResource(R.string.mm_restore)) }
            }
            snapshot.rows("receivers").forEach { receiver ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(receiver.getString("name").orEmpty())
                        Text(receiver.getString("address").orEmpty(), style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(
                        onClick = {
                            val address = receiver.getString("address").orEmpty()
                            val dualAllowed = experimental
                            action { MultiMonitorClient.connect(app, it, address, dualAllowed) }
                        },
                        enabled = canRequest && receiver.getBoolean("canConnect") && (wired.isEmpty() || experimental)
                    ) { Text(stringResource(R.string.mm_connect)) }
                }
            }
        }

        if (screens.isNotEmpty()) MonitorCard {
            val layout = snapshot.getBundle("pointerLayout")
            val canEditLayout = remote != null && !working
            val systemManagesGeometry = snapshot.getBoolean("systemManagesPointerGeometry")
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(stringResource(R.string.mm_phone_pointer), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall)
                Switch(
                    checked = if (systemManagesGeometry) layout?.getBoolean("includesPhone") == true
                        else snapshot.getBoolean("phonePointerEnabled", true),
                    enabled = canEditLayout && !systemManagesGeometry,
                    onCheckedChange = { allow ->
                        action { service -> MultiMonitorClient.setPhonePointerEnabled(app, service, allow) }
                    }
                )
            }
            Text(stringResource(if (systemManagesGeometry) R.string.mm_phone_pointer_system
                else R.string.mm_phone_pointer_note), style = MaterialTheme.typography.bodySmall)
            snapshot.getString("pointerSyncError")?.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            if (layout != null) {
                PointerLayoutPanel(layout, enabled = canEditLayout, error = operationError) {
                    revision, displayId, x, y ->
                    action { service -> service.applyPointerLayout(revision, displayId, x, y) }
                }
            } else if (screens.size >= 2) {
                Text(stringResource(R.string.mm_arrangement), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.mm_arrange_unavailable))
                snapshot.getString("pointerLayoutError")?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (operationError.isNotEmpty()) Text(operationError, color = MaterialTheme.colorScheme.error)
                Button(
                    onClick = { action { it.applyPointerLayout("", PointerLayout.REFRESH, 0f, 0f) } },
                    enabled = canEditLayout
                ) { Text(stringResource(if (working) R.string.mm_working else R.string.mm_arrange_refresh)) }
            }
        }

        if (screens.isNotEmpty()) MonitorCard {
            Text(stringResource(R.string.mm_displays), style = MaterialTheme.typography.titleMedium)
            screens.forEachIndexed { index, screen ->
                if (index > 0) HorizontalDivider()
                Text(screen.getString("name").orEmpty(), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.mm_display_id, screen.getInt("id"), screen.getInt("type"), screen.getInt("stack")))
                Text(stringResource(R.string.mm_display_metrics, screen.getInt("width"), screen.getInt("height"),
                    screen.getInt("dpi"), screen.getFloat("hz")))
                Text(stringResource(R.string.mm_display_state,
                    stringResource(when (screen.getInt("state")) {
                        Display.STATE_ON -> R.string.mm_on
                        Display.STATE_OFF -> R.string.mm_off
                        else -> R.string.mm_unknown
                    }), screen.getString("uniqueId").orEmpty()))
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

private fun screenKind(type: Int): Int = when (type) {
    1 -> R.string.mm_phone
    2 -> R.string.mm_wired
    else -> R.string.mm_wireless
}

@Suppress("DEPRECATION")
internal fun Bundle.rows(key: String): List<Bundle> = getParcelableArrayList<Bundle>(key).orEmpty()
