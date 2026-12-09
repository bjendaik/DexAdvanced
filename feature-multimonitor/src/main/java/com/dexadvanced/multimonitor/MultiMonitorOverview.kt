package com.dexadvanced.multimonitor

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun multiMonitorOverviewStatus(shizuku: ShizukuStatus, externalDisplayIds: Set<Int>): String {
    if (shizuku != ShizukuStatus.READY) return shizuku.getLabel(LocalContext.current)

    val remote by MultiMonitorClient.service.collectAsState()
    val service = remote ?: return stringResource(R.string.mm_overview_unknown)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val snapshot by produceState<Bundle?>(null, service, externalDisplayIds, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                val state = try {
                    withContext(Dispatchers.IO) { service.snapshot() }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    null
                }
                value = state
                if (state?.isWorking() != true) break
                delay(1_000)
            } while (true)
        }
    }
    val state = snapshot ?: return stringResource(R.string.mm_overview_unknown)
    val active = state.getInt("activeState", -1)
    val receiverName = state.getString("activeName").orEmpty()
    val owned = (state.rows("receivers") + state.rows("savedReceivers")).any { it.getBoolean("canDisconnect") }
    return when {
        owned && receiverName.isNotBlank() -> stringResource(R.string.mm_overview_connected, receiverName)
        owned -> stringResource(R.string.mm_connected)
        state.getBoolean("pending") -> stringResource(R.string.mm_connecting)
        state.isWorking() -> stringResource(R.string.mm_scanning)
        active > MiracastPlatform.WFD_IDLE -> stringResource(R.string.mm_overview_in_use)
        active == MiracastPlatform.WFD_IDLE -> stringResource(R.string.mm_overview_idle)
        else -> stringResource(R.string.mm_overview_unknown)
    }
}

private fun Bundle.isWorking(): Boolean =
    getBoolean("pending") || getBoolean("preparing") || getLong("scanEndsAt") > 0
