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
import android.view.MotionEvent
import com.dexadvanced.shizuku.ShellInput
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * Shizuku UID 2000 UserService for Game Mapper.
 *
 * Security & performance guarantees:
 * - Enforces `Process.myUid() == 2000` and owner app UID on every IPC.
 * - Event-driven `/dev/input/event*` blocking reads (zero CPU busy loop, zero polling, zero shell spawns).
 * - Uses Core `ShellInput` for multi-touch injection explicitly tagged with `targetDisplayId`.
 * - Never calls `/system/bin/dumpsys` during gameplay; inspects task focus & bounds via Binder IPC only.
 * - Never logs individual keystrokes, mouse coordinates, or screen content.
 * - Automatic `IBinder.linkToDeath` cleanup guarantees release of all active touches and cursor hide on crash/update.
 */
class GameMapperUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : IGameMapperService.Stub() {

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
    @Volatile private var multiControlObj: Any? = null
    @Volatile private var forceHideCursorMethod: Method? = null
    @Volatile private var cursorHideActive: Boolean = false
    @Volatile private var lastRecenterElapsedMs: Long = 0L

    // Active session state
    @Volatile private var sessionRunning: Boolean = false
    private var activeProfile: GameProfile? = null
    private var activeDisplayId: Int = Display.INVALID_DISPLAY
    private var activeBounds: GameBounds? = null
    private var activePhase: SessionPhase = SessionPhase.IDLE
    private var endReason: String = "none"
    private var clientToken: IBinder? = null
    private var clientDeathRecipient: IBinder.DeathRecipient? = null
    private var callback: IGameMapperCallback? = null

    private val injectionErrorCount = AtomicLong(0L)
    @Volatile private var lastInjectionError: String = ""

    // Evdev blocking readers (only active during a running session!)
    private val evdevEnabled = AtomicBoolean(false)
    private val evdevStreams = ConcurrentHashMap<String, FileInputStream>()
    private val evdevThreads = ConcurrentHashMap<String, Thread>()

    private var focusWatchTask: ScheduledFuture<*>? = null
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

