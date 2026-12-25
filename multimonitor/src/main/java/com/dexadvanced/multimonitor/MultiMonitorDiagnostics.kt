package com.dexadvanced.multimonitor

/** Pure-Kotlin diagnostic model and formatting shared by BugReport and unit tests (no sensitive data). */
data class MultiMonitorDiagSnapshot(
    val shizukuStatus: String = "unknown",
    val bindingError: String = "",
    val serviceAvailable: Boolean = false,
    val phase: String = "",
    val statusError: String = "",
    val pointerLayoutError: Boolean = false,
    val pointerSyncError: String = "",
    val hasHdcpRecovery: Boolean = false,
    val hdcpState: String = "",
    val hdcpRecoveryError: String = "",
    val hdcpRestoreFailed: Boolean = false,
    val hasPointerRecovery: Boolean = false,
    val pointerRecoveryError: String = "",
    val pointerRecoveryDetail: String = "",
    val flowPointerKey: String = FlowPointerSetting.KEY,
    val flowPointerState: Int = -1,
    val flowPointerError: String = "",
    val lastFlowPointerError: String = "",
    val lastFlowPointerErrorAtMs: Long = 0L,
    val lastFlowPointerOperation: String = "",
    val dragSupported: Boolean = false,
    val dragAvailable: Boolean = false,
    val dragEnabled: Boolean = false,
    val dragActive: Boolean = false,
    val dragBusy: Boolean = false,
    val dragPending: Boolean = false,
    val dragEdgeThresholdDp: Int = EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP,
    val dragResetDelayMs: Int = 0,
    val dragEffectiveTarget: String = "external",
    val dragRouteTarget: String = "none",
    val dragDisplaySummary: String = "",
    val dragCursorApi: String = "not_checked",
    val dragApplied: Int = 0,
    val dragExisting: Int = 0,
    val dragFailed: Int = 0,
    val dragResets: Long = 0L,
    val dragResetFailures: Long = 0L,
    val dragLastResetSkipReason: String = "",
    val dragError: String = "",
    val dragLastError: String = "",
    val dragLastErrorAtMs: Long = 0L,
    val dragLastResetFailure: String = "",
    val dragLastResetFailureAtMs: Long = 0L,
    val dragLastEdgeFromId: Int = -1,
    val dragLastEdgeToId: Int = -1,
    val dragLastEdgeEnterAtMs: Long = 0L,
    val dragLastEdgeElapsedMs: Long = -1L,
    val dragLastEdgeCancelAtMs: Long = 0L,
    val dragLastEdgeCancelReason: String = "",
    val dragRecentEvents: String = "",
)

internal data class DiagnosticEntry(val feature: String, val type: String, val detail: String, val identity: String)

internal object MultiMonitorDiagnostics {
    fun hasActiveDragError(s: MultiMonitorDiagSnapshot): Boolean =
        s.dragError.isNotEmpty()
            || s.dragResetFailures > 0L
            || s.dragFailed > 0
            || (s.dragPending && !s.dragEnabled && !s.dragBusy)

    fun hasActiveEdgeTriggerError(s: MultiMonitorDiagSnapshot): Boolean =
        s.dragEnabled && s.dragActive && s.dragCursorApi.startsWith("unavailable:")

    fun hasActiveFlowPointerError(s: MultiMonitorDiagSnapshot): Boolean =
        s.flowPointerError.isNotEmpty()

    /** Real errors only — NEVER reports an error simply because Window Drag Assist is enabled. */
    fun errorEntries(s: MultiMonitorDiagSnapshot): List<DiagnosticEntry> = buildList {
        if (s.bindingError.isNotEmpty()) {
            val detail = "shizuku=${s.shizukuStatus}; error=${s.bindingError}"
            add(DiagnosticEntry("shizuku.binding", "ShizukuBindingError", detail, "shizuku.binding|${s.bindingError}"))
        }
        if (s.dragError.isNotEmpty()) {
            val detail = "thresholdDp=${s.dragEdgeThresholdDp}; target=${s.dragEffectiveTarget}; route=${s.dragRouteTarget}; error=${s.dragError}"
            add(DiagnosticEntry("window_drag", "WindowDragError", detail, "window_drag|${s.dragError}"))
        }
        if (s.dragResetFailures > 0L) {
            val detail = "resetsOk=${s.dragResets}; resetsFail=${s.dragResetFailures}; target=${s.dragEffectiveTarget}; route=${s.dragRouteTarget}; lastFailure=${s.dragLastResetFailure}"
            add(
                DiagnosticEntry(
                    "window_drag.reset",
                    "ExternalResetFailure",
                    detail,
                    "window_drag.reset|${s.dragLastResetFailure.ifEmpty { "count:${s.dragResetFailures}" }}",
                ),
            )
        }
        if (s.dragFailed > 0) {
            val detail = "applied=${s.dragApplied}; existing=${s.dragExisting}; failed=${s.dragFailed}"
            add(DiagnosticEntry("window_drag.compat", "WindowDragCompatFailure", detail, "window_drag.compat|failed:${s.dragFailed}"))
        }
        if (s.dragPending && !s.dragEnabled && !s.dragBusy) {
            val detail = "recoveryPending=true; target=${s.dragEffectiveTarget}; route=${s.dragRouteTarget}; error=${s.dragError}"
            add(DiagnosticEntry("window_drag.recovery", "WindowDragRecoveryPending", detail, "window_drag.recovery|pending|${s.dragError}"))
        }
        if (hasActiveEdgeTriggerError(s)) {
            val detail = "thresholdDp=${s.dragEdgeThresholdDp}; cursorApi=${s.dragCursorApi}; displays=${s.dragDisplaySummary}"
            add(DiagnosticEntry("edge_trigger", "EdgeTriggerCursorApiUnavailable", detail, "edge_trigger|${s.dragCursorApi}"))
        }
        if (s.flowPointerError.isNotEmpty()) {
            val op = s.lastFlowPointerOperation.ifEmpty { "access" }
            val detail = "key=${s.flowPointerKey}; op=$op; state=${s.flowPointerState}; error=${s.flowPointerError}"
            add(DiagnosticEntry("flow_pointer", "FlowPointerSettingError", detail, "flow_pointer|$op|${s.flowPointerError}"))
        }
    }

