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

/** Short-lived Shizuku UserService client; always unbinds after each POC probe operation. */
object DexWallpaperProbeClient {
    private const val PROCESS_SUFFIX = "dwp_probe"
    private const val SERVICE_VERSION = 4
    private const val BIND_TIMEOUT_MS = 8_000L

    @Volatile
    private var activeArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    suspend fun runReadOnlyProbe(context: Context, dexDisplayId: Int): String =
        withService(context) { it.runReadOnlyProbe(dexDisplayId) }

    suspend fun testWallpaperToken(context: Context, dexDisplayId: Int): String =
        withService(context) { it.testWallpaperToken(dexDisplayId) }

    suspend fun testDexWallpaperPermissionGate(context: Context, dexDisplayId: Int): String =
        withService(context) { it.testDexWallpaperPermissionGate(dexDisplayId) }

    suspend fun testLiveComponentOnDex(context: Context, dexDisplayId: Int, componentFlat: String): String =
        withService(context) { it.testLiveComponentOnDex(dexDisplayId, componentFlat) }

    suspend fun testNativeVideoOnDex(context: Context, dexDisplayId: Int, videoPath: String): String =
        withService(context) { it.testNativeVideoOnDex(dexDisplayId, videoPath) }

    suspend fun restoreDexWallpaper(context: Context, backupKey: Int): String =
        withService(context) { it.restoreDexWallpaper(backupKey) }

    suspend fun applyActiveVideo(
        context: Context,
        dexDisplayId: Int,
        stagingPath: String,
        forceReapply: Boolean,
    ): String = withService(context) { it.applyActiveVideo(dexDisplayId, stagingPath, forceReapply) }

    suspend fun clearActiveVideo(context: Context, onlyIfOwned: Boolean): String =
        withService(context) { it.clearActiveVideo(onlyIfOwned) }

    suspend fun readActiveVideoState(context: Context): String =
        withService(context) { it.readActiveVideoState() }

    suspend fun recoverActiveVideo(
        context: Context,
        dexDisplayId: Int,
        preferNoClear: Boolean = true,
    ): String = withService(context) { it.recoverActiveVideo(dexDisplayId, preferNoClear) }

    suspend fun readGlobalSetting(context: Context, key: String): String =
        withService(context) { it.readGlobalSetting(key) }

    suspend fun writeGlobalSetting(context: Context, key: String, value: String): String =
        withService(context) { it.writeGlobalSetting(key, value) }

    suspend fun deleteGlobalSetting(context: Context, key: String): String =
        withService(context) { it.deleteGlobalSetting(key) }

    suspend fun stopLegacyWatchdog(context: Context, hostPackage: String): String =
        withService(context) { it.stopLegacyWatchdog(hostPackage) }

    fun release() {
        val args = activeArgs
        val conn = activeConnection
        activeArgs = null
        activeConnection = null
        if (args != null && conn != null) {
            runCatching { ShizukuAccess.unbind(args, conn) }
        }
    }

    private suspend fun withService(
        context: Context,
        block: (IDexWallpaperProbe) -> String,
    ): String = withContext(Dispatchers.IO) {
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return@withContext "SHIZUKU_NOT_READY: ${ShizukuAccess.status()}"
        }
        val app = context.applicationContext ?: context
        val args = ShizukuAccess.service(
            ComponentName(app, DexWallpaperProbeService::class.java),
            PROCESS_SUFFIX,
            SERVICE_VERSION,
            daemon = false,
        )
        val connected = CompletableDeferred<IDexWallpaperProbe?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val iface = service?.let { IDexWallpaperProbe.Stub.asInterface(it) }
                if (!connected.isCompleted) connected.complete(iface)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!connected.isCompleted) connected.complete(null)
            }
        }
        activeArgs = args
        activeConnection = conn
        try {
            ShizukuAccess.bind(args, conn)
            val service = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
                ?: return@withContext "BIND_TIMEOUT: Shizuku UserService did not connect within ${BIND_TIMEOUT_MS}ms"
            runCatching { block(service) }
                .getOrElse { "IPC_ERROR: ${it.javaClass.simpleName}: ${it.message}" }
        } catch (t: Throwable) {
            "BIND_ERROR: ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            activeArgs = null
            activeConnection = null
            runCatching { ShizukuAccess.unbind(args, conn) }
        }
    }
}