    private fun resolveMultiControl(): Boolean {
        if (multiControlObj != null && forceHideCursorMethod != null) return true
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "multicontrol") as? IBinder
                ?: return@runCatching false
            if (!binder.isBinderAlive) return@runCatching false
            val desc = runCatching { binder.interfaceDescriptor }.getOrNull()
            if (desc != "com.samsung.android.multicontrol.IMultiControlManager") return@runCatching false
            val stub = Class.forName("com.samsung.android.multicontrol.IMultiControlManager\$Stub")
            val iface = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return@runCatching false
            val method = iface.javaClass.methods.firstOrNull { m ->
                m.name == "forceHideCursor" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Boolean::class.javaPrimitiveType
            } ?: return@runCatching false
            multiControlObj = iface
            forceHideCursorMethod = method
            true
        }.getOrDefault(false)
    }

    private fun applyCursorHideLocked(hide: Boolean) {
        if (hide == cursorHideActive) return
        if (!resolveMultiControl()) {
            cursorHideActive = false
            return
        }
        val obj = multiControlObj ?: return
        val method = forceHideCursorMethod ?: return
        val ok = runCatching {
            method.invoke(obj, hide)
            true
        }.getOrDefault(false)
        cursorHideActive = if (hide) ok else false
    }

    override fun probeCapabilities(targetDisplayId: Int): String = withShellIdentity {
        val inputReady = ensureShellInput() != null
        val mcReady = resolveMultiControl()
        val evdevScan = probeEvdevDevices()
        val atmReady = getActivityTaskManager() != null
        val oneUi = readSemPlatformInt()

        JSONObject()
            .put("ok", true)
            .put("shellUid", Process.myUid())
            .put("androidSdk", Build.VERSION.SDK_INT)
            .put("oneUiPlatform", oneUi)
            .put("shellInputReady", inputReady)
            .put("evdevReadable", evdevScan.readableAny)
            .put("keyboardNodesCount", evdevScan.keyboards)
            .put("mouseNodesCount", evdevScan.mice)
            .put("taskStackListenerReady", atmReady)
            .put("cursorHideSupported", mcReady)
            .put("cursorRecenterSupported", inputReady)
            .put(
                "detail",
                "uid=${Process.myUid()},sdk=${Build.VERSION.SDK_INT},oneui=$oneUi," +
                    "kb=${evdevScan.keyboards},mouse=${evdevScan.mice},evdev=${evdevScan.readableAny}," +
                    "shellInput=$inputReady,mcHide=$mcReady,atm=$atmReady",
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
            injectionErrorCount.set(0L)
            lastInjectionError = ""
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
            touchEngine.setEditingPaused(paused)
            if (paused) {
                applyCursorHideLocked(false)
                activePhase = SessionPhase.PAUSED_EDITING
            } else {
                // Re-resolve bounds after returning from editor.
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
        endReason = reason
        activePhase = SessionPhase.STOPPED

        focusWatchTask?.cancel(false)
        focusWatchTask = null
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

    private fun recomputePhaseAndCursorLocked() {
        if (!sessionRunning) {
            activePhase = SessionPhase.STOPPED
            applyCursorHideLocked(false)
            return
        }
        val profile = activeProfile
        val bounds = activeBounds
        val shouldBeActive = when {
            activePhase == SessionPhase.PAUSED_EDITING -> false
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
            resolveMultiControl()
        applyCursorHideLocked(wantCursorHide)
    }

    private fun buildSnapshotLocked(): SessionRuntimeSnapshot = SessionRuntimeSnapshot(
        phase = activePhase,
        profileId = activeProfile?.id.orEmpty(),
        packageName = activeProfile?.packageName.orEmpty(),
        targetDisplayId = activeDisplayId,
        gameBounds = activeBounds,
        controlCount = activeProfile?.controls?.size ?: 0,
        activeTouchCount = touchEngine.activeTouchCount(),
        injectionErrorCount = injectionErrorCount.get(),
        lastInjectionError = lastInjectionError,
        cursorLockRequested = activeProfile?.lockCursorDuringGameplay == true,
        cursorLockActive = cursorHideActive,
        cursorReleasedByUser = touchEngine.isCursorReleasedByUser(),
        mappingEnabledByUser = touchEngine.isMappingEnabledByUser(),
        endReason = endReason,
    )

    private fun dispatchSnapshotLocked() {
        val cb = callback ?: return
        val payload = buildSnapshotLocked().toJson().toString()
        runCatching { cb.onSessionStateChanged(payload) }
    }

    // ---- Multi-touch Injection via Core ShellInput ----

    private fun injectTouchFrame(frame: MultiTouchEngine.TouchEventFrame): Boolean {
        val displayId = activeDisplayId
        if (displayId < 0 || frame.pointers.isEmpty()) return false
        val input = ensureShellInput() ?: run {
            injectionErrorCount.incrementAndGet()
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
            if (!ok) {
                injectionErrorCount.incrementAndGet()
                lastInjectionError = "inject_returned_false"
            }
            ok
        } catch (t: Throwable) {
            injectionErrorCount.incrementAndGet()
            lastInjectionError = t.javaClass.simpleName
            false
        } finally {
            motion.recycle()
        }
    }

    private fun maybeRecenterLockedCursor() {
        if (!cursorHideActive || !sessionRunning) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecenterElapsedMs < 80L) return
        val bounds = activeBounds ?: return
        if (!bounds.isReliable || !bounds.focused) return
        val input = ensureShellInput() ?: return
        lastRecenterElapsedMs = now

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
            input.injectMouse(hover, 0, activeDisplayId)
        } catch (_: Throwable) {
        } finally {
            hover.recycle()
        }
    }

    // ---- Event-Driven Linux evdev Readers (Zero Polling, Zero Shell Spawn) ----

    private data class EvdevProbeResult(
        val readableAny: Boolean,
        val keyboards: Int,
        val mice: Int,
    )

    private fun probeEvdevDevices(): EvdevProbeResult {
        val nodes = runCatching { File("/sys/class/input").listFiles() }.getOrNull()
            ?: return EvdevProbeResult(false, 0, 0)
        val is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        val wordBits = if (is64Bit) 64 else 32
        var readable = false
        var kbCount = 0
        var mouseCount = 0

        for (node in nodes) {
            val name = node.name
            if (!name.startsWith("event")) continue
            val devName = runCatching { File(node, "device/name").readText().trim() }.getOrNull()
            val evHex = runCatching { File(node, "device/capabilities/ev").readText() }.getOrNull()
            val keyHex = runCatching { File(node, "device/capabilities/key").readText() }.getOrNull()
            val relHex = runCatching { File(node, "device/capabilities/rel").readText() }.getOrNull()
            val role = EvdevInputParser.classifyDevice(devName, evHex, keyHex, relHex, wordBits)
            if (role == EvdevInputParser.DeviceRole.NONE) continue
            val canOpen = runCatching {
                FileInputStream(File("/dev/input/$name")).use { true }
            }.getOrDefault(false)
            if (canOpen) {
                readable = true
                if (role == EvdevInputParser.DeviceRole.KEYBOARD || role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE) {
                    kbCount++
                }
                if (role == EvdevInputParser.DeviceRole.MOUSE || role == EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE) {
                    mouseCount++
                }
            }
        }
        return EvdevProbeResult(readable, kbCount, mouseCount)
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
        for ((_, thread) in evdevThreads) {
            runCatching { thread.interrupt() }
        }
        evdevThreads.clear()
    }

    private fun attachEvdevDevicesLocked() {
        val nodes = runCatching { File("/sys/class/input").listFiles() }.getOrNull() ?: return
        val is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        val wordBits = if (is64Bit) 64 else 32
        val structSize = if (is64Bit) 24 else 16

        for (node in nodes) {
            val name = node.name
            if (!name.startsWith("event")) continue
            val devPath = "/dev/input/$name"
            if (evdevStreams.containsKey(devPath)) continue

            val devName = runCatching { File(node, "device/name").readText().trim() }.getOrNull()
            val evHex = runCatching { File(node, "device/capabilities/ev").readText() }.getOrNull()
            val keyHex = runCatching { File(node, "device/capabilities/key").readText() }.getOrNull()
            val relHex = runCatching { File(node, "device/capabilities/rel").readText() }.getOrNull()
            val role = EvdevInputParser.classifyDevice(devName, evHex, keyHex, relHex, wordBits)
            if (role == EvdevInputParser.DeviceRole.NONE) continue

            val stream = runCatching { FileInputStream(File(devPath)) }.getOrNull() ?: continue
            evdevStreams[devPath] = stream

            val reader = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                    val buf = ByteArray(structSize * 16)
                    var carry = 0
                    var pendingDx = 0
                    var pendingDy = 0
                    try {
                        while (evdevEnabled.get() && !Thread.currentThread().isInterrupted) {
                            val n = stream.read(buf, carry, buf.size - carry)
                            if (n <= 0) break
                            val total = carry + n
                            var pos = 0
                            while (pos + structSize <= total) {
                                val ev = if (is64Bit) {
                                    EvdevInputParser.parseEvent64(buf, pos)
                                } else {
                                    EvdevInputParser.parseEvent32(buf, pos)
                                }
                                if (ev != null) {
                                    when (ev.type) {
                                        EvdevInputParser.EV_KEY -> {
                                            touchEngine.onEvdevKeyOrButton(ev.code, ev.value)
                                        }
                                        EvdevInputParser.EV_REL -> {
                                            when (ev.code) {
                                                EvdevInputParser.REL_X -> pendingDx += ev.value
                                                EvdevInputParser.REL_Y -> pendingDy += ev.value
                                            }
                                        }
                                        EvdevInputParser.EV_SYN -> {
                                            if (ev.code == EvdevInputParser.SYN_REPORT && (pendingDx != 0 || pendingDy != 0)) {
                                                val dx = pendingDx
                                                val dy = pendingDy
                                                pendingDx = 0
                                                pendingDy = 0
                                                touchEngine.onRelativeMouseMove(dx, dy)
                                                maybeRecenterLockedCursor()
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
                        // Device disconnected or stream closed on stopSession.
                    } finally {
                        runCatching { stream.close() }
                        evdevStreams.remove(devPath, stream)
                        evdevThreads.remove(devPath)
                    }
                },
                "gamemapper_evdev_$name",
            ).apply {
                isDaemon = true
                start()
            }
            evdevThreads[devPath] = reader
        }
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
                    synchronized(evdevLock) {
                        if (evdevEnabled.get()) attachEvdevDevicesLocked()
                    }
                }

                override fun onInputDeviceRemoved(deviceId: Int) = Unit
                override fun onInputDeviceChanged(deviceId: Int) {
                    synchronized(evdevLock) {
                        if (evdevEnabled.get()) attachEvdevDevicesLocked()
                    }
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
        if (prevBounds != nextBounds || prevPhase != activePhase) {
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

    private fun resolveGameBoundsInternal(packageName: String, targetDisplayId: Int): GameBounds? {
        if (packageName.isBlank() || targetDisplayId < 0) return null
        val display = queryLiveDisplaysInternal().firstOrNull { it.displayId == targetDisplayId && it.stateOn }
            ?: return null

        val tasks = readTasksOnDisplayViaBinder(targetDisplayId)
        val matching = tasks.firstOrNull { task ->
            task.packageName.equals(packageName, ignoreCase = true) && task.visible
        } ?: tasks.firstOrNull { task ->
            task.packageName.equals(packageName, ignoreCase = true)
        } ?: return null

        val winBounds = matching.bounds ?: display.workArea
        val isFreeform = matching.windowingMode == WINDOWING_MODE_FREEFORM ||
            (winBounds.width < display.widthPx - 8 || winBounds.height < display.heightPx - 8)

        return GameCoordinateMapper.deriveContentBounds(
            displayId = display.displayId,
            displayWidthPx = display.widthPx,
            displayHeightPx = display.heightPx,
            workArea = display.workArea,
            windowBounds = winBounds,
            appBounds = matching.appBounds,
            isFreeform = isFreeform,
            dpi = display.dpi,
            focused = matching.focused && matching.visible,
            source = matching.source,
        )
    }

    private data class BinderTaskRecord(
        val packageName: String,
        val displayId: Int,
        val visible: Boolean,
        val focused: Boolean,
        val windowingMode: Int,
        val bounds: PixelRect?,
        val appBounds: PixelRect?,
        val source: String,
    )

    private fun readTasksOnDisplayViaBinder(targetDisplayId: Int): List<BinderTaskRecord> {
        val atm = getActivityTaskManager() ?: return emptyList()
        val rawList: List<*> = runCatching {
            val m = atm.javaClass.methods.firstOrNull {
                it.name == "getAllRootTaskInfosOnDisplay" && it.parameterTypes.size == 1
            }
            if (m != null) (m.invoke(atm, targetDisplayId) as? List<*>) else null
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

        val focusedOnDisplay = rawList.indexOfFirst { info ->
            if (info == null) return@indexOfFirst false
            val did = readIntField(info, "displayId", -1)
            val vis = readBoolField(info, "isVisible", true)
            val foc = readBoolField(info, "isFocused", false)
            did == targetDisplayId && vis && foc
        }

        val records = ArrayList<BinderTaskRecord>(rawList.size)
        rawList.forEachIndexed { idx, info ->
            if (info == null) return@forEachIndexed
            val did = readIntField(info, "displayId", targetDisplayId)
            if (did != targetDisplayId) return@forEachIndexed
            val topComp = readField(info, "topActivity") as? ComponentName
            val baseComp = readField(info, "baseActivity") as? ComponentName
            val pkg = topComp?.packageName ?: baseComp?.packageName ?: return@forEachIndexed
            val visible = readBoolField(info, "isVisible", true)
            val explicitFocused = readBoolField(info, "isFocused", false)
            val focused = if (focusedOnDisplay >= 0) explicitFocused else (visible && idx == 0)

            val config = readField(info, "configuration")
            val winCfg = config?.let { readField(it, "windowConfiguration") }
            val boundsRect = winCfg?.let { invokeRectMethod(it, "getBounds") }
                ?: (readField(info, "bounds") as? Rect)
            val appBoundsRect = winCfg?.let { invokeRectMethod(it, "getAppBounds") }
            val winMode = winCfg?.let { invokeIntMethod(it, "getWindowingMode", 1) } ?: 1

            records.add(
                BinderTaskRecord(
                    packageName = pkg,
                    displayId = did,
                    visible = visible,
                    focused = focused,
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

    private fun readBoolField(target: Any?, name: String, fallback: Boolean): Boolean {
        if (target == null) return fallback
        return (readField(target, name) as? Boolean) ?: fallback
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
        private const val WINDOWING_MODE_FREEFORM = 5
    }
}
