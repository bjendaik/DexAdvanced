package com.dexadvanced.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The application-level display listener exposes a verified cable state, or null if unknown. */
object WiredDisplayState {
    private val confirmed = MutableStateFlow<Boolean?>(null)
    val connected = confirmed.asStateFlow()
    private var monitor: Monitor? = null

    fun start(context: Context) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (monitor == null) monitor = Monitor(context.applicationContext)
        refresh()
    }

    fun refresh() {
        check(Looper.myLooper() == Looper.getMainLooper())
        monitor?.refresh()
    }

    private class Monitor(context: Context) : DisplayManager.DisplayListener, ServiceConnection {
        private val manager = context.getSystemService(DisplayManager::class.java)
        private val handler = Handler(Looper.getMainLooper())
        private val requests = Channel<Unit>(Channel.CONFLATED)
        private val args = ShizukuAccess.service(
            ComponentName(context, WiredDisplayProbe::class.java), "lab_display_probe", 1,
        )
        private var service: IWiredDisplayProbe? = null
        private var binding = false
        private val bindTimeout = Runnable {
            binding = false
            runCatching { ShizukuAccess.unbind(args, this) }
        }

        init {
            manager?.registerDisplayListener(this, handler)
            ShizukuAccess.observe { refresh() }
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                for (request in requests) {
                    val probe = service ?: continue
                    val state = withContext(Dispatchers.IO) {
                        try { probe.readState() } catch (_: Exception) { WiredDisplayRecovery.UNKNOWN }
                    }
                    if (service === probe && ShizukuAccess.status() == ShizukuStatus.READY) {
                        confirmed.value = when (state) {
                            WiredDisplayRecovery.WIRED -> true
                            WiredDisplayRecovery.NO_WIRED -> false
                            else -> null
                        }
                    }
                }
            }
        }

        fun refresh() {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                if (binding || service != null) runCatching { ShizukuAccess.unbind(args, this) }
                onServiceDisconnected(null)
                return
            }
            if (service?.asBinder()?.isBinderAlive == true) {
                requests.trySend(Unit)
            } else if (!binding) {
                confirmed.value = null
                binding = true
                handler.postDelayed(bindTimeout, 6_000)
                runCatching { ShizukuAccess.bind(args, this) }.onFailure { onServiceDisconnected(null) }
            }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!binding || ShizukuAccess.status() != ShizukuStatus.READY) return
            handler.removeCallbacks(bindTimeout)
            binding = false
            service = IWiredDisplayProbe.Stub.asInterface(binder)
            val death = IBinder.DeathRecipient {
                handler.post {
                    if (service?.asBinder() === binder) onServiceDisconnected(null)
                }
            }
            runCatching { binder.linkToDeath(death, 0) }.onFailure { onServiceDisconnected(null) }
            requests.trySend(Unit)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handler.removeCallbacks(bindTimeout)
            binding = false
            service = null
            confirmed.value = null
        }

        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) = refresh()
        override fun onDisplayChanged(displayId: Int) = refresh()
    }
}
