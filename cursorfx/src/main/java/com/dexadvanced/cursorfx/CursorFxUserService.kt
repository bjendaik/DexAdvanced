package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.view.PointerIcon
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UID 2000 UserService for the Cursor Effects POC.
 *
 * Uses runtime reflection against the live firmware's PointerIcon and IInputManager
 * interfaces (no hardcoded Binder transaction IDs), tests Parcelable serialization,
 * verifies readback after applying, and guarantees automatic restore after 15 seconds,
 * on DeX display disconnect, on client/Shizuku death, or on destroy().
 */
class CursorFxUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : ICursorFxService.Stub() {

    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cursorfx_failsafe").apply { isDaemon = true }
    }

    private var activeSessionOwned = false
    private var activeToolType = CursorFxPolicy.TOOL_TYPE_MOUSE
    private var activeDexDisplayId = -1
    private var activeApiUsed = ""
    private var activeExpiresAtElapsedMs = 0L

    private var savedBaselineCaptured = false
    private var savedBaselineIcon: PointerIcon? = null
    private var savedBaselineDefault = CursorFxPolicy.PointerIconSnapshot(present = false)
    private var savedBaselineForced = CursorFxPolicy.PointerIconSnapshot(present = false)

    private var appliedCustomIcon: PointerIcon? = null
    private var autoRestoreTask: ScheduledFuture<*>? = null
    private var dexWatchTask: ScheduledFuture<*>? = null

    private var watchedClientToken: IBinder? = null
    private var watchedClientDeathRecipient: IBinder.DeathRecipient? = null
    private var lastEventNote = "idle"

    override fun probeStatus(dexDisplayId: Int): String = synchronized(lock) {
        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)

        val handles = resolveInputHandles(diag)
        appendDiscoveredSignatures(diag, handles)

        val defaultRes = readPointerIcon(handles, isForced = false, toolType = CursorFxPolicy.TOOL_TYPE_MOUSE, expected = appliedCustomIcon)
        val forcedRes = readPointerIcon(handles, isForced = true, toolType = CursorFxPolicy.TOOL_TYPE_MOUSE, expected = appliedCustomIcon)
        val cursorPos = readCursorPosition(handles, dexDisplayId)

        diag.appendLine("\n--- Current PointerIcon State ---")
        diag.appendLine("getDefaultPointerIcon: ${defaultRes.logLine}")
        diag.appendLine("getForcedDefaultPointerIcon: ${forcedRes.logLine}")
        diag.appendLine("getCursorPositionInLogicalDisplay($dexDisplayId): $cursorPos")
        diag.appendLine("sessionOwned=$activeSessionOwned lastEvent=$lastEventNote remainingMs=${remainingMsLocked()}")

        CursorFxPolicy.ServiceReply(
            ok = handles.inputManager != null,
            code = if (handles.inputManager != null) "PROBE_OK" else "NO_INPUT_MANAGER",
            active = activeSessionOwned,
            apiUsed = activeApiUsed,
            binderStatus = if (handles.inputBinder?.isBinderAlive == true) "alive" else "unavailable",
            readbackBefore = "default=${defaultRes.snapshot.formatShort()} | forced=${forcedRes.snapshot.formatShort()}",
            readbackAfter = "",
            bitmapVerified = activeSessionOwned && (defaultRes.snapshot.equalsExpected == true || defaultRes.snapshot.isCustomBitmap()),
            cursorPos = cursorPos,
            remainingMs = remainingMsLocked(),
            detail = if (handles.inputManager != null) "InputManager ready (uid=${Process.myUid()})" else "Could not resolve IInputManager",
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    override fun applyCustomCursor(
        pngBytes: ByteArray?,
        hotspotX: Float,
        hotspotY: Float,
        toolType: Int,
        dexDisplayId: Int,
        autoRestoreMs: Long,
        clientToken: IBinder?,
    ): String = synchronized(lock) {
        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)
        val effectiveToolType = if (toolType > 0) toolType else CursorFxPolicy.TOOL_TYPE_MOUSE
        val effectiveTimeoutMs = autoRestoreMs.coerceIn(3_000L, 30_000L)

        val handles = resolveInputHandles(diag)
        appendDiscoveredSignatures(diag, handles)
        if (handles.inputManager == null || handles.inputBinder == null) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "NO_INPUT_MANAGER",
                binderStatus = "unavailable",
                detail = "Unable to bind IInputManager from ServiceManager('input')",
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        // 1. Decode or build the 64x64 ARGB_8888 Bitmap and create PointerIcon.
        val bitmap: Bitmap = try {
            val fromBytes = if (pngBytes != null && pngBytes.isNotEmpty()) {
                CursorBitmapFactory.decodeArgb8888(pngBytes)
            } else {
                null
            }
            fromBytes ?: CursorBitmapFactory.createNeonArrowBitmap()
        } catch (t: Throwable) {
            diag.appendLine("\n--- Bitmap Error ---")
            diag.appendLine(formatThrowable(t))
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "BITMAP_ERROR",
                binderStatus = binderAliveText(handles.inputBinder),
                detail = formatThrowable(t),
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        diag.appendLine("\n--- Custom Bitmap & PointerIcon ---")
        diag.appendLine(
            "bitmap=${bitmap.width}x${bitmap.height} config=${bitmap.config} " +
                "byteCount=${bitmap.byteCount} hasAlpha=${bitmap.hasAlpha()} hotspot=($hotspotX,$hotspotY)",
        )

        val customIcon: PointerIcon = try {
            PointerIcon.create(bitmap, hotspotX, hotspotY)
        } catch (t: Throwable) {
            diag.appendLine("PointerIcon.create failed: ${formatThrowable(t)}")
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "POINTER_ICON_CREATE_ERROR",
                binderStatus = binderAliveText(handles.inputBinder),
                detail = formatThrowable(t),
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        val parcelCheck = verifyParcelRoundTrip(customIcon)
        diag.appendLine("parcelRoundTrip=$parcelCheck")
        if (parcelCheck.startsWith("ERROR:")) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "PARCELABLE_ERROR",
                binderStatus = binderAliveText(handles.inputBinder),
                detail = parcelCheck,
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        // 2. Read baseline PointerIcon BEFORE modifying anything.
        val defaultBefore = readPointerIcon(handles, isForced = false, toolType = effectiveToolType, expected = appliedCustomIcon)
        val forcedBefore = readPointerIcon(handles, isForced = true, toolType = effectiveToolType, expected = appliedCustomIcon)
        val beforeSummary = "default=${defaultBefore.snapshot.formatShort()} | forced=${forcedBefore.snapshot.formatShort()}"
        diag.appendLine("\n--- Before Apply ---")
        diag.appendLine("getDefaultPointerIcon: ${defaultBefore.logLine}")
        diag.appendLine("getForcedDefaultPointerIcon: ${forcedBefore.logLine}")

        // 3. Refuse to overwrite an active custom/forced pointer owned by another app.
        when (
            val guard = CursorFxPolicy.evaluateOverwriteGuard(
                defaultBefore = defaultBefore.snapshot,
                forcedBefore = forcedBefore.snapshot,
                alreadyOwnedByUs = activeSessionOwned,
            )
        ) {
            is CursorFxPolicy.GuardDecision.Block -> {
                diag.appendLine("guard=BLOCKED(${guard.reasonCode}): ${guard.detail}")
                return@synchronized CursorFxPolicy.ServiceReply(
                    ok = false,
                    code = guard.reasonCode,
                    active = activeSessionOwned,
                    binderStatus = binderAliveText(handles.inputBinder),
                    readbackBefore = beforeSummary,
                    cursorPos = readCursorPosition(handles, dexDisplayId),
                    detail = guard.detail,
                    diagnostics = diag.toString().trimEnd(),
                ).encode()
            }
            CursorFxPolicy.GuardDecision.Allow -> {
                diag.appendLine("guard=ALLOW (alreadyOwned=$activeSessionOwned)")
            }
        }

        if (!savedBaselineCaptured) {
            savedBaselineIcon = defaultBefore.rawIcon
            savedBaselineDefault = defaultBefore.snapshot
            savedBaselineForced = forcedBefore.snapshot
            savedBaselineCaptured = true
            diag.appendLine("baselineSaved=true (${savedBaselineDefault.formatShort()})")
        } else {
            diag.appendLine("baselineSaved=reused (${savedBaselineDefault.formatShort()})")
        }

        // 4. Invoke via reflection: try PointerIcon.semSetDefaultPointerIcon first, then IInputManager.setDefaultPointerIcon.
        diag.appendLine("\n--- Apply Attempts (toolType=$effectiveToolType, forced=false) ---")
        var appliedOk = false
        var apiUsed = ""
        var applyErrorCode = "APPLY_FAILED"
        var lastErrorDetail = ""
        var afterDefault = defaultBefore
        var afterForced = forcedBefore

        val semAttempt = trySemSetDefaultPointerIcon(effectiveToolType, customIcon)
        diag.appendLine("attempt1[PointerIcon.semSetDefaultPointerIcon]: ${semAttempt.summary}")
        if (semAttempt.invokedOk) {
            afterDefault = readPointerIcon(handles, isForced = false, toolType = effectiveToolType, expected = customIcon)
            afterForced = readPointerIcon(handles, isForced = true, toolType = effectiveToolType, expected = customIcon)
            diag.appendLine("  readbackAfterAttempt1: default=${afterDefault.logLine} | forced=${afterForced.logLine}")
            if (afterDefault.snapshot.equalsExpected == true || afterDefault.snapshot.isCustomBitmap()) {
                appliedOk = true
                apiUsed = semAttempt.signature
            } else {
                diag.appendLine("  note: semSetDefaultPointerIcon returned cleanly but readback did not report TYPE_CUSTOM; trying IInputManager.setDefaultPointerIcon.")
            }
        } else {
            applyErrorCode = semAttempt.errorCode
            lastErrorDetail = semAttempt.summary
        }

        if (!appliedOk) {
            val binderAttempt = tryInputManagerSetDefaultPointerIcon(handles, effectiveToolType, customIcon, forced = false)
            diag.appendLine("attempt2[IInputManager.setDefaultPointerIcon]: ${binderAttempt.summary}")
            if (binderAttempt.invokedOk) {
                afterDefault = readPointerIcon(handles, isForced = false, toolType = effectiveToolType, expected = customIcon)
                afterForced = readPointerIcon(handles, isForced = true, toolType = effectiveToolType, expected = customIcon)
                diag.appendLine("  readbackAfterAttempt2: default=${afterDefault.logLine} | forced=${afterForced.logLine}")
                appliedOk = true
                apiUsed = binderAttempt.signature
            } else if (semAttempt.invokedOk) {
                // Attempt 1 succeeded without throwing even though readback was inconclusive.
                appliedOk = true
                apiUsed = semAttempt.signature
                lastErrorDetail = binderAttempt.summary
            } else {
                applyErrorCode = binderAttempt.errorCode
                lastErrorDetail = "${semAttempt.summary} | ${binderAttempt.summary}"
            }
        }

        val binderStatus = binderAliveText(handles.inputBinder)
        val cursorPos = readCursorPosition(handles, dexDisplayId)
        val afterSummary = "default=${afterDefault.snapshot.formatShort()} | forced=${afterForced.snapshot.formatShort()}"
        val bitmapVerified = afterDefault.snapshot.equalsExpected == true ||
            (afterDefault.snapshot.isCustomBitmap() && afterDefault.snapshot.bitmapWidth == bitmap.width && afterDefault.snapshot.bitmapHeight == bitmap.height) ||
            afterDefault.snapshot.type == CursorFxPolicy.TYPE_CUSTOM

        diag.appendLine("\n--- Post-Apply Verification ---")
        diag.appendLine("appliedOk=$appliedOk apiUsed=$apiUsed binder=$binderStatus bitmapVerified=$bitmapVerified")
        diag.appendLine("readbackAfter: $afterSummary")
        diag.appendLine("getCursorPositionInLogicalDisplay($dexDisplayId): $cursorPos")

        if (!appliedOk) {
            lastEventNote = "apply_failed:$applyErrorCode"
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = applyErrorCode,
                active = false,
                apiUsed = apiUsed,
                binderStatus = binderStatus,
                readbackBefore = beforeSummary,
                readbackAfter = afterSummary,
                bitmapVerified = false,
                cursorPos = cursorPos,
                detail = lastErrorDetail,
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        activeSessionOwned = true
        activeToolType = effectiveToolType
        activeDexDisplayId = dexDisplayId
        activeApiUsed = apiUsed
        appliedCustomIcon = customIcon
        lastEventNote = "applied:$apiUsed"

        attachClientDeathWatcherLocked(clientToken)
        scheduleFailsafesLocked(effectiveTimeoutMs, dexDisplayId)

        val statusCode = if (bitmapVerified) "APPLIED_VERIFIED" else "APPLIED_UNVERIFIED_READBACK"
        val detail = if (bitmapVerified) {
            "Applied via $apiUsed; readback confirmed custom PointerIcon."
        } else {
            "Call to $apiUsed succeeded without exception; inspect DeX pointer and readback ($afterSummary)."
        }

        CursorFxPolicy.ServiceReply(
            ok = true,
            code = statusCode,
            active = true,
            apiUsed = apiUsed,
            binderStatus = binderStatus,
            readbackBefore = beforeSummary,
            readbackAfter = afterSummary,
            bitmapVerified = bitmapVerified,
            cursorPos = cursorPos,
            remainingMs = remainingMsLocked(),
            detail = detail,
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    override fun restoreOriginalCursor(reason: String?, forceRestore: Boolean): String = synchronized(lock) {
        restoreLocked(reason ?: "manual", forceRestore).encode()
    }

    override fun readActiveState(): String = synchronized(lock) {
        val diag = StringBuilder()
        val handles = resolveInputHandles(diag)
        val defaultRes = readPointerIcon(handles, isForced = false, toolType = activeToolType, expected = appliedCustomIcon)
        val forcedRes = readPointerIcon(handles, isForced = true, toolType = activeToolType, expected = appliedCustomIcon)
        CursorFxPolicy.ServiceReply(
            ok = true,
            code = if (activeSessionOwned) "ACTIVE" else "IDLE",
            active = activeSessionOwned,
            apiUsed = activeApiUsed,
            binderStatus = binderAliveText(handles.inputBinder),
            readbackAfter = "default=${defaultRes.snapshot.formatShort()} | forced=${forcedRes.snapshot.formatShort()}",
            bitmapVerified = activeSessionOwned && (defaultRes.snapshot.equalsExpected == true || defaultRes.snapshot.isCustomBitmap()),
            cursorPos = readCursorPosition(handles, activeDexDisplayId),
            remainingMs = remainingMsLocked(),
            detail = lastEventNote,
            diagnostics = "lastEvent=$lastEventNote\ndefault=${defaultRes.logLine}\nforced=${forcedRes.logLine}",
        ).encode()
    }

    override fun destroy() {
        synchronized(lock) {
            if (activeSessionOwned) {
                runCatching { restoreLocked("service_destroy", forceRestore = false) }
            }
            cancelFailsafesLocked()
            detachClientDeathWatcherLocked()
        }
        runCatching { scheduler.shutdownNow() }
        exitProcess(0)
    }

    private fun restoreLocked(reason: String, forceRestore: Boolean): CursorFxPolicy.ServiceReply {
        cancelFailsafesLocked()
        detachClientDeathWatcherLocked()

        val diag = StringBuilder()
        appendEnvHeader(diag, activeDexDisplayId)
        diag.appendLine("\n--- Restore (reason=$reason, force=$forceRestore) ---")

        val handles = resolveInputHandles(diag)
        if (handles.inputManager == null || handles.inputBinder == null) {
            activeSessionOwned = false
            lastEventNote = "restore_no_input_manager:$reason"
            return CursorFxPolicy.ServiceReply(
                ok = false,
                code = "NO_INPUT_MANAGER",
                active = false,
                binderStatus = "unavailable",
                detail = "Could not resolve IInputManager during restore ($reason)",
                diagnostics = diag.toString().trimEnd(),
            )
        }

        val currentDefault = readPointerIcon(handles, isForced = false, toolType = activeToolType, expected = appliedCustomIcon)
        val currentForced = readPointerIcon(handles, isForced = true, toolType = activeToolType, expected = appliedCustomIcon)
        val beforeSummary = "default=${currentDefault.snapshot.formatShort()} | forced=${currentForced.snapshot.formatShort()}"
        diag.appendLine("beforeRestore: $beforeSummary")

        if (!forceRestore && activeSessionOwned) {
            val shouldRun = CursorFxPolicy.shouldAutoRestore(
                currentDefault = currentDefault.snapshot,
                currentForced = currentForced.snapshot,
                sessionOwnedByUs = activeSessionOwned,
                matchesOurCustomIcon = currentDefault.snapshot.equalsExpected,
            )
            if (!shouldRun) {
                activeSessionOwned = false
                appliedCustomIcon = null
                savedBaselineCaptured = false
                savedBaselineIcon = null
                lastEventNote = "auto_restore_skipped_external:$reason"
                diag.appendLine("decision=SKIPPED (pointer appears owned by another app)")
                return CursorFxPolicy.ServiceReply(
                    ok = true,
                    code = "RESTORE_SKIPPED_EXTERNAL",
                    active = false,
                    binderStatus = binderAliveText(handles.inputBinder),
                    readbackBefore = beforeSummary,
                    readbackAfter = beforeSummary,
                    detail = "Skipped auto-restore because another pointer icon is active.",
                    diagnostics = diag.toString().trimEnd(),
                )
            }
        }

        // Build ordered restore candidates: saved original icon (if non-custom), null (clear override), then TYPE_ARROW system icon.
        val restoreCandidates = buildList<Pair<String, PointerIcon?>> {
            val saved = savedBaselineIcon
            if (saved != null && !savedBaselineDefault.isCustomBitmap() && savedBaselineDefault.type != CursorFxPolicy.TYPE_NULL) {
                add("savedBaseline" to saved)
            }
            add("null" to null)
            resolveSystemArrowIcon()?.let { add("TYPE_ARROW(1000)" to it) }
        }

        var restored = false
        var restoreApi = ""
        var lastError = ""
        var afterDefault = currentDefault
        var afterForced = currentForced

        val preferBinderFirst = activeApiUsed.startsWith("IInputManager")
        for ((candidateLabel, candidateIcon) in restoreCandidates) {
            val attempts = if (preferBinderFirst) {
                listOf(
                    "IInputManager" to { tryInputManagerSetDefaultPointerIcon(handles, activeToolType, candidateIcon, forced = false) },
                    "PointerIcon.sem" to { trySemSetDefaultPointerIcon(activeToolType, candidateIcon) },
                )
            } else {
                listOf(
                    "PointerIcon.sem" to { trySemSetDefaultPointerIcon(activeToolType, candidateIcon) },
                    "IInputManager" to { tryInputManagerSetDefaultPointerIcon(handles, activeToolType, candidateIcon, forced = false) },
                )
            }
            for ((label, call) in attempts) {
                val res = call()
                diag.appendLine("restore[$label, icon=$candidateLabel]: ${res.summary}")
                if (res.invokedOk) {
                    afterDefault = readPointerIcon(handles, isForced = false, toolType = activeToolType, expected = appliedCustomIcon)
                    afterForced = readPointerIcon(handles, isForced = true, toolType = activeToolType, expected = appliedCustomIcon)
                    diag.appendLine("  readbackAfterRestore: default=${afterDefault.logLine} | forced=${afterForced.logLine}")
                    val stillCustom = afterDefault.snapshot.isCustomBitmap() || afterDefault.snapshot.equalsExpected == true
                    if (!stillCustom) {
                        restored = true
                        restoreApi = "${res.signature}($candidateLabel)"
                        break
                    }
                    lastError = "Readback still reports custom icon after $label($candidateLabel)"
                } else {
                    lastError = res.summary
                }
            }
            if (restored) break
        }

        activeSessionOwned = false
        appliedCustomIcon = null
        savedBaselineCaptured = false
        savedBaselineIcon = null
        activeExpiresAtElapsedMs = 0L
        lastEventNote = if (restored) "restored:$reason:$restoreApi" else "restore_failed:$reason:$lastError"

        val afterSummary = "default=${afterDefault.snapshot.formatShort()} | forced=${afterForced.snapshot.formatShort()}"
        return CursorFxPolicy.ServiceReply(
            ok = restored,
            code = if (restored) "RESTORED" else "RESTORE_FAILED",
            active = false,
            apiUsed = restoreApi,
            binderStatus = binderAliveText(handles.inputBinder),
            readbackBefore = beforeSummary,
            readbackAfter = afterSummary,
            bitmapVerified = false,
            cursorPos = readCursorPosition(handles, activeDexDisplayId),
            remainingMs = 0L,
            detail = if (restored) "Restored Samsung cursor ($reason) via $restoreApi." else lastError,
            diagnostics = diag.toString().trimEnd(),
        )
    }

    private fun scheduleFailsafesLocked(timeoutMs: Long, dexDisplayId: Int) {
        cancelFailsafesLocked()
        activeExpiresAtElapsedMs = SystemClock.elapsedRealtime() + timeoutMs
        autoRestoreTask = scheduler.schedule(
            {
                synchronized(lock) {
                    if (activeSessionOwned) {
                        runCatching { restoreLocked("auto_timeout_15s", forceRestore = false) }
                    }
                }
            },
            timeoutMs,
            TimeUnit.MILLISECONDS,
        )
        if (dexDisplayId > 0) {
            dexWatchTask = scheduler.scheduleAtFixedRate(
                {
                    synchronized(lock) {
                        if (!activeSessionOwned) {
                            cancelFailsafesLocked()
                            return@synchronized
                        }
                        if (!isDisplayPresent(dexDisplayId)) {
                            runCatching { restoreLocked("dex_disconnected_display_$dexDisplayId", forceRestore = false) }
                        }
                    }
                },
                1_000L,
                1_000L,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun cancelFailsafesLocked() {
        autoRestoreTask?.cancel(false)
        autoRestoreTask = null
        dexWatchTask?.cancel(false)
        dexWatchTask = null
        activeExpiresAtElapsedMs = 0L
    }

    private fun attachClientDeathWatcherLocked(token: IBinder?) {
        detachClientDeathWatcherLocked()
        if (token == null) return
        val recipient = IBinder.DeathRecipient {
            synchronized(lock) {
                if (activeSessionOwned) {
                    runCatching { restoreLocked("client_or_shizuku_lost", forceRestore = false) }
                }
            }
        }
        val linked = runCatching { token.linkToDeath(recipient, 0) }.isSuccess
        if (linked) {
            watchedClientToken = token
            watchedClientDeathRecipient = recipient
        }
    }

    private fun detachClientDeathWatcherLocked() {
        val token = watchedClientToken
        val recipient = watchedClientDeathRecipient
        if (token != null && recipient != null) {
            runCatching { token.unlinkToDeath(recipient, 0) }
        }
        watchedClientToken = null
        watchedClientDeathRecipient = null
    }

    private fun remainingMsLocked(): Long {
        if (!activeSessionOwned || activeExpiresAtElapsedMs <= 0L) return 0L
        return (activeExpiresAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    // ---- Reflection helpers (zero hardcoded transaction IDs) ----

    private data class InputHandles(
        val inputBinder: IBinder?,
        val inputInterface: Class<*>?,
        val inputManager: Any?,
    )

    private data class InvokeOutcome(
        val invokedOk: Boolean,
        val signature: String,
        val errorCode: String,
        val summary: String,
    )

    private data class ReadbackResult(
        val rawIcon: PointerIcon?,
        val snapshot: CursorFxPolicy.PointerIconSnapshot,
        val logLine: String,
    )

    private fun resolveInputHandles(diag: StringBuilder): InputHandles {
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as? IBinder
            if (binder == null) {
                diag.appendLine("ServiceManager.getService('input') returned null")
                return InputHandles(null, null, null)
            }
            val iface = Class.forName("android.hardware.input.IInputManager")
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val manager = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            InputHandles(binder, iface, manager)
        } catch (t: Throwable) {
            diag.appendLine("resolveInputHandles error: ${formatThrowable(t)}")
            InputHandles(null, null, null)
        }
    }

    private fun trySemSetDefaultPointerIcon(toolType: Int, icon: PointerIcon?): InvokeOutcome {
        val methods = PointerIcon::class.java.declaredMethods + PointerIcon::class.java.methods
        val method = CursorFxPolicy.selectMethod(
            methods = methods,
            name = "semSetDefaultPointerIcon",
            preferredParamTypeNames = listOf(
                listOf("int", "android.view.PointerIcon"),
                listOf("int", "android.view.PointerIcon", "boolean"),
            ),
            requireStatic = true,
        ) ?: return InvokeOutcome(
            invokedOk = false,
            signature = "PointerIcon.semSetDefaultPointerIcon",
            errorCode = "REFLECTION_METHOD_NOT_FOUND",
            summary = "not found on android.view.PointerIcon",
        )

        val sig = formatSignature("PointerIcon", method)
        return try {
            method.isAccessible = true
            when (method.parameterCount) {
                2 -> method.invoke(null, toolType, icon)
                3 -> method.invoke(null, toolType, icon, false)
                else -> return InvokeOutcome(false, sig, "REFLECTION_SIGNATURE_MISMATCH", "unexpected arg count ${method.parameterCount}")
            }
            InvokeOutcome(true, sig, "OK", "OK ($sig)")
        } catch (t: Throwable) {
            val cause = unwrapThrowable(t)
            InvokeOutcome(false, sig, classifyErrorCode(cause), "FAILED ($sig): ${formatThrowable(cause)}")
        }
    }

    private fun tryInputManagerSetDefaultPointerIcon(
        handles: InputHandles,
        toolType: Int,
        icon: PointerIcon?,
        forced: Boolean,
    ): InvokeOutcome {
        val manager = handles.inputManager ?: return InvokeOutcome(
            invokedOk = false,
            signature = "IInputManager.setDefaultPointerIcon",
            errorCode = "NO_INPUT_MANAGER",
            summary = "IInputManager unavailable",
        )
        val ifaceMethods = handles.inputInterface?.methods ?: emptyArray()
        val proxyMethods = manager.javaClass.methods
        val method = CursorFxPolicy.selectMethod(
            methods = ifaceMethods + proxyMethods,
            name = "setDefaultPointerIcon",
            preferredParamTypeNames = listOf(
                listOf("int", "android.view.PointerIcon", "boolean"),
                listOf("int", "android.view.PointerIcon"),
            ),
            requireStatic = false,
        ) ?: return InvokeOutcome(
            invokedOk = false,
            signature = "IInputManager.setDefaultPointerIcon",
            errorCode = "REFLECTION_METHOD_NOT_FOUND",
            summary = "setDefaultPointerIcon not found on IInputManager",
        )

        val sig = formatSignature("IInputManager", method)
        return try {
            method.isAccessible = true
            when (method.parameterCount) {
                3 -> method.invoke(manager, toolType, icon, forced)
                2 -> method.invoke(manager, toolType, icon)
                else -> return InvokeOutcome(false, sig, "REFLECTION_SIGNATURE_MISMATCH", "unexpected arg count ${method.parameterCount}")
            }
            InvokeOutcome(true, sig, "OK", "OK ($sig, binder=${binderAliveText(handles.inputBinder)})")
        } catch (t: Throwable) {
            val cause = unwrapThrowable(t)
            InvokeOutcome(false, sig, classifyErrorCode(cause), "FAILED ($sig): ${formatThrowable(cause)}")
        }
    }

    private fun readPointerIcon(
        handles: InputHandles,
        isForced: Boolean,
        toolType: Int,
        expected: PointerIcon?,
    ): ReadbackResult {
        val manager = handles.inputManager
            ?: return ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false), "unavailable(no IInputManager)")
        val methodName = if (isForced) "getForcedDefaultPointerIcon" else "getDefaultPointerIcon"
        val allMethods = (handles.inputInterface?.methods ?: emptyArray()) + manager.javaClass.methods
        val method = CursorFxPolicy.selectMethod(
            methods = allMethods,
            name = methodName,
            preferredParamTypeNames = listOf(
                listOf("int"),
                emptyList(),
            ),
            requireStatic = false,
        ) ?: return ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false), "method_not_found($methodName)")

        val sig = formatSignature("IInputManager", method)
        return try {
            method.isAccessible = true
            val raw = if (method.parameterCount == 1) method.invoke(manager, toolType) else method.invoke(manager)
            when (raw) {
                null -> ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false, rawSummary = "null"), "$sig -> null")
                is PointerIcon -> {
                    val snap = inspectPointerIcon(raw, expected)
                    ReadbackResult(raw, snap, "$sig -> ${snap.formatShort()} [${snap.rawSummary}]")
                }
                is Int -> {
                    val snap = CursorFxPolicy.PointerIconSnapshot(
                        present = raw != 0,
                        type = raw,
                        rawSummary = "int($raw)",
                    )
                    ReadbackResult(null, snap, "$sig -> int($raw)")
                }
                else -> {
                    val snap = CursorFxPolicy.PointerIconSnapshot(present = true, rawSummary = "${raw.javaClass.simpleName}:$raw")
                    ReadbackResult(null, snap, "$sig -> ${raw.javaClass.simpleName}:$raw")
                }
            }
        } catch (t: Throwable) {
            val cause = unwrapThrowable(t)
            val err = formatThrowable(cause)
            ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false, rawSummary = "err:$err"), "$sig -> ERROR($err)")
        }
    }

    private fun inspectPointerIcon(icon: PointerIcon, expected: PointerIcon?): CursorFxPolicy.PointerIconSnapshot {
        var type: Int? = readIntMember(icon, "getType", "mType")
        val bitmap: Bitmap? = readBitmapMember(icon)
        val hotspotX: Float? = readFloatMember(icon, "getHotSpotX", "mHotSpotX")
        val hotspotY: Float? = readFloatMember(icon, "getHotSpotY", "mHotSpotY")

        // 100% public SDK fallback: PointerIcon.writeToParcel always writes mType first.
        if (type == null) {
            type = runCatching {
                val p = Parcel.obtain()
                try {
                    icon.writeToParcel(p, 0)
                    p.setDataPosition(0)
                    p.readInt()
                } finally {
                    p.recycle()
                }
            }.getOrNull()
        }

        val matches = expected?.let { runCatching { icon == it }.getOrNull() }
        val bmpDesc = bitmap?.let { "${it.width}x${it.height}/${it.config}" } ?: "none"
        return CursorFxPolicy.PointerIconSnapshot(
            present = true,
            type = type,
            hasBitmap = bitmap != null,
            bitmapWidth = bitmap?.width ?: 0,
            bitmapHeight = bitmap?.height ?: 0,
            hotspotX = hotspotX,
            hotspotY = hotspotY,
            equalsExpected = matches,
            rawSummary = "bmp=$bmpDesc str=${icon.toString().take(80)}",
        )
    }

    private fun verifyParcelRoundTrip(icon: PointerIcon): String {
        val parcel = Parcel.obtain()
        return try {
            icon.writeToParcel(parcel, 0)
            val bytes = parcel.dataSize()
            parcel.setDataPosition(0)
            val restored = PointerIcon.CREATOR.createFromParcel(parcel)
            val eq = restored == icon
            val snap = inspectPointerIcon(restored, icon)
            "OK(bytes=$bytes,equals=$eq,${snap.formatShort()})"
        } catch (t: Throwable) {
            "ERROR:${formatThrowable(unwrapThrowable(t))}"
        } finally {
            parcel.recycle()
        }
    }

    private fun readCursorPosition(handles: InputHandles, dexDisplayId: Int): String {
        val manager = handles.inputManager ?: return "unavailable"
        val displayArg = if (dexDisplayId >= 0) dexDisplayId else 0
        val allMethods = (handles.inputInterface?.methods ?: emptyArray()) + manager.javaClass.methods
        val method = CursorFxPolicy.selectMethod(
            methods = allMethods,
            name = "getCursorPositionInLogicalDisplay",
            preferredParamTypeNames = listOf(listOf("int"), emptyList()),
            requireStatic = false,
        ) ?: return "method_not_found"
        return try {
            val raw = if (method.parameterCount == 1) method.invoke(manager, displayArg) else method.invoke(manager)
            when (raw) {
                is PointF -> String.format(Locale.US, "(%.1f, %.1f)@display#%d", raw.x, raw.y, displayArg)
                is FloatArray -> if (raw.size >= 2) {
                    String.format(Locale.US, "(%.1f, %.1f)@display#%d", raw[0], raw[1], displayArg)
                } else {
                    "empty_array"
                }
                else -> raw?.toString() ?: "null"
            }
        } catch (t: Throwable) {
            "ERROR:${formatThrowable(unwrapThrowable(t))}"
        }
    }

    private fun isDisplayPresent(displayId: Int): Boolean {
        if (displayId <= 0) return true
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "display") as? IBinder
                ?: return true
            val dm = Class.forName("android.hardware.display.IDisplayManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder) ?: return true
            val info = dm.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(dm, displayId)
            info != null
        }.getOrDefault(true)
    }

    private fun resolveSystemArrowIcon(): PointerIcon? = runCatching {
        val ctx = context ?: runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val current = at.getMethod("currentActivityThread").invoke(null)
                ?: at.getMethod("systemMain").invoke(null)
            at.getMethod("getSystemContext").invoke(current) as? Context
        }.getOrNull()
        ctx?.let { PointerIcon.getSystemIcon(it, PointerIcon.TYPE_ARROW) }
    }.getOrNull()

    private fun appendEnvHeader(diag: StringBuilder, dexDisplayId: Int) {
        diag.appendLine("=== Cursor Effects POC Diagnostics ===")
        diag.appendLine("module=cursorfx version=0.1.0-dev.1 uid=${Process.myUid()} pid=${Process.myPid()}")
        diag.appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        diag.appendLine("android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} oneui=${readProp("ro.build.version.oneui")}")
        diag.appendLine("dexDisplayId=$dexDisplayId")
    }

    private fun appendDiscoveredSignatures(diag: StringBuilder, handles: InputHandles) {
        diag.appendLine("\n--- Firmware Reflection Signatures ---")
        val piMethods = (PointerIcon::class.java.declaredMethods + PointerIcon::class.java.methods)
            .filter { m ->
                val n = m.name.lowercase(Locale.US)
                n.contains("default") || n.contains("sem") || n.contains("pointer")
            }
            .distinctBy { formatSignature("PointerIcon", it) }
            .sortedBy { it.name }
            .take(16)
        diag.appendLine(
            "PointerIcon: " + if (piMethods.isEmpty()) "(none)" else piMethods.joinToString("; ") { m ->
                val mod = if (Modifier.isStatic(m.modifiers)) "static " else ""
                "$mod${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}"
            },
        )

        val imClass = handles.inputInterface ?: handles.inputManager?.javaClass
        val imMethods = imClass?.methods
            ?.filter { m ->
                val n = m.name.lowercase(Locale.US)
                n.contains("pointericon") || n.contains("cursorposition")
            }
            ?.distinctBy { formatSignature("IInputManager", it) }
            ?.sortedBy { it.name }
            ?.take(20)
            .orEmpty()
        diag.appendLine(
            "IInputManager: " + if (imMethods.isEmpty()) "(none)" else imMethods.joinToString("; ") { m ->
                "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}"
            },
        )
    }

    private fun readIntMember(target: Any, getter: String, field: String): Int? {
        runCatching {
            val m = target.javaClass.getMethod(getter)
            (m.invoke(target) as? Int)?.let { return it }
        }
        return runCatching {
            val f = target.javaClass.getDeclaredField(field)
            f.isAccessible = true
            f.get(target) as? Int
        }.getOrNull()
    }

    private fun readFloatMember(target: Any, getter: String, field: String): Float? {
        runCatching {
            val m = target.javaClass.getMethod(getter)
            (m.invoke(target) as? Float)?.let { return it }
        }
        return runCatching {
            val f = target.javaClass.getDeclaredField(field)
            f.isAccessible = true
            f.get(target) as? Float
        }.getOrNull()
    }

    private fun readBitmapMember(target: Any): Bitmap? {
        runCatching {
            val m = target.javaClass.getMethod("getBitmap")
            (m.invoke(target) as? Bitmap)?.let { return it }
        }
        return runCatching {
            val f = target.javaClass.getDeclaredField("mBitmap")
            f.isAccessible = true
            f.get(target) as? Bitmap
        }.getOrNull()
    }

    private fun readProp(key: String): String = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
            .invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")

    private fun formatSignature(owner: String, method: Method): String =
        "$owner.${method.name}(${method.parameterTypes.joinToString(",") { it.simpleName }})"

    private fun unwrapThrowable(t: Throwable): Throwable =
        if (t is InvocationTargetException && t.targetException != null) t.targetException else t

    private fun classifyErrorCode(t: Throwable): String = when {
        t is SecurityException -> "SECURITY_EXCEPTION"
        t is NoSuchMethodException || t is ClassNotFoundException || t is IllegalAccessException -> "REFLECTION_ERROR"
        t.javaClass.simpleName.contains("Parcel", ignoreCase = true) -> "PARCELABLE_ERROR"
        t is IllegalArgumentException -> "INVALID_ARGUMENT"
        else -> "BINDER_OR_FRAMEWORK_ERROR"
    }

    private fun formatThrowable(t: Throwable): String {
        val msg = t.message?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        return if (msg.isNotEmpty()) "${t.javaClass.simpleName}: $msg" else t.javaClass.simpleName
    }

    private fun binderAliveText(binder: IBinder?): String = when {
        binder == null -> "null"
        binder.isBinderAlive -> "alive"
        else -> "dead"
    }
}
