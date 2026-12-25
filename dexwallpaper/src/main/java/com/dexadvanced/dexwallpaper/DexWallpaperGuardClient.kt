package com.dexadvanced.dexwallpaper

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/**
 * Client for the persistent Shizuku UID 2000 `dwp_guard` daemon.
 * Detaches with `remove=false` after start/status so the daemon survives app backgrounding on Samsung DeX,
 * and stops/removes cleanly on disable, clear, disconnect, update, or uninstall.
 */
object DexWallpaperGuardClient {
    private const val PROCESS_SUFFIX = "dwp_guard"
    private const val SERVICE_VERSION = 3
    private const val BIND_TIMEOUT_MS = 8_000L

    suspend fun start(context: Context, dexDisplayId: Int): String {
        if (!WallpaperLogic.WATCHDOG_ENABLED) {
            return "SKIPPED:WATCHDOG_DISABLED"
        }
        return withGuard(context, removeOnUnbind = false) { it.startGuard(dexDisplayId) }
    }

    suspend fun readStatus(context: Context): String {
        if (!WallpaperLogic.WATCHDOG_ENABLED) {
            return "running=false|disabled=true|note=watchdog_disabled"
        }
        return withGuard(context, removeOnUnbind = false) { it.readStatus() }
    }

    suspend fun stop(context: Context): String {
        if (!WallpaperLogic.WATCHDOG_ENABLED) {
            val hostPkg = (context.applicationContext ?: context).packageName
            return DexWallpaperProbeClient.stopLegacyWatchdog(context, hostPkg)
        }
        return withGuard(context, removeOnUnbind = true) { it.stopGuard() }
    }

    private suspend fun withGuard(
        context: Context,
        removeOnUnbind: Boolean,
        block: (IDexWallpaperGuard) -> String,
    ): String = withContext(Dispatchers.IO) {
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return@withContext "SHIZUKU_NOT_READY: ${ShizukuAccess.status()}"
        }
        val app = context.applicationContext ?: context
        val args = ShizukuAccess.service(
            ComponentName(app, DexWallpaperGuardService::class.java),
            PROCESS_SUFFIX,
            SERVICE_VERSION,
            daemon = true,
        )
        val connected = CompletableDeferred<IDexWallpaperGuard?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val iface = service?.let { IDexWallpaperGuard.Stub.asInterface(it) }
                if (!connected.isCompleted) connected.complete(iface)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!connected.isCompleted) connected.complete(null)
            }
        }
        try {
            Shizuku.bindUserService(args, conn)
            val service = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
                ?: return@withContext "BIND_TIMEOUT"
            runCatching { block(service) }
                .getOrElse { "IPC_ERROR: ${it.javaClass.simpleName}: ${it.message}" }
        } catch (t: Throwable) {
            "BIND_ERROR: ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            runCatching { Shizuku.unbindUserService(args, conn, removeOnUnbind) }
        }
    }
}
