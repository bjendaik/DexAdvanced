package com.dexadvanced.multimonitor

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import androidx.annotation.StringRes
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.MutableStateFlow

fun syncMultiMonitor(context: Context, status: ShizukuStatus) {
    if (status == ShizukuStatus.READY) MultiMonitorClient.ensureBound(context)
    else MultiMonitorClient.unavailable()
}

data class MultiMonitorProblem(@StringRes val message: Int, val samsungReason: Int? = null)

/** Reads the current service status for the user-requested report. Call on a worker thread. */
fun readMultiMonitorProblems(): List<MultiMonitorProblem> {
    val service = MultiMonitorClient.service.value
    val snapshot = try {
        service?.snapshot()
    } catch (_: Exception) {
        null
    } ?: return listOf(MultiMonitorProblem(R.string.mm_report_status_unavailable))

    return buildList {
        val phase = snapshot.getString("phase").orEmpty()
        val connectionProblem = connectionProblemMessage(phase)
        if (connectionProblem != null) {
            val prefix = "Samsung callback reason "
            val details = snapshot.getString("details").orEmpty()
            val reason = details.takeIf { phase == "failed" && it.startsWith(prefix) }
                ?.removePrefix(prefix)?.toIntOrNull()
            add(MultiMonitorProblem(connectionProblem, reason))
        }
        if (!snapshot.getString("statusError").isNullOrEmpty()) {
            add(MultiMonitorProblem(R.string.mm_report_status_unavailable))
        }
        if (snapshot.containsKey("pointerLayoutError") || !snapshot.getString("pointerSyncError").isNullOrEmpty()) {
            add(MultiMonitorProblem(R.string.mm_arrange_unavailable))
        }
        if (snapshot.getBoolean("canRetryRestore") || !snapshot.getString("recoveryError").isNullOrEmpty()) {
            add(MultiMonitorProblem(R.string.mm_restore_failed))
        }
        if (snapshot.getBoolean("historyUnavailable") || snapshot.getBoolean("historyWriteFailed")) {
            add(MultiMonitorProblem(R.string.mm_saved_receivers_error))
        }
    }
}

@StringRes
internal fun connectionProblemMessage(phase: String): Int? = when (phase) {
    "wifiEnableFailed" -> R.string.mm_wifi_enable_failed
    "wifiEnableTimeout" -> R.string.mm_wifi_enable_timeout
    "enableTimeout" -> R.string.mm_enable_timeout
    "receiverNotFound" -> R.string.mm_receiver_not_found
    "wiredLost" -> R.string.mm_wired_lost
    "timeout" -> R.string.mm_timeout
    "failed" -> R.string.mm_failed
    else -> null
}

internal object MultiMonitorClient {
    val service = MutableStateFlow<IMultiMonitor?>(null)
    val bindingError = MutableStateFlow("")
    private var binding = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            binding = false
            if (binder.isBinderAlive && ShizukuAccess.status() == ShizukuStatus.READY) {
                service.value = IMultiMonitor.Stub.asInterface(binder)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            binding = false
            service.value = null
        }
    }

    fun ensureBound(context: Context) {
        if (binding || service.value?.asBinder()?.isBinderAlive == true) return
        service.value = null
        binding = true
        bindingError.value = ""
        val target = ComponentName(context.packageName, MultiMonitorService::class.java.name)
        runCatching { ShizukuAccess.bind(ShizukuAccess.service(target, "multi_monitor", 19), connection) }
            .onFailure {
                binding = false
                bindingError.value = it.toString()
            }
    }

    fun unavailable() {
        binding = false
        service.value = null
        bindingError.value = ""
    }
}
