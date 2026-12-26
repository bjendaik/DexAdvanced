package com.dexadvanced.multimonitor

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import androidx.annotation.StringRes
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

fun syncMultiMonitor(context: Context, status: ShizukuStatus) {
    if (status == ShizukuStatus.READY) MultiMonitorClient.ensureBound(context)
    else MultiMonitorClient.unavailable()
}

data class MultiMonitorProblem(@StringRes val message: Int, val samsungReason: Int? = null, val detail: String? = null)

/** Reads the current service status for the user-requested report. Call on a worker thread. */
fun readMultiMonitorProblems(): List<MultiMonitorProblem> {
    val service = MultiMonitorClient.service.value
    val bindingError = MultiMonitorClient.bindingError.value
    val snapshot = try {
        service?.snapshot()
    } catch (error: Exception) {
        return buildList {
            if (bindingError.isNotEmpty()) {
                add(MultiMonitorProblem(R.string.mm_report_status_unavailable, detail = "shizuku.binding: $bindingError"))
            }
            add(MultiMonitorProblem(R.string.mm_report_status_unavailable, detail = "snapshot: ${error.javaClass.simpleName}"))
        }
    } ?: return buildList {
        val detail = bindingError.takeIf { it.isNotEmpty() }?.let { "shizuku.binding: $it" }
        add(MultiMonitorProblem(R.string.mm_report_status_unavailable, detail = detail))
    }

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
        val hdcpError = snapshot.getString("hdcpRecoveryError").orEmpty()
        if (snapshot.getBoolean("hasHdcpRecovery") || hdcpError.isNotEmpty() || snapshot.getBoolean("hdcpRestoreFailed")) {
            val state = snapshot.getString("hdcpState").orEmpty()
            val detail = "state=$state" + if (hdcpError.isNotEmpty()) ", error=$hdcpError" else ""
            add(MultiMonitorProblem(R.string.zz_mm_hdcp_recovery_pending, detail = detail))
        }
        val pointerRecovery = snapshot.getString("pointerRecoveryError")
            ?.takeIf { it.isNotEmpty() } ?: snapshot.getString("pointerRecoveryDetail")
        if (snapshot.hasPendingPointerRecovery()) {
            add(MultiMonitorProblem(R.string.mm_pointer_recovery_pending, detail = pointerRecovery))
        } else if (!pointerRecovery.isNullOrEmpty()) {
            add(MultiMonitorProblem(R.string.mm_pointer_layout, detail = pointerRecovery))
        }
        val diag = snapshot.toDiagSnapshot(bindingError = bindingError, serviceAvailable = true)
        if (MultiMonitorDiagnostics.hasActiveFlowPointerError(diag)) {
            add(
                MultiMonitorProblem(
                    R.string.zzz_mm_drag_zzzzzz_flow_pointer_title,
                    detail = "key=${diag.flowPointerKey}, op=${diag.lastFlowPointerOperation.ifEmpty { "access" }}, error=${diag.flowPointerError}",
                ),
            )
        }
        if (MultiMonitorDiagnostics.hasActiveDragError(diag) || MultiMonitorDiagnostics.hasActiveEdgeTriggerError(diag)) {
            val detail = "edgeDp=${diag.dragEdgeThresholdDp}, target=${diag.dragEffectiveTarget}, " +
                "route=${diag.dragRouteTarget}, resetsOk=${diag.dragResets}, resetsFail=${diag.dragResetFailures}, " +
                "compatFailed=${diag.dragFailed}, cursorApi=${diag.dragCursorApi}, " +
                "error=${diag.dragError.ifEmpty { diag.dragLastResetFailure }}"
            add(MultiMonitorProblem(R.string.zz_mm_drag_title, detail = detail))
        }
        if (snapshot.getBoolean("historyUnavailable") || snapshot.getBoolean("historyWriteFailed")) {
            add(MultiMonitorProblem(R.string.mm_saved_receivers_error))
        }
    }
}

