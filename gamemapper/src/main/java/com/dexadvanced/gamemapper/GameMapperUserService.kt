package com.dexadvanced.gamemapper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.dexadvanced.shizuku.ShellInput
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min
import kotlin.system.exitProcess

/**
 * Shizuku UID 2000 UserService for Game Mapper.
 *
 * Security & performance guarantees:
 * - Enforces `Process.myUid() == 2000` and owner app UID on every IPC.
 * - Event-driven `/dev/input/event*` blocking reads (zero CPU busy loop, zero polling, zero per-event shell spawns).
 * - Multi-source device discovery (Android InputManager/InputDevice, sysfs, `/proc/bus/input/devices`,
 *   `/dev/input`, and bounded one-time `getevent -ilp/-lp` capability inspection fallback).
 * - Uses Core `ShellInput` for multi-touch injection explicitly tagged with `targetDisplayId`.
 * - Never calls `/system/bin/dumpsys` during gameplay; inspects task focus & bounds via Binder IPC only.
 * - Never logs individual keystrokes, mouse coordinates, or screen content.
 * - Automatic `IBinder.linkToDeath` cleanup guarantees release of all active touches and cursor hide on crash/update.
 */
class GameMapperUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : IGameMapperService.Stub() {

    private data class MultiControlHandles(
        val binder: IBinder? = null,
        val descriptor: String = "",
        val ifaceClass: Class<*>? = null,
        val manager: Any? = null,
        val forceHideMethod: Method? = null,
        val methodSignature: String = "",
        val transientError: Boolean = false,
        val error: String = "",
    ) {
        val binderAlive: Boolean get() = binder != null && binder.isBinderAlive
        val descriptorOk: Boolean get() = descriptor == MULTICONTROL_DESCRIPTOR
        val available: Boolean get() = binderAlive && descriptorOk && manager != null && forceHideMethod != null
    }

    private data class CachedGetEventResult(
        val status: String,
        val parseResult: InputDeviceDiscovery.GetEventParseResult,
        val timestampMs: Long,
    )

