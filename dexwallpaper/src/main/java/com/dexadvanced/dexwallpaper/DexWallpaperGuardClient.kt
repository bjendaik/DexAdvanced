package com.dexadvanced.dexwallpaper

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/** Parsed snapshot of [DexWallpaperGuardService.readStatus] for diagnostics and lifecycle coordination. */
data class GuardStatusSnapshot(
    val running: Boolean = false,
    val displayId: Int = -1,
    val recoveries: Int = 0,
    val confirmed: Int = 0,
    val unconfirmed: Int = 0,
    val lastRecoveryMs: Long = 0L,
    val lastCheckMs: Long = 0L,
    val playback: String = "idle",
    val visibility: String = "UNKNOWN",
    val layer: String = "",
    val frames: Int = 0,
    val presentNs: String = "none",
    val reason: String = "none",
    val before: String = "none",
    val after: String = "none",
    val api: String = "unknown",
    val note: String = "idle",
) {
    companion object {
        fun parse(raw: String?): GuardStatusSnapshot? {
            if (raw.isNullOrBlank() || !raw.contains("running=")) return null
            val map = mutableMapOf<String, String>()
            for (part in raw.trim().split('|')) {
                val eq = part.indexOf('=')
                if (eq > 0) {
                    map[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
                }
            }
            return GuardStatusSnapshot(
                running = map["running"]?.toBooleanStrictOrNull() ?: false,
                displayId = map["displayId"]?.toIntOrNull() ?: -1,
                recoveries = map["recoveries"]?.toIntOrNull() ?: 0,
                confirmed = map["confirmed"]?.toIntOrNull() ?: 0,
                unconfirmed = map["unconfirmed"]?.toIntOrNull() ?: 0,
                lastRecoveryMs = map["lastRecoveryMs"]?.toLongOrNull() ?: 0L,
                lastCheckMs = map["lastCheckMs"]?.toLongOrNull() ?: 0L,
                playback = map["playback"].orEmpty().ifBlank { "idle" },
                visibility = map["vis"].orEmpty().ifBlank { "UNKNOWN" },
                layer = map["layer"].orEmpty(),
                frames = map["frames"]?.toIntOrNull() ?: 0,
                presentNs = map["ns"].orEmpty().ifBlank { "none" },
                reason = map["reason"].orEmpty().ifBlank { "none" },
                before = map["before"].orEmpty().ifBlank { "none" },
                after = map["after"].orEmpty().ifBlank { "none" },
                api = map["api"].orEmpty().ifBlank { "unknown" },
                note = map["note"].orEmpty().ifBlank { "idle" },
            )
        }
    }
}

/**
 * Client for the persistent Shizuku UID 2000 `dwp_guard_v2` daemon.
 *
 * Uses a distinct process suffix (`dwp_guard_v2`) so legacy 0.2.2 watchdog cleanup (`:dwp_guard`)
 * can never accidentally terminate the active compatibility watchdog.
 * Detaches with `remove=false` after start/status so the daemon runs independently when the app is
 * backgrounded, and stops/removes cleanly before video changes, disable, disconnect, update, or removal.
 */
object DexWallpaperGuardClient {
    internal const val PROCESS_SUFFIX = "dwp_guard_v2"
    private const val SERVICE_VERSION = 4
    private const val BIND_TIMEOUT_MS = 8_000L

    private val guardMutex = Mutex()

    @Volatile
    private var lastStatus: GuardStatusSnapshot? = null

    fun lastStatusSnapshot(): GuardStatusSnapshot? = lastStatus

    suspend fun start(context: Context, dexDisplayId: Int): String = guardMutex.withLock {
        if (!WallpaperLogic.WATCHDOG_ENABLED) {
            return@withLock "SKIPPED:WATCHDOG_DISABLED"
        }
        val res = withGuard(context, removeOnUnbind = false) { svc ->
            val started = svc.startGuard(dexDisplayId)
            val statusRaw = runCatching { svc.readStatus() }.getOrNull()
            GuardStatusSnapshot.parse(statusRaw)?.let { lastStatus = it }
            started
        }
        res
    }

    suspend fun readStatus(context: Context): String = guardMutex.withLock {
        if (!WallpaperLogic.WATCHDOG_ENABLED) {
            return@withLock "running=false|disabled=true|note=watchdog_disabled"
        }
        val raw = withGuard(context, removeOnUnbind = false) { it.readStatus() }
        GuardStatusSnapshot.parse(raw)?.let { lastStatus = it }
        raw
    }

    suspend fun stop(context: Context): String = guardMutex.withLock {
        if (!WallpaperLogic.WATCHDOG_ENABLED) {
            val hostPkg = (context.applicationContext ?: context).packageName
            return@withLock DexWallpaperProbeClient.stopLegacyWatchdog(context, hostPkg)
        }
        val res = withGuard(context, removeOnUnbind = true) { svc ->
            val statusBefore = runCatching { svc.readStatus() }.getOrNull()
            GuardStatusSnapshot.parse(statusBefore)?.let {
                lastStatus = it.copy(running = false, note = "stopped")
            }
            svc.stopGuard()
        }
        if (lastStatus == null) {
            lastStatus = GuardStatusSnapshot(running = false, note = "stopped")
        } else {
            lastStatus = lastStatus?.copy(running = false, note = "stopped")
        }
        res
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
            ComponentName(app.packageName, DexWallpaperGuardService::class.java.name),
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

            override fun onBindingDied(name: ComponentName?) {
                if (!connected.isCompleted) connected.complete(null)
            }

            override fun onNullBinding(name: ComponentName?) {
                if (!connected.isCompleted) connected.complete(null)
            }
        }
        try {
            withContext(Dispatchers.Main) {
                Shizuku.bindUserService(args, conn)
            }
            val service = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
                ?: return@withContext "BIND_TIMEOUT"
            runCatching { block(service) }
                .getOrElse { "IPC_ERROR: ${it.javaClass.simpleName}: ${it.message}" }
        } catch (t: Throwable) {
            "BIND_ERROR: ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            withContext(Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(args, conn, removeOnUnbind) }
            }
        }
    }
}