/** Collects non-sensitive status observations and records real/recovered errors into DiagnosticLog. */
fun collectMultiMonitorObservations(context: Context): List<String> {
    val service = MultiMonitorClient.service.value
    val bindingError = MultiMonitorClient.bindingError.value
    val shizukuStatus = ShizukuAccess.status().name
    val snapshot = try {
        service?.snapshot()
    } catch (error: Exception) {
        DiagnosticLog.record(context, "multimonitor", "binder.snapshot", error)
        null
    }
    if (snapshot == null) {
        val snap = MultiMonitorDiagSnapshot(
            shizukuStatus = shizukuStatus,
            bindingError = bindingError,
            serviceAvailable = false,
        )
        MultiMonitorDiagnostics.errorEntries(snap).forEach { entry ->
            DiagnosticLog.detail(context, "multimonitor", entry.feature, entry.type, entry.detail, identity = entry.identity)
        }
        return buildList {
            if (bindingError.isNotEmpty()) {
                add("Multi Monitor — Shizuku binding error: ${DiagnosticLog.redact(bindingError)}")
            } else {
                add(context.getString(R.string.mm_report_status_unavailable))
            }
            add(MultiMonitorDiagnostics.formatStatusObservation(snap))
        }
    }
    val diag = snapshot.toDiagSnapshot(
        shizukuStatus = shizukuStatus,
        bindingError = bindingError,
        serviceAvailable = true,
    )
    MultiMonitorDiagnostics.errorEntries(diag).forEach { entry ->
        DiagnosticLog.detail(context, "multimonitor", entry.feature, entry.type, entry.detail, identity = entry.identity)
    }
    val recovered = MultiMonitorDiagnostics.recoveredErrorEntries(diag)
    recovered.forEach { entry ->
        DiagnosticLog.detail(context, "multimonitor", entry.feature, entry.type, entry.detail, identity = entry.identity)
    }
    val problems = readMultiMonitorProblems().map { problem ->
        val msg = context.getString(problem.message)
        val suffix = problem.samsungReason?.let { " (Samsung reason $it)" }.orEmpty()
        val detail = problem.detail?.let { " — $it" }.orEmpty()
        "[ERROR] $msg$suffix$detail"
    }
    return buildList {
        addAll(problems.take(7))
        recovered.take(3).forEach { add(MultiMonitorDiagnostics.formatRecoveredObservation(it)) }
        add(MultiMonitorDiagnostics.formatStatusObservation(diag))
        MultiMonitorDiagnostics.formatDragTraceObservation(diag)?.let { add(it) }
    }
}

private fun Bundle.toDiagSnapshot(
    shizukuStatus: String = ShizukuAccess.status().name,
    bindingError: String = "",
    serviceAvailable: Boolean = false,
): MultiMonitorDiagSnapshot {
    val targetCode = getInt("dragEffectiveTarget", WindowDragAssist.TARGET_EXTERNAL)
    val effectiveTarget = runCatching { WindowDragAssist.ResetTarget.fromCode(targetCode).label }.getOrDefault("external")
    return MultiMonitorDiagSnapshot(
        shizukuStatus = shizukuStatus,
        bindingError = bindingError,
        serviceAvailable = serviceAvailable,
        phase = getString("phase").orEmpty(),
        statusError = getString("statusError").orEmpty(),
        pointerLayoutError = containsKey("pointerLayoutError"),
        pointerSyncError = getString("pointerSyncError").orEmpty(),
        hasHdcpRecovery = getBoolean("hasHdcpRecovery"),
        hdcpState = getString("hdcpState").orEmpty(),
        hdcpRecoveryError = getString("hdcpRecoveryError").orEmpty(),
        hdcpRestoreFailed = getBoolean("hdcpRestoreFailed"),
        hasPointerRecovery = hasPendingPointerRecovery(),
        pointerRecoveryError = getString("pointerRecoveryError").orEmpty(),
        pointerRecoveryDetail = getString("pointerRecoveryDetail").orEmpty(),
        flowPointerKey = getString("flowPointerKey").orEmpty().ifEmpty { FlowPointerSetting.KEY },
        flowPointerState = getInt("flowPointerState", -1),
        flowPointerError = getString("flowPointerError").orEmpty(),
        lastFlowPointerError = getString("lastFlowPointerError").orEmpty(),
        lastFlowPointerErrorAtMs = getLong("lastFlowPointerErrorAtMs", 0L),
        lastFlowPointerOperation = getString("lastFlowPointerOperation").orEmpty(),
        dragSupported = getBoolean("dragSupported"),
        dragAvailable = getBoolean("dragAvailable"),
        dragEnabled = getBoolean("dragEnabled"),
        dragActive = getBoolean("dragActive"),
        dragBusy = getBoolean("dragBusy"),
        dragPending = getBoolean("dragPending"),
        dragEdgeThresholdDp = getInt("dragEdgeThresholdDp", EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP),
        dragResetDelayMs = getInt("dragResetDelayMs", 0),
        dragEffectiveTarget = effectiveTarget,
        dragRouteTarget = getString("dragRouteTarget").orEmpty().ifEmpty { "none" },
        dragDisplaySummary = getString("dragDisplaySummary").orEmpty(),
        dragCursorApi = getString("dragCursorApi").orEmpty().ifEmpty { "not_checked" },
        dragApplied = getInt("dragApplied"),
        dragExisting = getInt("dragExisting"),
        dragFailed = getInt("dragFailed"),
        dragResets = getLong("dragResets"),
        dragResetFailures = getLong("dragResetFailures"),
        dragLastResetSkipReason = getString("dragLastResetSkipReason").orEmpty(),
        dragError = getString("dragError").orEmpty(),
        dragLastError = getString("dragLastError").orEmpty(),
        dragLastErrorAtMs = getLong("dragLastErrorAtMs", 0L),
        dragLastResetFailure = getString("dragLastResetFailure").orEmpty(),
        dragLastResetFailureAtMs = getLong("dragLastResetFailureAtMs", 0L),
        dragLastEdgeFromId = getInt("dragLastEdgeFromId", -1),
        dragLastEdgeToId = getInt("dragLastEdgeToId", -1),
        dragLastEdgeEnterAtMs = getLong("dragLastEdgeEnterAtMs", 0L),
        dragLastEdgeElapsedMs = getLong("dragLastEdgeElapsedMs", -1L),
        dragLastEdgeCancelAtMs = getLong("dragLastEdgeCancelAtMs", 0L),
        dragLastEdgeCancelReason = getString("dragLastEdgeCancelReason").orEmpty(),
        dragRecentEvents = getString("dragRecentEvents").orEmpty(),
    )
}

