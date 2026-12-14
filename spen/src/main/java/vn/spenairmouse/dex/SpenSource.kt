package vn.spenairmouse.dex

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.RemoteException
import android.os.SystemClock
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * Calls Samsung's published SDK API. The JARs are optional at build time so the diagnostic APK
 * can test Android input independently. No events are produced if the Samsung SDK is absent.
 */
internal class SpenSource(
    private val context: Context,
    private val main: Handler,
    private val status: (String) -> Unit,
    private val disconnected: (retryable: Boolean) -> Unit,
    private val motion: (Float, Float, Long) -> Unit,
    private val button: (down: Boolean) -> Unit,
    private val powerModeChanged: (PenPowerMode) -> Unit,
    private val subscribed: () -> Unit
) {
    private var sdk: Any? = null
    private var host: Activity? = null
    private var manager: Any? = null
    private val units = mutableListOf<Any>()
    private var motionUnit: Any? = null
    private var hasButtonListener = false
    private var motionGeneration = 0
    private var powerMode = PenPowerMode.ACTIVE
    private var buttonDown = false
    private var unpressedMotionLogged = false
    private var lastActivityAt = 0L
    private val idleCheck = Runnable { checkForStandby() }
    private var attempt = 0
    private var failed = false
    private val timedOut = Runnable {
        reportDisconnection(context.getString(R.string.spen_framework_timeout), retryable = true)
    }

    fun start(activity: Activity) {
        val current = ++attempt
        failed = false
        host = activity
        try {
            val sdkClass = type("SpenRemote")
            val remote = sdkClass.getMethod("getInstance").invoke(null) ?: error("SDK không khởi tạo.")
            sdk = remote
            val enabled = sdkClass.getMethod("isFeatureEnabled", Int::class.javaPrimitiveType)
            val hasMotion = enabled.invoke(remote, sdkClass.getField("FEATURE_TYPE_AIR_MOTION").getInt(null)) == true
            val hasButton = enabled.invoke(remote, sdkClass.getField("FEATURE_TYPE_BUTTON").getInt(null)) == true
            if (!hasMotion && !hasButton) {
                reportDisconnection(context.getString(R.string.spen_framework_unsupported), retryable = false)
                return
            }
            val stateType = type("SpenRemote\$ConnectionStateChangeListener")
            val states = type("SpenRemote\$State")
            val connectedState = states.getField("CONNECTED").getInt(null)
            sdkClass.getMethod("setConnectionStateChangeListener", stateType)
                .invoke(remote, listener(stateType) { _, args ->
                    if (args.firstOrNull() is Int && args.firstOrNull() != connectedState) main.post {
                        if (current == attempt && manager != null) {
                            reportDisconnection(context.getString(R.string.spen_framework_disconnected), retryable = true)
                        }
                    }
                })

            val callbackClass = type("SpenRemote\$ConnectionResultCallback")
            val callback = listener(callbackClass) { name, args ->
                main.post {
                    if (current != attempt) return@post
                    main.removeCallbacks(timedOut)
                    if (name == "onSuccess" && args.firstOrNull() != null) {
                        subscribe(args[0]!!, hasMotion, hasButton, current)
                    } else {
                        val cause = args.firstOrNull() as? Int
                        val unsupported = runCatching {
                            type("SpenRemote\$Error").getField("UNSUPPORTED_DEVICE").getInt(null)
                        }.getOrNull()
                        reportDisconnection(
                            context.getString(R.string.spen_framework_rejected, errorName(cause)),
                            retryable = cause == null || cause != unsupported
                        )
                    }
                }
            }
            val version = sdkClass.getMethod("getVersionName").invoke(remote)
            status(context.getString(R.string.spen_framework_connecting, version))
            main.postDelayed(timedOut, 8000)
            sdkClass.getMethod("connect", Context::class.java, callbackClass)
                .invoke(remote, activity, callback)
        } catch (failure: Exception) {
            fail(failure)
        } catch (failure: LinkageError) {
            fail(failure)
        }
    }

    private fun subscribe(unitManager: Any, hasMotion: Boolean, hasButton: Boolean, current: Int) {
        manager = unitManager
        val received = mutableListOf<String>()
        val failures = mutableListOf<String>()
        if (hasButton) hasButtonListener =
            register(unitManager, "BUTTON", context.getString(R.string.spen_framework_button), current, received, failures) != null
        if (hasMotion) motionUnit = register(unitManager, "AIR_MOTION", context.getString(R.string.spen_framework_motion), current, received, failures)
        if (received.isEmpty()) {
            reportDisconnection(context.getString(R.string.spen_framework_no_data, failures.joinToString()), retryable = true)
            return
        }
        val extra = if (failures.isEmpty()) "" else " Lỗi: ${failures.joinToString()}."
        status(context.getString(R.string.spen_framework_subscribing, received.joinToString()) + extra)
        armIdleCheck()
        subscribed()
    }

    fun noteActivity() {
        lastActivityAt = SystemClock.uptimeMillis()
        if (powerMode == PenPowerMode.LIGHT_STANDBY) resumeMotion()
    }

    private fun armIdleCheck() {
        main.removeCallbacks(idleCheck)
        if (!hasButtonListener || motionUnit == null) return
        noteActivity()
        main.postDelayed(idleCheck, SpenIdleTimeout.LIGHT_AFTER)
    }

    private fun checkForStandby() {
        if (!hasButtonListener || powerMode == PenPowerMode.DEEP_STANDBY) return
        val now = SystemClock.uptimeMillis()
        val step = SpenIdleTimeout.nextStep(lastActivityAt, now)
        if (!setMotionListening(step.listenForMotion)) {
            main.postDelayed(idleCheck, SpenIdleTimeout.WINDOW_MILLIS)
            return
        }
        updatePowerMode(step.mode)
        step.checkAfterMillis?.let { main.postAtTime(idleCheck, now + it) }
    }

    private fun updatePowerMode(mode: PenPowerMode) {
        if (powerMode == mode) return
        powerMode = mode
        powerModeChanged(mode)
    }

    private fun setMotionListening(listen: Boolean): Boolean {
        val unit = motionUnit
        if (listen == (unit != null)) return true
        val activeManager = manager ?: return false
        if (unit == null) {
            val failures = mutableListOf<String>()
            motionUnit = register(activeManager, "AIR_MOTION", context.getString(R.string.spen_framework_motion), attempt, mutableListOf(), failures)
            if (motionUnit == null) {
                SessionState.log("Không bật lại được cảm biến S Pen. ${failures.joinToString()}")
                return false
            }
            return true
        }

        return runCatching {
            type("SpenUnitManager").getMethod("unregisterSpenEventListener", type("SpenUnit"))
                .invoke(activeManager, unit)
        }.onSuccess {
            motionGeneration++
            units.remove(unit)
            motionUnit = null
        }.onFailure {
            com.dexadvanced.shizuku.DiagnosticLog.report(context, "spen", "sensor.unregister", it)
            SessionState.log("Không tạm dừng được cảm biến S Pen (${detail(it)}).")
        }.isSuccess
    }

    private fun resumeMotion() {
        if (!setMotionListening(true)) return
        if (powerMode == PenPowerMode.DEEP_STANDBY) unpressedMotionLogged = false
        updatePowerMode(PenPowerMode.ACTIVE)
        armIdleCheck()
    }

    private fun handleButton(down: Boolean) {
        buttonDown = down
        val waking = down && powerMode == PenPowerMode.DEEP_STANDBY
        button(down)
        if (waking) resumeMotion() else noteActivity()
    }

    fun noteMotion() {
        noteActivity()
        if (hasButtonListener && !buttonDown && !unpressedMotionLogged) {
            unpressedMotionLogged = true
            SessionState.log("Đã nhận chuyển động S Pen khi không giữ nút.")
        }
    }

    private fun register(
        unitManager: Any,
        kind: String,
        label: String,
        current: Int,
        received: MutableList<String>,
        failures: MutableList<String>
    ): Any? {
        try {
            val unitType = type("SpenUnit")
            val managerType = type("SpenUnitManager")
            val listenerType = type("SpenEventListener")
            val unitId = unitType.getField("TYPE_$kind").getInt(null)
            val unit = managerType.getMethod("getUnit", Int::class.javaPrimitiveType)
                .invoke(unitManager, unitId) ?: error("không có cảm biến")
            val eventType = type(if (kind == "BUTTON") "ButtonEvent" else "AirMotionEvent")
            val constructor = eventType.getConstructor(type("SpenEvent"))
            val readEvent: (Any) -> Unit = if (kind == "BUTTON") {
                val action = eventType.getMethod("getAction")
                val down = eventType.getField("ACTION_DOWN").getInt(null)
                val up = eventType.getField("ACTION_UP").getInt(null)
                val read: (Any) -> Unit = { event ->
                    when (action.invoke(event)) {
                        down -> handleButton(true)
                        up -> handleButton(false)
                    }
                }
                read
            } else {
                val x = eventType.getMethod("getDeltaX")
                val y = eventType.getMethod("getDeltaY")
                val time = eventType.getMethod("getTimeStamp")
                val read: (Any) -> Unit = { event ->
                    motion((x.invoke(event) as Number).toFloat(), (y.invoke(event) as Number).toFloat(),
                        (time.invoke(event) as Number).toLong())
                }
                read
            }
            val motionVersion = motionGeneration
            val callback = listener(listenerType) { _, args ->
                val event = args.firstOrNull() ?: return@listener
                main.post {
                    if (current != attempt || (kind == "AIR_MOTION" && motionVersion != motionGeneration)) return@post
                    try {
                        readEvent(constructor.newInstance(event))
                    } catch (failure: Exception) {
                        fail(failure)
                    } catch (failure: LinkageError) {
                        fail(failure)
                    }
                }
            }
            managerType.getMethod("registerSpenEventListener", listenerType, unitType)
                .invoke(unitManager, callback, unit)
            units.add(unit)
            received.add(label)
            return unit
        } catch (failure: Exception) {
            failures.add("$label (${detail(failure)})")
        } catch (failure: LinkageError) {
            failures.add("$label (${detail(failure)})")
        }
        return null
    }

    fun stop() {
        attempt++
        main.removeCallbacks(timedOut)
        main.removeCallbacks(idleCheck)
        motionUnit = null
        hasButtonListener = false
        powerMode = PenPowerMode.ACTIVE
        buttonDown = false
        unpressedMotionLogged = false
        val activity = host
        host = null
        val source = sdk ?: return
        val activeManager = manager
        if (activeManager != null) for (unit in units) {
            runCatching {
                type("SpenUnitManager").getMethod("unregisterSpenEventListener", type("SpenUnit"))
                    .invoke(activeManager, unit)
            }
        }
        units.clear()
        manager = null
        sdk = null
        runCatching {
            type("SpenRemote").getMethod(
                "setConnectionStateChangeListener", type("SpenRemote\$ConnectionStateChangeListener")
            ).invoke(source, null)
        }
        runCatching { type("SpenRemote").getMethod("disconnect", Context::class.java).invoke(source, activity) }
    }

    private fun fail(failure: Throwable) {
        if (failed) return
        failed = true
        val original = (failure as? InvocationTargetException)?.targetException ?: failure
        reportDisconnection("S Pen Remote SDK: ${detail(failure)}", retryable = original is RemoteException)
    }

    private fun reportDisconnection(message: String, retryable: Boolean) {
        status(message)
        stop()
        disconnected(retryable)
    }

    private fun errorName(cause: Int?): String {
        if (cause == null) return "không rõ"
        val field = runCatching {
            type("SpenRemote\$Error").fields.firstOrNull {
                it.type == Int::class.javaPrimitiveType && it.getInt(null) == cause
            }?.name
        }.getOrNull()
        return field?.let { "$cause, $it" } ?: cause.toString()
    }

    private fun detail(failure: Throwable): String {
        val original = (failure as? InvocationTargetException)?.targetException ?: failure
        return original.message ?: original.javaClass.simpleName
    }

    private fun type(name: String): Class<*> = Class.forName("com.samsung.android.sdk.penremote.$name")

    private inline fun listener(type: Class<*>, crossinline action: (String, Array<out Any?>) -> Unit): Any =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> type.simpleName
                else -> {
                    action(method.name, args ?: emptyArray())
                    null
                }
            }
        }

    companion object {
        fun packaged(): Boolean = BuildConfig.HAS_SPEN_SDK
    }
}
