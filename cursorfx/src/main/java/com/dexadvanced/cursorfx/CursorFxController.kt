package com.dexadvanced.cursorfx

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import com.dexadvanced.phonemirror.DexDisplayClassifier
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class CursorFxPhase {
    IDLE,
    ACTIVE,
    RESTORED,
    BLOCKED,
    ERROR,
}

data class CursorFxUiState(
    val busy: Boolean = false,
    val phase: CursorFxPhase = CursorFxPhase.IDLE,
    val remainingSeconds: Int = 0,
    val remainingFraction: Float = 0f,
    val apiUsed: String = "",
    val binderSummary: String = "",
    val lastCode: String = "",
    val lastDetail: String = "",
    val diagnosticReport: String = "",
)

/**
 * Coordinates the Cursor Effects POC lifecycle:
 * - DeX display discovery (via core-shizuku's DexDisplayClassifier)
 * - Exclusive resource lease ("input.dex.pointer_icon")
 * - Applying the 64x64 ARGB_8888 neon-green Bitmap PointerIcon via Shizuku UID 2000
 * - 15-second live countdown + automatic restore on timeout, DeX disconnect, Shizuku loss, or removal
 */
object CursorFxController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(CursorFxUiState())
    val uiState: StateFlow<CursorFxUiState> = _uiState.asStateFlow()

    @Volatile
    private var countdownJob: Job? = null

    fun detectActiveDexDisplayId(context: Context): Int {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return -1
        val defaultLayer = readLayerStack(dm.getDisplay(Display.DEFAULT_DISPLAY))
        return dm.displays
            .mapNotNull { d ->
                val type = readDisplayInt(d, "getType", -1)
                val owner = readDisplayString(d, "getOwnerPackageName")
                val layer = readLayerStack(d)
                val priority = DexDisplayClassifier.priorityFor(
                    displayId = d.displayId,
                    ownMirrorDisplayId = -1,
                    type = type,
                    state = d.state,
                    name = d.name ?: "",
                    ownerPackageName = owner,
                    layerStack = layer,
                    defaultLayerStack = defaultLayer,
                )
                if (priority > 0) d.displayId to priority else null
            }
            .maxByOrNull { it.second }
            ?.first ?: -1
    }

    suspend fun probeCurrentState(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        _uiState.update { it.copy(busy = true) }
        val reply = CursorFxClient.probeStatus(app, dexDisplayId)
        val binderText = formatBinderAndReadback(reply)
        _uiState.update { current ->
            val phase = when {
                !reply.ok -> CursorFxPhase.ERROR
                reply.active -> CursorFxPhase.ACTIVE
                else -> current.phase.takeIf { it == CursorFxPhase.RESTORED } ?: CursorFxPhase.IDLE
            }
            current.copy(
                busy = false,
                phase = phase,
                remainingSeconds = CursorFxPolicy.remainingSeconds(reply.remainingMs),
                remainingFraction = (reply.remainingMs.toFloat() / CursorFxPolicy.AUTO_RESTORE_MS).coerceIn(0f, 1f),
                apiUsed = reply.apiUsed.ifBlank { current.apiUsed },
                binderSummary = binderText,
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
    }

    suspend fun applyCustomCursor(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        _uiState.update { it.copy(busy = true) }

        val leaseConflict = CoreServices.resources().acquire(
            CursorFxPolicy.MODULE_ID,
            setOf(CursorFxPolicy.RESOURCE_POINTER_ICON),
        )
        if (leaseConflict != null) {
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.BLOCKED,
                    lastCode = "RESOURCE_CONFLICT",
                    lastDetail = leaseConflict,
                    diagnosticReport = "Resource lease conflict: $leaseConflict",
                )
            }
            DiagnosticLog.detail(app, CursorFxPolicy.MODULE_ID, "apply.blocked", "ResourceConflict", leaseConflict)
            return
        }

        val bitmap = CursorBitmapFactory.createNeonArrowBitmap()
        val pngBytes = try {
            CursorBitmapFactory.encodePng(bitmap)
        } finally {
            bitmap.recycle()
        }

        val reply = CursorFxClient.applyCustomCursor(
            context = app,
            pngBytes = pngBytes,
            hotspotX = CursorBitmapFactory.HOTSPOT_X,
            hotspotY = CursorBitmapFactory.HOTSPOT_Y,
            toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
            dexDisplayId = dexDisplayId,
            autoRestoreMs = CursorFxPolicy.AUTO_RESTORE_MS,
        )

        val binderText = formatBinderAndReadback(reply)
        if (reply.ok && reply.active) {
            CursorFxStateStore.markApplied(app, reply.apiUsed, reply.code)
            val durationMs = if (reply.remainingMs > 0L) reply.remainingMs else CursorFxPolicy.AUTO_RESTORE_MS
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.ACTIVE,
                    remainingSeconds = CursorFxPolicy.remainingSeconds(durationMs),
                    remainingFraction = 1f,
                    apiUsed = reply.apiUsed,
                    binderSummary = binderText,
                    lastCode = reply.code,
                    lastDetail = reply.detail,
                    diagnosticReport = reply.diagnostics,
                )
            }
            startCountdown(app, durationMs)
            DiagnosticLog.detail(
                app,
                CursorFxPolicy.MODULE_ID,
                "apply.ok",
                reply.code,
                "api=${reply.apiUsed} verified=${reply.bitmapVerified} after=${reply.readbackAfter}",
            )
        } else {
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
            val isBlocked = reply.code.startsWith("EXTERNAL_")
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = if (isBlocked) CursorFxPhase.BLOCKED else CursorFxPhase.ERROR,
                    remainingSeconds = 0,
                    remainingFraction = 0f,
                    apiUsed = reply.apiUsed,
                    binderSummary = binderText,
                    lastCode = reply.code,
                    lastDetail = reply.detail,
                    diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
                )
            }
            DiagnosticLog.detail(
                app,
                CursorFxPolicy.MODULE_ID,
                if (isBlocked) "apply.blocked" else "apply.error",
                reply.code,
                reply.detail,
            )
        }
    }

    suspend fun restoreSamsungCursor(
        context: Context,
        reason: String,
        forceRestore: Boolean,
    ): CursorFxPolicy.ServiceReply {
        val app = context.applicationContext ?: context
        cancelCountdown()
        _uiState.update { it.copy(busy = true) }

        val reply = CursorFxClient.restoreOriginalCursor(app, reason, forceRestore)
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)

        if (reply.ok) {
            CursorFxStateStore.markRestored(app, reason, reply.code)
        } else if (ShizukuAccess.status() != ShizukuStatus.READY) {
            CursorFxStateStore.markPendingRestore(app, reason)
        }

        val binderText = formatBinderAndReadback(reply)
        _uiState.update { current ->
            current.copy(
                busy = false,
                phase = if (reply.ok) CursorFxPhase.RESTORED else CursorFxPhase.ERROR,
                remainingSeconds = 0,
                remainingFraction = 0f,
                apiUsed = reply.apiUsed.ifBlank { current.apiUsed },
                binderSummary = binderText,
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
        DiagnosticLog.detail(
            app,
            CursorFxPolicy.MODULE_ID,
            if (reply.ok) "restore.ok" else "restore.error",
            reply.code,
            "reason=$reason ${reply.detail}",
        )
        return reply
    }

    fun onShizukuLost(context: Context) {
        val app = context.applicationContext ?: context
        cancelCountdown()
        val state = CursorFxStateStore.load(app)
        if (state.activeOwned || _uiState.value.phase == CursorFxPhase.ACTIVE) {
            CursorFxStateStore.markPendingRestore(app, "shizuku_lost")
        }
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        CursorFxClient.invalidateLocalCache()
        _uiState.update {
            if (it.phase == CursorFxPhase.ACTIVE) {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.IDLE,
                    remainingSeconds = 0,
                    remainingFraction = 0f,
                    lastCode = "SHIZUKU_LOST",
                    lastDetail = "Shizuku disconnected; pending restore check when Shizuku reconnects.",
                )
            } else {
                it
            }
        }
    }

    suspend fun reconcilePendingRestoreIfNeeded(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        val persisted = CursorFxStateStore.load(app)
        if (!persisted.activeOwned && !persisted.pendingRestore) return
        restoreSamsungCursor(app, reason = reason, forceRestore = false)
    }

    suspend fun onDexDisconnected(context: Context) {
        val app = context.applicationContext ?: context
        val persisted = CursorFxStateStore.load(app)
        if (!persisted.activeOwned && _uiState.value.phase != CursorFxPhase.ACTIVE) return
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            restoreSamsungCursor(app, reason = "dex_disconnected", forceRestore = false)
        } else {
            CursorFxStateStore.markPendingRestore(app, "dex_disconnected_no_shizuku")
            cancelCountdown()
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        }
    }

    suspend fun prepareForTeardown(context: Context, reason: String, clearPrefs: Boolean) {
        val app = context.applicationContext ?: context
        cancelCountdown()
        val persisted = CursorFxStateStore.load(app)
        if (persisted.activeOwned || persisted.pendingRestore || _uiState.value.phase == CursorFxPhase.ACTIVE) {
            if (ShizukuAccess.status() == ShizukuStatus.READY) {
                runCatching { CursorFxClient.restoreOriginalCursor(app, reason, forceRestore = false) }
            }
        }
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        CursorFxClient.releaseAndStop()
        if (clearPrefs) {
            CursorFxStateStore.clearAll(app)
        } else {
            CursorFxStateStore.markRestored(app, reason, "TEARDOWN")
        }
        _uiState.update {
            it.copy(busy = false, phase = CursorFxPhase.IDLE, remainingSeconds = 0, remainingFraction = 0f)
        }
    }

    private fun startCountdown(app: Context, durationMs: Long) {
        cancelCountdown()
        val expiresAt = SystemClock.elapsedRealtime() + durationMs
        countdownJob = scope.launch {
            while (true) {
                val left = (expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                _uiState.update {
                    if (it.phase != CursorFxPhase.ACTIVE) return@launch
                    it.copy(
                        remainingSeconds = CursorFxPolicy.remainingSeconds(left),
                        remainingFraction = (left.toFloat() / CursorFxPolicy.AUTO_RESTORE_MS).coerceIn(0f, 1f),
                    )
                }
                if (left <= 0L) break
                delay(250L)
            }
            // Wait briefly for server-side 15s timer to complete, then verify/ensure restored.
            delay(350L)
            if (_uiState.value.phase == CursorFxPhase.ACTIVE && ShizukuAccess.status() == ShizukuStatus.READY) {
                val activeReply = CursorFxClient.readActiveState(app)
                if (activeReply.active) {
                    restoreSamsungCursor(app, reason = "auto_timeout_15s_client", forceRestore = false)
                } else {
                    CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
                    CursorFxStateStore.markRestored(app, "auto_timeout_15s", activeReply.code)
                    _uiState.update { current ->
                        current.copy(
                            busy = false,
                            phase = CursorFxPhase.RESTORED,
                            remainingSeconds = 0,
                            remainingFraction = 0f,
                            binderSummary = formatBinderAndReadback(activeReply),
                            lastCode = "AUTO_RESTORED_15S",
                            lastDetail = "Auto-restored after 15s (${activeReply.readbackAfter})",
                            diagnosticReport = buildString {
                                if (current.diagnosticReport.isNotBlank()) {
                                    appendLine(current.diagnosticReport)
                                    appendLine()
                                }
                                appendLine("--- Auto-Restore (15s) Verification ---")
                                append(activeReply.diagnostics)
                            }.trimEnd(),
                        )
                    }
                }
            }
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
    }

    private fun formatBinderAndReadback(reply: CursorFxPolicy.ServiceReply): String = buildString {
        if (reply.binderStatus.isNotBlank()) append("binder=").append(reply.binderStatus)
        val rb = reply.readbackAfter.ifBlank { reply.readbackBefore }
        if (rb.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(rb)
        }
        if (reply.cursorPos.isNotBlank() && reply.cursorPos != "unavailable") {
            if (isNotEmpty()) append(" · pos=").append(reply.cursorPos)
        }
    }

    private fun readLayerStack(display: Display?): Int = runCatching {
        if (display == null) -1 else display.javaClass.getMethod("getLayerStack").invoke(display) as Int
    }.getOrDefault(-1)

    private fun readDisplayInt(display: Display, method: String, fallback: Int): Int = runCatching {
        display.javaClass.getMethod(method).invoke(display) as Int
    }.getOrDefault(fallback)

    private fun readDisplayString(display: Display, method: String): String = runCatching {
        display.javaClass.getMethod(method).invoke(display) as? String ?: ""
    }.getOrDefault("")
}
