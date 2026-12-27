package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.PointerIcon
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * Shizuku UID 2000 UserService for CursorFX 0.1.0-dev.10.
 *
 * Capabilities:
 * - Native Mode (DEV.1/DEV.2): `PointerIcon.semSetDefaultPointerIcon` / `IInputManager.setDefaultPointerIcon`.
 * - MultiControl Cursor Visibility Controller: reflection-verified `IMultiControlManager.forceHideCursor(boolean)`
 *   with zero hardcoded Binder transaction numbers and bounded retry on restore (`hide = false`).
 * - Independent Shizuku-side Lease Watchdog (`4s` renewable lease + `IBinder.linkToDeath` + DeX display watch)
 *   guaranteeing `forceHideCursor(false)` recovery even if the UI app crashes or is force-stopped.
 * - Authoritative in-process Binder `WindowManagerService` dump (`IBinder.dump`, zero shell spawn)
 *   detecting `mIsForceHiddenNonSystemOverlayWindow`, `mPolicyVisibility`, `Surface: shown`, and
 *   Z-order obstructing windows (DeX App Drawer, Taskbar Popups, File Pickers) off the hot path.
 * - Passive read-only `/dev/input/event*` mouse button monitor (DEV.10) piggybacked onto
 *   `readCursorFrameFast` with zero extra per-frame Binder calls, zero shell spawns, and zero event blocking.
 */
class CursorFxUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : ICursorFxService.Stub() {

