package com.chargingdisplay.test

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.chargingdisplay.display.failure
import com.dexadvanced.shizuku.ShizukuAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun <T> useShizukuService(
    context: Context,
    serviceClass: Class<*>,
    suffix: String,
    version: Int = 1,
    action: suspend (IBinder) -> T,
): T = withContext(Dispatchers.Main.immediate) {
    val args = ShizukuAccess.service(ComponentName(context, serviceClass), suffix, version)
    var connection: ServiceConnection? = null
    try {
        val binder = withTimeout(6_000) {
            suspendCancellableCoroutine { continuation ->
                val callback = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        if (continuation.isActive) continuation.resume(binder)
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException("UserService mất kết nối"))
                        }
                    }
                }
                connection = callback
                try {
                    ShizukuAccess.bind(args, callback)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        }
        action(binder)
    } finally {
        connection?.let {
            try {
                ShizukuAccess.unbind(args, it)
            } catch (error: Exception) {
                TestState.failure("Shizuku", "Dừng UserService", error)
            }
        }
    }
}