    /** Retains prior failures even after automatic recovery clears the active error field. */
    fun recoveredErrorEntries(s: MultiMonitorDiagSnapshot): List<DiagnosticEntry> = buildList {
        if (s.dragError.isEmpty() && s.dragLastError.isNotEmpty()) {
            val detail = "recovered=true; atMs=${s.dragLastErrorAtMs}; thresholdDp=${s.dragEdgeThresholdDp}; target=${s.dragEffectiveTarget}; lastError=${s.dragLastError}"
            add(DiagnosticEntry("window_drag.recovered", "WindowDragRecoveredError", detail, "window_drag.recovered|${s.dragLastErrorAtMs}|${s.dragLastError}"))
        }
        if (s.dragResetFailures == 0L && s.dragLastResetFailure.isNotEmpty()) {
            val detail = "recovered=true; atMs=${s.dragLastResetFailureAtMs}; resetsOk=${s.dragResets}; lastFailure=${s.dragLastResetFailure}"
            add(DiagnosticEntry("window_drag.reset.recovered", "ExternalResetRecoveredFailure", detail, "window_drag.reset.recovered|${s.dragLastResetFailureAtMs}|${s.dragLastResetFailure}"))
        }
        if (s.flowPointerError.isEmpty() && s.lastFlowPointerError.isNotEmpty()) {
            val op = s.lastFlowPointerOperation.ifEmpty { "access" }
            val detail = "recovered=true; key=${s.flowPointerKey}; op=$op; atMs=${s.lastFlowPointerErrorAtMs}; lastError=${s.lastFlowPointerError}"
            add(DiagnosticEntry("flow_pointer.recovered", "FlowPointerRecoveredError", detail, "flow_pointer.recovered|$op|${s.lastFlowPointerErrorAtMs}|${s.lastFlowPointerError}"))
        }
    }

    /** Non-sensitive diagnostic summary line (explicitly distinguished from real errors). */
    fun formatStatusObservation(s: MultiMonitorDiagSnapshot): String {
        val flowText = when (s.flowPointerState) {
            1 -> "on"
            0 -> "off"
            else -> "unknown"
        }
        val displays = s.dragDisplaySummary.ifEmpty { "unknown" }
        val skip = s.dragLastResetSkipReason.ifEmpty { "none" }
        val edgeLast = if (s.dragLastEdgeFromId >= 0 || s.dragLastEdgeEnterAtMs > 0L || s.dragLastEdgeCancelAtMs > 0L) {
            val from = if (s.dragLastEdgeFromId >= 0) "d${s.dragLastEdgeFromId}" else "none"
            val to = if (s.dragLastEdgeToId >= 0) "d${s.dragLastEdgeToId}" else "none"
            val actual = if (s.dragLastEdgeElapsedMs >= 0L) "${s.dragLastEdgeElapsedMs}ms" else "none"
            val cancelReason = s.dragLastEdgeCancelReason.ifEmpty { "none" }
            ", edgeLast=(from=$from, to=$to, enterAtMs=${s.dragLastEdgeEnterAtMs}, actual=$actual, " +
                "cancelAtMs=${s.dragLastEdgeCancelAtMs}, cancelReason=$cancelReason)"
        } else {
            ""
        }
        return "[DIAGNOSTIC] shizuku=${s.shizukuStatus}, service=${s.serviceAvailable}, displays=($displays), " +
            "flowPointer(${s.flowPointerKey})=$flowText, " +
            "drag(supported=${s.dragSupported}, available=${s.dragAvailable}, enabled=${s.dragEnabled}, " +
            "active=${s.dragActive}, pending=${s.dragPending}, edgeDp=${s.dragEdgeThresholdDp}, " +
            "triggerDelayMs=${s.dragResetDelayMs}, " +
            "target=${s.dragEffectiveTarget}, route=${s.dragRouteTarget}, " +
            "resetsOk=${s.dragResets}, resetsFail=${s.dragResetFailures}, skip=$skip, " +
            "compatApplied=${s.dragApplied}, compatFailed=${s.dragFailed}, cursorApi=${s.dragCursorApi}$edgeLast)"
    }

    fun formatDragTraceObservation(s: MultiMonitorDiagSnapshot): String? {
        val compact = s.dragRecentEvents.trim()
        if (compact.isEmpty()) return null
        return "[DIAGNOSTIC] dragTrace: ${compact.replace('\n', '|')}"
    }

    fun formatRecoveredObservation(entry: DiagnosticEntry): String =
        "[RECOVERED] ${entry.feature}: ${entry.detail}"
}
