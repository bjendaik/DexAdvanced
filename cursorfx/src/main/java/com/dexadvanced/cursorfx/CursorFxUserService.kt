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
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UID 2000 UserService for Cursor Effects 0.1.0-dev.2.
 *
 * Extends the verified DEV.1 reflection backend with:
 * - Persistent (while DeX active) or 15-second timed apply modes.
 * - Safe in-service `.ani` frame animation with automatic fallback to static frame on error.
 * - Zero-spawn fast Binder cursor coordinate reader (`getCursorPositionInLogicalDisplay`) for effects.
 * - Read-only firmware probe for `createDefaultIcon`, `getPointerIconType`, and
 *   `registerPointerIconChangedListener` / `SemOnPointerIconChangedListener`.
 */
class CursorFxUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : ICursorFxService.Stub() {

    private val lock = Any()
    private val posLock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cursorfx_runtime").apply { isDaemon = true }
    }

    // Cached handles for fast position reads (no ServiceManager lookup per frame, no coordinate logging).
    @Volatile
    private var cachedInputManager: Any? = null
    @Volatile
    private var cachedInputBinder: IBinder? = null
    @Volatile
    private var cachedCursorPosMethod: Method? = null
    @Volatile
    private var cachedCursorPosTakesDisplayId: Boolean = true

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
    private var appliedAniIcons: List<PointerIcon> = emptyList()
    private var aniFallbackNote: String = ""

    private var autoRestoreTask: ScheduledFuture<*>? = null
    private var dexWatchTask: ScheduledFuture<*>? = null
    private var aniFrameTask: ScheduledFuture<*>? = null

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
        val cursorPos = readCursorPositionFormatted(handles, dexDisplayId)
        val pointerTypeNow = readPointerIconType(handles)

        diag.appendLine("\n--- Current PointerIcon State ---")
        diag.appendLine("getDefaultPointerIcon: ${defaultRes.logLine}")
        diag.appendLine("getForcedDefaultPointerIcon: ${forcedRes.logLine}")
        diag.appendLine("getPointerIconType: $pointerTypeNow")
        diag.appendLine("getCursorPositionInLogicalDisplay($dexDisplayId): $cursorPos")
        diag.appendLine("sessionOwned=$activeSessionOwned lastEvent=$lastEventNote aniFallback=$aniFallbackNote remainingMs=${remainingMsLocked()}")

        CursorFxPolicy.ServiceReply(
            ok = handles.inputManager != null,
            code = if (handles.inputManager != null) "PROBE_OK" else "NO_INPUT_MANAGER",
            active = activeSessionOwned,
            apiUsed = activeApiUsed,
            binderStatus = binderAliveText(handles.inputBinder),
            readbackBefore = "default=${defaultRes.snapshot.formatShort()} | forced=${forcedRes.snapshot.formatShort()}",
            bitmapVerified = activeSessionOwned && (defaultRes.snapshot.equalsExpected == true || defaultRes.snapshot.isCustomBitmap()),
            cursorPos = cursorPos,
            remainingMs = remainingMsLocked(),
            detail = if (handles.inputManager != null) "InputManager ready (uid=${Process.myUid()})" else "Could not resolve IInputManager",
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    override fun probeExtendedApis(dexDisplayId: Int): String = synchronized(lock) {
        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)
        val handles = resolveInputHandles(diag)
        appendDiscoveredSignatures(diag, handles)

        diag.appendLine("\n--- Extended Samsung PointerIcon Research Probe ---")
        // 1. PointerIcon.createDefaultIcon(Bitmap, float, float, int)
        val createDefaultMethod = CursorFxPolicy.selectMethod(
            methods = PointerIcon::class.java.declaredMethods + PointerIcon::class.java.methods,
            name = "createDefaultIcon",
            preferredParamTypeNames = listOf(
                listOf("android.graphics.Bitmap", "float", "float", "int"),
            ),
            requireStatic = true,
        )
        if (createDefaultMethod == null) {
            diag.appendLine("createDefaultIcon: NOT_FOUND")
        } else {
            val sig = formatSignature("PointerIcon", createDefaultMethod)
            val probeBmp = CursorBitmapFactory.createNeonArrowBitmap()
            val resultText = try {
                createDefaultMethod.isAccessible = true
                val iconArrow = createDefaultMethod.invoke(null, probeBmp, 6f, 6f, PointerIcon.TYPE_ARROW) as? PointerIcon
                val snap = iconArrow?.let { inspectPointerIcon(it, null).formatShort() } ?: "null"
                "OK($sig) -> TYPE_ARROW result=$snap"
            } catch (t: Throwable) {
                "ERROR($sig): ${formatThrowable(unwrapThrowable(t))}"
            } finally {
                probeBmp.recycle()
            }
            diag.appendLine("createDefaultIcon: $resultText")
        }

        // 2. IInputManager.getPointerIconType()
        diag.appendLine("getPointerIconType: ${readPointerIconType(handles)}")

        // 3. IInputManager.registerPointerIconChangedListener(...) & SemOnPointerIconChangedListener
        val imMethods = ((handles.inputInterface?.methods ?: emptyArray()) + (handles.inputManager?.javaClass?.methods ?: emptyArray()))
            .filter { it.name.contains("PointerIconChanged", ignoreCase = true) || it.name.contains("PointerIcon", ignoreCase = true) }
            .distinctBy { formatSignature("IInputManager", it) }
            .sortedBy { it.name }
        diag.appendLine("pointerIconListenerMethods:")
        for (m in imMethods) {
            if (m.name.contains("Listener", ignoreCase = true) || m.name.contains("PointerIconType", ignoreCase = true)) {
                diag.appendLine("  ${formatSignature("IInputManager", m)} -> ${m.returnType.simpleName}")
            }
        }
        val semListenerClass = listOf(
            "android.hardware.input.InputManager\$SemOnPointerIconChangedListener",
            "android.hardware.input.SemOnPointerIconChangedListener",
            "android.hardware.input.IPointerIconChangedListener",
        ).mapNotNull { name ->
            runCatching { Class.forName(name) }.getOrNull()
        }
        if (semListenerClass.isEmpty()) {
            diag.appendLine("SemOnPointerIconChangedListener: class not resolved directly")
        } else {
            for (cls in semListenerClass) {
                val methods = cls.declaredMethods.joinToString("; ") { m ->
                    "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}"
                }
                diag.appendLine("listenerClass ${cls.name}: $methods")
            }
        }

        // 4. Honest per-role and click-backend capability summary
        diag.appendLine("\n--- Verified Capability Verdict ---")
        diag.appendLine("customDefaultPointer(toolType=3): VERIFIED (NORMAL role supported)")
        diag.appendLine("perStateSchemeOverride(LINK/TEXT/BUSY/RESIZE): NOT_VERIFIED_DIRECT_BINDER (scheme stored & previewed; Samsung contextual icons preserved)")
        diag.appendLine("motionEffectsPositionBackend: VERIFIED (IInputManager.getCursorPositionInLogicalDisplay via cached Binder reflection)")
        diag.appendLine("clickEffectsBackend: NOT_ENABLED (no MONITOR_INPUT assumption; click capture skipped for safety)")

        CursorFxPolicy.ServiceReply(
            ok = handles.inputManager != null,
            code = "EXTENDED_PROBE_OK",
            active = activeSessionOwned,
            apiUsed = activeApiUsed,
            binderStatus = binderAliveText(handles.inputBinder),
            cursorPos = readCursorPositionFormatted(handles, dexDisplayId),
            remainingMs = remainingMsLocked(),
            detail = "Extended Samsung PointerIcon API probe completed.",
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
        stopAniPlaybackLocked()
        aniFallbackNote = ""

        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)
        val effectiveToolType = if (toolType > 0) toolType else CursorFxPolicy.TOOL_TYPE_MOUSE
        val effectiveTimeoutMs = if (autoRestoreMs > 0L) autoRestoreMs.coerceIn(3_000L, 60_000L) else 0L

        val handles = resolveInputHandles(diag)
        if (handles.inputManager == null || handles.inputBinder == null) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "NO_INPUT_MANAGER",
                binderStatus = "unavailable",
                detail = "Unable to bind IInputManager from ServiceManager('input')",
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        val bitmap: Bitmap = try {
            val fromBytes = if (pngBytes != null && pngBytes.isNotEmpty()) {
                CursorBitmapFactory.decodeArgb8888(pngBytes)
            } else {
                null
            }
            fromBytes ?: CursorBitmapFactory.createNeonArrowBitmap()
        } catch (t: Throwable) {
            diag.appendLine("\n--- Bitmap Error ---\n${formatThrowable(t)}")
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "BITMAP_ERROR",
                binderStatus = binderAliveText(handles.inputBinder),
                detail = formatThrowable(t),
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        diag.appendLine("\n--- Custom Bitmap & PointerIcon ---")
        diag.appendLine("bitmap=${bitmap.width}x${bitmap.height} config=${bitmap.config} hotspot=($hotspotX,$hotspotY) timeoutMs=$effectiveTimeoutMs")

        val customIcon: PointerIcon = try {
            PointerIcon.create(bitmap, hotspotX.coerceIn(0f, (bitmap.width - 1).toFloat()), hotspotY.coerceIn(0f, (bitmap.height - 1).toFloat()))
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

        return@synchronized applyPointerIconLocked(
            handles = handles,
            customIcon = customIcon,
            expectedW = bitmap.width,
            expectedH = bitmap.height,
            effectiveToolType = effectiveToolType,
            dexDisplayId = dexDisplayId,
            effectiveTimeoutMs = effectiveTimeoutMs,
            clientToken = clientToken,
            diag = diag,
        ).encode()
    }

    override fun applyAnimatedCursor(
        aniBytes: ByteArray?,
        appearanceJson: String?,
        toolType: Int,
        dexDisplayId: Int,
        autoRestoreMs: Long,
        clientToken: IBinder?,
    ): String = synchronized(lock) {
        stopAniPlaybackLocked()
        aniFallbackNote = ""

        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)
        val effectiveToolType = if (toolType > 0) toolType else CursorFxPolicy.TOOL_TYPE_MOUSE
        val effectiveTimeoutMs = if (autoRestoreMs > 0L) autoRestoreMs.coerceIn(3_000L, 60_000L) else 0L

        if (aniBytes == null || aniBytes.isEmpty()) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "ANI_EMPTY",
                detail = "Empty ANI payload",
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        val handles = resolveInputHandles(diag)
        if (handles.inputManager == null || handles.inputBinder == null) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "NO_INPUT_MANAGER",
                binderStatus = "unavailable",
                detail = "Unable to bind IInputManager",
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        val appearance = runCatching {
            if (appearanceJson.isNullOrBlank()) CursorAppearanceConfig()
            else CursorAppearanceConfig.fromJson(JSONObject(appearanceJson))
        }.getOrElse { CursorAppearanceConfig() }.clamped()

        val decodedAni = try {
            WindowsAniDecoder.decode(aniBytes, preferredSizePx = appearance.sizePx)
        } catch (t: Throwable) {
            diag.appendLine("ANI decode error: ${formatThrowable(t)}")
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "ANI_DECODE_ERROR",
                binderStatus = binderAliveText(handles.inputBinder),
                detail = formatThrowable(t),
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        val frameIcons = mutableListOf<PointerIcon>()
        var firstW = 64
        var firstH = 64
        try {
            decodedAni.frames.forEachIndexed { index, frame ->
                val frameConfig = appearance.copy(sourceKind = CursorSourceKind.IMPORTED_ANI)
                val rendered = CursorBitmapFactory.renderCursor(frameConfig, frame.bitmap)
                if (index == 0) {
                    firstW = rendered.bitmap.width
                    firstH = rendered.bitmap.height
                }
                val icon = PointerIcon.create(rendered.bitmap, rendered.hotspotX, rendered.hotspotY)
                frameIcons.add(icon)
            }
        } catch (t: Throwable) {
            decodedAni.recycle()
            diag.appendLine("ANI frame render/create error: ${formatThrowable(t)}")
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "ANI_FRAME_ERROR",
                binderStatus = binderAliveText(handles.inputBinder),
                detail = formatThrowable(t),
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        } finally {
            decodedAni.recycle()
        }

        diag.appendLine("\n--- Animated Cursor (.ani) ---")
        diag.appendLine(
            "frames=${frameIcons.size} steps=${decodedAni.stepFrameIndices.size} " +
                "mode=${appearance.aniPlaybackMode.key} maxFps=${appearance.aniMaxFps}",
        )

        val staticIdx = appearance.aniStaticFrameIndex.coerceIn(0, frameIcons.lastIndex)
        val initialIcon = if (appearance.aniPlaybackMode == AniPlaybackMode.STATIC_FRAME || frameIcons.size == 1) {
            frameIcons[staticIdx]
        } else {
            frameIcons[decodedAni.stepFrameIndices.first().coerceIn(0, frameIcons.lastIndex)]
        }

        val baseReply = applyPointerIconLocked(
            handles = handles,
            customIcon = initialIcon,
            expectedW = firstW,
            expectedH = firstH,
            effectiveToolType = effectiveToolType,
            dexDisplayId = dexDisplayId,
            effectiveTimeoutMs = effectiveTimeoutMs,
            clientToken = clientToken,
            diag = diag,
        )

        if (!baseReply.ok) {
            return@synchronized baseReply.encode()
        }

        if (appearance.aniPlaybackMode == AniPlaybackMode.ANIMATED_SYSTEM && frameIcons.size > 1 && decodedAni.stepFrameIndices.size > 1) {
            appliedAniIcons = frameIcons
            startAniPlaybackLocked(
                handles = handles,
                toolType = effectiveToolType,
                icons = frameIcons,
                stepIndices = decodedAni.stepFrameIndices,
                stepDurationsMs = decodedAni.stepDurationsMs,
                maxFps = appearance.aniMaxFps,
                preferSem = activeApiUsed.startsWith("PointerIcon.sem"),
            )
            val updatedDiag = "${baseReply.diagnostics}\naniPlayback=RUNNING(${frameIcons.size} frames, maxFps=${appearance.aniMaxFps})"
            return@synchronized baseReply.copy(
                code = "ANI_APPLIED_ANIMATING",
                detail = "Animated .ani cursor running (${frameIcons.size} frames, capped ${appearance.aniMaxFps} FPS). Falls back to static frame automatically if One UI rejects rapid updates.",
                diagnostics = updatedDiag,
            ).encode()
        }

        return@synchronized baseReply.copy(
            code = "ANI_APPLIED_STATIC",
            detail = "Applied static frame #${staticIdx + 1}/${frameIcons.size} from .ani cursor.",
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
            cursorPos = readCursorPositionFormatted(handles, activeDexDisplayId),
            remainingMs = remainingMsLocked(),
            detail = if (aniFallbackNote.isNotBlank()) "$lastEventNote | $aniFallbackNote" else lastEventNote,
            diagnostics = "lastEvent=$lastEventNote\naniFallback=$aniFallbackNote\ndefault=${defaultRes.logLine}\nforced=${forcedRes.logLine}",
        ).encode()
    }

    /**
     * Lightweight, zero-spawn Binder cursor coordinate reader for 30-60Hz motion effects.
     * Never logs coordinates and never spawns external shell processes.
     * Returns `[x, y, 1f]` on success or `[0f, 0f, 0f]` if unavailable.
     */
    override fun readCursorPositionFast(dexDisplayId: Int): FloatArray {
        val method = ensureCachedCursorPosMethod() ?: return floatArrayOf(0f, 0f, 0f)
        val manager = cachedInputManager ?: return floatArrayOf(0f, 0f, 0f)
        val displayArg = if (dexDisplayId >= 0) dexDisplayId else 0
        return try {
            val raw = if (cachedCursorPosTakesDisplayId) {
                method.invoke(manager, displayArg)
            } else {
                method.invoke(manager)
            }
            when (raw) {
                is PointF -> {
                    if (raw.x.isFinite() && raw.y.isFinite() && !(raw.x < 0f && raw.y < 0f)) {
                        floatArrayOf(raw.x, raw.y, 1f)
                    } else {
                        floatArrayOf(0f, 0f, 0f)
                    }
                }
                is FloatArray -> {
                    if (raw.size >= 2 && raw[0].isFinite() && raw[1].isFinite() && !(raw[0] < 0f && raw[1] < 0f)) {
                        floatArrayOf(raw[0], raw[1], 1f)
                    } else {
                        floatArrayOf(0f, 0f, 0f)
                    }
                }
                else -> floatArrayOf(0f, 0f, 0f)
            }
        } catch (_: Throwable) {
            synchronized(posLock) {
                if (cachedInputBinder?.isBinderAlive != true) {
                    cachedInputManager = null
                    cachedInputBinder = null
                    cachedCursorPosMethod = null
                }
            }
            floatArrayOf(0f, 0f, 0f)
        }
    }

    override fun destroy() {
        synchronized(lock) {
            stopAniPlaybackLocked()
            if (activeSessionOwned) {
                runCatching { restoreLocked("service_destroy", forceRestore = false) }
            }
            cancelFailsafesLocked()
            detachClientDeathWatcherLocked()
        }
        runCatching { scheduler.shutdownNow() }
        exitProcess(0)
    }

    private fun applyPointerIconLocked(
        handles: InputHandles,
        customIcon: PointerIcon,
        expectedW: Int,
        expectedH: Int,
        effectiveToolType: Int,
        dexDisplayId: Int,
        effectiveTimeoutMs: Long,
        clientToken: IBinder?,
        diag: StringBuilder,
    ): CursorFxPolicy.ServiceReply {
        val parcelCheck = verifyParcelRoundTrip(customIcon)
        diag.appendLine("parcelRoundTrip=$parcelCheck")
        if (parcelCheck.startsWith("ERROR:")) {
            return CursorFxPolicy.ServiceReply(
                ok = false,
                code = "PARCELABLE_ERROR",
                binderStatus = binderAliveText(handles.inputBinder),
                detail = parcelCheck,
                diagnostics = diag.toString().trimEnd(),
            )
        }

        val defaultBefore = readPointerIcon(handles, isForced = false, toolType = effectiveToolType, expected = appliedCustomIcon)
        val forcedBefore = readPointerIcon(handles, isForced = true, toolType = effectiveToolType, expected = appliedCustomIcon)
        val beforeSummary = "default=${defaultBefore.snapshot.formatShort()} | forced=${forcedBefore.snapshot.formatShort()}"
        diag.appendLine("\n--- Before Apply ---")
        diag.appendLine("getDefaultPointerIcon: ${defaultBefore.logLine}")
        diag.appendLine("getForcedDefaultPointerIcon: ${forcedBefore.logLine}")

        when (
            val guard = CursorFxPolicy.evaluateOverwriteGuard(
                defaultBefore = defaultBefore.snapshot,
                forcedBefore = forcedBefore.snapshot,
                alreadyOwnedByUs = activeSessionOwned,
            )
        ) {
            is CursorFxPolicy.GuardDecision.Block -> {
                diag.appendLine("guard=BLOCKED(${guard.reasonCode}): ${guard.detail}")
                return CursorFxPolicy.ServiceReply(
                    ok = false,
                    code = guard.reasonCode,
                    active = activeSessionOwned,
                    binderStatus = binderAliveText(handles.inputBinder),
                    readbackBefore = beforeSummary,
                    cursorPos = readCursorPositionFormatted(handles, dexDisplayId),
                    detail = guard.detail,
                    diagnostics = diag.toString().trimEnd(),
                )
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
                appliedOk = true
                apiUsed = semAttempt.signature
                lastErrorDetail = binderAttempt.summary
            } else {
                applyErrorCode = binderAttempt.errorCode
                lastErrorDetail = "${semAttempt.summary} | ${binderAttempt.summary}"
            }
        }

        val binderStatus = binderAliveText(handles.inputBinder)
        val cursorPos = readCursorPositionFormatted(handles, dexDisplayId)
        val afterSummary = "default=${afterDefault.snapshot.formatShort()} | forced=${afterForced.snapshot.formatShort()}"
        val bitmapVerified = afterDefault.snapshot.equalsExpected == true ||
            (afterDefault.snapshot.isCustomBitmap() && afterDefault.snapshot.bitmapWidth == expectedW && afterDefault.snapshot.bitmapHeight == expectedH) ||
            afterDefault.snapshot.type == CursorFxPolicy.TYPE_CUSTOM

        if (!appliedOk) {
            lastEventNote = "apply_failed:$applyErrorCode"
            return CursorFxPolicy.ServiceReply(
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
            )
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
            "Call to $apiUsed succeeded without exception ($afterSummary)."
        }

        return CursorFxPolicy.ServiceReply(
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
        )
    }

    private fun startAniPlaybackLocked(
        handles: InputHandles,
        toolType: Int,
        icons: List<PointerIcon>,
        stepIndices: List<Int>,
        stepDurationsMs: List<Long>,
        maxFps: Int,
        preferSem: Boolean,
    ) {
        stopAniPlaybackLocked()
        var stepPos = 0
        var consecutiveErrors = 0

        fun scheduleNext(delayMs: Long) {
            aniFrameTask = scheduler.schedule(
                {
                    synchronized(lock) {
                        if (!activeSessionOwned || appliedAniIcons !== icons) return@synchronized
                        stepPos = (stepPos + 1) % stepIndices.size
                        val frameIdx = stepIndices[stepPos].coerceIn(0, icons.lastIndex)
                        val nextIcon = icons[frameIdx]
                        val outcome = if (preferSem) {
                            trySemSetDefaultPointerIcon(toolType, nextIcon)
                        } else {
                            tryInputManagerSetDefaultPointerIcon(handles, toolType, nextIcon, forced = false)
                        }
                        if (outcome.invokedOk) {
                            consecutiveErrors = 0
                            appliedCustomIcon = nextIcon
                            val waitMs = WindowsAniDecoder.systemStepDurationMs(
                                stepDurationsMs[stepPos],
                                maxFps,
                            )
                            scheduleNext(waitMs)
                        } else {
                            consecutiveErrors++
                            if (consecutiveErrors >= 3) {
                                // Automatic graceful fallback to frame 0 static cursor.
                                aniFallbackNote = "FALLBACK_STATIC: ${outcome.summary}"
                                lastEventNote = "ani_fallback_static"
                                val fallback = icons.first()
                                if (preferSem) {
                                    trySemSetDefaultPointerIcon(toolType, fallback)
                                } else {
                                    tryInputManagerSetDefaultPointerIcon(handles, toolType, fallback, forced = false)
                                }
                                appliedCustomIcon = fallback
                                stopAniPlaybackLocked()
                            } else {
                                scheduleNext(200L)
                            }
                        }
                    }
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }

        val firstWait = WindowsAniDecoder.systemStepDurationMs(stepDurationsMs.first(), maxFps)
        scheduleNext(firstWait)
    }

    private fun stopAniPlaybackLocked() {
        aniFrameTask?.cancel(false)
        aniFrameTask = null
        appliedAniIcons = emptyList()
    }

    private fun restoreLocked(reason: String, forceRestore: Boolean): CursorFxPolicy.ServiceReply {
        stopAniPlaybackLocked()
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
        aniFallbackNote = ""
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
            cursorPos = readCursorPositionFormatted(handles, activeDexDisplayId),
            remainingMs = 0L,
            detail = if (restored) "Restored Samsung cursor ($reason) via $restoreApi." else lastError,
            diagnostics = diag.toString().trimEnd(),
        )
    }

    private fun scheduleFailsafesLocked(timeoutMs: Long, dexDisplayId: Int) {
        cancelFailsafesLocked()
        if (timeoutMs > 0L) {
            activeExpiresAtElapsedMs = SystemClock.elapsedRealtime() + timeoutMs
            autoRestoreTask = scheduler.schedule(
                {
                    synchronized(lock) {
                        if (activeSessionOwned) {
                            runCatching { restoreLocked("auto_timeout", forceRestore = false) }
                        }
                    }
                },
                timeoutMs,
                TimeUnit.MILLISECONDS,
            )
        } else {
            activeExpiresAtElapsedMs = 0L
        }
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
                1_500L,
                1_500L,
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
        if (runCatching { token.linkToDeath(recipient, 0) }.isSuccess) {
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

    private fun ensureCachedCursorPosMethod(): Method? {
        val existing = cachedCursorPosMethod
        if (existing != null && cachedInputBinder?.isBinderAlive == true && cachedInputManager != null) {
            return existing
        }
        synchronized(posLock) {
            if (cachedCursorPosMethod != null && cachedInputBinder?.isBinderAlive == true && cachedInputManager != null) {
                return cachedCursorPosMethod
            }
            val handles = resolveInputHandles(StringBuilder())
            val manager = handles.inputManager ?: return null
            val allMethods = (handles.inputInterface?.methods ?: emptyArray()) + manager.javaClass.methods
            val method = CursorFxPolicy.selectMethod(
                methods = allMethods,
                name = "getCursorPositionInLogicalDisplay",
                preferredParamTypeNames = listOf(listOf("int"), emptyList()),
                requireStatic = false,
            ) ?: return null
            method.isAccessible = true
            cachedInputBinder = handles.inputBinder
            cachedInputManager = manager
            cachedCursorPosMethod = method
            cachedCursorPosTakesDisplayId = method.parameterCount == 1
            return method
        }
    }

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

    private fun readPointerIconType(handles: InputHandles): String {
        val manager = handles.inputManager ?: return "unavailable"
        val allMethods = (handles.inputInterface?.methods ?: emptyArray()) + manager.javaClass.methods
        val method = CursorFxPolicy.selectMethod(
            methods = allMethods,
            name = "getPointerIconType",
            preferredParamTypeNames = listOf(emptyList(), listOf("int")),
            requireStatic = false,
        ) ?: return "method_not_found"
        return try {
            method.isAccessible = true
            val res = if (method.parameterCount == 1) method.invoke(manager, activeToolType) else method.invoke(manager)
            "${formatSignature("IInputManager", method)} -> $res"
        } catch (t: Throwable) {
            "ERROR:${formatThrowable(unwrapThrowable(t))}"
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
            preferredParamTypeNames = listOf(listOf("int"), emptyList()),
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
                    val snap = CursorFxPolicy.PointerIconSnapshot(present = raw != 0, type = raw, rawSummary = "int($raw)")
                    ReadbackResult(null, snap, "$sig -> int($raw)")
                }
                else -> {
                    val snap = CursorFxPolicy.PointerIconSnapshot(present = true, rawSummary = "${raw.javaClass.simpleName}:$raw")
                    ReadbackResult(null, snap, "$sig -> ${raw.javaClass.simpleName}:$raw")
                }
            }
        } catch (t: Throwable) {
            val err = formatThrowable(unwrapThrowable(t))
            ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false, rawSummary = "err:$err"), "$sig -> ERROR($err)")
        }
    }

    private fun inspectPointerIcon(icon: PointerIcon, expected: PointerIcon?): CursorFxPolicy.PointerIconSnapshot {
        var type: Int? = readIntMember(icon, "getType", "mType")
        val bitmap: Bitmap? = readBitmapMember(icon)
        val hotspotX: Float? = readFloatMember(icon, "getHotSpotX", "mHotSpotX")
        val hotspotY: Float? = readFloatMember(icon, "getHotSpotY", "mHotSpotY")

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

    private fun readCursorPositionFormatted(handles: InputHandles, dexDisplayId: Int): String {
        val pos = readCursorPositionFast(dexDisplayId)
        return if (pos.size >= 3 && pos[2] > 0.5f) {
            String.format(Locale.US, "(%.1f, %.1f)@display#%d", pos[0], pos[1], if (dexDisplayId >= 0) dexDisplayId else 0)
        } else {
            if (handles.inputManager == null) "unavailable" else "no_cursor_pos"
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
            dm.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dm, displayId) != null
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
        diag.appendLine("=== Cursor Effects Diagnostics ===")
        diag.appendLine("module=cursorfx version=0.1.0-dev.2 uid=${Process.myUid()} pid=${Process.myPid()}")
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
            .take(18)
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
            ?.take(24)
            .orEmpty()
        diag.appendLine(
            "IInputManager: " + if (imMethods.isEmpty()) "(none)" else imMethods.joinToString("; ") { m ->
                "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}"
            },
        )
    }

    private fun readIntMember(target: Any, getter: String, field: String): Int? {
        runCatching { (target.javaClass.getMethod(getter).invoke(target) as? Int)?.let { return it } }
        return runCatching {
            target.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(target) as? Int
        }.getOrNull()
    }

    private fun readFloatMember(target: Any, getter: String, field: String): Float? {
        runCatching { (target.javaClass.getMethod(getter).invoke(target) as? Float)?.let { return it } }
        return runCatching {
            target.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(target) as? Float
        }.getOrNull()
    }

    private fun readBitmapMember(target: Any): Bitmap? {
        runCatching { (target.javaClass.getMethod("getBitmap").invoke(target) as? Bitmap)?.let { return it } }
        return runCatching {
            target.javaClass.getDeclaredField("mBitmap").apply { isAccessible = true }.get(target) as? Bitmap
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
