package com.dexadvanced.multimonitor

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.MutableStateFlow

fun syncMultiMonitor(context: Context, status: ShizukuStatus) {
    if (status == ShizukuStatus.READY) MultiMonitorClient.ensureBound(context)
    else MultiMonitorClient.unavailable()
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
        runCatching { ShizukuAccess.bind(ShizukuAccess.service(target, "multi_monitor", 18), connection) }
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