    private val lock = Any()
    private val fastLock = Any()
    private val dumpLock = Any()
    private val clickLock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cursorfx_runtime").apply { isDaemon = true }
    }
    private val dumpDrainExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cursorfx_wm_dump_drain").apply { isDaemon = true }
    }
    private val tier2VisTracker = OverlayVisibilityMonitor.VisibilityHysteresisTracker()

    // DEV.10/DEV.11 Passive mouse click & physical button monitor state (read-only /dev/input/event*, zero blocking, zero shell spawn).
    private val clickMonitorEnabled = AtomicBoolean(false)
    private val multiDisplayDragMonitorEnabled = AtomicBoolean(false)
    private val leftClickCounter = AtomicInteger(0)
    private val rightClickCounter = AtomicInteger(0)
    private val physicalLeftButtonDown = AtomicBoolean(false)
    private val activeEvdevStreams = ConcurrentHashMap<String, FileInputStream>()
    private val activeEvdevThreads = ConcurrentHashMap<String, Thread>()
    @Volatile private var clickRescanTask: ScheduledFuture<*>? = null
    @Volatile private var cachedTopologyDisplayIds: IntArray = IntArray(0)

    // Cached handles for low-latency fast path (never spawns shell processes, never logs coordinates).
    @Volatile private var cachedInputBinder: IBinder? = null
    @Volatile private var cachedInputManager: Any? = null
    @Volatile private var cachedLogicalPosMethod: Method? = null
    @Volatile private var cachedLogicalTakesId: Boolean = true
    @Volatile private var cachedPhysicalPosMethod: Method? = null
    @Volatile private var cachedPhysicalTakesId: Boolean = true
    @Volatile private var cachedPointerTypeMethod: Method? = null
    @Volatile private var cachedPointerTypeTakesArg: Boolean = false

    // Live pointer icon type listener state
    @Volatile private var pointerListenerRegistered: Boolean = false
    @Volatile private var pointerListenerProxy: Any? = null
    @Volatile private var listenerPointerType: Int = CursorRoleRegistry.TYPE_ARROW
    @Volatile private var listenerLastCallbackMs: Long = 0L
    @Volatile private var listenerCallbackCount: Long = 0L
    @Volatile private var polledPointerType: Int = CursorRoleRegistry.TYPE_ARROW
    @Volatile private var lastPointerPollMs: Long = 0L

    // MultiControl native hide + Lease Watchdog state
    @Volatile private var forceHideActive: Boolean = false
    @Volatile private var forceHideRuntimeVerified: Boolean = false
    @Volatile private var nativeBitmapRuntimeVerified: Boolean = false
    private var leaseSessionId: String? = null
    private var leaseExpiresAtMs: Long = 0L
    private var leaseHardStopAtMs: Long = 0L
    private var leaseDexDisplayId: Int = -1
    private var leaseWatchdogTask: ScheduledFuture<*>? = null
    private var timedHideTestTask: ScheduledFuture<*>? = null
    private var leaseClientToken: IBinder? = null
    private var leaseClientDeathRecipient: IBinder.DeathRecipient? = null
    private var leaseRenewalCount: Long = 0L
    private var watchdogRecoveryCount: Int = 0
    private var lastWatchdogNote: String = "idle"

    // Native Mode session state (DEV.1/DEV.2 preserved)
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

    // DEV.7 Pre-built in-memory Hybrid Native Bitmap PointerIcon (applied ONLY inside NATIVE_SYSTEM_REGION
    // so IInputManager stays 100% stock during FULL_OVERLAY, preserving all contextual pointer types!).
    private var cachedHybridNativeIcon: PointerIcon? = null
    private var cachedHybridNativeW: Int = 0
    private var cachedHybridNativeH: Int = 0
    private var cachedHybridNativeToolType: Int = CursorFxPolicy.TOOL_TYPE_MOUSE
    private var cachedHybridNativeDexDisplayId: Int = -1
    private var cachedHybridNativeClientToken: IBinder? = null
    private var hybridNativeIconCurrentlyApplied: Boolean = false

    private var autoRestoreTask: ScheduledFuture<*>? = null
    private var dexWatchTask: ScheduledFuture<*>? = null
    private var aniFrameTask: ScheduledFuture<*>? = null

    private var watchedClientToken: IBinder? = null
    private var watchedClientDeathRecipient: IBinder.DeathRecipient? = null
    private var lastEventNote = "idle"

    // ---- Capability & Diagnostics Probes ----

    override fun probeCapabilities(dexDisplayId: Int): String = synchronized(lock) {
        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)
        val input = resolveInputHandles(diag)
        val mc = resolveMultiControlHandles(diag)

        val logicalMethod = findPosMethod(input, physical = false)
        val physicalMethod = findPosMethod(input, physical = true)
        val pointerTypeMethod = findPointerTypeMethod(input)
        val listenerRegMethod = findRegisterListenerMethod(input)
        val mcConflict = inspectMultiControlConflict(mc)

        // Safe read-only verification calls (NEVER mutate system state during passive probe!)
        val dualCoords = readDualCursorCoordsFast(dexDisplayId)
        val logicalLiveOk = dualCoords.size >= 3 && dualCoords[2] > 0.5f
        val physicalLiveOk = dualCoords.size >= 6 && dualCoords[5] > 0.5f
        val ptrTypeVal = queryPointerTypeDirect(input)
        val ptrTypeLiveOk = ptrTypeVal != Int.MIN_VALUE

        val hasSemSet = CursorFxPolicy.selectMethod(
            methods = PointerIcon::class.java.declaredMethods + PointerIcon::class.java.methods,
            name = "semSetDefaultPointerIcon",
            preferredParamTypeNames = listOf(listOf("int", "android.view.PointerIcon"), listOf("int", "android.view.PointerIcon", "boolean")),
            requireStatic = true,
        ) != null
        val hasImSet = input.inputManager != null && CursorFxPolicy.selectMethod(
            methods = (input.inputInterface?.methods ?: emptyArray()) + input.inputManager.javaClass.methods,
            name = "setDefaultPointerIcon",
            preferredParamTypeNames = listOf(listOf("int", "android.view.PointerIcon", "boolean"), listOf("int", "android.view.PointerIcon")),
            requireStatic = false,
        ) != null
        val defaultRead = readPointerIcon(input, isForced = false, toolType = CursorFxPolicy.TOOL_TYPE_MOUSE, expected = appliedCustomIcon)
        val nativeBitmapProbe = when {
            (hasSemSet || hasImSet) && !defaultRead.logLine.contains("ERROR") -> "verified_api"
            hasSemSet || hasImSet -> "signature_only"
            else -> "unsupported"
        }

        diag.appendLine("\n--- DEV.4 Firmware Capabilities (Safe Read-Only Probe) ---")
        diag.appendLine("build.fingerprint=${Build.FINGERPRINT}")
        diag.appendLine("multicontrol.service=${mc.binder != null} alive=${mc.binder?.isBinderAlive == true} descriptor=${mc.descriptor}")
        diag.appendLine("multicontrol.forceHideCursor=${mc.forceHideMethod != null} (${mc.methodSignature}) runtimeVerified=$forceHideRuntimeVerified")
        diag.appendLine("multicontrol.conflictCheck=$mcConflict")
        diag.appendLine("input.nativeBitmap=$nativeBitmapProbe (semSet=$hasSemSet imSet=$hasImSet)")
        diag.appendLine("input.logicalPos.method=${logicalMethod != null} liveRead=$logicalLiveOk")
        diag.appendLine("input.physicalPos.method=${physicalMethod != null} liveRead=$physicalLiveOk")
        diag.appendLine("input.getPointerIconType.method=${pointerTypeMethod != null} liveRead=$ptrTypeLiveOk val=$ptrTypeVal")
        diag.appendLine("input.registerListener.method=${listenerRegMethod != null} active=$pointerListenerRegistered callbacks=$listenerCallbackCount")
        diag.appendLine("watchdog.supported=true forceHideActive=$forceHideActive leaseSession=${leaseSessionId ?: "none"} renewals=$leaseRenewalCount recoveries=$watchdogRecoveryCount note=$lastWatchdogNote")
        diag.appendLine("emergencyManualCommand(verified_S24U_OneUI9_only)=service call multicontrol 6 i32 0")

        val capJson = JSONObject()
            .put("uid", Process.myUid())
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("oneui", readProp("ro.build.version.oneui"))
            .put("fingerprint", Build.FINGERPRINT)
            .put("inputBinderAlive", input.inputBinder?.isBinderAlive == true)
            .put("nativeBitmap", nativeBitmapProbe)
            .put("nativeBitmapRuntimeVerified", activeSessionOwned || nativeBitmapRuntimeVerified)
            .put("logicalPosMethod", logicalMethod != null)
            .put("logicalPosLive", logicalLiveOk)
            .put("physicalPosMethod", physicalMethod != null)
            .put("physicalPosLive", physicalLiveOk)
            .put("pointerTypeMethod", pointerTypeMethod != null)
            .put("pointerTypeLive", ptrTypeLiveOk)
            .put("listenerMethod", listenerRegMethod != null)
            .put("listenerActive", pointerListenerRegistered)
            .put("listenerCallbacks", listenerCallbackCount)
            .put("multiControlService", mc.binder != null && mc.binder.isBinderAlive)
            .put("multiControlDescriptorOk", mc.descriptor == "com.samsung.android.multicontrol.IMultiControlManager")
            .put("forceHideMethod", mc.forceHideMethod != null)
            .put("forceHideRuntimeVerified", forceHideRuntimeVerified)
            .put("multiControlConflict", mcConflict)
            .put("watchdogSupported", true)
            .put("watchdogNote", lastWatchdogNote)
            .put("forceHideActive", forceHideActive)
            .toString()

        CursorFxPolicy.ServiceReply(
            ok = input.inputManager != null,
            code = if (mc.available) "CAPABILITIES_FULL" else "CAPABILITIES_NATIVE_ONLY",
            active = activeSessionOwned || forceHideActive || leaseSessionId != null,
            apiUsed = mc.methodSignature.ifBlank { activeApiUsed },
            binderStatus = binderAliveText(input.inputBinder),
            cursorPos = readCursorPositionFormatted(input, dexDisplayId),
            remainingMs = remainingMsLocked(),
            detail = capJson,
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    override fun probeStatus(dexDisplayId: Int): String = synchronized(lock) {
        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)

        val handles = resolveInputHandles(diag)
        val mc = resolveMultiControlHandles(diag)
        appendDiscoveredSignatures(diag, handles)

        val defaultRes = readPointerIcon(handles, isForced = false, toolType = CursorFxPolicy.TOOL_TYPE_MOUSE, expected = appliedCustomIcon)
        val forcedRes = readPointerIcon(handles, isForced = true, toolType = CursorFxPolicy.TOOL_TYPE_MOUSE, expected = appliedCustomIcon)
        val cursorPos = readCursorPositionFormatted(handles, dexDisplayId)
        val pointerTypeNow = readPointerIconTypeText(handles)

        diag.appendLine("\n--- Current PointerIcon & Visibility State ---")
        diag.appendLine("getDefaultPointerIcon: ${defaultRes.logLine}")
        diag.appendLine("getForcedDefaultPointerIcon: ${forcedRes.logLine}")
        diag.appendLine("getPointerIconType: $pointerTypeNow")
        diag.appendLine("getCursorPositionInLogicalDisplay($dexDisplayId): $cursorPos")
        diag.appendLine("multiControl.available=${mc.available} method=${mc.methodSignature} forceHideActive=$forceHideActive")
        diag.appendLine("listener.registered=$pointerListenerRegistered callbacks=$listenerCallbackCount")
        diag.appendLine("watchdog: lease=${leaseSessionId ?: "none"} renewals=$leaseRenewalCount recoveries=$watchdogRecoveryCount note=$lastWatchdogNote")
        diag.appendLine("nativeSessionOwned=$activeSessionOwned lastEvent=$lastEventNote aniFallback=$aniFallbackNote")

        CursorFxPolicy.ServiceReply(
            ok = handles.inputManager != null,
            code = if (handles.inputManager != null) "PROBE_OK" else "NO_INPUT_MANAGER",
            active = activeSessionOwned || forceHideActive,
            apiUsed = if (forceHideActive) mc.methodSignature else activeApiUsed,
            binderStatus = binderAliveText(handles.inputBinder),
            readbackBefore = "default=${defaultRes.snapshot.formatShort()} | forced=${forcedRes.snapshot.formatShort()}",
            bitmapVerified = activeSessionOwned && (defaultRes.snapshot.equalsExpected == true || defaultRes.snapshot.isCustomBitmap()),
            cursorPos = cursorPos,
            remainingMs = remainingMsLocked(),
            detail = "uid=${Process.myUid()} mc=${mc.available} hide=$forceHideActive listener=$pointerListenerRegistered",
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    override fun probeExtendedApis(dexDisplayId: Int): String = synchronized(lock) {
        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)
        val handles = resolveInputHandles(diag)
        val mc = resolveMultiControlHandles(diag)
        appendDiscoveredSignatures(diag, handles)

        diag.appendLine("\n--- MultiControl Service Inspection ---")
        diag.appendLine("descriptor=${mc.descriptor} available=${mc.available} sig=${mc.methodSignature}")
        diag.appendLine("conflict=${inspectMultiControlConflict(mc)}")
        mc.ifaceClass?.methods
            ?.filter { it.name.contains("cursor", true) || it.name.contains("control", true) || it.name.contains("allow", true) }
            ?.distinctBy { formatSignature("IMultiControlManager", it) }
            ?.take(16)
            ?.forEach { m -> diag.appendLine("  ${formatSignature("IMultiControlManager", m)} -> ${m.returnType.simpleName}") }

        diag.appendLine("\n--- PointerIcon & Listener Inspection ---")
        diag.appendLine("getPointerIconType: ${readPointerIconTypeText(handles)}")
        val listenerReg = findRegisterListenerMethod(handles)
        diag.appendLine("registerPointerIconChangedListener: ${listenerReg?.let { formatSignature("IInputManager", it) } ?: "NOT_FOUND"}")
        diag.appendLine("listenerRuntime: registered=$pointerListenerRegistered callbacks=$listenerCallbackCount lastType=$listenerPointerType")

        CursorFxPolicy.ServiceReply(
            ok = handles.inputManager != null,
            code = "EXTENDED_PROBE_OK",
            active = activeSessionOwned || forceHideActive,
            apiUsed = mc.methodSignature.ifBlank { activeApiUsed },
            binderStatus = binderAliveText(handles.inputBinder),
            cursorPos = readCursorPositionFormatted(handles, dexDisplayId),
            remainingMs = remainingMsLocked(),
            detail = "Extended MultiControl & InputManager API probe completed.",
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    // ---- Full Cursor Overlay Lease + MultiControl forceHideCursor(boolean) ----

    override fun beginFullOverlayLease(
        sessionId: String?,
        leaseMs: Long,
        hardMaxDurationMs: Long,
        dexDisplayId: Int,
        clientToken: IBinder?,
    ): String = synchronized(lock) {
        val sid = sessionId?.trim().orEmpty().ifBlank { "sess_${SystemClock.elapsedRealtime()}" }
        val effectiveLeaseMs = leaseMs.coerceIn(2_000L, 12_000L)
        val diag = StringBuilder()
        appendEnvHeader(diag, dexDisplayId)

        // 1. Verify MultiControl capability before attempting hide.
        val mc = resolveMultiControlHandles(diag)
        if (!mc.available) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "MULTICONTROL_UNAVAILABLE",
                active = false,
                detail = "Verified IMultiControlManager.forceHideCursor(boolean) not available; fall back to Native Mode.",
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        // 2. Check Multi Control conflict (informational + guard if actively busy).
        val conflict = inspectMultiControlConflict(mc)
        diag.appendLine("multiControl.conflictCheck=$conflict")

        // 3. Cancel any timed hide test and stop any native-mode custom icon animation cleanly.
        cancelTimedHideTestLocked()
        stopAniPlaybackLocked()

        // 4. Register IPointerIconChangedListener if supported (with polling fallback always ready).
        val input = resolveInputHandles(diag)
        val listenerResult = registerPointerListenerLocked(input)
        diag.appendLine("pointerListener=$listenerResult")

        // Initial pointer type query before hiding.
        val initialType = queryPointerTypeDirect(input)
        if (initialType != Int.MIN_VALUE) {
            polledPointerType = initialType
            if (!pointerListenerRegistered) {
                listenerPointerType = initialType
            }
        }

        // 5. Invoke forceHideCursor(true) via verified reflection.
        val hideErr = invokeForceHideCursor(mc, hide = true)
        if (hideErr != null) {
            unregisterPointerListenerLocked(input)
            diag.appendLine("forceHideCursor(true) FAILED: $hideErr")
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "FORCE_HIDE_FAILED",
                active = false,
                apiUsed = mc.methodSignature,
                detail = hideErr,
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        val now = SystemClock.elapsedRealtime()
        tier2VisTracker.reset()
        forceHideActive = true
        forceHideRuntimeVerified = true
        leaseSessionId = sid
        leaseExpiresAtMs = now + effectiveLeaseMs
        leaseHardStopAtMs = if (hardMaxDurationMs > 0L) now + hardMaxDurationMs.coerceIn(5_000L, 600_000L) else 0L
        leaseDexDisplayId = dexDisplayId
        leaseRenewalCount = 0L
        lastWatchdogNote = "active(lease=${effectiveLeaseMs}ms,sid=$sid)"
        lastEventNote = "full_overlay_active:$sid"

        attachLeaseClientDeathWatcherLocked(clientToken, sid)
        startLeaseWatchdogLocked()

        diag.appendLine("forceHideCursor(true)=OK (${mc.methodSignature})")
        diag.appendLine("lease=active sid=$sid leaseMs=$effectiveLeaseMs hardMaxMs=$hardMaxDurationMs")

        CursorFxPolicy.ServiceReply(
            ok = true,
            code = "FULL_OVERLAY_ACTIVE",
            active = true,
            apiUsed = mc.methodSignature,
            binderStatus = binderAliveText(mc.binder),
            cursorPos = readCursorPositionFormatted(input, dexDisplayId),
            detail = "forceHideCursor(true) active · listener=$pointerListenerRegistered · watchdog=${effectiveLeaseMs}ms lease",
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    override fun renewFullOverlayLease(sessionId: String?, leaseMs: Long): Boolean = synchronized(lock) {
        if (sessionId.isNullOrBlank() || leaseSessionId != sessionId) {
            return@synchronized false
        }
        val now = SystemClock.elapsedRealtime()
        if (leaseHardStopAtMs > 0L && now >= leaseHardStopAtMs) {
            endFullOverlayLeaseLocked(sessionId, "hard_timeout_reached")
            return@synchronized false
        }
        val effectiveLeaseMs = leaseMs.coerceIn(2_000L, 12_000L)
        leaseExpiresAtMs = now + effectiveLeaseMs
        leaseRenewalCount++
        lastWatchdogNote = if (forceHideActive) {
            "healthy(renewals=$leaseRenewalCount)"
        } else {
            "healthy_taskbar_fallback(renewals=$leaseRenewalCount)"
        }
        true
    }

    /**
     * DEV.8 Transition-only Hybrid native cursor visibility & cached Native Bitmap controller:
     * - Entering Taskbar / System Popup / Hidden Overlay (`hide == false`): attempts pre-cached
     *   in-memory theme `PointerIcon` BEFORE calling `forceHideCursor(false)` with bounded retry;
     *   if Bitmap apply fails, STILL reveals Samsung's default cursor so cursor NEVER vanishes.
     * - Leaving Taskbar / System Popup (`hide == true`): calls `forceHideCursor(true)` FIRST
     *   (zero stock-arrow flash), then restores stock `IInputManager` default `PointerIcon` so
     *   contextual `getPointerIconType()` and `IPointerIconChangedListener` remain 100% stock.
     */
    override fun setFullOverlayNativeHidden(sessionId: String?, hide: Boolean): Boolean = synchronized(lock) {
        if (sessionId.isNullOrBlank() || leaseSessionId != sessionId) {
            return@synchronized false
        }
        if (forceHideActive == hide) {
            return@synchronized true
        }
        val mc = resolveMultiControlHandles(StringBuilder())
        if (!mc.available) return@synchronized false

        if (!hide) {
            // Entering Taskbar / System Popup / Hidden Overlay -> best-effort apply pre-cached Bitmap
            // BEFORE unhiding native; never let a Bitmap error block forceHideCursor(false)!
            runCatching { applyCachedHybridNativeIconIfNeededLocked() }
        }

        val err = invokeForceHideCursorWithRetry(mc, hide = hide, maxAttempts = if (hide) 1 else 3)
        if (err != null) {
            lastWatchdogNote = "region_toggle_err:$err"
            return@synchronized false
        }
        forceHideActive = hide
        forceHideRuntimeVerified = true

        if (hide && hybridNativeIconCurrentlyApplied) {
            // Returned to Full Cursor Overlay (native now invisible) -> restore stock PointerIcon silently
            // so Samsung contextual pointer types (Text, Hand, Move, Resize) never get stuck at TYPE_CUSTOM (-1)!
            restoreHybridNativeIconSilentlyLocked()
        }

        lastWatchdogNote = if (hide) "healthy(overlay_active)" else "healthy(system_region_native_bitmap)"
        true
    }

    /**
     * DEV.8 Authoritative Overlay Visibility & Z-Order System Popup Detector (runs off the hot path
     * on an isolated low-frequency monitor thread — ZERO shell process spawns, ZERO render-loop calls).
     *
     * Tier 1: In-process Binder `IBinder.dump("windows", "visible")` (plus targeted `"windows", "DexAdvancedCursorFx"`
     *         when hidden/absent) -> reads real WindowManager `mIsForceHiddenNonSystemOverlayWindow`,
     *         `mPolicyVisibility`, `Surface: shown`, `isOnScreen`, `isVisible`, AND exact Z-order `frame`
     *         bounds of every genuinely shown window layered ABOVE `DexAdvancedCursorFx` on [dexDisplayId]
     *         (DeX App Drawer, Notification/QS/Calendar/Search/Volume popups, Taskbar, File Pickers).
     * Tier 2: Reflection fallback via `SemWindowManager.getVisibleWindowInfoList()` + `topFocusedDisplayId`
     *         + `IActivityTaskManager.getFocusedRootTaskInfo()`.
     *
     * Payload format: `"v2|vis|reason|source|fullObstruct(0/1)|focusedSysUi(0/1)|l,t,r,b;..."`
     */
    override fun readSystemPopupRegions(dexDisplayId: Int): String {
        val nowMs = SystemClock.elapsedRealtime()
        if (dexDisplayId <= 0) {
            return OverlayVisibilityMonitor.encodePayload(
                OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
                    visibility = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN,
                    reason = "no_dex",
                    source = "no_dex",
                    capturedAtMs = nowMs,
                ),
            )
        }

        // Tier 1: Authoritative in-process Binder WindowManager dump (zero shell process spawn, isolated dumpLock).
        val wmSnapshot = synchronized(dumpLock) {
            readOverlayVisibilityViaWindowDumpLocked(dexDisplayId, nowMs)
        }
        if (wmSnapshot != null) {
            return OverlayVisibilityMonitor.encodePayload(wmSnapshot)
        }

        // Tier 2: Reflection fallback if WindowManager IBinder.dump is unavailable on this firmware.
        val rects = ArrayList<TaskbarRegionFallbackPolicy.RectFSimple>(4)
        var fullPopup = false
        var focusedSysUi = false
        var source = "none"
        var vis = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN
        var visReason = "tier2_reflection"

        val topFocusedDisplayId = readTopFocusedDisplayIdReflection()
        val visibleList = queryVisibleWindowsReflection()
        if (visibleList != null) {
            source = "visible_window_info"
            var overlayFoundInList = false
            for (win in visibleList) {
                if (win == null) continue
                val winDisplayId = readAnyInt(win, "displayId", "getDisplayId")
                val winType = readAnyInt(win, "type", "windowType", "getType") ?: 0
                val pkg = readAnyString(win, "packageName", "getPackageName")
                val title = readAnyString(win, "name", "title", "windowName", "getName")
                val focused = readAnyBoolean(win, "focused", "isFocused") ?: false

                if (title.contains(OverlayVisibilityMonitor.OVERLAY_WINDOW_TITLE, ignoreCase = true) &&
                    (winDisplayId == null || winDisplayId == dexDisplayId)
                ) {
                    overlayFoundInList = true
                    continue
                }

                val rawRect = readAnyRect(win, "bounds", "frame", "windowFrame", "getBounds")
                val simpleBounds = rawRect?.takeIf { !it.isEmpty }?.let {
                    TaskbarRegionFallbackPolicy.RectFSimple(
                        it.left.toFloat(),
                        it.top.toFloat(),
                        it.right.toFloat(),
                        it.bottom.toFloat(),
                    )
                }

                when (
                    val decision = HybridCursorStateMachine.classifyVisibleWindowForPopup(
                        windowType = winType,
                        packageName = pkg,
                        windowTitle = title,
                        focused = focused,
                        windowDisplayId = winDisplayId,
                        targetDexDisplayId = dexDisplayId,
                        topFocusedDisplayId = topFocusedDisplayId,
                        bounds = simpleBounds,
                    )
                ) {
                    HybridCursorStateMachine.PopupWindowDecision.Ignore -> Unit
                    is HybridCursorStateMachine.PopupWindowDecision.PartialRect -> rects.add(decision.rect)
                    HybridCursorStateMachine.PopupWindowDecision.FocusedPopup -> focusedSysUi = true
                }
            }
            vis = tier2VisTracker.evaluateVisibleListPresence(
                listNonEmpty = visibleList.isNotEmpty(),
                overlayPresentInList = overlayFoundInList,
            )
            visReason = when (vis) {
                OverlayVisibilityMonitor.OverlayVisibility.VISIBLE -> "visible_list_present"
                OverlayVisibilityMonitor.OverlayVisibility.HIDDEN -> "visible_list_overlay_vanished"
                OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN -> "visible_list_unconfirmed"
            }
        }

        if (visibleList == null && topFocusedDisplayId == dexDisplayId && isStatusBarPanelExpandedReflection()) {
            source = "statusbar_panel"
            fullPopup = true
        }

        if (!focusedSysUi) {
            val focusedPkg = readFocusedPackageOnDisplayReflection(dexDisplayId)
            if (focusedPkg != null && (focusedPkg.contains("systemui", true) ||
                    focusedPkg.contains("desktopmode.uiservice", true) ||
                    focusedPkg.contains("desktopsystemui", true) ||
                    focusedPkg.contains("galaxyfinder", true) ||
                    focusedPkg.contains("documentsui", true))
            ) {
                source = if (source == "none") "focused_task" else "$source+focus"
                focusedSysUi = true
            }
        }

        return OverlayVisibilityMonitor.encodePayload(
            OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
                visibility = vis,
                reason = visReason,
                obstructingRects = rects,
                fullDisplayObstructed = fullPopup,
                focusedSystemUiPopup = focusedSysUi,
                source = source,
                capturedAtMs = nowMs,
            ),
        )
    }

    private fun readOverlayVisibilityViaWindowDumpLocked(
        dexDisplayId: Int,
        nowMs: Long,
    ): OverlayVisibilityMonitor.OverlayVisibilitySnapshot? {
        val windowBinder = resolveWindowServiceBinder() ?: return null
        val visibleDump = dumpBinderWithPipe(
            binder = windowBinder,
            args = arrayOf("windows", "visible"),
            maxBytes = 524_288,
            timeoutMs = 450L,
        ) ?: return null

        // Quick scan: if our overlay is missing from `windows visible` or shows any hidden flag,
        // perform a tiny (~2KB) targeted `windows DexAdvancedCursorFx` dump for authoritative confirmation!
        val mentionsOverlay = visibleDump.contains(OverlayVisibilityMonitor.OVERLAY_WINDOW_TITLE, ignoreCase = true)
        val possibleHidden = !mentionsOverlay ||
            visibleDump.contains("mIsForceHiddenNonSystemOverlayWindow=true") ||
            visibleDump.contains("mPolicyVisibility=false") ||
            visibleDump.contains("shown=false")

        val targetedDump = if (possibleHidden) {
            dumpBinderWithPipe(
                binder = windowBinder,
                args = arrayOf("windows", OverlayVisibilityMonitor.OVERLAY_WINDOW_TITLE),
                maxBytes = 32_768,
                timeoutMs = 300L,
            )
        } else {
            null
        }

        // DEV.9: Enrich WM dump with real focused window title from SemWindowManager (catches non-Activity
        // DeX App Drawer / Taskbar popups that ActivityTaskManager does not report as focused!).
        val semFocused = readFocusedPopupInfoFromSemWindowManager(dexDisplayId)
        val focusedTitle = semFocused.focusedWindowTitle
            .ifBlank { readFocusedPackageOnDisplayReflection(dexDisplayId).orEmpty() }

        val snap = OverlayVisibilityMonitor.analyzeWindowDump(
            visibleWindowsDump = visibleDump,
            targetOverlayDump = targetedDump,
            targetDexDisplayId = dexDisplayId,
            focusedWindowTitle = focusedTitle,
            nowMs = nowMs,
        )

        // If our overlay is confirmed VISIBLE, supplement any embedded / SurfaceControlViewHost popup
        // reported as actively focused or bounded by SemWindowManager on dexDisplayId (never overriding
        // normal DeX desktop launcher, which classifyVisibleWindowForPopup explicitly ignores!).
        if (snap.visibility == OverlayVisibilityMonitor.OverlayVisibility.VISIBLE &&
            !snap.fullDisplayObstructed &&
            (semFocused.focusedPopupActive || semFocused.partialRects.isNotEmpty())
        ) {
            val mergedRects = if (semFocused.partialRects.isEmpty()) {
                snap.obstructingRects
            } else {
                (snap.obstructingRects + semFocused.partialRects).distinct()
            }
            return snap.copy(
                obstructingRects = mergedRects,
                focusedSystemUiPopup = snap.focusedSystemUiPopup || semFocused.focusedPopupActive,
                reason = if (semFocused.focusedPopupActive && semFocused.focusedWindowTitle.isNotBlank()) {
                    "wm+sem_focus:${semFocused.focusedWindowTitle.take(24)}"
                } else {
                    snap.reason
                },
            )
        }
        return snap
    }

    private data class SemFocusedPopupInfo(
        val focusedWindowTitle: String = "",
        val focusedPopupActive: Boolean = false,
        val partialRects: List<TaskbarRegionFallbackPolicy.RectFSimple> = emptyList(),
    )

    private fun readFocusedPopupInfoFromSemWindowManager(dexDisplayId: Int): SemFocusedPopupInfo {
        val visibleList = queryVisibleWindowsReflection() ?: return SemFocusedPopupInfo()
        val topFocusedDisplayId = readTopFocusedDisplayIdReflection()
        var focusedTitle = ""
        var focusedPopup = false
        val rects = ArrayList<TaskbarRegionFallbackPolicy.RectFSimple>(2)
        for (win in visibleList) {
            if (win == null) continue
            val winDisplayId = readAnyInt(win, "displayId", "getDisplayId")
            if (winDisplayId != null && winDisplayId != dexDisplayId) continue
            val focused = readAnyBoolean(win, "focused", "isFocused") ?: false
            val title = readAnyString(win, "name", "title", "windowName", "getName")
            val pkg = readAnyString(win, "packageName", "getPackageName")
            val winType = readAnyInt(win, "type", "windowType", "getType") ?: 0
            if (focused && (winDisplayId == dexDisplayId || topFocusedDisplayId == dexDisplayId)) {
                if (focusedTitle.isEmpty() && title.isNotBlank()) focusedTitle = title
            }
            val rawRect = readAnyRect(win, "bounds", "frame", "windowFrame", "getBounds")
            val simpleBounds = rawRect?.takeIf { !it.isEmpty }?.let {
                TaskbarRegionFallbackPolicy.RectFSimple(
                    it.left.toFloat(),
                    it.top.toFloat(),
                    it.right.toFloat(),
                    it.bottom.toFloat(),
                )
            }
            when (
                val decision = HybridCursorStateMachine.classifyVisibleWindowForPopup(
                    windowType = winType,
                    packageName = pkg,
                    windowTitle = title,
                    focused = focused,
                    windowDisplayId = winDisplayId,
                    targetDexDisplayId = dexDisplayId,
                    topFocusedDisplayId = topFocusedDisplayId,
                    bounds = simpleBounds,
                )
            ) {
                HybridCursorStateMachine.PopupWindowDecision.Ignore -> Unit
                is HybridCursorStateMachine.PopupWindowDecision.PartialRect -> rects.add(decision.rect)
                HybridCursorStateMachine.PopupWindowDecision.FocusedPopup -> focusedPopup = true
            }
        }
        return SemFocusedPopupInfo(
            focusedWindowTitle = focusedTitle,
            focusedPopupActive = focusedPopup,
            partialRects = rects,
        )
    }

    private fun resolveWindowServiceBinder(): IBinder? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "window") as? IBinder
        if (binder != null && binder.isBinderAlive) binder else null
    }.getOrNull()

    /**
     * Performs an in-process `IBinder.dump(fd, args)` using a non-blocking concurrent pipe drainer.
     * Spawns ZERO shell processes, caps memory at [maxBytes], and guarantees FD cleanup.
     */
    private fun dumpBinderWithPipe(
        binder: IBinder,
        args: Array<String>,
        maxBytes: Int,
        timeoutMs: Long,
    ): String? {
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val drainFuture = dumpDrainExecutor.submit<String> {
            val out = ByteArrayOutputStream(minOf(maxBytes, 16_384))
            val buf = ByteArray(8_192)
            var total = 0
            try {
                FileInputStream(readEnd.fileDescriptor).use { fis ->
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        val keep = minOf(n, maxBytes - total)
                        if (keep > 0) {
                            out.write(buf, 0, keep)
                            total += keep
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { readEnd.close() }
            }
            out.toString("UTF-8")
        }
        return try {
            binder.dump(writeEnd.fileDescriptor, args)
            runCatching { writeEnd.close() }
            drainFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runCatching { writeEnd.close() }
            drainFuture.cancel(true)
            runCatching { readEnd.close() }
            null
        }
    }

    /**
     * DEV.7 Cached Hybrid Native Bitmap fallback: pre-decodes & caches the active theme's static NORMAL
     * `PointerIcon` in Shizuku RAM ONCE per session/theme/size update. Does NOT mutate `IInputManager`
     * while `FULL_OVERLAY` is active (keeping contextual pointer detection 100% stock), and applies the
     * cached icon instantaneously only when entering Taskbar or System Popups.
     */
    override fun setHybridNativeFallbackIcon(
        pngBytes: ByteArray?,
        hotspotX: Float,
        hotspotY: Float,
        toolType: Int,
        dexDisplayId: Int,
        clientToken: IBinder?,
    ): String = synchronized(lock) {
        if (pngBytes == null || pngBytes.isEmpty()) {
            cachedHybridNativeIcon = null
            cachedHybridNativeW = 0
            cachedHybridNativeH = 0
            if (hybridNativeIconCurrentlyApplied) {
                restoreHybridNativeIconSilentlyLocked()
            }
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = true,
                code = "HYBRID_NATIVE_SAMSUNG_DEFAULT",
                active = leaseSessionId != null,
                detail = "No custom bitmap supplied; Samsung native cursor will be used on system regions.",
            ).encode()
        }
        val bitmap = runCatching { CursorBitmapFactory.decodeArgb8888(pngBytes) }.getOrNull()
            ?: return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "BITMAP_ERROR",
                detail = "Failed to decode cached Hybrid native fallback PNG.",
            ).encode()
        val icon = runCatching {
            PointerIcon.create(
                bitmap,
                hotspotX.coerceIn(0f, (bitmap.width - 1).toFloat()),
                hotspotY.coerceIn(0f, (bitmap.height - 1).toFloat()),
            )
        }.getOrNull()
            ?: return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "POINTER_ICON_CREATE_ERROR",
                detail = "PointerIcon.create failed for Hybrid native fallback.",
            ).encode()

        cachedHybridNativeIcon = icon
        cachedHybridNativeW = bitmap.width
        cachedHybridNativeH = bitmap.height
        cachedHybridNativeToolType = if (toolType > 0) toolType else CursorFxPolicy.TOOL_TYPE_MOUSE
        cachedHybridNativeDexDisplayId = dexDisplayId
        cachedHybridNativeClientToken = clientToken

        // Only apply immediately if Hybrid is CURRENTLY showing the native cursor over a system region!
        if (leaseSessionId != null && !forceHideActive) {
            hybridNativeIconCurrentlyApplied = false
            applyCachedHybridNativeIconIfNeededLocked()
        }

        return@synchronized CursorFxPolicy.ServiceReply(
            ok = true,
            code = "HYBRID_NATIVE_CACHED",
            active = leaseSessionId != null,
            detail = "Cached Hybrid native fallback PointerIcon (${bitmap.width}x${bitmap.height}); applied only on system regions.",
        ).encode()
    }

    private fun applyCachedHybridNativeIconIfNeededLocked() {
        val icon = cachedHybridNativeIcon ?: return
        if (hybridNativeIconCurrentlyApplied) return
        val diag = StringBuilder()
        val handles = resolveInputHandles(diag)
        if (handles.inputManager == null || handles.inputBinder == null) return
        val reply = applyPointerIconLocked(
            handles = handles,
            customIcon = icon,
            expectedW = cachedHybridNativeW,
            expectedH = cachedHybridNativeH,
            effectiveToolType = cachedHybridNativeToolType,
            dexDisplayId = cachedHybridNativeDexDisplayId,
            effectiveTimeoutMs = 0L,
            clientToken = cachedHybridNativeClientToken,
            diag = diag,
        )
        if (reply.ok) {
            hybridNativeIconCurrentlyApplied = true
        }
    }

    private fun restoreHybridNativeIconSilentlyLocked() {
        hybridNativeIconCurrentlyApplied = false
        if (activeSessionOwned) {
            runCatching { restoreLocked("hybrid_return_full_overlay", forceRestore = false) }
        }
    }

    /**
     * DEV.5 Two-way Samsung Pointer Size Sync: writes `Settings.System.mouse_pointer_size_step`
     * directly from Shizuku UID 2000 (no shell process spawn) and verifies readback.
     */
    override fun setSamsungPointerSizeStep(step: Int): Boolean = synchronized(lock) {
        val clamped = SamsungPointerSizeSync.clampUiStep(step)
        val ctx = resolveSystemContext() ?: return@synchronized false
        return@synchronized runCatching {
            val wrote = Settings.System.putInt(ctx.contentResolver, SamsungPointerSizeSync.SETTING_KEY, clamped)
            val verified = Settings.System.getInt(ctx.contentResolver, SamsungPointerSizeSync.SETTING_KEY, -1)
            wrote && verified == clamped
        }.getOrDefault(false)
    }

    override fun endFullOverlayLease(sessionId: String?, reason: String?): String = synchronized(lock) {
        endFullOverlayLeaseLocked(sessionId, reason ?: "ended").encode()
    }

    override fun testNativeCursorHideTimed(durationSec: Int): String = synchronized(lock) {
        val secs = durationSec.coerceIn(2, 10)
        val diag = StringBuilder()
        appendEnvHeader(diag, activeDexDisplayId)
        val mc = resolveMultiControlHandles(diag)
        if (!mc.available) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "MULTICONTROL_UNAVAILABLE",
                detail = "IMultiControlManager.forceHideCursor(boolean) unavailable on this firmware.",
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }
        if (leaseSessionId != null) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "LEASE_ALREADY_ACTIVE",
                detail = "End Full Overlay session before running timed hide/show test.",
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        cancelTimedHideTestLocked()
        val hideErr = invokeForceHideCursor(mc, hide = true)
        if (hideErr != null) {
            return@synchronized CursorFxPolicy.ServiceReply(
                ok = false,
                code = "FORCE_HIDE_FAILED",
                apiUsed = mc.methodSignature,
                detail = hideErr,
                diagnostics = diag.toString().trimEnd(),
            ).encode()
        }

        forceHideActive = true
        forceHideRuntimeVerified = true
        lastWatchdogNote = "timed_test_${secs}s"
        timedHideTestTask = scheduler.schedule(
            {
                synchronized(lock) {
                    if (leaseSessionId == null && forceHideActive) {
                        val mcRestore = resolveMultiControlHandles(StringBuilder())
                        val err = invokeForceHideCursorWithRetry(mcRestore, hide = false, maxAttempts = 3)
                        if (err == null) {
                            forceHideActive = false
                            lastWatchdogNote = "timed_test_restored"
                        } else {
                            lastWatchdogNote = "timed_test_restore_failed:$err"
                        }
                    }
                }
            },
            secs.toLong(),
            TimeUnit.SECONDS,
        )

        diag.appendLine("timedTest=forceHideCursor(true) -> auto restore in ${secs}s via ${mc.methodSignature}")
        CursorFxPolicy.ServiceReply(
            ok = true,
            code = "TIMED_HIDE_TEST_STARTED",
            active = true,
            apiUsed = mc.methodSignature,
            binderStatus = binderAliveText(mc.binder),
            detail = "Native Samsung cursor hidden for ${secs}s; auto-restoring via forceHideCursor(false).",
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    override fun emergencyRestoreAll(reason: String?): String = synchronized(lock) {
        val why = reason ?: "emergency_restore"
        val diag = StringBuilder()
        appendEnvHeader(diag, activeDexDisplayId)
        diag.appendLine("\n--- Emergency Restore ($why) ---")

        cancelTimedHideTestLocked()
        stopLeaseWatchdogLocked()
        detachLeaseClientDeathWatcherLocked()

        val input = resolveInputHandles(diag)
        unregisterPointerListenerLocked(input)

        val mc = resolveMultiControlHandles(diag)
        var hideRestoredText = "mc_unavailable"
        var hideRestoreOk = !forceHideActive
        if (mc.available) {
            val err = invokeForceHideCursorWithRetry(mc, hide = false, maxAttempts = 3)
            if (err == null) {
                hideRestoredText = "forceHideCursor(false)=OK"
                hideRestoreOk = true
                forceHideActive = false
            } else {
                hideRestoredText = "ERROR:$err"
                hideRestoreOk = false
                // DEV.8: NEVER clear forceHideActive when forceHideCursor(false) failed!
            }
        }
        leaseSessionId = null
        leaseExpiresAtMs = 0L
        leaseHardStopAtMs = 0L
        cachedHybridNativeIcon = null
        hybridNativeIconCurrentlyApplied = false
        lastWatchdogNote = if (hideRestoreOk) "emergency_restored:$why" else "emergency_restore_failed:$why:$hideRestoredText"
        diag.appendLine("multiControlRestore=$hideRestoredText (forceHideActive=$forceHideActive)")

        val nativeReply = restoreLocked(why, forceRestore = true)
        diag.appendLine("nativePointerRestore=${nativeReply.code}: ${nativeReply.detail}")

        CursorFxPolicy.ServiceReply(
            ok = hideRestoreOk && nativeReply.ok,
            code = if (hideRestoreOk && nativeReply.ok) "EMERGENCY_RESTORED" else "EMERGENCY_RESTORE_PARTIAL",
            active = forceHideActive || activeSessionOwned,
            apiUsed = mc.methodSignature.ifBlank { nativeReply.apiUsed },
            binderStatus = binderAliveText(input.inputBinder),
            readbackAfter = nativeReply.readbackAfter,
            detail = "MultiControl=$hideRestoredText | Pointer=${nativeReply.code}",
            diagnostics = diag.toString().trimEnd(),
        ).encode()
    }

    /**
     * Ultra-fast single-Binder-call cursor frame sampler for Low Latency Cursor Engine.
     *
     * Returns `float[6]`:
     * - `[0]` = X coordinate (logical or physical)
     * - `[1]` = Y coordinate
     * - `[2]` = 1f if position valid, else 0f
     * - `[3]` = current Pointer Type ID (from listener if active, else throttled poll)
     * - `[4]` = pointer source (`2f`=listener, `1f`=poll, `0f`=unknown)
     * - `[5]` = 1f if `forceHideActive`, else 0f
     */
    /**
     * DEV.10/DEV.11 Passive Mouse Click & Physical Button Monitor (Shizuku UID 2000, group `input`):
     * - Opens ONLY real physical `/dev/input/event*` nodes that advertise `BTN_LEFT (272)` or `BTN_RIGHT (273)`
     *   in `/sys/class/input/eventN/device/capabilities/key`, explicitly skipping Multi Monitor's virtual
     *   `DexAdvanced Drag Reset` uinput device so synthetic RESET pulses never masquerade as user input.
     * - 100% passive: NEVER intercepts, delays, filters, consumes, or re-injects mouse events.
     * - Zero shell spawning, zero `dumpsys`, zero extra per-frame Binder calls.
     * - Runs ONLY while Click Highlight OR Multi-Display handoff drag tracking is enabled.
     */
    override fun setClickMonitorEnabled(enabled: Boolean, dexDisplayId: Int): Boolean = synchronized(clickLock) {
        clickMonitorEnabled.set(enabled)
        reconcileEvdevMonitorLocked()
    }

    override fun setMultiDisplayDragMonitorEnabled(enabled: Boolean): Boolean = synchronized(clickLock) {
        multiDisplayDragMonitorEnabled.set(enabled)
        reconcileEvdevMonitorLocked()
    }

    private fun reconcileEvdevMonitorLocked(): Boolean {
        val wantActive = clickMonitorEnabled.get() || multiDisplayDragMonitorEnabled.get()
        if (!wantActive) {
            stopClickMonitorLocked()
            return true
        }
        scanAndAttachMouseEvdevDevicesLocked()
        if (clickRescanTask == null) {
            // Lightweight 4s hotplug check (pure filename listing, zero Binder/shell calls) to pick up
            // Bluetooth/USB mice connected after CursorFX started.
            clickRescanTask = scheduler.scheduleAtFixedRate(
                {
                    if (clickMonitorEnabled.get() || multiDisplayDragMonitorEnabled.get()) {
                        synchronized(clickLock) {
                            if (clickMonitorEnabled.get() || multiDisplayDragMonitorEnabled.get()) {
                                scanAndAttachMouseEvdevDevicesLocked()
                            }
                        }
                    }
                },
                4_000L,
                4_000L,
                TimeUnit.MILLISECONDS,
            )
        }
        return activeEvdevStreams.isNotEmpty()
    }

    private fun stopClickMonitorLocked() {
        clickMonitorEnabled.set(false)
        multiDisplayDragMonitorEnabled.set(false)
        physicalLeftButtonDown.set(false)
        clickRescanTask?.cancel(false)
        clickRescanTask = null
        for ((_, stream) in activeEvdevStreams) {
            runCatching { stream.close() }
        }
        activeEvdevStreams.clear()
        for ((_, thread) in activeEvdevThreads) {
            runCatching { thread.interrupt() }
        }
        activeEvdevThreads.clear()
    }

    private fun scanAndAttachMouseEvdevDevicesLocked() {
        val sysInputDir = File("/sys/class/input")
        val nodes = runCatching { sysInputDir.listFiles() }.getOrNull() ?: return
        val is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        val wordBits = if (is64Bit) 64 else 32
        val structSize = if (is64Bit) 24 else 16

        for (node in nodes) {
            val name = node.name
            if (!name.startsWith("event")) continue
            val devPath = "/dev/input/$name"
            if (activeEvdevStreams.containsKey(devPath)) continue

            val devName = runCatching { File(node, "device/name").readText() }.getOrNull()
            if (CursorClickHighlight.EvdevMouseParser.isVirtualDragResetDevice(devName)) continue

            val capsFile = File(node, "device/capabilities/key")
            val capsHex = runCatching { capsFile.readText() }.getOrNull() ?: continue
            if (!CursorClickHighlight.EvdevMouseParser.hasMouseButtonsCapability(capsHex, wordBits)) continue

            val stream = runCatching { FileInputStream(File(devPath)) }.getOrNull() ?: continue
            activeEvdevStreams[devPath] = stream
            val readerThread = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                    val buf = ByteArray(structSize * 8)
                    var carry = 0
                    try {
                        while ((clickMonitorEnabled.get() || multiDisplayDragMonitorEnabled.get()) && !Thread.currentThread().isInterrupted) {
                            val n = stream.read(buf, carry, buf.size - carry)
                            if (n <= 0) break
                            val total = carry + n
                            var pos = 0
                            while (pos + structSize <= total) {
                                val keyEv = if (is64Bit) {
                                    CursorClickHighlight.EvdevMouseParser.parseKeyEvent64(buf, pos)
                                } else {
                                    CursorClickHighlight.EvdevMouseParser.parseKeyEvent32(buf, pos)
                                }
                                if (keyEv != null) {
                                    when (keyEv.button) {
                                        CursorClickHighlight.ClickButton.LEFT -> {
                                            physicalLeftButtonDown.set(keyEv.pressed)
                                            if (keyEv.pressed && clickMonitorEnabled.get()) {
                                                leftClickCounter.updateAndGet { (it + 1) % CursorClickHighlight.COUNTER_WRAP_MODULO }
                                            }
                                        }
                                        CursorClickHighlight.ClickButton.RIGHT -> {
                                            if (keyEv.pressed && clickMonitorEnabled.get()) {
                                                rightClickCounter.updateAndGet { (it + 1) % CursorClickHighlight.COUNTER_WRAP_MODULO }
                                            }
                                        }
                                    }
                                }
                                pos += structSize
                            }
                            carry = total - pos
                            if (carry > 0 && pos > 0) {
                                System.arraycopy(buf, pos, buf, 0, carry)
                            }
                        }
                    } catch (_: Throwable) {
                        // Device unplugged or closed on stopClickMonitorLocked()
                    } finally {
                        runCatching { stream.close() }
                        activeEvdevStreams.remove(devPath, stream)
                        activeEvdevThreads.remove(devPath)
                        if (activeEvdevStreams.isEmpty()) {
                            physicalLeftButtonDown.set(false)
                        }
                    }
                },
                "cursorfx_evdev_$name",
            ).apply {
                isDaemon = true
                start()
            }
            activeEvdevThreads[devPath] = readerThread
        }
    }

    /**
     * DEV.11 Live Samsung `DisplayTopology` reader via reflection (`IDisplayManager.getDisplayTopology()`,
     * verified on Android 17 / One UI 9). Zero hardcoded display IDs, resolutions, or offsets.
     * Also refreshes [cachedTopologyDisplayIds] for zero-overhead in-process multi-display pointer discovery.
     */
    override fun readDisplayTopology(): String {
        val tiles = readDisplayTopologyTilesReflection()
        cachedTopologyDisplayIds = tiles.map { it.displayId }.toIntArray()
        return MultiDisplayHandoff.TopologySnapshot.encode(tiles)
    }

    private fun readDisplayTopologyTilesReflection(): List<MultiDisplayHandoff.TopologyTile> = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "display") as? IBinder ?: return emptyList()
        val dm = Class.forName("android.hardware.display.IDisplayManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return emptyList()
        val topology = dm.javaClass.getMethod("getDisplayTopology").invoke(dm) ?: return emptyList()
        val root = topology.javaClass.getMethod("getRoot").invoke(topology) ?: return emptyList()
        val out = ArrayList<MultiDisplayHandoff.TopologyTile>(4)
        val seen = HashSet<Int>(8)

        fun visit(node: Any, parent: MultiDisplayHandoff.TopologyTile?) {
            if (out.size >= 32) return
            val id = (node.javaClass.getMethod("getDisplayId").invoke(node) as? Int) ?: return
            if (!seen.add(id)) return
            val w = (node.javaClass.getMethod("getWidth").invoke(node) as? Number)?.toFloat() ?: return
            val h = (node.javaClass.getMethod("getHeight").invoke(node) as? Number)?.toFloat() ?: return
            if (!w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) return
            val tile = if (parent == null) {
                MultiDisplayHandoff.TopologyTile(id, 0f, 0f, w, h)
            } else {
                val offset = (node.javaClass.getMethod("getOffset").invoke(node) as? Number)?.toFloat() ?: 0f
                val pos = (node.javaClass.getMethod("getPosition").invoke(node) as? Int) ?: 2
                when (pos) {
                    0 -> MultiDisplayHandoff.TopologyTile(id, parent.xDp - w, parent.yDp + offset, w, h)
                    1 -> MultiDisplayHandoff.TopologyTile(id, parent.xDp + offset, parent.yDp - h, w, h)
                    2 -> MultiDisplayHandoff.TopologyTile(id, parent.rightDp, parent.yDp + offset, w, h)
                    3 -> MultiDisplayHandoff.TopologyTile(id, parent.xDp + offset, parent.bottomDp, w, h)
                    else -> MultiDisplayHandoff.TopologyTile(id, parent.rightDp, parent.yDp + offset, w, h)
                }
            }
            out.add(tile)
            val children = node.javaClass.getMethod("getChildren").invoke(node) as? List<*> ?: return
            for (child in children) {
                if (child != null) visit(child, tile)
            }
        }

        visit(root, null)
        out
    }.getOrDefault(emptyList())

    /** Updates active lease target display ID atomically during Multi-Display Cursor Handoff. */
    override fun updateFullOverlayLeaseDisplay(sessionId: String?, newDexDisplayId: Int): Boolean = synchronized(lock) {
        if (sessionId.isNullOrBlank() || leaseSessionId != sessionId || newDexDisplayId <= 0) {
            return@synchronized false
        }
        leaseDexDisplayId = newDexDisplayId
        cachedHybridNativeDexDisplayId = newDexDisplayId
        lastWatchdogNote = "handoff_display(d$newDexDisplayId)"
        true
    }

    /**
     * DEV.11 Ultra-fast transition-only `forceHideCursor(!nativeVisible)` for Multi-Display Cursor Handoff.
     * Executes in a single Binder call (<0.5ms) without performing slow custom-bitmap readback on the
     * latency-critical display boundary crossing so Samsung `PointerChoreographer` unblocks immediately.
     */
    override fun setHandoffNativeVisible(sessionId: String?, nativeVisible: Boolean): Boolean = synchronized(lock) {
        if (sessionId.isNullOrBlank() || leaseSessionId != sessionId) {
            return@synchronized false
        }
        val targetHide = !nativeVisible
        if (forceHideActive == targetHide) {
            return@synchronized true
        }
        val mc = resolveMultiControlHandles(StringBuilder())
        if (!mc.available) return@synchronized false

        val err = invokeForceHideCursorWithRetry(mc, hide = targetHide, maxAttempts = if (targetHide) 1 else 3)
        if (err != null) {
            lastWatchdogNote = "handoff_vis_err:$err"
            return@synchronized false
        }
        forceHideActive = targetHide
        forceHideRuntimeVerified = true
        if (targetHide && hybridNativeIconCurrentlyApplied) {
            restoreHybridNativeIconSilentlyLocked()
        }
        lastWatchdogNote = if (nativeVisible) "healthy(handoff_native_visible)" else "healthy(overlay_active)"
        true
    }

    /**
     * Single-call ultra-fast multi-display frame sample returning `float[11]`:
     * - `[0]` = x, `[1]` = y, `[2]` = 1f if valid position else 0f
     * - `[3]` = current Pointer Type ID (from listener if active, else throttled poll)
     * - `[4]` = pointer source (`2f`=listener, `1f`=poll, `0f`=unknown)
     * - `[5]` = 1f if `forceHideActive`, else 0f
     * - `[6]` = passive left-click wrapping counter (DEV.10, zero extra Binder calls)
     * - `[7]` = passive right-click wrapping counter (DEV.10, zero extra Binder calls)
     * - `[8]` = 1f if passive click monitor is actively reading mouse device(s), else 0f
     * - `[9]` = actual pointer display ID (`>= 0`, real `IInputManager` display owning pointer, or `-1f`)
     * - `[10]` = physical `BTN_LEFT` state (`1f`=DOWN, `0f`=UP, `-1f`=UNKNOWN)
     *
     * Hot-path guarantee: in steady state (`probeOtherDisplays == false` and cursor on `requestedDisplayId`),
     * executes the EXACT same single `IInputManager.getCursorPositionInLogicalDisplay(requestedDisplayId)`
     * call as DEV.10 (zero extra Binder or reflection overhead).
     */
    override fun readCursorFrameMultiDisplayFast(
        requestedDisplayId: Int,
        usePhysical: Boolean,
        probeOtherDisplays: Boolean,
    ): FloatArray {
        ensureFastInputHandles()
        val leftClicks = leftClickCounter.get().toFloat()
        val rightClicks = rightClickCounter.get().toFloat()
        val evdevOpen = activeEvdevStreams.isNotEmpty()
        val clickMon = if (clickMonitorEnabled.get() && evdevOpen) 1f else 0f
        val leftBtnState = if (evdevOpen) {
            if (physicalLeftButtonDown.get()) 1f else 0f
        } else {
            -1f
        }
        val manager = cachedInputManager ?: return floatArrayOf(
            0f, 0f, 0f, 1000f, 0f, if (forceHideActive) 1f else 0f,
            leftClicks, rightClicks, clickMon, -1f, leftBtnState,
        )
        val displayArg = if (requestedDisplayId >= 0) requestedDisplayId else 0

        val posMethod = if (usePhysical && cachedPhysicalPosMethod != null) cachedPhysicalPosMethod else cachedLogicalPosMethod
        val takesId = if (usePhysical && cachedPhysicalPosMethod != null) cachedPhysicalTakesId else cachedLogicalTakesId

        var x = 0f
        var y = 0f
        var valid = 0f
        var actualDisplayId = -1

        fun readPosOn(targetDispId: Int): Boolean {
            if (posMethod == null) return false
            return try {
                val raw = if (takesId) posMethod.invoke(manager, targetDispId) else posMethod.invoke(manager)
                when (raw) {
                    is PointF -> if (raw.x.isFinite() && raw.y.isFinite() && !(raw.x < 0f && raw.y < 0f)) {
                        x = raw.x; y = raw.y; valid = 1f; actualDisplayId = targetDispId
                        true
                    } else false
                    is FloatArray -> if (raw.size >= 2 && raw[0].isFinite() && raw[1].isFinite() && !(raw[0] < 0f && raw[1] < 0f)) {
                        x = raw[0]; y = raw[1]; valid = 1f; actualDisplayId = targetDispId
                        true
                    } else false
                    else -> false
                }
            } catch (_: Throwable) {
                invalidateFastHandlesIfDead()
                false
            }
        }

        val topoIds = cachedTopologyDisplayIds
        if (probeOtherDisplays && takesId && topoIds.size >= 2) {
            // During active handoff, probe other topology displays first so any transition away from
            // `displayArg` is detected immediately even on firmwares that clamp old display coordinates.
            var foundOnOther = false
            for (otherId in topoIds) {
                if (otherId == displayArg) continue
                if (readPosOn(otherId)) {
                    foundOnOther = true
                    break
                }
            }
            if (!foundOnOther) {
                readPosOn(displayArg)
            }
        } else {
            val foundOnRequested = readPosOn(displayArg)
            if (!foundOnRequested && takesId && topoIds.size >= 2) {
                // Pointer left requestedDisplayId (e.g. via taskbar or sudden jump) -> discover actual display!
                for (otherId in topoIds) {
                    if (otherId == displayArg) continue
                    if (readPosOn(otherId)) break
                }
            }
        }

        // Pointer type: prefer live IPointerIconChangedListener value, with throttled fallback polling (~35ms)
        // when listener is absent or hasn't fired recently (validates behavior during forceHideCursor(true)).
        val nowMs = SystemClock.uptimeMillis()
        var ptrType = listenerPointerType
        var ptrSource = if (pointerListenerRegistered && listenerCallbackCount > 0L) 2f else 0f

        val needPoll = !pointerListenerRegistered || (nowMs - listenerLastCallbackMs > 250L && nowMs - lastPointerPollMs >= 35L)
        if (needPoll && nowMs - lastPointerPollMs >= 35L) {
            lastPointerPollMs = nowMs
            val ptMethod = cachedPointerTypeMethod
            if (ptMethod != null) {
                runCatching {
                    val rawType = if (cachedPointerTypeTakesArg) ptMethod.invoke(manager, activeToolType) else ptMethod.invoke(manager)
                    if (rawType is Int) {
                        polledPointerType = rawType
                    }
                }
            }
            if (!pointerListenerRegistered || listenerCallbackCount == 0L) {
                ptrType = polledPointerType
                ptrSource = 1f
            } else if (polledPointerType != listenerPointerType && (nowMs - listenerLastCallbackMs > 250L)) {
                // Reconcile if listener missed a transition during forceHideCursor(true).
                ptrType = polledPointerType
                ptrSource = 1f
            }
        } else if (ptrSource == 0f) {
            ptrType = polledPointerType
            ptrSource = 1f
        }

        return floatArrayOf(
            x, y, valid, ptrType.toFloat(), ptrSource, if (forceHideActive) 1f else 0f,
            leftClicks, rightClicks, clickMon, actualDisplayId.toFloat(), leftBtnState,
        )
    }

    override fun readCursorFrameFast(dexDisplayId: Int, usePhysical: Boolean): FloatArray =
        readCursorFrameMultiDisplayFast(dexDisplayId, usePhysical, probeOtherDisplays = false)

    override fun readCursorPositionFast(dexDisplayId: Int): FloatArray {
        val frame = readCursorFrameFast(dexDisplayId, usePhysical = false)
        return floatArrayOf(frame[0], frame[1], frame[2])
    }

    /**
     * DEV.4 Coordinate Calibration Debug helper: reads BOTH `getCursorPositionInLogicalDisplay`
     * AND `getCursorPositionInPhysicalDisplay` in a single Binder call.
     * Only invoked when Calibration Debug Mode is explicitly enabled (zero overhead when off).
     *
     * Returns `float[6]`: `[logicalX, logicalY, logicalValid, physicalX, physicalY, physicalValid]`.
     */
    override fun readDualCursorCoordsFast(dexDisplayId: Int): FloatArray {
        ensureFastInputHandles()
        val manager = cachedInputManager ?: return floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f)
        val displayArg = if (dexDisplayId >= 0) dexDisplayId else 0
        var lx = 0f; var ly = 0f; var lValid = 0f
        var px = 0f; var py = 0f; var pValid = 0f

        fun readOne(method: Method?, takesId: Boolean): Triple<Float, Float, Float> {
            if (method == null) return Triple(0f, 0f, 0f)
            return try {
                val raw = if (takesId) method.invoke(manager, displayArg) else method.invoke(manager)
                when (raw) {
                    is PointF -> if (raw.x.isFinite() && raw.y.isFinite() && !(raw.x < 0f && raw.y < 0f)) {
                        Triple(raw.x, raw.y, 1f)
                    } else Triple(0f, 0f, 0f)
                    is FloatArray -> if (raw.size >= 2 && raw[0].isFinite() && raw[1].isFinite() && !(raw[0] < 0f && raw[1] < 0f)) {
                        Triple(raw[0], raw[1], 1f)
                    } else Triple(0f, 0f, 0f)
                    else -> Triple(0f, 0f, 0f)
                }
            } catch (_: Throwable) {
                invalidateFastHandlesIfDead()
                Triple(0f, 0f, 0f)
            }
        }

        val l = readOne(cachedLogicalPosMethod, cachedLogicalTakesId)
        lx = l.first; ly = l.second; lValid = l.third
        val p = readOne(cachedPhysicalPosMethod, cachedPhysicalTakesId)
        px = p.first; py = p.second; pValid = p.third
        return floatArrayOf(lx, ly, lValid, px, py, pValid)
    }

    // ---- Native Mode Apply & Restore (DEV.1/DEV.2 preserved cleanly) ----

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

        val customIcon: PointerIcon = try {
            PointerIcon.create(
                bitmap,
                hotspotX.coerceIn(0f, (bitmap.width - 1).toFloat()),
                hotspotY.coerceIn(0f, (bitmap.height - 1).toFloat()),
            )
        } catch (t: Throwable) {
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
            return@synchronized CursorFxPolicy.ServiceReply(ok = false, code = "ANI_EMPTY", detail = "Empty ANI payload").encode()
        }

        val handles = resolveInputHandles(diag)
        if (handles.inputManager == null || handles.inputBinder == null) {
            return@synchronized CursorFxPolicy.ServiceReply(ok = false, code = "NO_INPUT_MANAGER", detail = "Unable to bind IInputManager").encode()
        }

        val appearance = runCatching {
            if (appearanceJson.isNullOrBlank()) CursorAppearanceConfig()
            else CursorAppearanceConfig.fromJson(JSONObject(appearanceJson))
        }.getOrElse { CursorAppearanceConfig() }.clamped()

        val decodedAni = try {
            WindowsAniDecoder.decode(aniBytes, preferredSizePx = appearance.sizePx)
        } catch (t: Throwable) {
            return@synchronized CursorFxPolicy.ServiceReply(ok = false, code = "ANI_DECODE_ERROR", detail = formatThrowable(t)).encode()
        }

        val frameIcons = mutableListOf<PointerIcon>()
        var firstW = 64
        var firstH = 64
        try {
            decodedAni.frames.forEachIndexed { index, frame ->
                val rendered = CursorBitmapFactory.renderCursor(appearance.copy(sourceKind = CursorSourceKind.IMPORTED_ANI), frame.bitmap)
                if (index == 0) {
                    firstW = rendered.bitmap.width
                    firstH = rendered.bitmap.height
                }
                frameIcons.add(PointerIcon.create(rendered.bitmap, rendered.hotspotX, rendered.hotspotY))
            }
        } catch (t: Throwable) {
            decodedAni.recycle()
            return@synchronized CursorFxPolicy.ServiceReply(ok = false, code = "ANI_FRAME_ERROR", detail = formatThrowable(t)).encode()
        } finally {
            decodedAni.recycle()
        }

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
        if (!baseReply.ok) return@synchronized baseReply.encode()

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
            return@synchronized baseReply.copy(
                code = "ANI_APPLIED_ANIMATING",
                detail = "Animated .ani cursor running (${frameIcons.size} frames, capped ${appearance.aniMaxFps} FPS).",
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
            code = when {
                forceHideActive -> "FULL_OVERLAY_ACTIVE"
                activeSessionOwned -> "ACTIVE"
                else -> "IDLE"
            },
            active = activeSessionOwned || forceHideActive,
            apiUsed = activeApiUsed,
            binderStatus = binderAliveText(handles.inputBinder),
            readbackAfter = "default=${defaultRes.snapshot.formatShort()} | forced=${forcedRes.snapshot.formatShort()} | forceHide=$forceHideActive",
            bitmapVerified = activeSessionOwned && (defaultRes.snapshot.equalsExpected == true || defaultRes.snapshot.isCustomBitmap()),
            cursorPos = readCursorPositionFormatted(handles, activeDexDisplayId),
            remainingMs = remainingMsLocked(),
            detail = "watchdog=$lastWatchdogNote | lastEvent=$lastEventNote",
            diagnostics = "forceHide=$forceHideActive\nwatchdog=$lastWatchdogNote\nrenewals=$leaseRenewalCount\nrecoveries=$watchdogRecoveryCount\nlistener=$pointerListenerRegistered($listenerCallbackCount)",
        ).encode()
    }

    override fun destroy() {
        synchronized(clickLock) {
            stopClickMonitorLocked()
        }
        synchronized(lock) {
            cancelTimedHideTestLocked()
            stopAniPlaybackLocked()
            if (forceHideActive || leaseSessionId != null) {
                runCatching { endFullOverlayLeaseLocked(leaseSessionId, "service_destroy") }
            }
            if (activeSessionOwned) {
                runCatching { restoreLocked("service_destroy", forceRestore = false) }
            }
            cancelFailsafesLocked()
            detachClientDeathWatcherLocked()
        }
        runCatching { scheduler.shutdownNow() }
        runCatching { dumpDrainExecutor.shutdownNow() }
        exitProcess(0)
    }

    // ---- Lease Watchdog & MultiControl Internals ----

    private fun endFullOverlayLeaseLocked(sessionId: String?, reason: String): CursorFxPolicy.ServiceReply {
        // Ignore stale sessionId unless null (wildcard recovery)
        if (sessionId != null && leaseSessionId != null && sessionId != leaseSessionId) {
            return CursorFxPolicy.ServiceReply(
                ok = true,
                code = "STALE_SESSION_IGNORED",
                active = forceHideActive,
                detail = "Ignored end request for stale session $sessionId (active=$leaseSessionId).",
            )
        }
        stopLeaseWatchdogLocked()
        detachLeaseClientDeathWatcherLocked()

        val diag = StringBuilder()
        val input = resolveInputHandles(diag)
        unregisterPointerListenerLocked(input)

        val mc = resolveMultiControlHandles(diag)
        var restoreErr: String? = null
        if (forceHideActive) {
            if (mc.available) {
                restoreErr = invokeForceHideCursorWithRetry(mc, hide = false, maxAttempts = 3)
                if (restoreErr == null) {
                    forceHideActive = false
                }
            } else {
                restoreErr = "IMultiControlManager unavailable while forceHideActive=true"
            }
        }
        leaseSessionId = null
        leaseExpiresAtMs = 0L
        leaseHardStopAtMs = 0L
        cachedHybridNativeIcon = null
        hybridNativeIconCurrentlyApplied = false
        // DEV.5/DEV.8 Hybrid: also restore the cached Native Bitmap PointerIcon baseline if owned by our session.
        if (activeSessionOwned) {
            runCatching { restoreLocked("hybrid_end:$reason", forceRestore = false) }
        }
        lastWatchdogNote = if (restoreErr == null) "restored:$reason" else "restore_err:$reason:$restoreErr"
        lastEventNote = "full_overlay_ended:$reason"

        return CursorFxPolicy.ServiceReply(
            ok = restoreErr == null,
            code = if (restoreErr == null) "FULL_OVERLAY_RESTORED" else "FORCE_SHOW_FAILED",
            active = forceHideActive || activeSessionOwned,
            apiUsed = mc.methodSignature,
            binderStatus = binderAliveText(mc.binder),
            detail = if (restoreErr == null) "forceHideCursor(false) restored ($reason)." else restoreErr,
            diagnostics = diag.toString().trimEnd(),
        )
    }

    private fun startLeaseWatchdogLocked() {
        stopLeaseWatchdogLocked()
        leaseWatchdogTask = scheduler.scheduleAtFixedRate(
            {
                synchronized(lock) {
                    if (leaseSessionId == null) {
                        stopLeaseWatchdogLocked()
                        return@synchronized
                    }
                    val now = SystemClock.elapsedRealtime()
                    val expired = now > leaseExpiresAtMs
                    val hardExceeded = leaseHardStopAtMs > 0L && now >= leaseHardStopAtMs
                    val primaryGone = leaseDexDisplayId > 0 && !isDisplayPresent(leaseDexDisplayId)
                    val dexGone = if (primaryGone) {
                        val otherAlive = cachedTopologyDisplayIds.any { id ->
                            id > 0 && id != leaseDexDisplayId && isDisplayPresent(id)
                        }
                        !otherAlive
                    } else {
                        false
                    }
                    if (expired || hardExceeded || dexGone) {
                        val cause = when {
                            dexGone -> "watchdog_dex_disconnected"
                            hardExceeded -> "watchdog_hard_timeout"
                            else -> "watchdog_lease_expired"
                        }
                        watchdogRecoveryCount++
                        runCatching { endFullOverlayLeaseLocked(leaseSessionId, cause) }
                    }
                }
            },
            500L,
            500L,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun stopLeaseWatchdogLocked() {
        leaseWatchdogTask?.cancel(false)
        leaseWatchdogTask = null
    }

    private fun cancelTimedHideTestLocked() {
        timedHideTestTask?.cancel(false)
        timedHideTestTask = null
    }

    private fun attachLeaseClientDeathWatcherLocked(token: IBinder?, sid: String) {
        detachLeaseClientDeathWatcherLocked()
        if (token == null) return
        val recipient = IBinder.DeathRecipient {
            synchronized(lock) {
                if (leaseSessionId == sid) {
                    watchdogRecoveryCount++
                    runCatching { endFullOverlayLeaseLocked(sid, "watchdog_client_died") }
                }
            }
        }
        if (runCatching { token.linkToDeath(recipient, 0) }.isSuccess) {
            leaseClientToken = token
            leaseClientDeathRecipient = recipient
        }
    }

    private fun detachLeaseClientDeathWatcherLocked() {
        val token = leaseClientToken
        val recipient = leaseClientDeathRecipient
        if (token != null && recipient != null) {
            runCatching { token.unlinkToDeath(recipient, 0) }
        }
        leaseClientToken = null
        leaseClientDeathRecipient = null
    }

    // ---- Dynamic IPointerIconChangedListener (Reflection-verified, zero hardcoded transaction) ----

    private fun registerPointerListenerLocked(handles: InputHandles): String {
        if (pointerListenerRegistered) return "already_registered"
        val manager = handles.inputManager ?: return "no_input_manager"
        val regMethod = findRegisterListenerMethod(handles) ?: return "method_not_found"
        val listenerIface = regMethod.parameterTypes.firstOrNull() ?: return "no_param_type"
        if (!listenerIface.isInterface) return "param_not_interface(${listenerIface.name})"

        return try {
            val stubClass = Class.forName("${listenerIface.name}\$Stub")
            val descriptor = runCatching {
                stubClass.getDeclaredField("DESCRIPTOR").apply { isAccessible = true }.get(null) as? String
            }.getOrNull() ?: listenerIface.name
            val txCode = runCatching {
                stubClass.declaredFields
                    .firstOrNull { it.name.contains("onPointerIconChanged", ignoreCase = true) && it.type == Int::class.javaPrimitiveType }
                    ?.apply { isAccessible = true }
                    ?.getInt(null)
            }.getOrNull() ?: return "stub_tx_not_found"

            val binderStub = object : Binder() {
                init {
                    attachInterface(null, descriptor)
                }

                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == txCode) {
                        runCatching {
                            data.enforceInterface(descriptor)
                            val newType = data.readInt()
                            listenerPointerType = newType
                            listenerLastCallbackMs = SystemClock.uptimeMillis()
                            listenerCallbackCount++
                        }
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }

            val proxy = Proxy.newProxyInstance(
                listenerIface.classLoader,
                arrayOf(listenerIface),
            ) { _, method, _ ->
                when (method.name) {
                    "asBinder" -> binderStub
                    "toString" -> "CursorFxPointerListenerProxy"
                    "hashCode" -> System.identityHashCode(binderStub)
                    "equals" -> false
                    else -> null
                }
            }

            regMethod.isAccessible = true
            regMethod.invoke(manager, proxy)
            pointerListenerProxy = proxy
            pointerListenerRegistered = true
            "OK(tx=$txCode,desc=$descriptor)"
        } catch (t: Throwable) {
            "FAILED(${formatThrowable(unwrapThrowable(t))})"
        }
    }

    private fun unregisterPointerListenerLocked(handles: InputHandles) {
        val proxy = pointerListenerProxy ?: return
        pointerListenerProxy = null
        pointerListenerRegistered = false
        val manager = handles.inputManager ?: return
        val unregMethod = ((handles.inputInterface?.methods ?: emptyArray()) + manager.javaClass.methods)
            .firstOrNull { it.name == "unregisterPointerIconChangedListener" && it.parameterCount == 1 }
            ?: return
        runCatching {
            unregMethod.isAccessible = true
            unregMethod.invoke(manager, proxy)
        }
    }

    // ---- MultiControl Reflection Helpers ----

    private data class MultiControlHandles(
        val binder: IBinder?,
        val descriptor: String,
        val ifaceClass: Class<*>?,
        val manager: Any?,
        val forceHideMethod: Method?,
        val methodSignature: String,
    ) {
        val available: Boolean get() = binder != null && binder.isBinderAlive && manager != null && forceHideMethod != null
    }

    private fun resolveMultiControlHandles(diag: StringBuilder): MultiControlHandles {
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "multicontrol") as? IBinder
                ?: return MultiControlHandles(null, "", null, null, null, "")
            val descriptor = runCatching { binder.interfaceDescriptor.orEmpty() }.getOrDefault("")
            if (descriptor != "com.samsung.android.multicontrol.IMultiControlManager") {
                diag.appendLine("multicontrol unexpected descriptor: '$descriptor'")
                return MultiControlHandles(binder, descriptor, null, null, null, "")
            }
            val iface = Class.forName("com.samsung.android.multicontrol.IMultiControlManager")
            val stub = Class.forName("com.samsung.android.multicontrol.IMultiControlManager\$Stub")
            val manager = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val method = CursorFxPolicy.selectMethod(
                methods = iface.methods + (manager?.javaClass?.methods ?: emptyArray()),
                name = "forceHideCursor",
                preferredParamTypeNames = listOf(listOf("boolean")),
                requireStatic = false,
            )
            val sig = method?.let { formatSignature("IMultiControlManager", it) }.orEmpty()
            MultiControlHandles(binder, descriptor, iface, manager, method, sig)
        } catch (t: Throwable) {
            diag.appendLine("resolveMultiControlHandles error: ${formatThrowable(unwrapThrowable(t))}")
            MultiControlHandles(null, "", null, null, null, "")
        }
    }

    private fun invokeForceHideCursor(mc: MultiControlHandles, hide: Boolean): String? {
        val manager = mc.manager ?: return "IMultiControlManager unavailable"
        val method = mc.forceHideMethod ?: return "forceHideCursor(boolean) method unavailable"
        return try {
            method.isAccessible = true
            method.invoke(manager, hide)
            null
        } catch (t: Throwable) {
            formatThrowable(unwrapThrowable(t))
        }
    }

    /**
     * Bounded retry with short backoff for critical native-reveal (`hide = false`) calls so a
     * transient Binder glitch never leaves the Samsung cursor permanently hidden. Never loops infinitely.
     */
    private fun invokeForceHideCursorWithRetry(
        mc: MultiControlHandles,
        hide: Boolean,
        maxAttempts: Int = 3,
    ): String? {
        val attempts = maxAttempts.coerceIn(1, 4)
        var currentHandles = mc
        var lastErr: String? = null
        for (i in 0 until attempts) {
            val err = invokeForceHideCursor(currentHandles, hide)
            if (err == null) return null
            lastErr = err
            if (i + 1 < attempts) {
                val backoffMs = if (i == 0) 40L else 100L
                runCatching { Thread.sleep(backoffMs) }
                currentHandles = resolveMultiControlHandles(StringBuilder())
                if (!currentHandles.available) break
            }
        }
        return lastErr
    }

    private fun inspectMultiControlConflict(mc: MultiControlHandles): String {
        val manager = mc.manager ?: return "service_unavailable"
        return runCatching {
            val parts = mutableListOf<String>()
            val isAllowed = manager.javaClass.methods.firstOrNull { it.name == "isAllowed" && it.parameterCount == 0 }
            if (isAllowed != null) {
                parts.add("isAllowed=${runCatching { isAllowed.invoke(manager) }.getOrElse { "err" }}")
            }
            val proto = manager.javaClass.methods.firstOrNull { it.name == "getProtocolVersion" && it.parameterCount == 0 }
            if (proto != null) {
                parts.add("proto=${runCatching { proto.invoke(manager) }.getOrElse { "err" }}")
            }
            parts.joinToString(",").ifBlank { "none_detected" }
        }.getOrDefault("unknown")
    }

    // ---- Native PointerIcon Apply / ANI / Restore Helpers ----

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
            return CursorFxPolicy.ServiceReply(ok = false, code = "PARCELABLE_ERROR", detail = parcelCheck, diagnostics = diag.toString().trimEnd())
        }

        val defaultBefore = readPointerIcon(handles, isForced = false, toolType = effectiveToolType, expected = appliedCustomIcon)
        val forcedBefore = readPointerIcon(handles, isForced = true, toolType = effectiveToolType, expected = appliedCustomIcon)
        val beforeSummary = "default=${defaultBefore.snapshot.formatShort()} | forced=${forcedBefore.snapshot.formatShort()}"

        when (
            val guard = CursorFxPolicy.evaluateOverwriteGuard(
                defaultBefore = defaultBefore.snapshot,
                forcedBefore = forcedBefore.snapshot,
                alreadyOwnedByUs = activeSessionOwned,
            )
        ) {
            is CursorFxPolicy.GuardDecision.Block -> {
                return CursorFxPolicy.ServiceReply(
                    ok = false,
                    code = guard.reasonCode,
                    active = activeSessionOwned,
                    binderStatus = binderAliveText(handles.inputBinder),
                    readbackBefore = beforeSummary,
                    detail = guard.detail,
                    diagnostics = diag.toString().trimEnd(),
                )
            }
            CursorFxPolicy.GuardDecision.Allow -> Unit
        }

        if (!savedBaselineCaptured) {
            savedBaselineIcon = defaultBefore.rawIcon
            savedBaselineDefault = defaultBefore.snapshot
            savedBaselineForced = forcedBefore.snapshot
            savedBaselineCaptured = true
        }

        var appliedOk = false
        var apiUsed = ""
        var applyErrorCode = "APPLY_FAILED"
        var lastErrorDetail = ""
        var afterDefault = defaultBefore
        var afterForced = forcedBefore

        val semAttempt = trySemSetDefaultPointerIcon(effectiveToolType, customIcon)
        if (semAttempt.invokedOk) {
            afterDefault = readPointerIcon(handles, isForced = false, toolType = effectiveToolType, expected = customIcon)
            afterForced = readPointerIcon(handles, isForced = true, toolType = effectiveToolType, expected = customIcon)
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
            if (binderAttempt.invokedOk) {
                afterDefault = readPointerIcon(handles, isForced = false, toolType = effectiveToolType, expected = customIcon)
                afterForced = readPointerIcon(handles, isForced = true, toolType = effectiveToolType, expected = customIcon)
                appliedOk = true
                apiUsed = binderAttempt.signature
            } else if (semAttempt.invokedOk) {
                appliedOk = true
                apiUsed = semAttempt.signature
            } else {
                applyErrorCode = binderAttempt.errorCode
                lastErrorDetail = "${semAttempt.summary} | ${binderAttempt.summary}"
            }
        }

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
                binderStatus = binderAliveText(handles.inputBinder),
                readbackBefore = beforeSummary,
                readbackAfter = afterSummary,
                detail = lastErrorDetail,
                diagnostics = diag.toString().trimEnd(),
            )
        }

        activeSessionOwned = true
        nativeBitmapRuntimeVerified = true
        activeToolType = effectiveToolType
        activeDexDisplayId = dexDisplayId
        activeApiUsed = apiUsed
        appliedCustomIcon = customIcon
        lastEventNote = "applied:$apiUsed"

        attachClientDeathWatcherLocked(clientToken)
        scheduleFailsafesLocked(effectiveTimeoutMs, dexDisplayId)

        return CursorFxPolicy.ServiceReply(
            ok = true,
            code = if (bitmapVerified) "APPLIED_VERIFIED" else "APPLIED_UNVERIFIED_READBACK",
            active = true,
            apiUsed = apiUsed,
            binderStatus = binderAliveText(handles.inputBinder),
            readbackBefore = beforeSummary,
            readbackAfter = afterSummary,
            bitmapVerified = bitmapVerified,
            cursorPos = readCursorPositionFormatted(handles, dexDisplayId),
            remainingMs = remainingMsLocked(),
            detail = "Applied via $apiUsed ($afterSummary).",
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
                        val nextIcon = icons[stepIndices[stepPos].coerceIn(0, icons.lastIndex)]
                        val outcome = if (preferSem) {
                            trySemSetDefaultPointerIcon(toolType, nextIcon)
                        } else {
                            tryInputManagerSetDefaultPointerIcon(handles, toolType, nextIcon, forced = false)
                        }
                        if (outcome.invokedOk) {
                            consecutiveErrors = 0
                            appliedCustomIcon = nextIcon
                            scheduleNext(WindowsAniDecoder.systemStepDurationMs(stepDurationsMs[stepPos], maxFps))
                        } else {
                            consecutiveErrors++
                            if (consecutiveErrors >= 3) {
                                aniFallbackNote = "FALLBACK_STATIC: ${outcome.summary}"
                                val fallback = icons.first()
                                if (preferSem) trySemSetDefaultPointerIcon(toolType, fallback)
                                else tryInputManagerSetDefaultPointerIcon(handles, toolType, fallback, forced = false)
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
        scheduleNext(WindowsAniDecoder.systemStepDurationMs(stepDurationsMs.first(), maxFps))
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
        val handles = resolveInputHandles(diag)
        if (handles.inputManager == null || handles.inputBinder == null) {
            activeSessionOwned = false
            return CursorFxPolicy.ServiceReply(ok = false, code = "NO_INPUT_MANAGER", detail = "No IInputManager during restore ($reason)")
        }

        val currentDefault = readPointerIcon(handles, isForced = false, toolType = activeToolType, expected = appliedCustomIcon)
        val currentForced = readPointerIcon(handles, isForced = true, toolType = activeToolType, expected = appliedCustomIcon)
        val beforeSummary = "default=${currentDefault.snapshot.formatShort()} | forced=${currentForced.snapshot.formatShort()}"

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
                return CursorFxPolicy.ServiceReply(ok = true, code = "RESTORE_SKIPPED_EXTERNAL", readbackBefore = beforeSummary, readbackAfter = beforeSummary)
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
            for ((_, call) in attempts) {
                val res = call()
                if (res.invokedOk) {
                    afterDefault = readPointerIcon(handles, isForced = false, toolType = activeToolType, expected = appliedCustomIcon)
                    afterForced = readPointerIcon(handles, isForced = true, toolType = activeToolType, expected = appliedCustomIcon)
                    if (!afterDefault.snapshot.isCustomBitmap() && afterDefault.snapshot.equalsExpected != true) {
                        restored = true
                        restoreApi = "${res.signature}($candidateLabel)"
                        break
                    }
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
            detail = if (restored) "Restored Samsung cursor ($reason)." else lastError,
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
                        if (activeSessionOwned) runCatching { restoreLocked("auto_timeout", forceRestore = false) }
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
        autoRestoreTask?.cancel(false); autoRestoreTask = null
        dexWatchTask?.cancel(false); dexWatchTask = null
        activeExpiresAtElapsedMs = 0L
    }

    private fun attachClientDeathWatcherLocked(token: IBinder?) {
        detachClientDeathWatcherLocked()
        if (token == null) return
        val recipient = IBinder.DeathRecipient {
            synchronized(lock) {
                if (activeSessionOwned) runCatching { restoreLocked("client_or_shizuku_lost", forceRestore = false) }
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
        if (token != null && recipient != null) runCatching { token.unlinkToDeath(recipient, 0) }
        watchedClientToken = null
        watchedClientDeathRecipient = null
    }

    private fun remainingMsLocked(): Long {
        if (!activeSessionOwned || activeExpiresAtElapsedMs <= 0L) return 0L
        return (activeExpiresAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    // ---- InputManager Reflection Helpers ----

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

    private fun ensureFastInputHandles() {
        if (cachedInputManager != null && cachedInputBinder?.isBinderAlive == true && cachedLogicalPosMethod != null) return
        synchronized(fastLock) {
            if (cachedInputManager != null && cachedInputBinder?.isBinderAlive == true && cachedLogicalPosMethod != null) return
            val h = resolveInputHandles(StringBuilder())
            val mgr = h.inputManager ?: return
            cachedInputBinder = h.inputBinder
            cachedInputManager = mgr
            findPosMethod(h, physical = false)?.let { m ->
                m.isAccessible = true
                cachedLogicalPosMethod = m
                cachedLogicalTakesId = m.parameterCount == 1
            }
            findPosMethod(h, physical = true)?.let { m ->
                m.isAccessible = true
                cachedPhysicalPosMethod = m
                cachedPhysicalTakesId = m.parameterCount == 1
            }
            findPointerTypeMethod(h)?.let { m ->
                m.isAccessible = true
                cachedPointerTypeMethod = m
                cachedPointerTypeTakesArg = m.parameterCount == 1
            }
        }
    }

    private fun invalidateFastHandlesIfDead() {
        synchronized(fastLock) {
            if (cachedInputBinder?.isBinderAlive != true) {
                cachedInputBinder = null
                cachedInputManager = null
                cachedLogicalPosMethod = null
                cachedPhysicalPosMethod = null
                cachedPointerTypeMethod = null
            }
        }
    }

    private fun findPosMethod(h: InputHandles, physical: Boolean): Method? {
        val mgr = h.inputManager ?: return null
        val all = (h.inputInterface?.methods ?: emptyArray()) + mgr.javaClass.methods
        val name = if (physical) "getCursorPositionInPhysicalDisplay" else "getCursorPositionInLogicalDisplay"
        return CursorFxPolicy.selectMethod(all, name, listOf(listOf("int"), emptyList()), requireStatic = false)
    }

    private fun findPointerTypeMethod(h: InputHandles): Method? {
        val mgr = h.inputManager ?: return null
        val all = (h.inputInterface?.methods ?: emptyArray()) + mgr.javaClass.methods
        return CursorFxPolicy.selectMethod(all, "getPointerIconType", listOf(emptyList(), listOf("int")), requireStatic = false)
    }

    private fun findRegisterListenerMethod(h: InputHandles): Method? {
        val mgr = h.inputManager ?: return null
        val all = (h.inputInterface?.methods ?: emptyArray()) + mgr.javaClass.methods
        return all.firstOrNull { it.name == "registerPointerIconChangedListener" && it.parameterCount == 1 }
    }

    private fun queryPointerTypeDirect(h: InputHandles): Int {
        val mgr = h.inputManager ?: return Int.MIN_VALUE
        val m = findPointerTypeMethod(h) ?: return Int.MIN_VALUE
        return runCatching {
            m.isAccessible = true
            val res = if (m.parameterCount == 1) m.invoke(mgr, activeToolType) else m.invoke(mgr)
            res as? Int ?: Int.MIN_VALUE
        }.getOrDefault(Int.MIN_VALUE)
    }

    private fun readPointerIconTypeText(h: InputHandles): String {
        val v = queryPointerTypeDirect(h)
        return if (v == Int.MIN_VALUE) "unavailable" else "$v (${CursorRoleRegistry.describePointerType(v)})"
    }

    private fun resolveInputHandles(diag: StringBuilder): InputHandles {
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as? IBinder
                ?: return InputHandles(null, null, null)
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
        val method = CursorFxPolicy.selectMethod(
            methods = PointerIcon::class.java.declaredMethods + PointerIcon::class.java.methods,
            name = "semSetDefaultPointerIcon",
            preferredParamTypeNames = listOf(listOf("int", "android.view.PointerIcon"), listOf("int", "android.view.PointerIcon", "boolean")),
            requireStatic = true,
        ) ?: return InvokeOutcome(false, "PointerIcon.semSetDefaultPointerIcon", "REFLECTION_METHOD_NOT_FOUND", "not found")
        val sig = formatSignature("PointerIcon", method)
        return try {
            method.isAccessible = true
            if (method.parameterCount == 2) method.invoke(null, toolType, icon) else method.invoke(null, toolType, icon, false)
            InvokeOutcome(true, sig, "OK", "OK ($sig)")
        } catch (t: Throwable) {
            val c = unwrapThrowable(t)
            InvokeOutcome(false, sig, classifyErrorCode(c), "FAILED ($sig): ${formatThrowable(c)}")
        }
    }

    private fun tryInputManagerSetDefaultPointerIcon(handles: InputHandles, toolType: Int, icon: PointerIcon?, forced: Boolean): InvokeOutcome {
        val manager = handles.inputManager ?: return InvokeOutcome(false, "IInputManager.setDefaultPointerIcon", "NO_INPUT_MANAGER", "unavailable")
        val method = CursorFxPolicy.selectMethod(
            methods = (handles.inputInterface?.methods ?: emptyArray()) + manager.javaClass.methods,
            name = "setDefaultPointerIcon",
            preferredParamTypeNames = listOf(listOf("int", "android.view.PointerIcon", "boolean"), listOf("int", "android.view.PointerIcon")),
            requireStatic = false,
        ) ?: return InvokeOutcome(false, "IInputManager.setDefaultPointerIcon", "REFLECTION_METHOD_NOT_FOUND", "not found")
        val sig = formatSignature("IInputManager", method)
        return try {
            method.isAccessible = true
            if (method.parameterCount == 3) method.invoke(manager, toolType, icon, forced) else method.invoke(manager, toolType, icon)
            InvokeOutcome(true, sig, "OK", "OK ($sig)")
        } catch (t: Throwable) {
            val c = unwrapThrowable(t)
            InvokeOutcome(false, sig, classifyErrorCode(c), "FAILED ($sig): ${formatThrowable(c)}")
        }
    }

    private fun readPointerIcon(handles: InputHandles, isForced: Boolean, toolType: Int, expected: PointerIcon?): ReadbackResult {
        val manager = handles.inputManager ?: return ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false), "unavailable")
        val methodName = if (isForced) "getForcedDefaultPointerIcon" else "getDefaultPointerIcon"
        val method = CursorFxPolicy.selectMethod(
            methods = (handles.inputInterface?.methods ?: emptyArray()) + manager.javaClass.methods,
            name = methodName,
            preferredParamTypeNames = listOf(listOf("int"), emptyList()),
            requireStatic = false,
        ) ?: return ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false), "method_not_found")
        val sig = formatSignature("IInputManager", method)
        return try {
            method.isAccessible = true
            val raw = if (method.parameterCount == 1) method.invoke(manager, toolType) else method.invoke(manager)
            when (raw) {
                null -> ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = false, rawSummary = "null"), "$sig -> null")
                is PointerIcon -> {
                    val snap = inspectPointerIcon(raw, expected)
                    ReadbackResult(raw, snap, "$sig -> ${snap.formatShort()}")
                }
                is Int -> ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = raw != 0, type = raw), "$sig -> int($raw)")
                else -> ReadbackResult(null, CursorFxPolicy.PointerIconSnapshot(present = true, rawSummary = raw.toString()), "$sig -> $raw")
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
                    icon.writeToParcel(p, 0); p.setDataPosition(0); p.readInt()
                } finally { p.recycle() }
            }.getOrNull()
        }
        val matches = expected?.let { runCatching { icon == it }.getOrNull() }
        return CursorFxPolicy.PointerIconSnapshot(
            present = true,
            type = type,
            hasBitmap = bitmap != null,
            bitmapWidth = bitmap?.width ?: 0,
            bitmapHeight = bitmap?.height ?: 0,
            hotspotX = hotspotX,
            hotspotY = hotspotY,
            equalsExpected = matches,
            rawSummary = bitmap?.let { "${it.width}x${it.height}" } ?: "none",
        )
    }

    private fun verifyParcelRoundTrip(icon: PointerIcon): String {
        val parcel = Parcel.obtain()
        return try {
            icon.writeToParcel(parcel, 0)
            val bytes = parcel.dataSize()
            parcel.setDataPosition(0)
            val restored = PointerIcon.CREATOR.createFromParcel(parcel)
            "OK(bytes=$bytes,equals=${restored == icon})"
        } catch (t: Throwable) {
            "ERROR:${formatThrowable(unwrapThrowable(t))}"
        } finally {
            parcel.recycle()
        }
    }

    private fun readCursorPositionFormatted(handles: InputHandles, dexDisplayId: Int): String {
        val frame = readCursorFrameFast(dexDisplayId, usePhysical = false)
        return if (frame.size >= 3 && frame[2] > 0.5f) {
            String.format(Locale.US, "(%.1f, %.1f)@display#%d", frame[0], frame[1], if (dexDisplayId >= 0) dexDisplayId else 0)
        } else {
            if (handles.inputManager == null) "unavailable" else "no_cursor_pos"
        }
    }

    private fun isDisplayPresent(displayId: Int): Boolean {
        if (displayId <= 0) return true
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "display") as? IBinder ?: return true
            val dm = Class.forName("android.hardware.display.IDisplayManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return true
            dm.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dm, displayId) != null
        }.getOrDefault(true)
    }

    private fun resolveSystemContext(): Context? = context ?: runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null) ?: at.getMethod("systemMain").invoke(null)
        at.getMethod("getSystemContext").invoke(current) as? Context
    }.getOrNull()

    private fun resolveSystemArrowIcon(): PointerIcon? = runCatching {
        resolveSystemContext()?.let { PointerIcon.getSystemIcon(it, PointerIcon.TYPE_ARROW) }
    }.getOrNull()

    private fun queryVisibleWindowsReflection(): List<*>? {
        // 1. Try Samsung SemWindowManager.getInstance().getVisibleWindowInfoList()
        runCatching {
            val semCls = Class.forName("com.samsung.android.view.SemWindowManager")
            val inst = semCls.getMethod("getInstance").invoke(null)
            val m = semCls.methods.firstOrNull {
                (it.name == "getVisibleWindowInfoList" || it.name == "getVisibleWindowInfo") && it.parameterCount == 0
            }
            if (inst != null && m != null) {
                val res = m.invoke(inst)
                if (res is List<*>) return res
            }
        }
        // 2. Fallback: IWindowManager.getVisibleWindowInfoList()
        runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "window") as? IBinder ?: return null
            val wm = Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
            val m = wm.javaClass.methods.firstOrNull {
                (it.name == "getVisibleWindowInfoList" || it.name == "getVisibleWindowInfo") && it.parameterCount == 0
            } ?: return null
            val res = m.invoke(wm)
            if (res is List<*>) return res
        }
        return null
    }

    private fun isStatusBarPanelExpandedReflection(): Boolean = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "statusbar") as? IBinder ?: return false
        val sb = Class.forName("com.android.internal.statusbar.IStatusBarService\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return false
        val m = sb.javaClass.methods.firstOrNull {
            (it.name == "isPanelExpanded" || it.name == "isExpanded") && it.parameterCount == 0
        } ?: return false
        (m.invoke(sb) as? Boolean) == true
    }.getOrDefault(false)

    private fun readTopFocusedDisplayIdReflection(): Int? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "window") as? IBinder ?: return null
        val wm = Class.forName("android.view.IWindowManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
        val m = wm.javaClass.methods.firstOrNull {
            it.name == "getTopFocusedDisplayId" && it.parameterCount == 0
        } ?: return null
        m.invoke(wm) as? Int
    }.getOrNull()

    private fun readFocusedPackageOnDisplayReflection(targetDisplayId: Int): String? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "activity_task") as? IBinder ?: return null
        val atm = Class.forName("android.app.IActivityTaskManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
        val m = atm.javaClass.methods.firstOrNull { it.name == "getFocusedRootTaskInfo" && it.parameterCount == 0 } ?: return null
        val info = m.invoke(atm) ?: return null
        val dId = readAnyInt(info, "displayId", "getDisplayId") ?: return null
        if (dId != targetDisplayId) return null
        val topAct = runCatching { info.javaClass.getField("topActivity").get(info) }.getOrNull()
        topAct?.let { runCatching { it.javaClass.getMethod("getPackageName").invoke(it) as? String }.getOrNull() }
    }.getOrNull()

    private fun readAnyInt(target: Any, vararg names: String): Int? {
        for (n in names) {
            runCatching { (target.javaClass.getMethod(n).invoke(target) as? Int)?.let { return it } }
            runCatching { (target.javaClass.getField(n).get(target) as? Int)?.let { return it } }
            runCatching { (target.javaClass.getDeclaredField(n).apply { isAccessible = true }.get(target) as? Int)?.let { return it } }
        }
        return null
    }

    private fun readAnyString(target: Any, vararg names: String): String {
        for (n in names) {
            runCatching { (target.javaClass.getMethod(n).invoke(target) as? CharSequence)?.toString()?.let { return it } }
            runCatching { (target.javaClass.getField(n).get(target) as? CharSequence)?.toString()?.let { return it } }
            runCatching { (target.javaClass.getDeclaredField(n).apply { isAccessible = true }.get(target) as? CharSequence)?.toString()?.let { return it } }
        }
        return ""
    }

    private fun readAnyBoolean(target: Any, vararg names: String): Boolean? {
        for (n in names) {
            runCatching { (target.javaClass.getMethod(n).invoke(target) as? Boolean)?.let { return it } }
            runCatching { (target.javaClass.getField(n).get(target) as? Boolean)?.let { return it } }
            runCatching { (target.javaClass.getDeclaredField(n).apply { isAccessible = true }.get(target) as? Boolean)?.let { return it } }
        }
        return null
    }

    private fun readAnyRect(target: Any, vararg names: String): Rect? {
        for (n in names) {
            runCatching { (target.javaClass.getMethod(n).invoke(target) as? Rect)?.let { return it } }
            runCatching { (target.javaClass.getField(n).get(target) as? Rect)?.let { return it } }
            runCatching { (target.javaClass.getDeclaredField(n).apply { isAccessible = true }.get(target) as? Rect)?.let { return it } }
        }
        return null
    }

    private fun appendEnvHeader(diag: StringBuilder, dexDisplayId: Int) {
        diag.appendLine("=== CursorFX Diagnostics ===")
        diag.appendLine("module=cursorfx version=0.1.0-dev.11 uid=${Process.myUid()} pid=${Process.myPid()}")
        diag.appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        diag.appendLine("android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} oneui=${readProp("ro.build.version.oneui")}")
        diag.appendLine("dexDisplayId=$dexDisplayId")
    }

    private fun appendDiscoveredSignatures(diag: StringBuilder, handles: InputHandles) {
        diag.appendLine("\n--- Firmware Reflection Signatures ---")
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
        runCatching { (target.javaClass.getMethod(getter).invoke(target) as? Int)?.let { return it } }
        return runCatching { target.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(target) as? Int }.getOrNull()
    }

    private fun readFloatMember(target: Any, getter: String, field: String): Float? {
        runCatching { (target.javaClass.getMethod(getter).invoke(target) as? Float)?.let { return it } }
        return runCatching { target.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(target) as? Float }.getOrNull()
    }

    private fun readBitmapMember(target: Any): Bitmap? {
        runCatching { (target.javaClass.getMethod("getBitmap").invoke(target) as? Bitmap)?.let { return it } }
        return runCatching { target.javaClass.getDeclaredField("mBitmap").apply { isAccessible = true }.get(target) as? Bitmap }.getOrNull()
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