private fun Bundle.hasPendingPointerRecovery(): Boolean =
    getBoolean("hasPointerRecovery", false) || !getString("pointerRecoveryError").isNullOrEmpty()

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
    private const val USER_SERVICE_VERSION = 50
    val service = MutableStateFlow<IMultiMonitor?>(null)
    val bindingError = MutableStateFlow("")
    private var binding = false
    private var bindingStartedAt = 0L
    private var appContext: Context? = null
    private var serviceArgs: Shizuku.UserServiceArgs? = null
    private val operations = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wireless = setOf(ResourceCatalog.DISPLAY_WIRELESS_MIRACAST)
    private val pointer = setOf(ResourceCatalog.DISPLAY_POINTER_LAYOUT)
    private val resources = CoreServices.resources()
    private var leaseWatcher: Job? = null

    suspend fun perform(resource: String?, block: (IMultiMonitor) -> Unit) = operations.withLock {
        check(!CoreServices.packageChange().isPreparingFor("multimonitor")) { "Lab is preparing an APK change" }
        val remote = checkNotNull(service.value)
        val claim = when (resource) {
            ResourceCatalog.DISPLAY_WIRELESS_MIRACAST -> wireless
            ResourceCatalog.DISPLAY_POINTER_LAYOUT -> pointer
            else -> emptySet()
        }
        val conflict = resources.acquire("multimonitor", claim)
        check(conflict == null) { conflict.orEmpty() }
        try {
            if (claim == wireless || claim == pointer) setPending(
                if (claim == wireless) "wireless_pending" else "pointer_pending", true,
            )
            block(remote)
        } finally {
            val snapshot = runCatching { remote.snapshot() }.getOrNull()
            if (snapshot?.containsKey("dragPending") == true) setPending("drag_pending", snapshot.getBoolean("dragPending"))
            if (claim == wireless) {
                if (snapshot != null && snapshot.containsKey("ownsWirelessWork")
                    && !snapshot.getBoolean("ownsWirelessWork")
                ) {
                    setPending("wireless_pending", false)
                    resources.releaseSpecific("multimonitor", wireless)
                    leaseWatcher?.cancel()
                    leaseWatcher = null
                } else if (leaseWatcher?.isActive != true) {
                    leaseWatcher = scope.launch {
                        while (true) {
                            delay(500)
                            val idle = operations.withLock checkIdle@{
                                val latest = runCatching { service.value?.snapshot() }.getOrNull()
                                if (latest?.containsKey("ownsWirelessWork") != true ||
                                    latest.getBoolean("ownsWirelessWork")) return@checkIdle false
                                setPending("wireless_pending", false)
                                resources.releaseSpecific("multimonitor", wireless)
                                leaseWatcher = null
                                true
                            }
                            if (idle) break
                        }
                    }
                }
            } else {
                if (claim == pointer && snapshot != null) {
                    setPending("pointer_pending", snapshot.hasPendingPointerRecovery())
                }
                resources.releaseSpecific("multimonitor", claim)
            }
        }
    }

    internal fun reconcilePendingFlags(snapshot: Bundle) {
        if (snapshot.containsKey("ownsWirelessWork") && !snapshot.getBoolean("ownsWirelessWork")) {
            setPending("wireless_pending", false)
            resources.releaseSpecific("multimonitor", wireless)
        }
        if (snapshot.containsKey("hasPointerRecovery")) {
            setPending("pointer_pending", snapshot.hasPendingPointerRecovery())
        }
        if (snapshot.containsKey("hasHdcpRecovery")) {
            setPending("hdcp_pending", snapshot.getBoolean("hasHdcpRecovery"))
        }
        if (snapshot.containsKey("dragPending")) setPending("drag_pending", snapshot.getBoolean("dragPending"))
    }

    internal fun hdcpRecoveryPending(context: Context): Boolean =
        context.getSharedPreferences("lab_multimonitor_recovery", Context.MODE_PRIVATE)
            .getBoolean("hdcp_pending", false)

    internal fun pointerRecoveryPending(context: Context): Boolean =
        context.getSharedPreferences("lab_multimonitor_recovery", Context.MODE_PRIVATE)
            .getBoolean("pointer_pending", false)

    suspend fun snapshotWithDragState(remote: IMultiMonitor): Bundle = operations.withLock {
        remote.snapshot().also {
            if (it.containsKey("dragPending")) setPending("drag_pending", it.getBoolean("dragPending"))
            if (it.containsKey("hasHdcpRecovery")) setPending("hdcp_pending", it.getBoolean("hasHdcpRecovery"))
        }
    }

    internal fun dragRecoveryPending(context: Context): Boolean =
        context.getSharedPreferences("lab_multimonitor_recovery", Context.MODE_PRIVATE)
            .getBoolean("drag_pending", false)

    internal fun setDragEnabled(remote: IMultiMonitor, enabled: Boolean) {
        if (enabled) setPending("drag_pending", true)
        remote.setWindowDragEnabled(enabled)
    }

    internal fun setDragMode(remote: IMultiMonitor, mode: Int) {
        remote.setWindowDragMode(mode)
    }

    internal fun setDragResetDelay(remote: IMultiMonitor, delayMs: Int) {
        remote.setWindowDragResetDelay(delayMs)
    }

    internal fun setDragResetTarget(remote: IMultiMonitor, target: Int) {
        remote.setWindowDragResetTarget(target)
    }

    internal fun setDragEdgeThresholdDp(remote: IMultiMonitor, thresholdDp: Int) {
        remote.setWindowDragEdgeThresholdDp(thresholdDp)
    }

    internal fun setFlowPointerToDeviceScreen(remote: IMultiMonitor, enabled: Boolean) {
        remote.setFlowPointerToDeviceScreen(enabled)
    }

    suspend fun prepareForPackageChange(context: Context, removing: Boolean = false) = operations.withLock {
        val app = context.applicationContext
        appContext = app
        val recovery = app.getSharedPreferences("lab_multimonitor_recovery", Context.MODE_PRIVATE)
        val wirelessPending = recovery.getBoolean("wireless_pending", false)
        val pointerPending = pointerRecoveryPending(app)
        val hdcpPending = hdcpRecoveryPending(app)
        val dragPending = dragRecoveryPending(app)
        val pending = wirelessPending || pointerPending || hdcpPending || dragPending
        val holdsWireless = resources.ownerOf(ResourceCatalog.DISPLAY_WIRELESS_MIRACAST) == "multimonitor"
        if (service.value == null && ShizukuAccess.status() == ShizukuStatus.READY) {
            withContext(Dispatchers.Main) {
                if (binding && SystemClock.elapsedRealtime() - bindingStartedAt > 1_500L) binding = false
                ensureBound(app, cleanup = true)
            }
            withTimeoutOrNull(8_000) {
                while (service.value == null) delay(200)
            }
        }
        val remote = service.value
        if (remote == null) {
            check(ShizukuAccess.status() != ShizukuStatus.READY) {
                "Multi Monitor could not verify whether pointer recovery is pending."
            }
            check(!pending && !holdsWireless) {
                "Reconnect Shizuku to restore wireless display, pointer layout or window drag settings."
            }
            resources.release("multimonitor")
            return@withLock
        }
        try {
            withTimeout(if (dragPending) 180_000L else 12_000L) {
                while (!remote.prepareForPackageChange(wirelessPending, removing)) delay(300)
            }
            remote.snapshot().also { result ->
                if (!result.containsKey("dragPending") || result.getBoolean("dragPending")) {
                    setPending("drag_pending", true)
                    error("Multi Monitor could not confirm window drag cleanup.")
                }
                if (result.getBoolean("hasHdcpRecovery", false)) {
                    setPending("hdcp_pending", true)
                    error("Multi Monitor could not confirm WFD HDCP config restoration.")
                }
                if (!result.containsKey("hasPointerRecovery") || result.hasPendingPointerRecovery()) {
                    setPending("pointer_pending", true)
                    error("Multi Monitor could not confirm that pointer cleanup completed.")
                }
                if (!result.containsKey("ownsWirelessWork") || result.getBoolean("ownsWirelessWork")) {
                    setPending("wireless_pending", true)
                    error("Multi Monitor could not confirm that Wireless Display cleanup completed.")
                }
            }
        } catch (error: Throwable) {
            runCatching { remote.resumeAfterPackageChange() }
            throw error
        }
        leaseWatcher?.cancel()
        leaseWatcher = null
        setPending("wireless_pending", false)
        setPending("pointer_pending", false)
        setPending("hdcp_pending", false)
        setPending("drag_pending", false)
        resources.release("multimonitor")
        withContext(Dispatchers.Main) {
            serviceArgs?.let { unbind(it) }
            unavailable()
        }
    }

    private fun setPending(key: String, pending: Boolean) {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences("lab_multimonitor_recovery", Context.MODE_PRIVATE)
        if (prefs.getBoolean(key, false) == pending) return
        check(prefs.edit().putBoolean(key, pending).commit()) {
            "Could not update Multi Monitor recovery state"
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            binding = false
            if (binder.isBinderAlive && ShizukuAccess.status() == ShizukuStatus.READY) {
                val proxy = IMultiMonitor.Stub.asInterface(binder)
                runCatching {
                    binder.linkToDeath({
                        scope.launch(Dispatchers.Main) {
                            if (service.value?.asBinder() === binder) {
                                service.value = null
                                binding = false
                            }
                        }
                    }, 0)
                }
                service.value = proxy
                scope.launch {
                    operations.withLock {
                        if (service.value === proxy) {
                            runCatching { proxy.snapshot() }.getOrNull()?.let(::reconcilePendingFlags)
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            binding = false
            service.value = null
        }

        override fun onBindingDied(name: ComponentName) {
            binding = false
            service.value = null
            val message = "Shizuku MultiMonitor service binding died"
            bindingError.value = message
            appContext?.let {
                DiagnosticLog.detail(it, "multimonitor", "shizuku.binding", "ShizukuBindingDied", message, identity = "shizuku.binding|died")
            }
        }

        override fun onNullBinding(name: ComponentName) {
            binding = false
            service.value = null
            val message = "Shizuku MultiMonitor service returned null binder"
            bindingError.value = message
            appContext?.let {
                DiagnosticLog.detail(it, "multimonitor", "shizuku.binding", "ShizukuNullBinding", message, identity = "shizuku.binding|null")
            }
        }
    }

    private fun serviceArgs(context: Context) = ShizukuAccess.service(
        ComponentName(context.packageName, MultiMonitorService::class.java.name),
        "multi_monitor",
        USER_SERVICE_VERSION,
        // Verified wireless ownership must survive a restart of the Host process.
        true,
    ).also { serviceArgs = it }

    private fun unbind(args: Shizuku.UserServiceArgs) {
        // Shizuku uses separate paths for clearing its connection cache and stopping the daemon.
        runCatching { Shizuku.unbindUserService(args, connection, false) }
        ShizukuAccess.unbind(args, connection)
    }

    fun ensureBound(context: Context, cleanup: Boolean = false) {
        if (!cleanup && CoreServices.packageChange().isPreparingFor("multimonitor")) return
        appContext = context.applicationContext
        if (binding || service.value?.asBinder()?.isBinderAlive == true) return
        service.value = null
        binding = true
        bindingStartedAt = SystemClock.elapsedRealtime()
        bindingError.value = ""
        val args = serviceArgs(context)
        runCatching { ShizukuAccess.bind(args, connection) }
            .onFailure {
                binding = false
                bindingError.value = it.toString()
                DiagnosticLog.report(context, "multimonitor", "shizuku.binding", it, "MultiMonitorClient.ensureBound")
            }
    }

    fun unavailable() {
        val prior = service.value
        if (prior != null) scope.launch { runCatching { prior.setWindowDragEnabled(false) } }
        binding = false
        service.value = null
        bindingError.value = ""
    }
}
