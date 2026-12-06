package com.dexadvanced.phonemirror

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Shizuku UserService (UID 2000) mirroring Display.DEFAULT_DISPLAY and injecting input to it. */
class PhoneMirrorShellService(private val context: Context) : IPhoneMirror.Stub() {
    private val ownerUid = context.applicationInfo.uid
    private val lock = Any()

    private val displayManagerGlobal by lazy {
        Class.forName("android.hardware.display.DisplayManagerGlobal")
            .getMethod("getInstance")
            .invoke(null)!!
    }
    private val getDisplayIdsMethod: Method by lazy {
        displayManagerGlobal.javaClass.getMethod("getDisplayIds", Boolean::class.javaPrimitiveType)
    }
    private val getDisplayInfoMethod: Method by lazy {
        displayManagerGlobal.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
    }

    private val inputManager: Any by lazy {
        val clazz = runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }
            .getOrElse { Class.forName("android.hardware.input.InputManager") }
        clazz.getMethod("getInstance").invoke(null)!!
    }
    private val injectInputMethod: Method by lazy {
        inputManager.javaClass.getMethod(
            "injectInputEvent",
            InputEvent::class.java,
            Int::class.javaPrimitiveType,
        )
    }
    private val setDisplayIdMethod: Method by lazy {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }
    private val windowManager: Any? by lazy {
        runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "window") as? IBinder
                ?: return@runCatching null
            Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.getOrNull()
    }
    private val setInTouchModeDisplayMethod: Method? by lazy {
        runCatching {
            windowManager?.javaClass?.getMethod(
                "setInTouchMode",
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }
    private val setInTouchModeMethod: Method? by lazy {
        runCatching {
            windowManager?.javaClass?.getMethod("setInTouchMode", Boolean::class.javaPrimitiveType)
        }.getOrNull()
    }
    private val setFocusedDisplayMethod: Method? by lazy {
        runCatching {
            windowManager?.javaClass?.getMethod("setFocusedDisplay", Int::class.javaPrimitiveType)
        }.getOrNull()
    }

    private var activeSession: MirrorSession? = null
    private var activeDownTime: Long = 0L
    private val keyDownTimes = HashMap<Int, Long>()
    private var physicalScreenOff = false
    private var mirrorRequestedScreenOff = false
    private var dexAlwaysScreenOff = false
    private var biometricWakeActive = false
    private var lastBiometricSeenAtMs = 0L
    private var displayWakeLock: PowerManager.WakeLock? = null
    private var dexWatcherThread: HandlerThread? = null
    private var dexWatcherHandler: Handler? = null
    private var dexDisplayListener: DisplayManager.DisplayListener? = null
    private val dexPollRunnable = Runnable { tickDexWatcher() }

    override fun startMirror(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
        preferScreenshot: Boolean,
        lifetime: IBinder?,
    ): Bundle = asShell {
        stopSessionLocked()
        val safeWidth = width.coerceAtLeast(2)
        val safeHeight = height.coerceAtLeast(2)
        val safeDpi = dpi.coerceIn(120, 640)

        var virtualDisplay: VirtualDisplay? = null
        var backend = BACKEND_SCREEN_CAPTURE
        var fallbackReason = ""

        if (!preferScreenshot) {
            try {
                virtualDisplay = createAutoMirrorVirtualDisplay(surface, safeWidth, safeHeight, safeDpi)
                backend = BACKEND_VIRTUAL_DISPLAY
            } catch (error: Throwable) {
                fallbackReason = describe(error)
                Log.w(TAG, "AUTO_MIRROR VirtualDisplay failed, falling back to ScreenCapture: $fallbackReason")
            }
        }

        val session = if (virtualDisplay != null) {
            MirrorSession(
                surface = surface,
                virtualDisplay = virtualDisplay,
                captureThread = null,
                lifetime = lifetime,
                targetWidth = safeWidth,
                targetHeight = safeHeight,
                targetDpi = safeDpi,
            )
        } else {
            val token = resolveDefaultDisplayToken()
                ?: error("Không tìm thấy DisplayToken của màn hình điện thoại.")
            val created = MirrorSession(
                surface = surface,
                virtualDisplay = null,
                captureThread = null,
                lifetime = lifetime,
                targetWidth = safeWidth,
                targetHeight = safeHeight,
                targetDpi = safeDpi,
                displayToken = token,
            )
            created.startCaptureLoop()
            created
        }

        if (lifetime != null) {
            try {
                lifetime.linkToDeath(session.deathRecipient, 0)
            } catch (_: Throwable) {
                session.close()
                error("Tiến trình ứng dụng đã đóng trước khi bắt đầu phản chiếu.")
            }
        }
        activeSession = session

        Bundle().apply {
            putString("backend", backend)
            if (fallbackReason.isNotEmpty()) putString("fallbackReason", fallbackReason)
        }
    }

    override fun resizeMirror(width: Int, height: Int, dpi: Int): Boolean = asShell {
        val session = activeSession ?: return@asShell false
        val safeWidth = width.coerceAtLeast(2)
        val safeHeight = height.coerceAtLeast(2)
        val safeDpi = dpi.coerceIn(120, 640)
        session.targetWidth = safeWidth
        session.targetHeight = safeHeight
        session.targetDpi = safeDpi
        session.virtualDisplay?.resize(safeWidth, safeHeight, safeDpi)
        true
    }

    override fun stopMirror() {
        asShell {
            mirrorRequestedScreenOff = false
            stopSessionLocked()
            enforceEffectiveScreenStateLocked()
        }
    }

    override fun getPhoneDisplayInfo(): Bundle = asShell {
        val info = readDisplayInfo(Display.DEFAULT_DISPLAY)
            ?: error("Không đọc được thông tin màn hình điện thoại.")
        val mode = info.javaClass.getMethod("getMode").invoke(info) as Display.Mode
        val dex = readBestDexDisplayLocked()
        Bundle().apply {
            putInt("width", info.javaClass.getField("logicalWidth").getInt(info))
            putInt("height", info.javaClass.getField("logicalHeight").getInt(info))
            putInt("dpi", info.javaClass.getField("logicalDensityDpi").getInt(info))
            putInt("rotation", info.javaClass.getField("rotation").getInt(info))
            putInt("state", info.javaClass.getField("state").getInt(info))
            putFloat("refreshRate", mode.refreshRate)
            putBoolean("hasWiredExternal", dex.hasWiredExternal)
            putBoolean("physicalScreenOff", physicalScreenOff)
            putBoolean("dexAlwaysScreenOff", dexAlwaysScreenOff)
            putBoolean("biometricScreenOn", biometricWakeActive)
            putInt("dexDisplayId", dex.id)
            putInt("dexDisplayType", dex.type)
            putString("dexDisplayName", dex.name)
        }
    }

    override fun launchOnDisplay(displayId: Int): String = asShell {
        if (displayId <= Display.DEFAULT_DISPLAY) {
            return@asShell "Display đích không hợp lệ: #$displayId"
        }
        val flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
            android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
            android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION
        val command = listOf(
            "/system/bin/am", "start",
            "--user", "current",
            "--display", displayId.toString(),
            "-f", flags.toString(),
            "-n", "${context.packageName}/com.dexadvanced.app.MainActivity",
            "--ez", PhoneMirrorPanel.OPEN_PAGE, "true",
        )
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        try {
            val finished = process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) return@asShell "Android không phản hồi khi mở trên màn hình #$displayId."
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val errorLine = output.lineSequence().map(String::trim).firstOrNull {
                it.startsWith("Error", ignoreCase = true) ||
                    it.contains("Exception") ||
                    it.contains("Unknown option", ignoreCase = true)
            }
            if (process.exitValue() != 0 || errorLine != null) {
                errorLine ?: "Không thể mở PhoneMirror trên màn hình #$displayId."
            } else {
                ""
            }
        } finally {
            process.destroy()
        }
    }

    override fun allowOverlayPermission(packageName: String): Boolean = asShell {
        if (packageName != context.packageName) return@asShell false
        val process = ProcessBuilder(
            listOf("/system/bin/appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow"),
        ).redirectErrorStream(true).start()
        try {
            process.waitFor(4, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            process.destroy()
        }
    }

    override fun setPhysicalScreenOff(off: Boolean): Bundle = asShell {
        val result = Bundle()
        mirrorRequestedScreenOff = off
        try {
            enforceEffectiveScreenStateLocked()
            result.putBoolean("active", physicalScreenOff)
        } catch (error: Throwable) {
            mirrorRequestedScreenOff = false
            enforceEffectiveScreenStateLocked()
            result.putBoolean("active", physicalScreenOff)
            result.putString("error", describe(error))
        }
        result
    }

    override fun setDexAlwaysScreenOff(enabled: Boolean): Bundle = asShell {
        val result = Bundle()
        dexAlwaysScreenOff = enabled
        try {
            if (enabled) {
                ensureDexWatcherLocked()
                val hasDex = readBestDexDisplayLocked().id > Display.DEFAULT_DISPLAY
                if (hasDex) {
                    val bioNow = detectBiometricPromptActive()
                    if (bioNow) {
                        lastBiometricSeenAtMs = SystemClock.elapsedRealtime()
                        biometricWakeActive = true
                    } else {
                        biometricWakeActive = false
                    }
                }
                enforceEffectiveScreenStateLocked()
            } else {
                mirrorRequestedScreenOff = false
                biometricWakeActive = false
                stopDexWatcherLocked()
                restorePhysicalScreenLocked()
            }
            val dex = readBestDexDisplayLocked()
            result.putBoolean("enabled", dexAlwaysScreenOff)
            result.putBoolean("active", physicalScreenOff)
            result.putBoolean("biometricScreenOn", biometricWakeActive)
            result.putBoolean("hasDexDisplay", dex.id > Display.DEFAULT_DISPLAY)
        } catch (error: Throwable) {
            result.putBoolean("enabled", dexAlwaysScreenOff)
            result.putBoolean("active", physicalScreenOff)
            result.putString("error", describe(error))
        }
        result
    }

    override fun injectTouch(action: Int, x: Float, y: Float) {
        asShell {
            ensureInputTargetAwakeLocked()
            val now = SystemClock.uptimeMillis()
            val masked = action and MotionEvent.ACTION_MASK
            if (masked == MotionEvent.ACTION_DOWN) {
                ensurePhoneTouchFocusLocked()
                activeDownTime = now
            } else if (activeDownTime == 0L) {
                activeDownTime = now
            }
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    pressure = if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) 0f else 1f
                    size = 1f
                },
            )
            val motion = MotionEvent.obtain(
                activeDownTime,
                now,
                masked,
                1,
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
            val injectMode = if (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_UP) {
                INJECT_MODE_WAIT_FOR_FINISH
            } else {
                INJECT_MODE_ASYNC
            }
            try {
                dispatchToPhone(motion, injectMode)
            } finally {
                motion.recycle()
                if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                    activeDownTime = 0L
                }
            }
        }
    }

    override fun injectScroll(x: Float, y: Float, hScroll: Float, vScroll: Float) {
        asShell {
            ensureInputTargetAwakeLocked()
            val now = SystemClock.uptimeMillis()
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_MOUSE
                },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll.coerceIn(-16f, 16f))
                    setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll.coerceIn(-16f, 16f))
                },
            )
            val motion = MotionEvent.obtain(
                now,
                now,
                MotionEvent.ACTION_SCROLL,
                1,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_MOUSE,
                0,
            )
            try {
                dispatchToPhone(motion)
            } finally {
                motion.recycle()
            }
        }
    }

    override fun injectKeyEvent(event: KeyEvent) {
        asShell {
            if (event.keyCode != KeyEvent.KEYCODE_POWER && event.keyCode != KeyEvent.KEYCODE_WAKEUP) {
                ensureInputTargetAwakeLocked()
            }
            val now = SystemClock.uptimeMillis()
            val copy = when (event.action) {
                KeyEvent.ACTION_MULTIPLE -> {
                    val chars = event.characters
                    if (!chars.isNullOrEmpty()) {
                        @Suppress("DEPRECATION")
                        KeyEvent(now, chars, KeyCharacterMap.VIRTUAL_KEYBOARD, event.flags)
                    } else {
                        null
                    }
                }
                KeyEvent.ACTION_DOWN -> {
                    val downTime = if (event.repeatCount == 0) {
                        keyDownTimes[event.keyCode] = now
                        now
                    } else {
                        keyDownTimes[event.keyCode] ?: now
                    }
                    KeyEvent(
                        downTime,
                        now,
                        KeyEvent.ACTION_DOWN,
                        event.keyCode,
                        event.repeatCount,
                        event.metaState,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,
                        event.scanCode,
                        event.flags,
                        InputDevice.SOURCE_KEYBOARD,
                    )
                }
                KeyEvent.ACTION_UP -> {
                    val downTime = keyDownTimes.remove(event.keyCode) ?: now
                    KeyEvent(
                        downTime,
                        now,
                        KeyEvent.ACTION_UP,
                        event.keyCode,
                        0,
                        event.metaState,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,
                        event.scanCode,
                        event.flags,
                        InputDevice.SOURCE_KEYBOARD,
                    )
                }
                else -> null
            } ?: return@asShell
            dispatchToPhone(copy)
        }
    }

    override fun sendNavAction(action: Int) {
        asShell {
            val keyCode = PhoneNavAction.keyCodeFor(action)
                ?: throw IllegalArgumentException("Thao tác điều hướng không hợp lệ: $action")
            if (action == PhoneNavAction.POWER && physicalScreenOff) {
                if (!dexAlwaysScreenOff) {
                    mirrorRequestedScreenOff = false
                    restorePhysicalScreenLocked()
                }
                return@asShell
            }
            if (action != PhoneNavAction.WAKE && action != PhoneNavAction.POWER) {
                ensureInputTargetAwakeLocked()
            }
            sendSingleKey(keyCode)
            if (action == PhoneNavAction.WAKE && physicalScreenOff) {
                runCatching { applyDisplayPowerMode(POWER_MODE_OFF) }
            }
        }
    }

    override fun destroy() {
        val caller = Binder.getCallingUid()
        if (caller != ownerUid && caller != SHELL_UID && caller != 0) {
            throw SecurityException("Caller not authorized")
        }
        synchronized(lock) {
            dexAlwaysScreenOff = false
            mirrorRequestedScreenOff = false
            biometricWakeActive = false
            stopDexWatcherLocked()
            restorePhysicalScreenLocked()
            stopSessionLocked()
        }
        Process.killProcess(Process.myPid())
    }

    private inline fun <T> asShell(block: () -> T): T {
        if (Process.myUid() != SHELL_UID || Binder.getCallingUid() != ownerUid) {
            throw SecurityException("PhoneMirror yêu cầu Shizuku chạy bằng ADB shell (UID 2000).")
        }
        val identity = Binder.clearCallingIdentity()
        return synchronized(lock) {
            try {
                block()
            } catch (error: RuntimeException) {
                throw error
            } catch (error: Throwable) {
                throw IllegalStateException(describe(error), error)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun ensureInputTargetAwakeLocked() {
        val state = readDefaultDisplayState()
        if (state != Display.STATE_ON) {
            sendSingleKey(KeyEvent.KEYCODE_WAKEUP)
            if (physicalScreenOff) {
                runCatching { applyDisplayPowerMode(POWER_MODE_OFF) }
            }
        }
    }

    private fun wakeDisplaySilentlyWithPowerOffLocked() {
        sendSingleKey(KeyEvent.KEYCODE_WAKEUP)
        var reachedOn = false
        for (step in 0 until 16) {
            sleepQuietly(15L)
            if (readDefaultDisplayState() == Display.STATE_ON) {
                reachedOn = true
                runCatching { applyDisplayPowerMode(POWER_MODE_OFF) }
                break
            }
        }
        // DisplayPowerController posts POWER_MODE_NORMAL asynchronously right around STATE_ON.
        sleepQuietly(if (reachedOn) 45L else 40L)
        applyDisplayPowerMode(POWER_MODE_OFF)
    }

    private fun readDefaultDisplayState(): Int = runCatching {
        val info = readDisplayInfo(Display.DEFAULT_DISPLAY)
        info?.javaClass?.getField("state")?.getInt(info) ?: Display.STATE_ON
    }.getOrDefault(Display.STATE_ON)

    private fun sendSingleKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(
            now,
            now,
            KeyEvent.ACTION_DOWN,
            keyCode,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD,
        )
        val up = KeyEvent(
            now,
            now + 10L,
            KeyEvent.ACTION_UP,
            keyCode,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD,
        )
        dispatchToPhone(down)
        dispatchToPhone(up)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout")
    private fun acquireDisplayWakeLockLocked() {
        val existing = displayWakeLock
        if (existing != null && existing.isHeld) return
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        // SCREEN_BRIGHT_WAKE_LOCK keeps PowerManager policy BRIGHT (prevents POLICY_DIM after timeout),
        // and ON_AFTER_RELEASE resets user activity so restoring the screen comes back at full brightness.
        val wl = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
            "PhoneMirror:KeepDisplayAwake",
        )
        wl.setReferenceCounted(false)
        wl.acquire()
        displayWakeLock = wl
    }

    private fun releaseDisplayWakeLockLocked() {
        val existing = displayWakeLock ?: return
        displayWakeLock = null
        runCatching { if (existing.isHeld) existing.release() }
    }

    private fun pokeUserActivityLocked() {
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        val now = SystemClock.uptimeMillis()
        val invokedModern = runCatching {
            pm.javaClass.getMethod(
                "userActivity",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).invoke(pm, now, 0, 0)
            true
        }.getOrDefault(false)
        if (!invokedModern) {
            runCatching {
                pm.javaClass.getMethod(
                    "userActivity",
                    Long::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                ).invoke(pm, now, false)
            }
        }
        runCatching {
            pm.javaClass.getMethod(
                "wakeUp",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).invoke(pm, now, 0, "PhoneMirror:RestoreScreen")
        }.onFailure {
            runCatching {
                pm.javaClass.getMethod(
                    "wakeUp",
                    Long::class.javaPrimitiveType,
                    String::class.java,
                ).invoke(pm, now, "PhoneMirror:RestoreScreen")
            }
        }
    }

    private fun applyDisplayPowerMode(mode: Int) {
        val token = resolveDefaultDisplayToken()
            ?: error("Không tìm thấy DisplayToken của màn hình điện thoại.")
        val surfaceControl = Class.forName("android.view.SurfaceControl")
        val method = surfaceControl.getMethod(
            "setDisplayPowerMode",
            IBinder::class.java,
            Int::class.javaPrimitiveType,
        )
        method.invoke(null, token, mode)
    }

    private fun restorePhysicalScreenLocked() {
        val wasOff = physicalScreenOff
        physicalScreenOff = false
        if (wasOff) {
            runCatching { applyDisplayPowerMode(POWER_MODE_NORMAL) }
            if (readDefaultDisplayState() != Display.STATE_ON) {
                sendSingleKey(KeyEvent.KEYCODE_WAKEUP)
                sleepQuietly(60L)
                runCatching { applyDisplayPowerMode(POWER_MODE_NORMAL) }
            }
            pokeUserActivityLocked()
        }
        releaseDisplayWakeLockLocked()
    }

    private data class DexDisplayMatch(
        val id: Int,
        val type: Int,
        val name: String,
        val hasWiredExternal: Boolean,
    )

    private fun readBestDexDisplayLocked(): DexDisplayMatch {
        val ownMirrorDisplayId = activeSession?.virtualDisplay?.display?.displayId ?: -1
        val defaultInfo = readDisplayInfo(Display.DEFAULT_DISPLAY)
        val defaultLayerStack = runCatching {
            defaultInfo?.javaClass?.getField("layerStack")?.getInt(defaultInfo)
        }.getOrNull() ?: -1
        val ids = getDisplayIdsMethod.invoke(displayManagerGlobal, false) as IntArray
        var hasWiredExternal = false
        var bestDexId = -1
        var bestDexType = 0
        var bestDexName = ""
        var bestPriority = 0
        for (id in ids) {
            if (id == Display.DEFAULT_DISPLAY || id == ownMirrorDisplayId) continue
            val other = readDisplayInfo(id) ?: continue
            val type = other.javaClass.getField("type").getInt(other)
            val state = other.javaClass.getField("state").getInt(other)
            if (type == DISPLAY_TYPE_EXTERNAL) hasWiredExternal = true
            val name = runCatching {
                other.javaClass.getField("name").get(other)?.toString().orEmpty()
            }.getOrDefault("")
            val ownerPkg = runCatching {
                other.javaClass.getField("ownerPackageName").get(other)?.toString().orEmpty()
            }.getOrDefault("")
            val layerStack = runCatching {
                other.javaClass.getField("layerStack").getInt(other)
            }.getOrDefault(-1)
            val priority = DexDisplayClassifier.priorityFor(
                displayId = id,
                ownMirrorDisplayId = ownMirrorDisplayId,
                type = type,
                state = state,
                name = name,
                ownerPackageName = ownerPkg,
                layerStack = layerStack,
                defaultLayerStack = defaultLayerStack,
            )
            if (priority > bestPriority) {
                bestPriority = priority
                bestDexId = id
                bestDexType = type
                bestDexName = name
            }
        }
        return DexDisplayMatch(bestDexId, bestDexType, bestDexName, hasWiredExternal)
    }

    private fun enforceEffectiveScreenStateLocked() {
        val hasDex = readBestDexDisplayLocked().id > Display.DEFAULT_DISPLAY
        val wantOff = !biometricWakeActive && (mirrorRequestedScreenOff || (dexAlwaysScreenOff && hasDex))
        if (wantOff) {
            val state = readDefaultDisplayState()
            if (state == Display.STATE_ON) {
                acquireDisplayWakeLockLocked()
                applyDisplayPowerMode(POWER_MODE_OFF)
                physicalScreenOff = true
            } else if (activeSession != null) {
                acquireDisplayWakeLockLocked()
                wakeDisplaySilentlyWithPowerOffLocked()
                physicalScreenOff = true
            } else {
                if (state != Display.STATE_OFF) {
                    runCatching { applyDisplayPowerMode(POWER_MODE_OFF) }
                }
                releaseDisplayWakeLockLocked()
                physicalScreenOff = true
            }
        } else {
            if (physicalScreenOff || displayWakeLock != null) {
                restorePhysicalScreenLocked()
            }
        }
    }

    private fun ensureDexWatcherLocked() {
        if (dexWatcherThread != null) return
        val thread = HandlerThread("PhoneMirror-DexWatcher").apply {
            isDaemon = true
            start()
        }
        val handler = Handler(thread.looper)
        val dm = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = scheduleImmediateWatcherTick()
            override fun onDisplayRemoved(displayId: Int) = scheduleImmediateWatcherTick()
            override fun onDisplayChanged(displayId: Int) = scheduleImmediateWatcherTick()
        }
        runCatching { dm?.registerDisplayListener(listener, handler) }
        dexWatcherThread = thread
        dexWatcherHandler = handler
        dexDisplayListener = listener
        handler.postDelayed(dexPollRunnable, 200L)
    }

    private fun stopDexWatcherLocked() {
        val handler = dexWatcherHandler
        val listener = dexDisplayListener
        val thread = dexWatcherThread
        dexWatcherHandler = null
        dexDisplayListener = null
        dexWatcherThread = null
        handler?.removeCallbacks(dexPollRunnable)
        if (listener != null) {
            runCatching {
                context.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener)
            }
        }
        thread?.quitSafely()
    }

    private fun scheduleImmediateWatcherTick() {
        val handler = dexWatcherHandler ?: return
        handler.removeCallbacks(dexPollRunnable)
        handler.post(dexPollRunnable)
    }

    private fun tickDexWatcher() {
        val identity = Binder.clearCallingIdentity()
        try {
            val shouldCheckBio: Boolean
            val hasDex: Boolean
            synchronized(lock) {
                if (!dexAlwaysScreenOff) return
                hasDex = readBestDexDisplayLocked().id > Display.DEFAULT_DISPLAY
                shouldCheckBio = hasDex
            }
            val bioNow = if (shouldCheckBio) detectBiometricPromptActive() else false
            synchronized(lock) {
                if (!dexAlwaysScreenOff) return
                val now = SystemClock.elapsedRealtime()
                val dexPresentNow = readBestDexDisplayLocked().id > Display.DEFAULT_DISPLAY
                if (!dexPresentNow) {
                    biometricWakeActive = false
                } else if (bioNow) {
                    lastBiometricSeenAtMs = now
                    biometricWakeActive = true
                } else if (biometricWakeActive && now - lastBiometricSeenAtMs >= BIOMETRIC_RESTORE_DELAY_MS) {
                    biometricWakeActive = false
                }
                runCatching { enforceEffectiveScreenStateLocked() }
            }
            val nextDelay = if (hasDex) 250L else 1_500L
            dexWatcherHandler?.postDelayed(dexPollRunnable, nextDelay)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun detectBiometricPromptActive(): Boolean {
        val biometricDump = dumpSystemService("biometric")
        if (BiometricPromptDetector.hasActiveBiometricSession(biometricDump)) return true
        val visibleWindowDump = dumpSystemService("window", "visible-apps")
            .ifBlank { dumpSystemService("window", "windows") }
        if (BiometricPromptDetector.hasVisibleBiometricWindow(visibleWindowDump)) return true
        val fpDump = dumpSystemService("fingerprint")
        if (BiometricPromptDetector.hasNonKeyguardBiometricClient(fpDump)) return true
        val faceDump = dumpSystemService("face")
        return BiometricPromptDetector.hasNonKeyguardBiometricClient(faceDump)
    }

    private fun dumpSystemService(serviceName: String, vararg args: String): String {
        val binder = runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            sm.getMethod("getService", String::class.java).invoke(null, serviceName) as? IBinder
        }.getOrNull() ?: return ""
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return ""
        val readFd = pipe[0]
        val writeFd = pipe[1]
        val out = StringBuilder(2048)
        val reader = Thread({
            runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(readFd).bufferedReader().use { br ->
                    val buf = CharArray(2048)
                    while (true) {
                        val n = br.read(buf)
                        if (n <= 0) break
                        if (out.length < MAX_SERVICE_DUMP_CHARS) {
                            val remain = MAX_SERVICE_DUMP_CHARS - out.length
                            out.append(buf, 0, minOf(n, remain))
                        }
                    }
                }
            }
        }, "pm-dump-$serviceName").apply {
            isDaemon = true
            start()
        }
        try {
            binder.dump(writeFd.fileDescriptor, args)
        } catch (_: Throwable) {
        } finally {
            runCatching { writeFd.close() }
        }
        runCatching { reader.join(250L) }
        runCatching { readFd.close() }
        return out.toString()
    }

    private fun stopSessionLocked() {
        val session = activeSession ?: return
        activeSession = null
        session.close()
    }

    @SuppressLint("WrongConstant")
    private fun createAutoMirrorVirtualDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
    ): VirtualDisplay {
        val shellContext = context.createPackageContext("com.android.shell", 0)
        val manager = shellContext.getSystemService(DisplayManager::class.java)
            ?: error("Không lấy được DisplayManager từ shell.")
        val builder = VirtualDisplayConfig.Builder("PhoneMirror", width, height, dpi)
            .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
            .setSurface(surface)
        runCatching {
            builder.javaClass.getMethod("setDisplayIdToMirror", Int::class.javaPrimitiveType)
                .invoke(builder, Display.DEFAULT_DISPLAY)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching {
                builder.javaClass.getMethod("setRequestedRefreshRate", Float::class.javaPrimitiveType)
                    .invoke(builder, 60f)
            }
        }
        return manager.createVirtualDisplay(builder.build())
            ?: error("DisplayManager từ chối tạo VirtualDisplay.")
    }

    private fun readDisplayInfo(displayId: Int): Any? =
        getDisplayInfoMethod.invoke(displayManagerGlobal, displayId)

    private fun resolveDefaultDisplayToken(): IBinder? {
        val surfaceControl = Class.forName("android.view.SurfaceControl")
        val info = readDisplayInfo(Display.DEFAULT_DISPLAY)
        var physicalId: Long? = null
        if (info != null) {
            val address = runCatching { info.javaClass.getField("address").get(info) }.getOrNull()
            if (address != null && address.javaClass.name == "android.view.DisplayAddress\$Physical") {
                physicalId = runCatching {
                    address.javaClass.getMethod("getPhysicalDisplayId").invoke(address) as Long
                }.getOrNull()
            }
            if (physicalId == null) {
                val unique = runCatching { info.javaClass.getField("uniqueId").get(info) as? String }.getOrNull()
                if (unique != null && unique.startsWith("local:")) {
                    physicalId = unique.removePrefix("local:").toLongOrNull()
                        ?: runCatching { java.lang.Long.parseUnsignedLong(unique.removePrefix("local:")) }.getOrNull()
                }
            }
        }
        if (physicalId != null) {
            val token = runCatching {
                surfaceControl.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, physicalId) as? IBinder
            }.getOrNull()
            if (token != null) return token
        }
        val ids = runCatching {
            surfaceControl.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
        }.getOrNull()
        if (ids != null && ids.isNotEmpty()) {
            val token = runCatching {
                surfaceControl.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, ids[0]) as? IBinder
            }.getOrNull()
            if (token != null) return token
        }
        return runCatching {
            surfaceControl.getMethod("getInternalDisplayToken").invoke(null) as? IBinder
        }.getOrNull()
    }

    private fun ensurePhoneTouchFocusLocked() {
        val wm = windowManager ?: return
        runCatching {
            val perDisplay = setInTouchModeDisplayMethod
            if (perDisplay != null) {
                perDisplay.invoke(wm, true, Display.DEFAULT_DISPLAY)
            } else {
                setInTouchModeMethod?.invoke(wm, true)
            }
        }
        runCatching {
            setFocusedDisplayMethod?.invoke(wm, Display.DEFAULT_DISPLAY)
        }
    }

    private fun dispatchToPhone(event: InputEvent, mode: Int = INJECT_MODE_ASYNC) {
        setDisplayIdMethod.invoke(event, Display.DEFAULT_DISPLAY)
        var accepted = injectInputMethod.invoke(inputManager, event, mode) as Boolean
        if (!accepted && mode != INJECT_MODE_ASYNC) {
            accepted = injectInputMethod.invoke(inputManager, event, INJECT_MODE_ASYNC) as Boolean
        }
        if (!accepted) {
            throw IllegalStateException("InputManager từ chối sự kiện cho màn hình điện thoại.")
        }
    }

    private inner class MirrorSession(
        private val surface: Surface,
        val virtualDisplay: VirtualDisplay?,
        private var captureThread: Thread?,
        private val lifetime: IBinder?,
        @Volatile var targetWidth: Int,
        @Volatile var targetHeight: Int,
        @Volatile var targetDpi: Int,
        private val displayToken: IBinder? = null,
    ) {
        @Volatile
        private var stopped = false

        val deathRecipient = IBinder.DeathRecipient {
            synchronized(lock) {
                restorePhysicalScreenLocked()
                if (activeSession === this) {
                    activeSession = null
                }
            }
            close()
        }

        fun startCaptureLoop() {
            val token = displayToken ?: return
            val thread = Thread({
                captureLoop(token)
            }, "phonemirror-capture")
            captureThread = thread
            thread.start()
        }

        private fun captureLoop(token: IBinder) {
            val capturer = FrameCapturer(token)
            while (!stopped && surface.isValid) {
                val frameStart = SystemClock.elapsedRealtime()
                val state = readDefaultDisplayState()
                if (state != Display.STATE_ON) {
                    sleepQuietly(150L)
                    continue
                }

                try {
                    val w = targetWidth
                    val h = targetHeight
                    val shot = capturer.capture(w, h)
                    if (shot != null && !stopped && surface.isValid) {
                        drawShot(shot)
                    }
                } catch (error: Throwable) {
                    if (!stopped) {
                        Log.w(TAG, "Frame capture error: ${describe(error)}")
                    }
                    sleepQuietly(120L)
                    continue
                }

                val elapsed = SystemClock.elapsedRealtime() - frameStart
                val wait = 33L - elapsed
                if (wait > 0L) sleepQuietly(wait)
            }
        }

        private fun drawShot(shot: CapturedFrame) {
            var bitmap: Bitmap? = null
            try {
                bitmap = Bitmap.wrapHardwareBuffer(shot.buffer, shot.colorSpace)
                    ?: return
                if (!surface.isValid || stopped) return
                val canvas = surface.lockHardwareCanvas()
                try {
                    canvas.drawBitmap(bitmap, null, Rect(0, 0, canvas.width, canvas.height), null)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
            } finally {
                bitmap?.recycle()
                shot.buffer.close()
            }
        }

        fun close() {
            stopped = true
            runCatching { lifetime?.unlinkToDeath(deathRecipient, 0) }
            runCatching { virtualDisplay?.release() }
            val thread = captureThread
            if (thread != null && thread !== Thread.currentThread()) {
                runCatching { thread.join(600L) }
            }
            runCatching { surface.release() }
        }
    }

    private data class CapturedFrame(val buffer: HardwareBuffer, val colorSpace: ColorSpace?)

    private class FrameCapturer(private val displayToken: IBinder) {
        private val builderClass: Class<*>
        private val setSizeMethod: Method
        private val setSecureMethod: Method?
        private val setAllowProtectedMethod: Method?
        private val buildMethod: Method
        private val captureMethod: Method
        private val createSyncListenerMethod: Method?

        init {
            val modern = if (Build.VERSION.SDK_INT >= 34) {
                runCatching { Class.forName("android.window.ScreenCapture") }.getOrNull()
            } else null

            if (modern != null) {
                builderClass = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs\$Builder")
                val argsClass = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs")
                setSizeMethod = builderClass.getMethod("setSize", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                setSecureMethod = runCatching {
                    builderClass.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType)
                }.getOrNull()
                setAllowProtectedMethod = runCatching {
                    builderClass.getMethod("setAllowProtected", Boolean::class.javaPrimitiveType)
                }.getOrNull()
                buildMethod = builderClass.getMethod("build")

                val directCapture = runCatching { modern.getMethod("captureDisplay", argsClass) }.getOrNull()
                if (directCapture != null) {
                    captureMethod = directCapture
                    createSyncListenerMethod = null
                } else {
                    val listenerClass = Class.forName("android.window.ScreenCapture\$ScreenCaptureListener")
                    createSyncListenerMethod = modern.getMethod("createSyncCaptureListener")
                    captureMethod = modern.getMethod("captureDisplay", argsClass, listenerClass)
                }
            } else {
                val sc = Class.forName("android.view.SurfaceControl")
                builderClass = Class.forName("android.view.SurfaceControl\$DisplayCaptureArgs\$Builder")
                val argsClass = Class.forName("android.view.SurfaceControl\$DisplayCaptureArgs")
                setSizeMethod = builderClass.getMethod("setSize", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                setSecureMethod = runCatching {
                    builderClass.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType)
                }.getOrNull()
                setAllowProtectedMethod = runCatching {
                    builderClass.getMethod("setAllowProtected", Boolean::class.javaPrimitiveType)
                }.getOrNull()
                buildMethod = builderClass.getMethod("build")
                captureMethod = sc.getMethod("captureDisplay", argsClass)
                createSyncListenerMethod = null
            }
        }

        fun capture(width: Int, height: Int): CapturedFrame? {
            val ctor = builderClass.getConstructor(IBinder::class.java)
            val builder = ctor.newInstance(displayToken)
            setSizeMethod.invoke(builder, width, height)
            runCatching { setSecureMethod?.invoke(builder, true) }
            runCatching { setAllowProtectedMethod?.invoke(builder, true) }
            val args = buildMethod.invoke(builder)
            val screenshot = if (createSyncListenerMethod == null) {
                captureMethod.invoke(null, args)
            } else {
                val syncListener = createSyncListenerMethod.invoke(null) ?: return null
                captureMethod.invoke(null, args, syncListener)
                syncListener.javaClass.getMethod("getBuffer").invoke(syncListener)
            } ?: return null
            val buffer = screenshot.javaClass.getMethod("getHardwareBuffer").invoke(screenshot) as? HardwareBuffer
                ?: return null
            val colorSpace = runCatching {
                screenshot.javaClass.getMethod("getColorSpace").invoke(screenshot) as? ColorSpace
            }.getOrNull()
            return CapturedFrame(buffer, colorSpace)
        }
    }

    private companion object {
        const val TAG = "PhoneMirrorShell"
        const val SHELL_UID = 2000
        const val DISPLAY_TYPE_EXTERNAL = 2
        const val DISPLAY_TYPE_WIFI = 3
        const val DISPLAY_TYPE_VIRTUAL = 5
        const val POWER_MODE_OFF = 0
        const val POWER_MODE_NORMAL = 2
        const val BIOMETRIC_RESTORE_DELAY_MS = 500L
        const val MAX_SERVICE_DUMP_CHARS = 65_536
        const val INJECT_MODE_ASYNC = 0
        const val INJECT_MODE_WAIT_FOR_FINISH = 2
        const val BACKEND_VIRTUAL_DISPLAY = "virtual"
        const val BACKEND_SCREEN_CAPTURE = "screencap"

        fun sleepQuietly(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        fun describe(error: Throwable): String {
            var current: Throwable = error
            while (current is InvocationTargetException && current.cause != null) {
                current = current.cause!!
            }
            return "${current.javaClass.simpleName}: ${current.message.orEmpty()}"
        }
    }
}
