package com.dexadvanced.firewall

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
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * Client for the persistent Shizuku UID 2000 `fw_dns_auto` daemon.
 * Detaches with `remove=false` while Auto-DNS is enabled so event-driven switching works
 * when DexAdvanced UI is closed, and removes cleanly on disable/update/uninstall.
 */
object AutoDnsGuardClient {
    private const val PROCESS_SUFFIX = "fw_dns_auto"
    private const val SERVICE_VERSION = 1
    private const val BIND_TIMEOUT_MS = 8_000L

    suspend fun configureAndStart(
        context: Context,
        config: AutoDnsConfig,
        backgroundSpec: ResolvedDnsSpec,
        clearExternalPause: Boolean = false,
    ): AutoDnsMonitorState {
        val payload = JSONObject().apply {
            put("enabled", config.enabled)
            put("clearExternalPause", clearExternalPause)
            put("backgroundMode", backgroundSpec.mode)
            put("backgroundSpecifier", backgroundSpec.specifier ?: JSONObject.NULL)
            put(
                "rules",
                JSONArray().apply {
                    config.rules.take(AutoDnsConfig.MAX_RULES).forEach { r ->
                        put(
                            JSONObject()
                                .put("packageName", r.packageName)
                                .put("userId", r.userId)
                                .put("preset", r.dnsConfig.preset.key)
                                .put("customHostname", r.dnsConfig.customHostname),
                        )
                    }
                },
            )
        }.toString()
        val raw = withGuard(context, removeOnUnbind = false) { it.configureAndStart(payload) }
        return parseStatus(raw)
    }

    suspend fun readStatus(context: Context): AutoDnsMonitorState {
        val raw = withGuard(context, removeOnUnbind = false) { it.readStatus() }
        return parseStatus(raw)
    }

    suspend fun stopAndRestore(context: Context, restoreBackground: Boolean = true): AutoDnsMonitorState {
        val raw = withGuard(context, removeOnUnbind = true) { it.stopAndRestore(restoreBackground) }
        return parseStatus(raw)
    }

    suspend fun resumeAfterExternalChange(context: Context): AutoDnsMonitorState {
        val raw = withGuard(context, removeOnUnbind = false) { it.resumeAfterExternalChange() }
        return parseStatus(raw)
    }

    private suspend fun withGuard(
        context: Context,
        removeOnUnbind: Boolean,
        block: (IAutoDnsGuard) -> String?,
    ): String? = withContext(Dispatchers.IO) {
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return@withContext null
        }
        val app = context.applicationContext ?: context
        val args = ShizukuAccess.service(
            ComponentName(app.packageName, AutoDnsGuardService::class.java.name),
            PROCESS_SUFFIX,
            SERVICE_VERSION,
            daemon = true,
        )
        val connected = CompletableDeferred<IAutoDnsGuard?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val iface = service?.let { IAutoDnsGuard.Stub.asInterface(it) }
                if (!connected.isCompleted) connected.complete(iface)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!connected.isCompleted) connected.complete(null)
            }
        }
        try {
            Shizuku.bindUserService(args, conn)
            val service = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
                ?: return@withContext JSONObject().put("lastError", "bind_timeout").toString()
            runCatching { block(service) }
                .getOrElse { JSONObject().put("lastError", "ipc_${it.javaClass.simpleName}").toString() }
        } catch (t: Throwable) {
            JSONObject().put("lastError", "bind_${t.javaClass.simpleName}").toString()
        } finally {
            runCatching { Shizuku.unbindUserService(args, conn, removeOnUnbind) }
        }
    }

    private fun parseStatus(raw: String?): AutoDnsMonitorState {
        if (raw == null) {
            return AutoDnsMonitorState(
                running = false,
                backend = AutoDnsMonitorState.BACKEND_SHIZUKU_MISSING,
                lastError = "shizuku_not_ready",
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        return runCatching {
            val j = JSONObject(raw)
            AutoDnsMonitorState(
                running = j.optBoolean("running", false),
                listenerRegistered = j.optBoolean("listenerRegistered", false),
                backend = j.optString("backend", AutoDnsMonitorState.BACKEND_IDLE),
                screenInteractive = j.optBoolean("screenInteractive", true),
                keyguardLocked = j.optBoolean("keyguardLocked", false),
                activeRuleId = if (j.optBoolean("hasActiveRule", false)) "active" else null,
                appliedMode = if (j.isNull("appliedMode")) null else j.optString("appliedMode", "").takeIf { it.isNotEmpty() },
                appliedSpecifier = if (j.isNull("appliedSpecifier")) null else j.optString("appliedSpecifier", "").takeIf { it.isNotEmpty() },
                pausedByExternalChange = j.optBoolean("pausedByExternalChange", false),
                pendingRestore = j.optBoolean("pendingRestore", false),
                switchCount = j.optInt("switchCount", 0),
                lastError = j.optString("lastError", ""),
                updatedAtMs = j.optLong("updatedAtMs", System.currentTimeMillis()),
            )
        }.getOrElse {
            AutoDnsMonitorState(
                running = false,
                lastError = "malformed_status",
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }
}
