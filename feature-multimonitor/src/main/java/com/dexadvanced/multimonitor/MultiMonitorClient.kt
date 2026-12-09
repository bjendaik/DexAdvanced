package com.dexadvanced.multimonitor

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.util.AtomicFile
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun syncMultiMonitor(context: Context, status: ShizukuStatus) {
    if (status == ShizukuStatus.READY) MultiMonitorClient.ensureBound(context)
    else MultiMonitorClient.unavailable()
}

internal object MultiMonitorClient {
    val service = MutableStateFlow<IMultiMonitor?>(null)
    val bindingError = MutableStateFlow("")
    private val actions = Mutex()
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
        runCatching { ShizukuAccess.bind(ShizukuAccess.service(target, "multi_monitor", 10), connection) }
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

    suspend fun connect(context: Context, remote: IMultiMonitor, address: String, experimental: Boolean) {
        actions.withLock {
            val before = remote.connectionBaseline()
            val journal = journal(context)
            val file = journal.startWrite()
            try {
                file.write(before.toByteArray(Charsets.UTF_8))
                journal.finishWrite(file)
            } catch (error: Exception) {
                journal.failWrite(file)
                throw error
            }
            remote.connect(address, experimental)
        }
    }

    suspend fun report(context: Context, remote: IMultiMonitor): String = actions.withLock {
        val journal = journal(context)
        val before = if (journal.baseFile.exists()) {
            "=== BEFORE CONNECTION ===\n" + journal.readFully().toString(Charsets.UTF_8) + "\n\n"
        } else ""
        before + "=== CURRENT OBSERVATION ===\n" + remote.report()
    }

    private fun journal(context: Context) =
        AtomicFile(context.noBackupFilesDir.resolve("multi-monitor-recovery.txt"))
}