    private val ownerUid: Int = context?.applicationInfo?.uid ?: -1
    private val lock = Any()
    private val evdevLock = Any()

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "gamemapper_sched").apply { isDaemon = true }
    }
    private val listenerThread = HandlerThread("gamemapper_listeners").apply {
        isDaemon = true
        start()
    }
    private val listenerHandler = Handler(listenerThread.looper)

    @Volatile private var shellInput: ShellInput? = null
    @Volatile private var cachedMultiControl: MultiControlHandles? = null
    @Volatile private var forceHideRuntimeVerified: Boolean = false
    @Volatile private var cursorHideActive: Boolean = false
    @Volatile private var cursorHideRuntimeStatus: String = "idle"
    @Volatile private var cursorConfinementRuntimeStatus: String = "idle"
    @Volatile private var lastCursorError: String = ""
    @Volatile private var lastRecenterElapsedMs: Long = 0L
    @Volatile private var accumulatedLockDriftX: Int = 0
    @Volatile private var accumulatedLockDriftY: Int = 0

    // Active session state
    @Volatile private var sessionRunning: Boolean = false
    private var editingPaused: Boolean = false
    private var activeProfile: GameProfile? = null
    private var activeDisplayId: Int = Display.INVALID_DISPLAY
    private var activeBounds: GameBounds? = null
    private var activeFocusReason: String = ""
    private var activePhase: SessionPhase = SessionPhase.IDLE
    private var endReason: String = "none"
    private var clientToken: IBinder? = null
    private var clientDeathRecipient: IBinder.DeathRecipient? = null
    private var callback: IGameMapperCallback? = null

    // Sanitized aggregate counters (zero keystroke text or coordinate logging)
    private val receivedKeyDownCount = AtomicLong(0L)
    private val receivedKeyUpCount = AtomicLong(0L)
    private val receivedMouseEventCount = AtomicLong(0L)
    private val synDroppedCount = AtomicLong(0L)
    private val injectionAttemptCount = AtomicLong(0L)
    private val injectionAcceptedCount = AtomicLong(0L)
    private val injectionFailedCount = AtomicLong(0L)
    @Volatile private var lastInjectionError: String = ""

    // Evdev blocking readers (only active during a running session!)
    private val evdevEnabled = AtomicBoolean(false)
    private val evdevStreams = ConcurrentHashMap<String, FileInputStream>()
    private val evdevThreads = ConcurrentHashMap<String, Thread>()
    private val evdevRoles = ConcurrentHashMap<String, EvdevInputParser.DeviceRole>()
    @Volatile private var detectedKeyboardsCount: Int = 0
    @Volatile private var detectedMiceCount: Int = 0
    @Volatile private var detectedAndroidKeyboardsCount: Int = 0
    @Volatile private var detectedAndroidMiceCount: Int = 0
    @Volatile private var lastDiscoverySource: String = "none"
    @Volatile private var selectedInputBackend: String = "none"
    @Volatile private var inputPipelineState: String = "unknown"
    @Volatile private var inputReaderFailures: String = ""
    @Volatile private var lastMeaningfulInputFailure: String = ""
    @Volatile private var cachedGetEvent: CachedGetEventResult? = null
    @Volatile private var cachedMonitorProbe: String? = null

    private var focusWatchTask: ScheduledFuture<*>? = null
    private var hotplugRescanTask1: ScheduledFuture<*>? = null
    private var hotplugRescanTask2: ScheduledFuture<*>? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var inputDeviceListener: InputManager.InputDeviceListener? = null

    private val engineScheduler = object : MultiTouchEngine.EngineScheduler {
        override fun scheduleDelayed(delayMs: Long, action: Runnable): MultiTouchEngine.CancellableTask {
            val future = scheduler.schedule(action, delayMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            return object : MultiTouchEngine.CancellableTask {
                override fun cancel() {
                    future.cancel(false)
                }
            }
        }
    }

    private val engineCallbacks = object : MultiTouchEngine.EngineCallbacks {
        override fun onMappingEnabledChanged(enabled: Boolean) {
            synchronized(lock) {
                if (!sessionRunning) return
                if (!enabled) {
                    applyCursorHideLocked(false)
                    activePhase = SessionPhase.PAUSED_USER
                } else {
                    recomputePhaseAndCursorLocked()
                }
                dispatchSnapshotLocked()
            }
        }

        override fun onCursorReleasedChanged(released: Boolean) {
            synchronized(lock) {
                if (!sessionRunning) return
                if (released) {
                    applyCursorHideLocked(false)
                } else {
                    recomputePhaseAndCursorLocked()
                }
                dispatchSnapshotLocked()
            }
        }
    }

    private val touchEngine = MultiTouchEngine(
        emitter = MultiTouchEngine.TouchEmitter { frame -> injectTouchFrame(frame) },
        scheduler = engineScheduler,
        clock = { SystemClock.uptimeMillis() },
        callbacks = engineCallbacks,
    )

    private fun enforceCaller() {
        val myUid = Process.myUid()
        val callerUid = Binder.getCallingUid()
        if (myUid != 2000) {
            throw SecurityException("GameMapperUserService requires Shizuku shell UID 2000 (actual=$myUid)")
        }
        if (ownerUid > 0 && callerUid != ownerUid && callerUid != 2000) {
            throw SecurityException("Unauthorized caller UID $callerUid")
        }
    }

    private inline fun <T> withShellIdentity(block: () -> T): T {
        enforceCaller()
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun shellContext(): Context? {
        val base = context ?: return null
        return runCatching { base.createPackageContext("com.android.shell", 0) }.getOrDefault(base)
    }

    private fun ensureShellInput(): ShellInput? {
        shellInput?.let { return it }
        return runCatching { ShellInput().also { shellInput = it } }.getOrNull()
    }

    private fun unwrapThrowable(t: Throwable): Throwable {
        var cur = t
        var depth = 0
        while (cur is InvocationTargetException && cur.targetException != null && depth < 5) {
            cur = cur.targetException
            depth++
        }
        return cur
    }

    private fun formatError(t: Throwable): String {
        val root = unwrapThrowable(t)
        val msg = root.message?.trim().orEmpty()
        return if (msg.isNotEmpty()) "${root.javaClass.simpleName}: ${msg.take(96)}" else root.javaClass.simpleName
    }

    /**
     * Independently resolves Samsung `IMultiControlManager.forceHideCursor(boolean)` via reflection,
     * checking both the public interface and proxy methods and verifying Binder liveness & descriptor.
     * Distinguishes transient Binder errors from genuine firmware unsupport.
     */
    private fun resolveMultiControlHandles(forceRefresh: Boolean = false): MultiControlHandles {
        if (!forceRefresh) {
            val cached = cachedMultiControl
            if (cached != null && cached.available) return cached
        }
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "multicontrol") as? IBinder
                ?: return MultiControlHandles(error = "service_not_found").also { cachedMultiControl = null }
            if (!binder.isBinderAlive) {
                return MultiControlHandles(binder = binder, transientError = true, error = "binder_not_alive")
                    .also { cachedMultiControl = null }
            }
            val descriptor = runCatching { binder.interfaceDescriptor.orEmpty() }.getOrElse { err ->
                return MultiControlHandles(
                    binder = binder,
                    transientError = true,
                    error = "descriptor_err:${formatError(err)}",
                ).also { cachedMultiControl = null }
            }
            if (descriptor != MULTICONTROL_DESCRIPTOR) {
                return MultiControlHandles(
                    binder = binder,
                    descriptor = descriptor,
                    error = "unexpected_descriptor:$descriptor",
                ).also { cachedMultiControl = null }
            }
            val ifaceClass = runCatching { Class.forName(MULTICONTROL_DESCRIPTOR) }.getOrNull()
            val stubClass = Class.forName("$MULTICONTROL_DESCRIPTOR\$Stub")
            val manager = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?: return MultiControlHandles(
                    binder = binder,
                    descriptor = descriptor,
                    ifaceClass = ifaceClass,
                    transientError = true,
                    error = "asInterface_null",
                ).also { cachedMultiControl = null }

            val candidateMethods = buildList<Method> {
                ifaceClass?.methods?.let { addAll(it) }
                addAll(manager.javaClass.methods)
            }
            val method = candidateMethods.firstOrNull { m ->
                m.name == "forceHideCursor" &&
                    m.parameterTypes.size == 1 &&
                    (m.parameterTypes[0] == Boolean::class.javaPrimitiveType || m.parameterTypes[0].name == "boolean")
            }
            if (method == null) {
                return MultiControlHandles(
                    binder = binder,
                    descriptor = descriptor,
                    ifaceClass = ifaceClass,
                    manager = manager,
                    error = "forceHideCursor_method_missing",
                ).also { cachedMultiControl = null }
            }
            runCatching { method.isAccessible = true }
            val sig = "IMultiControlManager.${method.name}(boolean)"
            MultiControlHandles(
                binder = binder,
                descriptor = descriptor,
                ifaceClass = ifaceClass,
                manager = manager,
                forceHideMethod = method,
                methodSignature = sig,
            ).also { cachedMultiControl = it }
        } catch (t: Throwable) {
            val root = unwrapThrowable(t)
            val isMissingClass = root is ClassNotFoundException || root is NoSuchMethodException
            MultiControlHandles(
                transientError = !isMissingClass,
                error = formatError(root),
            ).also { cachedMultiControl = null }
        }
    }

    private fun inspectMultiControlConflict(mc: MultiControlHandles): String {
        val manager = mc.manager ?: return "service_unavailable"
        return runCatching {
            val parts = mutableListOf<String>()
            val isAllowed = manager.javaClass.methods.firstOrNull { it.name == "isAllowed" && it.parameterCount == 0 }
            if (isAllowed != null) {
                runCatching { isAllowed.isAccessible = true }
                parts.add("isAllowed=${runCatching { isAllowed.invoke(manager) }.getOrElse { "err" }}")
            }
            val proto = manager.javaClass.methods.firstOrNull { it.name == "getProtocolVersion" && it.parameterCount == 0 }
            if (proto != null) {
                runCatching { proto.isAccessible = true }
                parts.add("proto=${runCatching { proto.invoke(manager) }.getOrElse { "err" }}")
            }
            parts.joinToString(",").ifBlank { "none_detected" }
        }.getOrDefault("unknown")
    }

    private fun invokeForceHideCursor(mc: MultiControlHandles, hide: Boolean): String? {
        val manager = mc.manager ?: return "IMultiControlManager unavailable"
        val method = mc.forceHideMethod ?: return "forceHideCursor(boolean) unavailable"
        return try {
            method.isAccessible = true
            method.invoke(manager, hide)
            null
        } catch (t: Throwable) {
            formatError(t)
        }
    }

    /**
     * Bounded retry (up to 3 attempts, 40ms/100ms backoff) on reveal (`hide = false`) so a
     * transient Binder glitch never leaves the Samsung system cursor permanently hidden.
     * Single attempt on hide (`hide = true`) to fail gracefully without fighting other controllers.
     */
    private fun invokeForceHideCursorWithRetry(
        mc: MultiControlHandles,
        hide: Boolean,
        maxAttempts: Int,
    ): String? {
        val attempts = maxAttempts.coerceIn(1, 3)
        var current = mc
        var lastErr: String? = null
        for (i in 0 until attempts) {
            val err = invokeForceHideCursor(current, hide)
            if (err == null) return null
            lastErr = err
            if (i + 1 < attempts) {
                val backoffMs = if (i == 0) 40L else 100L
                runCatching { Thread.sleep(backoffMs) }
                current = resolveMultiControlHandles(forceRefresh = true)
                if (!current.available) break
            }
        }
        return lastErr
    }

    private fun applyCursorHideLocked(hide: Boolean) {
        if (!hide && !cursorHideActive) {
            cursorHideRuntimeStatus = "inactive"
            cursorConfinementRuntimeStatus = "idle"
            accumulatedLockDriftX = 0
            accumulatedLockDriftY = 0
            return
        }
        if (hide && cursorHideActive) return

        val mc = resolveMultiControlHandles(forceRefresh = !hide)
        if (!mc.available) {
            cursorHideActive = false
            cursorHideRuntimeStatus = if (mc.transientError) "transient_error" else "unsupported"
            cursorConfinementRuntimeStatus = "idle"
            if (mc.error.isNotBlank()) lastCursorError = mc.error
            return
        }

        if (hide) {
            val conflict = inspectMultiControlConflict(mc)
            if (conflict.startsWith("ACTIVE", ignoreCase = true)) {
                cursorHideActive = false
                cursorHideRuntimeStatus = "conflict"
                cursorConfinementRuntimeStatus = "idle"
                lastCursorError = "multicontrol_conflict:$conflict"
                return
            }
        }

        val err = invokeForceHideCursorWithRetry(mc, hide = hide, maxAttempts = if (hide) 1 else 3)
        if (err == null) {
            cursorHideActive = hide
            forceHideRuntimeVerified = true
            cursorHideRuntimeStatus = if (hide) "active" else "inactive"
            if (!hide) {
                cursorConfinementRuntimeStatus = "idle"
                accumulatedLockDriftX = 0
                accumulatedLockDriftY = 0
            } else {
                accumulatedLockDriftX = 0
                accumulatedLockDriftY = 0
                cursorConfinementRuntimeStatus = if (ensureShellInput() != null) "ready" else "limited_hide_only"
            }
        } else {
            lastCursorError = "${if (hide) "hide" else "restore"}:$err"
            cursorHideRuntimeStatus = if (hide) "failed" else "restore_failed"
            if (hide) {
                cursorHideActive = false
                cursorConfinementRuntimeStatus = "idle"
            } else {
                // Clear local active flag after bounded restore retries so state never gets stuck looping.
                cursorHideActive = false
                cursorConfinementRuntimeStatus = "idle"
            }
        }
    }

    override fun probeCapabilities(targetDisplayId: Int): String = withShellIdentity {
        cachedGetEvent = null
        val inputReady = ensureShellInput() != null
        val mc = resolveMultiControlHandles(forceRefresh = true)
        val mcConflict = if (mc.available) inspectMultiControlConflict(mc) else "service_unavailable"
        val evdevScan = probeEvdevDevices()
        val atmReady = getActivityTaskManager() != null
        val oneUi = readSemPlatformInt()
        val monitorProbe = probeMonitorGestureApiPresence()

        JSONObject()
            .put("ok", true)
            .put("shellUid", Process.myUid())
            .put("androidSdk", Build.VERSION.SDK_INT)
            .put("oneUiPlatform", oneUi)
            .put("shellInputReady", inputReady)
            .put("evdevReadable", evdevScan.readableAny)
            .put("keyboardNodesCount", evdevScan.detectedKeyboards)
            .put("readableKeyboardNodesCount", evdevScan.readableKeyboards)
            .put("mouseNodesCount", evdevScan.detectedMice)
            .put("readableMouseNodesCount", evdevScan.readableMice)
            .put("inputProbeError", evdevScan.errorSummary)
            .put("androidKeyboardCount", evdevScan.androidSummary.keyboardCount)
            .put("androidMouseCount", evdevScan.androidSummary.mouseCount)
            .put("androidExternalCount", evdevScan.androidSummary.externalCount)
            .put("androidVirtualSkippedCount", evdevScan.androidSummary.virtualSkippedCount)
            .put("androidInputError", evdevScan.androidSummary.error)
            .put("sysfsNodesCount", evdevScan.sysfsNodesCount)
            .put("devInputNodesCount", evdevScan.devInputNodesCount)
            .put("procInputNodesCount", evdevScan.procInputNodesCount)
            .put("getEventStatus", evdevScan.getEventStatus)
            .put("discoverySource", evdevScan.discoverySource)
            .put("selectedInputBackend", if (evdevScan.readableAny) "evdev_direct" else "none")
            .put("inputPipelineState", evdevScan.pipelineState)
            .put("monitorGestureApiProbe", monitorProbe)
            .put("taskStackListenerReady", atmReady)
            .put("multiControlServiceAlive", mc.binderAlive)
            .put("multiControlDescriptorOk", mc.descriptorOk)
            .put("forceHideMethodFound", mc.forceHideMethod != null)
            .put("forceHideRuntimeVerified", forceHideRuntimeVerified)
            .put("multiControlConflict", mcConflict)
            .put("cursorHideSupported", mc.available)
            .put("cursorRecenterSupported", inputReady)
            .put("cursorProbeTransientError", mc.transientError)
            .put("cursorProbeError", mc.error)
            .put(
                "detail",
                "uid=${Process.myUid()},sdk=${Build.VERSION.SDK_INT},oneui=$oneUi," +
                    "aKb=${evdevScan.androidSummary.keyboardCount},aMouse=${evdevScan.androidSummary.mouseCount}," +
                    "kb=${evdevScan.readableKeyboards}/${evdevScan.detectedKeyboards}," +
                    "mouse=${evdevScan.readableMice}/${evdevScan.detectedMice}," +
                    "src=${evdevScan.discoverySource},state=${evdevScan.pipelineState}," +
                    "evdev=${evdevScan.readableAny},shellInput=$inputReady,mon=$monitorProbe," +
                    "mc=${mc.available}(alive=${mc.binderAlive},desc=${mc.descriptorOk},m=${mc.forceHideMethod != null},rt=$forceHideRuntimeVerified)," +
                    "atm=$atmReady",
            )
            .toString()
    }

    override fun listLaunchableApps(): String = withShellIdentity {
        val array = JSONArray()
        val pm = shellContext()?.packageManager
        val seen = HashSet<String>()
        val entries = mutableListOf<JSONObject>()

        if (pm != null) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                }
            }.getOrDefault(emptyList())

            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                if (!ai.enabled || !ai.exported) continue
                val pkg = ai.packageName ?: continue
                val cls = ai.name ?: continue
                if (pkg == "com.dexadvanced.app") continue
                val key = "$pkg/$cls"
                if (!seen.add(key)) continue
                val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: runCatching { ai.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                    ?: pkg
                val isGame = runCatching {
                    val appInfo = ai.applicationInfo
                    appInfo.category == ApplicationInfo.CATEGORY_GAME ||
                        (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                }.getOrDefault(false)
                entries.add(
                    JSONObject()
                        .put("packageName", pkg)
                        .put("className", cls)
                        .put("label", label)
                        .put("isGameHint", isGame),
                )
            }
        }

        // Games sorted first, then alphabetical by label.
        entries.sortWith(
            compareByDescending<JSONObject> { it.optBoolean("isGameHint", false) }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.optString("label", "") },
        )
        entries.forEach { array.put(it) }
        JSONObject().put("ok", true).put("apps", array).toString()
    }

    override fun loadAppIconPng(packageName: String?, className: String?, sizePx: Int): ByteArray? = withShellIdentity {
        if (packageName.isNullOrBlank()) return@withShellIdentity null
        val pm = shellContext()?.packageManager ?: return@withShellIdentity null
        val clampedSize = sizePx.coerceIn(32, 96)
        val drawable: Drawable = runCatching {
            if (!className.isNullOrBlank()) {
                pm.getActivityIcon(ComponentName(packageName, className))
            } else {
                pm.getApplicationIcon(packageName)
            }
        }.getOrElse {
            runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
        } ?: return@withShellIdentity null

        val bitmap = drawableToBitmap(drawable, clampedSize)
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
        bitmap.recycle()
        if (ok) out.toByteArray() else null
    }

    override fun listDisplays(): String = withShellIdentity {
        val displays = queryLiveDisplaysInternal()
        val arr = JSONArray()
        for (d in displays) {
            arr.put(
                JSONObject()
                    .put("displayId", d.displayId)
                    .put("uniqueId", d.uniqueId)
                    .put("name", d.name)
                    .put("kind", d.kind.key)
                    .put("dexPriority", d.dexPriority)
                    .put("widthPx", d.widthPx)
                    .put("heightPx", d.heightPx)
                    .put("dpi", d.dpi)
                    .put("rotation", d.rotation)
                    .put("stateOn", d.stateOn)
                    .put("workLeft", d.workArea.left)
                    .put("workTop", d.workArea.top)
                    .put("workRight", d.workArea.right)
                    .put("workBottom", d.workArea.bottom),
            )
        }
        JSONObject().put("ok", true).put("displays", arr).toString()
    }

    override fun resolveGameBounds(packageName: String?, targetDisplayId: Int): String = withShellIdentity {
        val bounds = resolveGameBoundsInternal(packageName.orEmpty().trim(), targetDisplayId)
        if (bounds == null) {
            JSONObject().put("ok", false).toString()
        } else {
            JSONObject().put("ok", true).put("bounds", bounds.toJson()).toString()
        }
    }

    override fun launchOrActivateGame(packageName: String?, className: String?, targetDisplayId: Int): String = withShellIdentity {
        val pkg = packageName.orEmpty().trim()
        val cls = className.orEmpty().trim()
        if (pkg.isEmpty() || targetDisplayId < 0) {
            return@withShellIdentity JSONObject().put("ok", false).put("reason", "invalid_args").toString()
        }

        // First verify target display is online.
        val targetDisplay = queryLiveDisplaysInternal().firstOrNull { it.displayId == targetDisplayId && it.stateOn }
            ?: return@withShellIdentity JSONObject().put("ok", false).put("reason", "display_unavailable").toString()

        // If task is already running on target display, bring it to front via ActivityTaskManager or am start.
        val component = if (cls.isNotEmpty()) "$pkg/$cls" else resolveMainComponent(pkg)
        if (component.isNullOrEmpty()) {
            return@withShellIdentity JSONObject().put("ok", false).put("reason", "app_not_found").toString()
        }

        val cmd = listOf(
            "/system/bin/am", "start",
            "--user", "current",
            "--display", targetDisplay.displayId.toString(),
            "-n", component,
            "-f", (Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).toString(),
        )
        val launched = runCatching {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            try {
                val finished = proc.waitFor(5, TimeUnit.SECONDS)
                finished && proc.exitValue() == 0
            } finally {
                proc.destroy()
            }
        }.getOrDefault(false)

        JSONObject()
            .put("ok", launched)
            .put("displayId", targetDisplay.displayId)
            .put("component", component)
            .toString()
    }

    override fun startSession(
        sessionConfigJson: String?,
        token: IBinder?,
        cb: IGameMapperCallback?,
    ): String = withShellIdentity {
        synchronized(lock) {
            // Never create multiple concurrent sessions: cleanly tear down any existing session first.
            if (sessionRunning) {
                stopSessionLocked("replaced_by_new_session", notify = false)
            }
            val parsed = runCatching { JSONObject(sessionConfigJson.orEmpty()) }.getOrNull()
                ?: return@withShellIdentity JSONObject().put("ok", false).put("reason", "invalid_config").toString()
            val profile = GameProfile.fromJson(parsed.optJSONObject("profile"))
                ?: return@withShellIdentity JSONObject().put("ok", false).put("reason", "invalid_profile").toString()
            val targetDisplayId = parsed.optInt("targetDisplayId", Display.INVALID_DISPLAY)
            if (targetDisplayId < 0 || profile.packageName.isBlank()) {
                return@withShellIdentity JSONObject().put("ok", false).put("reason", "invalid_target").toString()
            }
            if (ensureShellInput() == null) {
                return@withShellIdentity JSONObject().put("ok", false).put("reason", "shell_input_unavailable").toString()
            }

            // Link to client death for guaranteed cleanup if app dies or updates.
            clientToken = token
            callback = cb
            if (token != null) {
                val dr = IBinder.DeathRecipient {
                    synchronized(lock) {
                        stopSessionLocked("client_process_died", notify = false)
                    }
                }
                val linked = runCatching { token.linkToDeath(dr, 0); true }.getOrDefault(false)
                if (!linked) {
                    return@withShellIdentity JSONObject().put("ok", false).put("reason", "client_dead").toString()
                }
                clientDeathRecipient = dr
            }

            activeProfile = profile
            activeDisplayId = targetDisplayId
            editingPaused = false
            receivedKeyDownCount.set(0L)
            receivedKeyUpCount.set(0L)
            receivedMouseEventCount.set(0L)
            synDroppedCount.set(0L)
            injectionAttemptCount.set(0L)
            injectionAcceptedCount.set(0L)
            injectionFailedCount.set(0L)
            lastInjectionError = ""
            lastCursorError = ""
            cursorHideRuntimeStatus = "idle"
            cursorConfinementRuntimeStatus = "idle"
            inputReaderFailures = ""
            cachedGetEvent = null
            endReason = "none"
            sessionRunning = true

            val initialBounds = resolveGameBoundsInternal(profile.packageName, targetDisplayId)
            activeBounds = initialBounds
            val focusValid = initialBounds != null && initialBounds.focused && initialBounds.isReliable

            touchEngine.configureSession(
                profile = profile,
                bounds = initialBounds,
                focusValid = focusValid,
                preserveUserFlags = false,
            )

            registerSystemListenersLocked()
            startEvdevReadersLocked()
            startFocusWatchLocked()
            recomputePhaseAndCursorLocked()
            dispatchSnapshotLocked()

            JSONObject()
                .put("ok", true)
                .put("snapshot", buildSnapshotLocked().toJson())
                .toString()
        }
    }

    override fun updateSessionConfig(sessionConfigJson: String?): String = withShellIdentity {
        synchronized(lock) {
            if (!sessionRunning) {
                return@withShellIdentity JSONObject().put("ok", false).put("reason", "not_running").toString()
            }
            val parsed = runCatching { JSONObject(sessionConfigJson.orEmpty()) }.getOrNull()
                ?: return@withShellIdentity JSONObject().put("ok", false).put("reason", "invalid_config").toString()
            val profile = GameProfile.fromJson(parsed.optJSONObject("profile"))
                ?: return@withShellIdentity JSONObject().put("ok", false).put("reason", "invalid_profile").toString()

            activeProfile = profile
            touchEngine.updateProfile(profile)
            recomputePhaseAndCursorLocked()
            dispatchSnapshotLocked()
            JSONObject()
                .put("ok", true)
                .put("snapshot", buildSnapshotLocked().toJson())
                .toString()
        }
    }

    override fun setEditingPaused(paused: Boolean) = withShellIdentity {
        synchronized(lock) {
            if (!sessionRunning) return@synchronized
            editingPaused = paused
            touchEngine.setEditingPaused(paused)
            if (paused) {
                applyCursorHideLocked(false)
                activePhase = SessionPhase.PAUSED_EDITING
            } else {
                // Explicitly leave PAUSED_EDITING and re-resolve live game bounds & focus.
                val pkg = activeProfile?.packageName.orEmpty()
                activeBounds = resolveGameBoundsInternal(pkg, activeDisplayId)
                touchEngine.updateBoundsAndFocus(activeBounds, activeBounds?.focused == true)
                recomputePhaseAndCursorLocked()
            }
            dispatchSnapshotLocked()
        }
    }

    override fun releaseCursorManual() = withShellIdentity {
        synchronized(lock) {
            if (!sessionRunning) return@synchronized
            applyCursorHideLocked(false)
            touchEngine.setCursorReleasedManually(true)
            dispatchSnapshotLocked()
        }
    }

    override fun stopSession(reason: String?) = withShellIdentity {
        synchronized(lock) {
            stopSessionLocked(reason?.trim().orEmpty().ifEmpty { "user_stopped" }, notify = true)
        }
    }

    override fun getSessionDiagnostics(): String = withShellIdentity {
        synchronized(lock) {
            buildSnapshotLocked().toJson().toString()
        }
    }

    override fun destroy() {
        runCatching {
            synchronized(lock) {
                stopSessionLocked("service_destroyed", notify = false)
            }
            scheduler.shutdownNow()
            listenerThread.quitSafely()
        }
        exitProcess(0)
    }

    private fun stopSessionLocked(reason: String, notify: Boolean) {
        sessionRunning = false
        editingPaused = false
        endReason = reason
        activePhase = SessionPhase.STOPPED

        focusWatchTask?.cancel(false)
        focusWatchTask = null
        hotplugRescanTask1?.cancel(false)
        hotplugRescanTask1 = null
        hotplugRescanTask2?.cancel(false)
        hotplugRescanTask2 = null
        unregisterSystemListenersLocked()
        stopEvdevReadersLocked()
        touchEngine.stopSession()
        applyCursorHideLocked(false)

        val snap = buildSnapshotLocked()
        val cb = callback
        unlinkClientLocked()
        activeProfile = null
        activeDisplayId = Display.INVALID_DISPLAY
        activeBounds = null
        activeFocusReason = ""

        if (notify && cb != null) {
            runCatching { cb.onSessionStateChanged(snap.toJson().toString()) }
        }
    }

    private fun unlinkClientLocked() {
        val tok = clientToken
        val dr = clientDeathRecipient
        if (tok != null && dr != null) {
            runCatching { tok.unlinkToDeath(dr, 0) }
        }
        clientToken = null
        clientDeathRecipient = null
        callback = null
    }

    private fun activeMouseReadersCount(): Int =
        evdevRoles.values.count {
            it == EvdevInputParser.DeviceRole.MOUSE || it == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE
        }

    private fun hasActiveMouseReader(): Boolean = activeMouseReadersCount() > 0

    private fun recomputePhaseAndCursorLocked() {
        if (!sessionRunning) {
            activePhase = SessionPhase.STOPPED
            applyCursorHideLocked(false)
            return
        }
        val profile = activeProfile
        val bounds = activeBounds
        val hasReaders = evdevStreams.isNotEmpty()
        val shouldBeActive = when {
            editingPaused -> {
                activePhase = SessionPhase.PAUSED_EDITING
                false
            }
            !hasReaders -> {
                activePhase = SessionPhase.PAUSED_INPUT
                false
            }
            !touchEngine.isMappingEnabledByUser() -> {
                activePhase = SessionPhase.PAUSED_USER
                false
            }
            bounds == null || !bounds.isReliable -> {
                activePhase = SessionPhase.PAUSED_BOUNDS
                false
            }
            !bounds.focused -> {
                activePhase = SessionPhase.PAUSED_FOCUS
                false
            }
            else -> {
                activePhase = SessionPhase.ACTIVE
                true
            }
        }
        val wantCursorHide = shouldBeActive &&
            profile != null &&
            profile.lockCursorDuringGameplay &&
            !touchEngine.isCursorReleasedByUser() &&
            hasActiveMouseReader() &&
            resolveMultiControlHandles().available
        applyCursorHideLocked(wantCursorHide)
    }

    private fun buildSnapshotLocked(): SessionRuntimeSnapshot {
        val failed = injectionFailedCount.get()
        val keyDown = receivedKeyDownCount.get()
        val keyUp = receivedKeyUpCount.get()
        val mouseEv = receivedMouseEventCount.get()
        val livePipeline = if (keyDown + keyUp + mouseEv > 0L) {
            "events_received"
        } else if (evdevStreams.isNotEmpty()) {
            "reader_operational"
        } else {
            inputPipelineState
        }
        return SessionRuntimeSnapshot(
            phase = activePhase,
            profileId = activeProfile?.id.orEmpty(),
            packageName = activeProfile?.packageName.orEmpty(),
            targetDisplayId = activeDisplayId,
            gameBounds = activeBounds,
            focusReason = activeFocusReason,
            controlCount = activeProfile?.controls?.size ?: 0,
            activeTouchCount = touchEngine.activeTouchCount(),
            connectedKeyboardsCount = detectedKeyboardsCount,
            connectedMiceCount = detectedMiceCount,
            androidKeyboardsCount = detectedAndroidKeyboardsCount,
            androidMiceCount = detectedAndroidMiceCount,
            activeEvdevReadersCount = evdevStreams.size,
            activeMouseReadersCount = activeMouseReadersCount(),
            discoverySource = lastDiscoverySource,
            selectedInputBackend = selectedInputBackend,
            inputPipelineState = livePipeline,
            inputReaderFailures = inputReaderFailures,
            lastMeaningfulInputFailure = lastMeaningfulInputFailure,
            receivedKeyDownCount = keyDown,
            receivedKeyUpCount = keyUp,
            receivedMouseEventCount = mouseEv,
            synDroppedCount = synDroppedCount.get(),
            matchedMappingEventCount = touchEngine.matchedMappingEventCount(),
            injectionAttemptCount = injectionAttemptCount.get(),
            injectionAcceptedCount = injectionAcceptedCount.get(),
            injectionFailedCount = failed,
            injectionErrorCount = failed,
            lastInjectionError = lastInjectionError,
            cursorLockRequested = activeProfile?.lockCursorDuringGameplay == true,
            cursorLockActive = cursorHideActive,
            cursorHideRuntimeStatus = cursorHideRuntimeStatus,
            cursorConfinementRuntimeStatus = cursorConfinementRuntimeStatus,
            lastCursorError = lastCursorError,
            cursorReleasedByUser = touchEngine.isCursorReleasedByUser(),
            mappingEnabledByUser = touchEngine.isMappingEnabledByUser(),
            endReason = endReason,
        )
    }

    private fun dispatchSnapshotLocked() {
        val cb = callback ?: return
        val payload = buildSnapshotLocked().toJson().toString()
        runCatching { cb.onSessionStateChanged(payload) }
    }

    // ---- Multi-touch Injection via Core ShellInput ----

    private fun injectTouchFrame(frame: MultiTouchEngine.TouchEventFrame): Boolean {
        val displayId = activeDisplayId
        if (displayId < 0 || frame.pointers.isEmpty()) return false
        injectionAttemptCount.incrementAndGet()
        val input = ensureShellInput() ?: run {
            injectionFailedCount.incrementAndGet()
            lastInjectionError = "shell_input_null"
            return false
        }
        val count = frame.pointers.size
        val props = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = frame.pointers[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            MotionEvent.PointerCoords().apply {
                x = frame.pointers[i].x
                y = frame.pointers[i].y
                pressure = frame.pointers[i].pressure
                size = 0.2f
            }
        }
        val motion = MotionEvent.obtain(
            frame.downTimeMs,
            frame.eventTimeMs,
            frame.action,
            count,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
        // ASYNC (0) for ultra-low latency during play; WAIT_FOR_FINISH (2) on CANCEL for guaranteed clean release.
        val mode = if (frame.action == MotionEvent.ACTION_CANCEL) 2 else 0
        return try {
            val ok = input.inject(motion, displayId, mode)
            if (ok) {
                injectionAcceptedCount.incrementAndGet()
            } else {
                injectionFailedCount.incrementAndGet()
                lastInjectionError = "inject_returned_false"
            }
            ok
        } catch (t: Throwable) {
            injectionFailedCount.incrementAndGet()
            lastInjectionError = formatError(t)
            false
        } finally {
            motion.recycle()
        }
    }

    private fun maybeRecenterLockedCursor(dx: Int, dy: Int) {
        if (!cursorHideActive || !sessionRunning || activePhase != SessionPhase.ACTIVE) return
        if (touchEngine.isCursorReleasedByUser()) return
        val bounds = activeBounds ?: return
        if (!bounds.isReliable || !bounds.focused) return

        accumulatedLockDriftX += dx
        accumulatedLockDriftY += dy
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastRecenterElapsedMs
        if (elapsed < MIN_RECENTER_COOLDOWN_MS) return

        val driftThreshold = (min(bounds.contentBounds.width, bounds.contentBounds.height) * 0.2f)
            .toInt()
            .coerceIn(48, 220)
        val driftExceeded = abs(accumulatedLockDriftX) >= driftThreshold || abs(accumulatedLockDriftY) >= driftThreshold
        if (!driftExceeded && elapsed < PERIODIC_RECENTER_MS) return

        val input = ensureShellInput() ?: run {
            cursorConfinementRuntimeStatus = "limited_hide_only"
            return
        }
        lastRecenterElapsedMs = now
        accumulatedLockDriftX = 0
        accumulatedLockDriftY = 0

        val cx = (bounds.contentBounds.left + bounds.contentBounds.right) * 0.5f
        val cy = (bounds.contentBounds.top + bounds.contentBounds.bottom) * 0.5f
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            },
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = cx
                y = cy
            },
        )
        val t = SystemClock.uptimeMillis()
        val hover = MotionEvent.obtain(
            t, t, MotionEvent.ACTION_HOVER_MOVE, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0,
        )
        try {
            val ok = input.injectMouse(hover, 0, activeDisplayId)
            cursorConfinementRuntimeStatus = if (ok) "active" else "limited_recenter_rejected"
        } catch (tErr: Throwable) {
            val msg = formatError(tErr)
            cursorConfinementRuntimeStatus = "failed:$msg"
            lastCursorError = "recenter:$msg"
        } finally {
            hover.recycle()
        }
    }

    // ---- Multi-Source Android + Linux evdev Discovery & Event-Driven Readers ----

    private data class EvdevProbeResult(
        val androidSummary: InputDeviceDiscovery.AndroidDiscoverySummary,
        val sysfsNodesCount: Int,
        val devInputNodesCount: Int,
        val procInputNodesCount: Int,
        val getEventStatus: String,
        val discoverySource: String,
        val pipelineState: String,
        val readableAny: Boolean,
        val detectedKeyboards: Int,
        val readableKeyboards: Int,
        val detectedMice: Int,
        val readableMice: Int,
        val errorSummary: String,
    )

    private data class FullDiscoveryBundle(
        val androidSummary: InputDeviceDiscovery.AndroidDiscoverySummary,
        val merged: InputDeviceDiscovery.MergedDiscoveryResult,
        val sysfsNodesCount: Int,
        val devInputNodesCount: Int,
        val procInputNodesCount: Int,
        val getEventStatus: String,
        val sourceErrors: List<String>,
    )

    private fun kernelSysfsWordBits(): Int =
        if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) 64 else 32

    private fun processInputEventIs64Bit(): Boolean =
        runCatching { Process.is64Bit() }.getOrElse { Build.SUPPORTED_64_BIT_ABIS.isNotEmpty() }

    private fun isPermissionDeniedError(err: Throwable?): Boolean {
        if (err == null) return false
        if (err is SecurityException) return true
        val msg = err.message.orEmpty().lowercase()
        return msg.contains("permission denied") || msg.contains("eacces") || msg.contains("eperm")
    }

    private fun probeMonitorGestureApiPresence(): String {
        cachedMonitorProbe?.let { return it }
        val result = runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as? IBinder
                ?: return@runCatching "no_binder"
            val iim = Class.forName("android.hardware.input.IInputManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder) ?: return@runCatching "no_iface"
            val hasMonitor = iim.javaClass.methods.any { it.name == "monitorGestureInput" }
            if (hasMonitor) "api_present_pointer_only" else "api_absent"
        }.getOrElse { "err:${it.javaClass.simpleName}" }
        cachedMonitorProbe = result
        return result
    }

    private fun queryAndroidInputSummary(): InputDeviceDiscovery.AndroidDiscoverySummary {
        return try {
            val im = shellContext()?.getSystemService(InputManager::class.java)
                ?: context?.getSystemService(InputManager::class.java)
            val ids = im?.inputDeviceIds ?: InputDevice.getDeviceIds() ?: IntArray(0)
            val infos = ArrayList<InputDeviceDiscovery.AndroidInputDeviceInfo>(ids.size)
            for (id in ids) {
                val dev = runCatching { im?.getInputDevice(id) ?: InputDevice.getDevice(id) }.getOrNull() ?: continue
                val isVirt = runCatching { dev.isVirtual }.getOrDefault(id < 0)
                val isExt = if (Build.VERSION.SDK_INT >= 29) {
                    runCatching { dev.isExternal }.getOrDefault(false)
                } else {
                    false
                }
                val hasGameplayKeys = if (!isVirt && id >= 0) {
                    runCatching {
                        val flags = dev.hasKeys(*ANDROID_GAMEPLAY_PROBE_KEYS)
                        flags.count { it } >= 4
                    }.getOrDefault(false)
                } else {
                    false
                }
                val hasMouseMotion = runCatching {
                    dev.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_MOUSE) != null &&
                        dev.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_MOUSE) != null
                }.getOrDefault(false)
                val hasRelMotion = runCatching {
                    dev.getMotionRange(MotionEvent.AXIS_RELATIVE_X, InputDevice.SOURCE_MOUSE_RELATIVE) != null ||
                        dev.getMotionRange(MotionEvent.AXIS_RELATIVE_Y, InputDevice.SOURCE_MOUSE_RELATIVE) != null ||
                        dev.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_MOUSE_RELATIVE) != null
                }.getOrDefault(false)
                infos.add(
                    InputDeviceDiscovery.AndroidInputDeviceInfo(
                        id = id,
                        name = dev.name.orEmpty(),
                        descriptor = dev.descriptor.orEmpty(),
                        vendorId = dev.vendorId,
                        productId = dev.productId,
                        sources = dev.sources,
                        keyboardType = dev.keyboardType,
                        isVirtual = isVirt,
                        isExternal = isExt,
                        hasGameplayKeys = hasGameplayKeys,
                        hasMouseMotion = hasMouseMotion,
                        hasRelativeMotion = hasRelMotion,
                    ),
                )
            }
            InputDeviceDiscovery.summarizeAndroidDevices(infos)
        } catch (t: Throwable) {
            InputDeviceDiscovery.AndroidDiscoverySummary(
                classifiedDevices = emptyList(),
                keyboardCount = 0,
                mouseCount = 0,
                externalCount = 0,
                virtualSkippedCount = 0,
                error = formatError(t),
            )
        }
    }

    private fun readSysfsInputNodes(errors: MutableList<String>): List<InputDeviceDiscovery.LinuxNodeMetadata> {
        val sysDir = File("/sys/class/input")
        val listing = runCatching { sysDir.listFiles() }.getOrElse { err ->
            errors.add("sysfs_list:${formatError(err)}")
            return emptyList()
        } ?: run {
            errors.add("sysfs_unreadable")
            return emptyList()
        }

        val out = mutableListOf<InputDeviceDiscovery.LinuxNodeMetadata>()
        var capsDeniedCount = 0
        for (node in listing) {
            val name = node.name
            if (!name.startsWith("event")) continue
            val devName = runCatching { File(node, "device/name").readText().trim() }.getOrNull()
            val evRes = runCatching { File(node, "device/capabilities/ev").readText() }
            val keyRes = runCatching { File(node, "device/capabilities/key").readText() }
            val relRes = runCatching { File(node, "device/capabilities/rel").readText() }
            val absRes = runCatching { File(node, "device/capabilities/abs").readText() }
            val vendorHex = runCatching { File(node, "device/id/vendor").readText().trim() }.getOrNull()
            val productHex = runCatching { File(node, "device/id/product").readText().trim() }.getOrNull()
            val sysPath = runCatching { node.canonicalPath }.getOrNull()

            if (evRes.isFailure && keyRes.isFailure && relRes.isFailure) {
                capsDeniedCount++
            }
            out.add(
                InputDeviceDiscovery.LinuxNodeMetadata(
                    eventName = name,
                    name = devName?.takeIf { it.isNotBlank() },
                    vendorId = vendorHex?.toIntOrNull(16) ?: 0,
                    productId = productHex?.toIntOrNull(16) ?: 0,
                    sysfsPath = sysPath,
                    evCapsHex = evRes.getOrNull(),
                    keyCapsHex = keyRes.getOrNull(),
                    relCapsHex = relRes.getOrNull(),
                    absCapsHex = absRes.getOrNull(),
                    source = "sysfs",
                ),
            )
        }
        if (capsDeniedCount > 0) {
            errors.add("sysfs_caps_unreadable:$capsDeniedCount/${out.size}")
        }
        return out
    }

    private fun readProcBusInputDevices(errors: MutableList<String>): List<InputDeviceDiscovery.LinuxNodeMetadata> {
        val file = File("/proc/bus/input/devices")
        val content = runCatching { file.readText() }.getOrElse { err ->
            errors.add("proc_input:${formatError(err)}")
            return emptyList()
        }
        return InputDeviceDiscovery.parseProcBusInputDevices(content)
    }

    private fun listDevInputEventNames(errors: MutableList<String>): Set<String> {
        val dir = File("/dev/input")
        val files = runCatching { dir.listFiles() }.getOrElse { err ->
            errors.add("dev_input_list:${formatError(err)}")
            return emptySet()
        } ?: run {
            errors.add("dev_input_unreadable")
            return emptySet()
        }
        val names = LinkedHashSet<String>()
        for (f in files) {
            if (f.name.startsWith("event")) names.add(f.name)
        }
        return names
    }

    /**
     * Bounded, one-time capability inspection using `/system/bin/getevent`.
     * Never called per event or in a polling loop; cached until hotplug or explicit capability probe.
     */
    private fun runBoundedGetEventProbe(wordBits: Int): CachedGetEventResult {
        val now = SystemClock.elapsedRealtime()
        cachedGetEvent?.let { prev ->
            if ((now - prev.timestampMs) < GETEVENT_CACHE_TTL_MS) return prev
        }

        val candidates = listOf(
            listOf("/system/bin/getevent", "-ilp"),
            listOf("/system/bin/getevent", "-lp"),
            listOf("/system/bin/getevent", "-p"),
        )
        var bestStatus = "unavailable"
        var bestParse = InputDeviceDiscovery.GetEventParseResult(emptyList(), emptyList())

        for (cmd in candidates) {
            val outcome = runCatching {
                val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                try {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    val input = proc.inputStream
                    val deadline = SystemClock.elapsedRealtime() + GETEVENT_TIMEOUT_MS
                    while (SystemClock.elapsedRealtime() < deadline) {
                        while (input.available() > 0 && out.size() < GETEVENT_MAX_BYTES) {
                            val r = input.read(buf, 0, minOf(buf.size, GETEVENT_MAX_BYTES - out.size()))
                            if (r <= 0) break
                            out.write(buf, 0, r)
                        }
                        if (runCatching { proc.exitValue() }.isSuccess) break
                        if (out.size() >= GETEVENT_MAX_BYTES) break
                        Thread.sleep(15L)
                    }
                    val finished = proc.waitFor(100L, TimeUnit.MILLISECONDS)
                    while (input.available() > 0 && out.size() < GETEVENT_MAX_BYTES) {
                        val r = input.read(buf, 0, minOf(buf.size, GETEVENT_MAX_BYTES - out.size()))
                        if (r <= 0) break
                        out.write(buf, 0, r)
                    }
                    val text = out.toString("UTF-8")
                    val parsed = InputDeviceDiscovery.parseGetEventOutput(text, wordBits)
                    Triple(finished, parsed, if (finished) proc.exitValue() else -1)
                } finally {
                    proc.destroyForcibly()
                }
            }
            val res = outcome.getOrNull()
            if (res == null) {
                bestStatus = "err:${outcome.exceptionOrNull()?.javaClass?.simpleName ?: "exec"}"
                continue
            }
            val (finished, parsed, exitCode) = res
            if (parsed.nodes.isNotEmpty() || parsed.errors.isNotEmpty()) {
                bestParse = parsed
                val flag = cmd.last()
                bestStatus = if (parsed.nodes.isNotEmpty()) "ok($flag:${parsed.nodes.size})" else "denied($flag:${parsed.errors.size})"
                break
            }
            bestStatus = if (!finished) "timeout" else "empty(rc=$exitCode)"
        }

        return CachedGetEventResult(bestStatus, bestParse, SystemClock.elapsedRealtime()).also {
            cachedGetEvent = it
        }
    }

    private fun discoverInputDevices(allowGetEventFallback: Boolean): FullDiscoveryBundle {
        val wordBits = kernelSysfsWordBits()
        val sourceErrors = mutableListOf<String>()
        val androidSummary = queryAndroidInputSummary()
        val sysfsNodes = readSysfsInputNodes(sourceErrors)
        val procNodes = readProcBusInputDevices(sourceErrors)
        val devNames = listDevInputEventNames(sourceErrors)

        val preliminary = InputDeviceDiscovery.mergeAndClassifyNodes(
            sysfsNodes = sysfsNodes,
            procNodes = procNodes,
            getEventNodes = emptyList(),
            devEventNames = devNames,
            androidDevices = androidSummary.classifiedDevices,
            wordBits = wordBits,
        )

        val needsGetEvent = allowGetEventFallback && (
            preliminary.classifiedNodes.isEmpty() ||
                (androidSummary.keyboardCount > 0 && preliminary.detectedKeyboards == 0) ||
                (androidSummary.mouseCount > 0 && preliminary.detectedMice == 0) ||
                preliminary.hadMissingCaps
            )

        val getEventRes = if (needsGetEvent) {
            runBoundedGetEventProbe(wordBits)
        } else {
            cachedGetEvent
        }
        val getEventStatus = getEventRes?.status ?: "skipped"
        val getEventNodes = getEventRes?.parseResult?.nodes.orEmpty()
        if (getEventRes != null && getEventRes.parseResult.errors.isNotEmpty()) {
            sourceErrors.addAll(getEventRes.parseResult.errors.take(2).map { "ge:$it" })
        }

        val merged = if (getEventNodes.isNotEmpty()) {
            InputDeviceDiscovery.mergeAndClassifyNodes(
                sysfsNodes = sysfsNodes,
                procNodes = procNodes,
                getEventNodes = getEventNodes,
                devEventNames = devNames,
                androidDevices = androidSummary.classifiedDevices,
                wordBits = wordBits,
            )
        } else {
            preliminary
        }

        return FullDiscoveryBundle(
            androidSummary = androidSummary,
            merged = merged,
            sysfsNodesCount = sysfsNodes.size,
            devInputNodesCount = devNames.size,
            procInputNodesCount = procNodes.size,
            getEventStatus = getEventStatus,
            sourceErrors = sourceErrors,
        )
    }

    private fun recordMeaningfulFailure(failure: String) {
        if (failure.isNotBlank()) {
            lastMeaningfulInputFailure = failure
        }
    }

    private fun probeEvdevDevices(): EvdevProbeResult {
        val bundle = discoverInputDevices(allowGetEventFallback = true)
        val merged = bundle.merged
        var readable = false
        var readableKb = 0
        var readableMouse = 0
        var hadPermDenied = false
        var hadReaderErr = false
        val openErrors = LinkedHashSet<String>()

        for (node in merged.classifiedNodes) {
            val isKb = node.role == EvdevInputParser.DeviceRole.KEYBOARD || node.role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE
            val isMouse = node.role == EvdevInputParser.DeviceRole.MOUSE || node.role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE
            val openResult = runCatching {
                FileInputStream(File(node.devPath)).use { true }
            }
            if (openResult.isSuccess) {
                readable = true
                if (isKb) readableKb++
                if (isMouse) readableMouse++
            } else {
                val ex = openResult.exceptionOrNull()
                if (isPermissionDeniedError(ex)) hadPermDenied = true else hadReaderErr = true
                val err = ex?.let { formatError(it) } ?: "open_failed"
                if (openErrors.size < 3) openErrors.add("${node.eventName}:$err")
            }
        }

        val pipelineState = InputDeviceDiscovery.classifyPipelineState(
            androidKb = bundle.androidSummary.keyboardCount,
            androidMouse = bundle.androidSummary.mouseCount,
            totalCandidateNodes = merged.totalCandidateNodes,
            linuxKb = merged.detectedKeyboards,
            linuxMouse = merged.detectedMice,
            readableNodes = readableKb + readableMouse,
            activeReaders = evdevStreams.size,
            eventsReceived = receivedKeyDownCount.get() + receivedKeyUpCount.get() + receivedMouseEventCount.get(),
            hadMissingCaps = merged.hadMissingCaps,
            hadPermissionDenied = hadPermDenied,
            hadReaderError = hadReaderErr,
        )

        val errSummary = buildList {
            addAll(openErrors)
            if (openErrors.isEmpty() && !readable) {
                add(pipelineState)
            }
            addAll(bundle.sourceErrors.take(2))
        }.distinct().joinToString("; ")

        detectedAndroidKeyboardsCount = bundle.androidSummary.keyboardCount
        detectedAndroidMiceCount = bundle.androidSummary.mouseCount
        detectedKeyboardsCount = merged.detectedKeyboards
        detectedMiceCount = merged.detectedMice
        lastDiscoverySource = merged.discoverySource
        inputPipelineState = pipelineState
        if (!readable && errSummary.isNotBlank()) {
            recordMeaningfulFailure(errSummary)
        }

        return EvdevProbeResult(
            androidSummary = bundle.androidSummary,
            sysfsNodesCount = bundle.sysfsNodesCount,
            devInputNodesCount = bundle.devInputNodesCount,
            procInputNodesCount = bundle.procInputNodesCount,
            getEventStatus = bundle.getEventStatus,
            discoverySource = merged.discoverySource,
            pipelineState = pipelineState,
            readableAny = readable,
            detectedKeyboards = merged.detectedKeyboards,
            readableKeyboards = readableKb,
            detectedMice = merged.detectedMice,
            readableMice = readableMouse,
            errorSummary = errSummary,
        )
    }

    private fun startEvdevReadersLocked() = synchronized(evdevLock) {
        evdevEnabled.set(true)
        attachEvdevDevicesLocked()
    }

    private fun stopEvdevReadersLocked() = synchronized(evdevLock) {
        evdevEnabled.set(false)
        for ((_, stream) in evdevStreams) {
            runCatching { stream.close() }
        }
        evdevStreams.clear()
        evdevRoles.clear()
        for ((_, thread) in evdevThreads) {
            runCatching { thread.interrupt() }
        }
        evdevThreads.clear()
    }

    private fun attachEvdevDevicesLocked() {
        val bundle = discoverInputDevices(allowGetEventFallback = true)
        val merged = bundle.merged
        val is64Bit = processInputEventIs64Bit()
        val structSize = if (is64Bit) EvdevInputParser.STRUCT_SIZE_64 else EvdevInputParser.STRUCT_SIZE_32

        val livePaths = HashSet<String>()
        val openErrors = LinkedHashSet<String>()
        var hadPermDenied = false
        var hadReaderErr = false

        for (node in merged.classifiedNodes) {
            val devPath = node.devPath
            val name = node.eventName
            val role = node.role
            livePaths.add(devPath)

            if (evdevStreams.containsKey(devPath)) {
                evdevRoles[devPath] = role
                continue
            }

            val streamResult = runCatching { FileInputStream(File(devPath)) }
            val stream = streamResult.getOrNull()
            if (stream == null) {
                val ex = streamResult.exceptionOrNull()
                if (isPermissionDeniedError(ex)) hadPermDenied = true else hadReaderErr = true
                val err = ex?.let { formatError(it) } ?: "open_failed"
                if (openErrors.size < 3) openErrors.add("$name:$err")
                continue
            }
            evdevStreams[devPath] = stream
            evdevRoles[devPath] = role

            val reader = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                    val buf = ByteArray(structSize * 32)
                    val decoder = EvdevInputParser.StreamDecoder(is64Bit)
                    val eventListener = object : EvdevInputParser.StreamEventListener {
                        override fun onKey(code: Int, value: Int) {
                            val isMouseBtn = code >= InputBindings.EVDEV_BTN_LEFT && code <= InputBindings.EVDEV_BTN_EXTRA
                            if (isMouseBtn) {
                                if (value == 0 || value == 1) receivedMouseEventCount.incrementAndGet()
                            } else {
                                if (value == 1) {
                                    receivedKeyDownCount.incrementAndGet()
                                } else if (value == 0) {
                                    receivedKeyUpCount.incrementAndGet()
                                }
                            }
                            touchEngine.onEvdevKeyOrButton(code, value)
                        }

                        override fun onRelativeMove(dx: Int, dy: Int) {
                            receivedMouseEventCount.incrementAndGet()
                            touchEngine.onRelativeMouseMove(dx, dy)
                            maybeRecenterLockedCursor(dx, dy)
                        }

                        override fun onSyncDropped() {
                            synDroppedCount.incrementAndGet()
                            touchEngine.onInputSyncDropped()
                        }
                    }

                    try {
                        while (evdevEnabled.get() && !Thread.currentThread().isInterrupted) {
                            val n = stream.read(buf, 0, buf.size)
                            if (n <= 0) break
                            decoder.feed(buf, n, eventListener)
                        }
                    } catch (_: Throwable) {
                        // Device disconnected or stream closed on stopSession.
                    } finally {
                        decoder.reset()
                        runCatching { stream.close() }
                        val removed = evdevStreams.remove(devPath, stream)
                        if (removed) {
                            evdevRoles.remove(devPath)
                        }
                        evdevThreads.remove(devPath)
                        if (evdevEnabled.get()) {
                            // Device unplugged during gameplay: clear any held touches from that device
                            // and recompute phase/cursor so no key or cursor stays stuck.
                            touchEngine.onInputSyncDropped()
                            synchronized(lock) {
                                if (sessionRunning) {
                                    val prevPhase = activePhase
                                    selectedInputBackend = if (evdevStreams.isNotEmpty()) "evdev_direct" else "none"
                                    recomputePhaseAndCursorLocked()
                                    if (prevPhase != activePhase || evdevStreams.isEmpty()) {
                                        dispatchSnapshotLocked()
                                    }
                                }
                            }
                        }
                    }
                },
                "gamemapper_evdev_$name",
            ).apply {
                isDaemon = true
                start()
            }
            evdevThreads[devPath] = reader
        }

        // Prune streams whose nodes disappeared.
        val stale = evdevStreams.keys.filter { it !in livePaths }
        for (path in stale) {
            evdevStreams.remove(path)?.let { runCatching { it.close() } }
            evdevRoles.remove(path)
            evdevThreads.remove(path)?.let { runCatching { it.interrupt() } }
        }

        detectedAndroidKeyboardsCount = bundle.androidSummary.keyboardCount
        detectedAndroidMiceCount = bundle.androidSummary.mouseCount
        detectedKeyboardsCount = merged.detectedKeyboards
        detectedMiceCount = merged.detectedMice
        lastDiscoverySource = merged.discoverySource
        selectedInputBackend = if (evdevStreams.isNotEmpty()) "evdev_direct" else "none"

        val pipelineState = InputDeviceDiscovery.classifyPipelineState(
            androidKb = bundle.androidSummary.keyboardCount,
            androidMouse = bundle.androidSummary.mouseCount,
            totalCandidateNodes = merged.totalCandidateNodes,
            linuxKb = merged.detectedKeyboards,
            linuxMouse = merged.detectedMice,
            readableNodes = evdevStreams.size,
            activeReaders = evdevStreams.size,
            eventsReceived = receivedKeyDownCount.get() + receivedKeyUpCount.get() + receivedMouseEventCount.get(),
            hadMissingCaps = merged.hadMissingCaps,
            hadPermissionDenied = hadPermDenied,
            hadReaderError = hadReaderErr,
        )
        inputPipelineState = pipelineState

        inputReaderFailures = if (evdevStreams.isNotEmpty()) {
            ""
        } else {
            buildList {
                addAll(openErrors)
                if (openErrors.isEmpty()) {
                    add(pipelineState)
                }
                addAll(bundle.sourceErrors.take(2))
            }.distinct().joinToString("; ")
        }
        if (inputReaderFailures.isNotBlank()) {
            recordMeaningfulFailure(inputReaderFailures)
        }
    }

    private fun scheduleHotplugRescan() {
        cachedGetEvent = null
        hotplugRescanTask1?.cancel(false)
        hotplugRescanTask2?.cancel(false)
        val rescan = Runnable {
            if (!evdevEnabled.get()) return@Runnable
            synchronized(evdevLock) {
                if (evdevEnabled.get()) attachEvdevDevicesLocked()
            }
            synchronized(lock) {
                if (sessionRunning) {
                    recomputePhaseAndCursorLocked()
                    dispatchSnapshotLocked()
                }
            }
        }
        // Bounded two-stage rescan (150ms + 650ms) to allow USB/Bluetooth HID evdev nodes to finish appearing.
        hotplugRescanTask1 = scheduler.schedule(rescan, 150L, TimeUnit.MILLISECONDS)
        hotplugRescanTask2 = scheduler.schedule(rescan, 650L, TimeUnit.MILLISECONDS)
    }

    // ---- Event-Driven Display & InputDevice Listeners + Lightweight Binder Focus Check ----

    private fun registerSystemListenersLocked() {
        val ctx = shellContext() ?: return
        val dm = ctx.getSystemService(DisplayManager::class.java)
        if (dm != null && displayListener == null) {
            val dl = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) {
                    synchronized(lock) {
                        if (sessionRunning && displayId == activeDisplayId) {
                            stopSessionLocked("target_display_disconnected", notify = true)
                        }
                    }
                }

                override fun onDisplayChanged(displayId: Int) {
                    synchronized(lock) {
                        if (!sessionRunning || displayId != activeDisplayId) return
                        refreshGameBoundsAndFocusLocked()
                    }
                }
            }
            runCatching {
                dm.registerDisplayListener(dl, listenerHandler)
                displayListener = dl
            }
        }

        val im = ctx.getSystemService(InputManager::class.java)
        if (im != null && inputDeviceListener == null) {
            val il = object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) {
                    cachedGetEvent = null
                    if (evdevEnabled.get()) scheduleHotplugRescan()
                }

                override fun onInputDeviceRemoved(deviceId: Int) {
                    cachedGetEvent = null
                    if (evdevEnabled.get()) scheduleHotplugRescan()
                }

                override fun onInputDeviceChanged(deviceId: Int) {
                    cachedGetEvent = null
                    if (evdevEnabled.get()) scheduleHotplugRescan()
                }
            }
            runCatching {
                im.registerInputDeviceListener(il, listenerHandler)
                inputDeviceListener = il
            }
        }
    }

    private fun unregisterSystemListenersLocked() {
        val ctx = shellContext() ?: return
        displayListener?.let { dl ->
            runCatching { ctx.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(dl) }
            displayListener = null
        }
        inputDeviceListener?.let { il ->
            runCatching { ctx.getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(il) }
            inputDeviceListener = null
        }
    }

    private fun startFocusWatchLocked() {
        focusWatchTask?.cancel(false)
        // Lightweight Binder-only task check (zero dumpsys subprocesses, 1s cadence while playing)
        // to detect game close, app switch, or window resize cleanly.
        focusWatchTask = scheduler.scheduleWithFixedDelay(
            {
                synchronized(lock) {
                    if (!sessionRunning) return@synchronized
                    refreshGameBoundsAndFocusLocked()
                }
            },
            750L,
            1_000L,
            TimeUnit.MILLISECONDS,
        )
    }

    @Volatile private var lastSnapshotDispatchElapsedMs: Long = 0L

    private fun refreshGameBoundsAndFocusLocked() {
        if (!sessionRunning) return
        val profile = activeProfile ?: return
        val displayOnline = queryLiveDisplaysInternal().any { it.displayId == activeDisplayId && it.stateOn }
        if (!displayOnline) {
            stopSessionLocked("target_display_disconnected", notify = true)
            return
        }
        val prevBounds = activeBounds
        val prevPhase = activePhase
        val nextBounds = resolveGameBoundsInternal(profile.packageName, activeDisplayId)
        activeBounds = nextBounds
        touchEngine.updateBoundsAndFocus(nextBounds, nextBounds?.focused == true)
        recomputePhaseAndCursorLocked()
        val now = SystemClock.elapsedRealtime()
        val periodicSyncDue = (now - lastSnapshotDispatchElapsedMs) >= 5_000L
        if (prevBounds != nextBounds || prevPhase != activePhase || periodicSyncDue) {
            lastSnapshotDispatchElapsedMs = now
            dispatchSnapshotLocked()
        }
    }

    // ---- Display & Binder Task/Window Inspection (Zero Continuous Dumpsys) ----

    private fun queryLiveDisplaysInternal(): List<LiveDisplayInfo> {
        return runCatching {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val ids = (dmgClass.getMethod("getDisplayIds").invoke(dmg) as? IntArray)
                ?: intArrayOf(Display.DEFAULT_DISPLAY)
            val getDisplayInfo = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
            val defaultInfo = runCatching { getDisplayInfo.invoke(dmg, Display.DEFAULT_DISPLAY) }.getOrNull()
            val defaultLayerStack = readIntField(defaultInfo, "layerStack", Display.DEFAULT_DISPLAY)

            buildList {
                for (id in ids) {
                    val info = runCatching { getDisplayInfo.invoke(dmg, id) }.getOrNull() ?: continue
                    val state = readIntField(info, "state", Display.STATE_OFF)
                    val stateOn = state == Display.STATE_ON
                    val type = readIntField(info, "type", 0)
                    val name = readStringField(info, "name", "Display #$id")
                    val uniqueId = readStringField(info, "uniqueId", "")
                    val ownerPkg = readStringField(info, "ownerPackageName", "")
                    val layerStack = readIntField(info, "layerStack", id)
                    val width = readIntField(info, "logicalWidth", 0)
                    val height = readIntField(info, "logicalHeight", 0)
                    val dpi = readIntField(info, "logicalDensityDpi", 160)
                    val rotation = readIntField(info, "rotation", 0)

                    val classified = GameDisplayResolver.classifyDisplay(
                        displayId = id,
                        type = type,
                        stateOn = stateOn,
                        name = name,
                        ownerPackageName = ownerPkg,
                        layerStack = layerStack,
                        defaultLayerStack = defaultLayerStack,
                    ) ?: continue

                    val fullW = width.coerceAtLeast(1)
                    val fullH = height.coerceAtLeast(1)
                    val workRect = computeConservativeWorkArea(fullW, fullH, dpi, classified.first)
                    add(
                        LiveDisplayInfo(
                            displayId = id,
                            uniqueId = uniqueId,
                            name = name,
                            kind = classified.first,
                            widthPx = fullW,
                            heightPx = fullH,
                            dpi = dpi,
                            rotation = rotation,
                            workArea = workRect,
                            stateOn = stateOn,
                            dexPriority = classified.second,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun computeConservativeWorkArea(width: Int, height: Int, dpi: Int, kind: DisplayKind): PixelRect {
        // Reserve standard DeX taskbar height only when window appBounds isn't provided by ActivityTaskManager.
        if (!kind.isDexCapable) return PixelRect.fromDisplaySize(width, height)
        val taskbarPx = ((48f * dpi.coerceIn(120, 640)) / 160f).toInt().coerceIn(36, 96)
        return PixelRect(0, 0, width, (height - taskbarPx).coerceAtLeast(GameMapperConstants.MIN_GAME_BOUNDS_PX))
    }

    private data class GlobalFocusInfo(
        val taskId: Int?,
        val displayId: Int?,
        val packageName: String?,
    )

    private fun readGlobalFocusedRootTask(atm: Any): GlobalFocusInfo? = runCatching {
        val method = atm.javaClass.methods.firstOrNull {
            (it.name == "getFocusedRootTaskInfo" || it.name == "getFocusedStackInfo") && it.parameterTypes.isEmpty()
        } ?: return@runCatching null
        runCatching { method.isAccessible = true }
        val info = method.invoke(atm) ?: return@runCatching null
        val did = readIntField(info, "displayId", -1).takeIf { it >= 0 }
        val tid = readIntField(info, "taskId", -1).takeIf { it >= 0 }
        val topComp = readField(info, "topActivity") as? ComponentName
        val realComp = readField(info, "realActivity") as? ComponentName
        val baseComp = readField(info, "baseActivity") as? ComponentName
        val pkg = topComp?.packageName ?: realComp?.packageName ?: baseComp?.packageName
        GlobalFocusInfo(taskId = tid, displayId = did, packageName = pkg)
    }.getOrNull()

    private fun resolveGameBoundsInternal(packageName: String, targetDisplayId: Int): GameBounds? {
        if (packageName.isBlank() || targetDisplayId < 0) {
            activeFocusReason = "invalid_target"
            return null
        }
        val display = queryLiveDisplaysInternal().firstOrNull { it.displayId == targetDisplayId && it.stateOn }
            ?: run {
                activeFocusReason = "display_offline"
                return null
            }

        val atm = getActivityTaskManager()
        val tasks = readTasksOnDisplayViaBinder(atm, targetDisplayId)
        val globalFocus = atm?.let { readGlobalFocusedRootTask(it) }
        val resolution = GameWindowFocusResolver.resolve(
            allTasks = tasks,
            targetPackageName = packageName,
            targetDisplayId = targetDisplayId,
            globalFocusedTaskId = globalFocus?.taskId,
            globalFocusedDisplayId = globalFocus?.displayId,
            globalFocusedPackage = globalFocus?.packageName,
        )
        activeFocusReason = resolution.reason
        val matching = resolution.matchedTask ?: return null

        val winBounds = matching.bounds ?: display.workArea
        val isFreeform = GameWindowFocusResolver.isFreeformWindow(
            windowingMode = matching.windowingMode,
            windowBounds = winBounds,
            displayWidthPx = display.widthPx,
            displayHeightPx = display.heightPx,
        )

        return GameCoordinateMapper.deriveContentBounds(
            displayId = display.displayId,
            displayWidthPx = display.widthPx,
            displayHeightPx = display.heightPx,
            workArea = display.workArea,
            windowBounds = winBounds,
            appBounds = matching.appBounds,
            isFreeform = isFreeform,
            dpi = display.dpi,
            focused = resolution.focused && matching.visible,
            source = matching.source,
        )
    }

    private fun readTasksOnDisplayViaBinder(
        atm: Any?,
        targetDisplayId: Int,
    ): List<GameWindowFocusResolver.TaskSnapshot> {
        if (atm == null) return emptyList()
        var fromDisplayScopedApi = false
        val rawList: List<*> = runCatching {
            val m = atm.javaClass.methods.firstOrNull {
                it.name == "getAllRootTaskInfosOnDisplay" && it.parameterTypes.size == 1
            }
            if (m != null) {
                runCatching { m.isAccessible = true }
                (m.invoke(atm, targetDisplayId) as? List<*>)?.also { fromDisplayScopedApi = true }
            } else {
                null
            }
        }.getOrNull() ?: runCatching {
            val m = atm.javaClass.methods.firstOrNull {
                it.name == "getTasks" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (m != null) (m.invoke(atm, 24) as? List<*>) else null
        }.getOrNull() ?: runCatching {
            val m = atm.javaClass.methods.firstOrNull {
                it.name == "getTasks" && it.parameterTypes.size == 3
            }
            if (m != null) (m.invoke(atm, 24, false, false) as? List<*>) else null
        }.getOrNull() ?: emptyList<Any>()

        val records = ArrayList<GameWindowFocusResolver.TaskSnapshot>(rawList.size)
        for (info in rawList) {
            if (info == null) continue
            val fallbackDid = if (fromDisplayScopedApi) targetDisplayId else -1
            val did = readIntField(info, "displayId", fallbackDid)
            if (did < 0) continue

            val taskId = readIntField(info, "taskId", -1)
            val topComp = readField(info, "topActivity") as? ComponentName
            val realComp = readField(info, "realActivity") as? ComponentName
            val baseComp = readField(info, "baseActivity") as? ComponentName
            val pkg = topComp?.packageName ?: realComp?.packageName ?: baseComp?.packageName ?: continue

            val visible = readOptionalBoolField(info, "isVisible")
                ?: readOptionalBoolField(info, "visible")
                ?: readOptionalBoolMethod(info, "isVisible")
                ?: readOptionalBoolField(info, "isVisibleRequested")
                ?: true
            val explicitFocused = readOptionalBoolField(info, "isFocused")
                ?: readOptionalBoolField(info, "focused")
                ?: readOptionalBoolMethod(info, "isFocused")

            val config = readField(info, "configuration")
            val winCfg = config?.let { readField(it, "windowConfiguration") }
            val boundsRect = winCfg?.let { invokeRectMethod(it, "getBounds") }
                ?: (readField(info, "bounds") as? Rect)
            val appBoundsRect = winCfg?.let { invokeRectMethod(it, "getAppBounds") }
            val winMode = winCfg?.let { invokeIntMethod(it, "getWindowingMode", 1) } ?: 1

            records.add(
                GameWindowFocusResolver.TaskSnapshot(
                    taskId = taskId,
                    packageName = pkg,
                    displayId = did,
                    visible = visible,
                    explicitFocused = explicitFocused,
                    windowingMode = winMode,
                    bounds = boundsRect?.toPixelRect(),
                    appBounds = appBoundsRect?.toPixelRect(),
                    source = if (appBoundsRect != null) "atm_app_bounds" else "atm_bounds",
                ),
            )
        }
        return records
    }

    private fun getActivityTaskManager(): Any? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "activity_task") as? IBinder
            ?: return@runCatching null
        Class.forName("android.app.IActivityTaskManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
    }.getOrNull()

    private fun resolveMainComponent(packageName: String): String? {
        val pm = shellContext()?.packageManager ?: return null
        val launch = pm.getLaunchIntentForPackage(packageName)
        return launch?.component?.flattenToShortString()
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null &&
            drawable.bitmap.width == sizePx && drawable.bitmap.height == sizePx
        ) {
            return drawable.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }

    private fun Rect.toPixelRect(): PixelRect? =
        PixelRect(left, top, right, bottom).takeIf { it.isValid }

    private fun readField(target: Any, name: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun readIntField(target: Any?, name: String, fallback: Int): Int {
        if (target == null) return fallback
        return (readField(target, name) as? Number)?.toInt() ?: fallback
    }

    private fun readOptionalBoolField(target: Any?, name: String): Boolean? {
        if (target == null) return null
        return readField(target, name) as? Boolean
    }

    private fun readOptionalBoolMethod(target: Any?, name: String): Boolean? {
        if (target == null) return null
        return runCatching {
            val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
                ?: return@runCatching null
            runCatching { m.isAccessible = true }
            m.invoke(target) as? Boolean
        }.getOrNull()
    }

    private fun readStringField(target: Any?, name: String, fallback: String): String {
        if (target == null) return fallback
        return (readField(target, name) as? String)?.trim().orEmpty().ifEmpty { fallback }
    }

    private fun invokeRectMethod(target: Any, methodName: String): Rect? = runCatching {
        target.javaClass.getMethod(methodName).invoke(target) as? Rect
    }.getOrNull()

    private fun invokeIntMethod(target: Any, methodName: String, fallback: Int): Int = runCatching {
        (target.javaClass.getMethod(methodName).invoke(target) as? Number)?.toInt() ?: fallback
    }.getOrDefault(fallback)

    private fun readSemPlatformInt(): Int = runCatching {
        Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
    }.getOrDefault(0)

    companion object {
        private const val MULTICONTROL_DESCRIPTOR = "com.samsung.android.multicontrol.IMultiControlManager"
        private const val MIN_RECENTER_COOLDOWN_MS = 40L
        private const val PERIODIC_RECENTER_MS = 120L
        private const val GETEVENT_TIMEOUT_MS = 2_000L
        private const val GETEVENT_MAX_BYTES = 131_072
        private const val GETEVENT_CACHE_TTL_MS = 30_000L
        private val ANDROID_GAMEPLAY_PROBE_KEYS = intArrayOf(
            KeyEvent.KEYCODE_W,
            KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_S,
            KeyEvent.KEYCODE_D,
            KeyEvent.KEYCODE_Q,
            KeyEvent.KEYCODE_E,
            KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_F,
            KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_Z,
            KeyEvent.KEYCODE_X,
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_SHIFT_LEFT,
            KeyEvent.KEYCODE_CTRL_LEFT,
            KeyEvent.KEYCODE_1,
            KeyEvent.KEYCODE_2,
            KeyEvent.KEYCODE_3,
            KeyEvent.KEYCODE_4,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
        )
    }
}
