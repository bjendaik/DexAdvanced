package vn.spenairmouse.dex

import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.Surface
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import com.dexadvanced.notifications.ActivityNotifications
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.notifications.ActivityNotifications.Slot
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class Backend(val title: String) {
    AUTO("Tự động · UHID trước"), UHID("UHID"), UINPUT("uinput");

    fun choices(): List<Backend> = when (this) {
        AUTO -> listOf(UHID, UINPUT)
        else -> listOf(this)
    }
}

internal fun shellAvailability(context: Context): String? =
    ShizukuAccess.status().takeUnless { it == ShizukuStatus.READY }?.getLabel(context)

class MouseSessionService : Service(), DisplayManager.DisplayListener, InputManager.InputDeviceListener,
    SharedPreferences.OnSharedPreferenceChangeListener {
    private val main = Handler(Looper.getMainLooper())
    private val output = Executors.newSingleThreadExecutor()
    private val batteryExecutor = Executors.newSingleThreadExecutor()
    private val batteryThrottle = SpenBatteryThrottle()
    @Volatile private var batteryEpoch = 0
    private var batteryProbeLogged = false
    private val destroyed = CountDownLatch(1)
    private lateinit var settings: MouseSettings
    private lateinit var pen: SpenSource
    private var penHost: Activity? = null
    private var pendingPenHost: String? = null
    private var penInserted: Boolean? = null
    private var autoStartPending = false
    private var automaticSession = false
    private val penReconnectBackoff = PenReconnectBackoff()
    private var penReconnectPending = false
    private var waitingForReconnectedPenData = false
    private lateinit var displayManager: DisplayManager
    private lateinit var input: InputManager
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }
    private val motionMapper = MotionMapper()
    private val penGesture = PenButtonGesture()
    private val scrollNavigationGesture = ScrollNavigationGesture()
    private var choices = emptyList<Backend>()
    private var pendingName: String? = null
    private var shell: IShellMouse? = null
    private var shellConnection: ServiceConnection? = null
    @Volatile private var outputEpoch = 0
    private var lastRoute: Int? = null
    private var routedDisplayId = Display.DEFAULT_DISPLAY
    private var pointerExtent: PointerExtent? = null
    private var routePending = false
    private var lastPowerStatus: String? = null
    private var reportedPenWhilePhoneDark = false
    private var initialPointerMotionPending = true
    private var lastMotion = 0L
    private var lastMotionWasScroll = false
    private var suppressedPress = false
    private var buttons = 0
    private var firstMotion = true
    private var firstButton = true
    private val centers = mutableListOf<Pair<Float, Float>>()
    private var angularSweep: AngularSweep? = null
    private val routeUpdate = Runnable { updateRoute() }
    private val multiClickTimeout = Runnable {
        if (instance === this && SessionState.running && pointerInteractive()) {
            applyGestureEvent(penGesture.onTimeout(SystemClock.uptimeMillis(), settings.buttonBindings))
        }
    }
    private val secondLeftClick = Runnable {
        if (instance === this && SessionState.running && !SessionState.dragging && pointerInteractive()) {
            click(1)
        }
    }
    private val revealPointer = Runnable {
        if (initialPointerMotionPending && !SessionState.dragging && pointerInteractive()) send(x = 1)
    }
    private val penReconnectTask = Runnable {
        penReconnectPending = false
        if (instance === this && SessionState.running) {
            connectPen(penHost?.takeUnless { it.isFinishing || it.isDestroyed } ?: SessionState.visibleActivity())
        }
    }
    private val dragTimeout = Runnable {
        if (SessionState.dragging) {
            setDrag(false)
            resetInputGesture()
            SessionState.log("Đã nhả kéo sau 15 giây không nhận chuyển động.")
        }
    }
    private val calibrationTimeout = Runnable {
        if (SessionState.calibrating) {
            finishCalibration(if (angularSweep != null) "Đã hết giờ quét góc 90°." else
                "Hiệu chỉnh hết giờ. Cần 40 mẫu khi giữ bút đứng yên.")
        }
    }
    private lateinit var shizukuObservation: AutoCloseable
    private val dockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                PEN_INSERT_ACTION -> handleDockIntent(intent)
                Intent.ACTION_USER_PRESENT -> {
                    startAutomaticSessionIfReady()
                    requestAutomaticPenHost()
                    schedulePointerReveal()
                }
            }
        }
    }
    private val args by lazy {
        ShizukuAccess.service(ComponentName(this, ShellMouse::class.java), "mouse_shell", BuildConfig.USER_SERVICE_VERSION)
    }
    private fun newShellConnection() = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            main.post {
                if (shellConnection !== this || shell != null) return@post
                shell = IShellMouse.Stub.asInterface(binder)
                SessionState.log("Đã kết nối UserService. Đang kiểm tra UID và thiết bị.")
                openNextBackend()
                requestAutomaticPenHost()
                if (SessionState.penConnected && SessionState.batteryPercent == null) {
                    refreshBatteryIfConnected(force = true)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            main.post {
                if (shellConnection === this) loseOutput("UserService đã ngắt.")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = MouseSettings(this)
        input = getSystemService(InputManager::class.java)
        input.registerInputDeviceListener(this, main)
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(this, main)
        settings.prefs.registerOnSharedPreferenceChangeListener(this)
        shizukuObservation = ShizukuAccess.observe { status ->
            when (status) {
                ShizukuStatus.READY -> startAutomaticSessionIfReady()
                ShizukuStatus.DISCONNECTED -> if (automaticSession) {
                    endSession()
                    autoPenStatus(R.string.spen_watch_shizuku_disconnected)
                } else if (SessionState.running) {
                    loseOutput("Shizuku đã ngắt kết nối.")
                }
                else -> Unit
            }
        }
        pen = SpenSource(this, main, ::penStatus, ::onPenConnectionLost, ::onMotion, ::onButton, ::onPenPowerModeChanged) {
            SessionState.penConnected = true
            SessionState.notifyChanged()
            refreshBatteryIfConnected(force = true)
            (penHost as? PenConnectionActivity)?.penSubscribed()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (CoreServices.packageChange().isPreparingFor("spen") || !hasSpenHardware() || !SpenSource.packaged() || !hasPenPermission()) {
            SessionState.starting = false
            SessionState.notifyChanged()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> stopActiveSession()
            ACTION_DISABLE_AUTO -> {
                settings.prefs.edit().putBoolean("autoPenSession", false).apply()
            }
            ACTION_SCROLL -> setScroll(!SessionState.scroll)
            ACTION_START, ACTION_WATCH, null -> {
                try {
                    ActivityNotifications.start(this, Slot.SPEN, notification(), 0)
                    if (settings.autoPenSession && SpenSource.packaged()) startWatchingPen()
                    if (intent?.action == ACTION_START && !SessionState.running) {
                        startSession(Backend.valueOf(intent.getStringExtra(EXTRA_BACKEND) ?: Backend.AUTO.name))
                    } else if (intent?.action == ACTION_START) {
                        SessionState.starting = false
                        SessionState.notifyChanged()
                    }
                } catch (failure: Exception) {
                    SessionState.starting = false
                    SessionState.notifyChanged()
                    autoPenStatus(R.string.spen_watch_start_failed, failure.message ?: failure.javaClass.simpleName)
                    stopSelf()
                }
            }
        }
        if (!SessionState.running && !SessionState.watchingPen) {
            SessionState.starting = false
            SessionState.notifyChanged()
            stopSelf(startId)
        }
        return if (SessionState.watchingPen) START_STICKY else START_NOT_STICKY
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // Android 12 and earlier use a sender permission.
    private fun startWatchingPen() {
        if (SessionState.watchingPen || !hasPenPermission()) return
        val filter = IntentFilter(PEN_INSERT_ACTION).apply { addAction(Intent.ACTION_USER_PRESENT) }
        val sticky = if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(dockReceiver, filter, null, main, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(dockReceiver, filter, "android.permission.DUMP", main)
        }
        SessionState.watchingPen = true
        autoPenStatus(R.string.spen_watch_wait)
        if (sticky != null) handleDockIntent(sticky)
    }

    private fun stopWatchingPen() {
        if (SessionState.watchingPen) unregisterReceiver(dockReceiver)
        SessionState.watchingPen = false
        penInserted = null
        autoStartPending = false
        if (automaticSession) endSession()
        autoPenStatus(R.string.spen_watch_disabled)
        if (!SessionState.running) stopSelf()
    }

    private fun handleDockIntent(intent: Intent) {
        if (!SessionState.watchingPen || !settings.autoPenSession || intent.action != PEN_INSERT_ACTION ||
            !intent.hasExtra(PEN_INSERT_EXTRA)) return
        val inserted = intent.getBooleanExtra(PEN_INSERT_EXTRA, true)
        if (penInserted == inserted) return
        penInserted = inserted
        autoStartPending = !inserted
        if (inserted) {
            endSession()
            autoPenStatus(R.string.spen_watch_inserted)
        } else {
            autoPenStatus(R.string.spen_watch_removed)
            startAutomaticSessionIfReady()
        }
    }

    private fun startAutomaticSessionIfReady() {
        if (instance !== this || !SessionState.watchingPen || !settings.autoPenSession || !autoStartPending ||
            SessionState.running) return
        val problem = shellAvailability(this)
        if (problem != null) {
            autoPenStatus(problem)
            return
        }
        val backend = Backend.entries.getOrNull(settings.prefs.getInt("backend", 0)) ?: Backend.AUTO
        startSession(backend, automatic = true)
    }

    internal fun stopActiveSession() {
        autoStartPending = false
        endSession()
        if (SessionState.watchingPen) {
            autoPenStatus(R.string.spen_watch_session_stopped)
        } else stopSelf()
    }

    private fun autoPenStatus(message: String) {
        SessionState.autoPenStatus = message
        SessionState.log(message)
        SessionState.notifyChanged()
        refreshNotification()
    }

    private fun autoPenStatus(messageRes: Int, vararg args: Any) =
        autoPenStatus(AppLocales.localizedContext(this).getString(messageRes, *args))

    private fun startSession(backend: Backend, automatic: Boolean = false) {
        if (CoreServices.packageChange().isPreparingFor("spen")) {
            SessionState.starting = false
            SessionState.notifyChanged()
            return
        }
        val conflict = CoreServices.resources().acquire("spen", setOf(ResourceCatalog.BLUETOOTH_SPEN, ResourceCatalog.INPUT_VIRTUAL_MOUSE))
        if (conflict != null) {
            SessionState.starting = false
            autoPenStatus(conflict)
            penStatus(conflict)
            SessionState.notifyChanged()
            return
        }
        SessionState.starting = false
        SessionState.running = true
        SessionState.penConnected = false
        batteryEpoch++
        batteryThrottle.reset()
        batteryProbeLogged = false
        SessionState.updateBattery(null)
        SessionState.notifyChanged()
        automaticSession = automatic
        if (automatic) {
            autoPenStatus(R.string.spen_watch_session_started)
        }
        SessionState.penPowerMode = PenPowerMode.ACTIVE
        SessionState.calibration = if (settings.biasX != 0f || settings.biasY != 0f) {
            "Đang dùng hiệu chỉnh đã lưu"
        } else "Tâm mặc định"
        val samsungVersion = runCatching {
            Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null).toString()
        }.getOrDefault("không đọc được")
        SessionState.log("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · Samsung $samsungVersion")
        SessionState.log("Màn hình: ${visibleDisplays().joinToString { "#${it.displayId} ${it.name}" }}")
        val problem = shellAvailability(this)
        if (problem != null) {
            if (automatic) {
                endSession()
                autoPenStatus(problem)
                return
            }
            SessionState.backend = problem
            SessionState.log(problem)
        } else {
            choices = backend.choices()
            SessionState.backend = "Đang khởi động UserService của Shizuku…"
            try {
                val connection = newShellConnection()
                shellConnection = connection
                ShizukuAccess.bind(args, connection)
                main.postDelayed({
                    if (shellConnection === connection && shell == null) {
                        loseOutput("Shizuku UserService không phản hồi sau 8 giây.")
                    }
                }, 8000)
            } catch (failure: Exception) {
                loseOutput("Không khởi động được UserService: ${failure.message}.")
            }
        }
        if (!SessionState.running) return
        if (SpenSource.packaged()) {
            connectPen(SessionState.visibleActivity())
        } else {
            penStatus("APK thiếu thư viện Samsung S Pen Remote SDK.")
            endSession(preservePenStatus = true)
            return
        }
        refreshNotification()
    }

    private fun connectPen(activity: Activity?) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            penHost = null
            if (automaticSession) {
                penStatus("Đang chờ kết nối tự động với S Pen Framework…")
                requestAutomaticPenHost()
            } else penStatus("Mở lại ứng dụng để kết nối S Pen Framework.")
            return
        }
        // Samsung SDK 1.0.1 binds through an Activity and needs that same Activity to unbind.
        penHost = activity
        pen.start(activity)
    }

    private fun requestAutomaticPenHost() {
        val service = shell ?: return
        if (!automaticSession || !SessionState.running || !SpenSource.packaged() ||
            penHost != null || pendingPenHost != null || penReconnectPending || keyguardManager.isDeviceLocked) return
        val visible = SessionState.visibleActivity()
        if (visible != null) {
            connectPen(visible)
            return
        }
        // DeX may draw a title bar even for a transparent Activity. Keep the SDK host on the handset.
        val token = UUID.randomUUID().toString().replace("-", "")
        pendingPenHost = token
        val epoch = outputEpoch
        output.execute {
            if (epoch != outputEpoch) return@execute
            val error = call { service.launchPenHost(token) }
            main.post {
                if (epoch != outputEpoch || pendingPenHost != token) return@post
                if (!error.isNullOrEmpty()) {
                    pendingPenHost = null
                    penStatus("Android không mở được kết nối tự động S Pen: $error")
                } else {
                    main.postDelayed({
                        if (epoch == outputEpoch && pendingPenHost == token) {
                            pendingPenHost = null
                            penStatus("Cửa sổ kết nối S Pen trên điện thoại không phản hồi sau 4 giây.")
                        }
                    }, 4_000L)
                }
            }
        }
    }

    internal fun attachPenHost(activity: PenConnectionActivity, token: String?): Boolean {
        if (!automaticSession || !SessionState.running || token == null || token != pendingPenHost || penHost != null) {
            return false
        }
        pendingPenHost = null
        if (activity.display?.displayId != Display.DEFAULT_DISPLAY) {
            penStatus("Android chuyển cửa sổ kết nối S Pen sang màn hình ngoài. Đã đóng cửa sổ đó.")
            return false
        }
        connectPen(activity)
        return true
    }

    internal fun panelStarted(activity: Activity) {
        if (SessionState.running && SpenSource.packaged() && penHost == null && !penReconnectPending) {
            pendingPenHost = null
            connectPen(activity)
        }
        refreshBatteryIfConnected(force = false)
    }

    internal fun panelDestroyed(activity: Activity, allowReconnect: Boolean = true) {
        if (activity !== penHost) return
        pen.stop()
        penHost = null
        penDisconnected()
        if (!allowReconnect) {
            main.removeCallbacks(penReconnectTask)
            penReconnectPending = false
            waitingForReconnectedPenData = false
            penStatus("Android chuyển cửa sổ kết nối S Pen sang màn hình ngoài. Đã đóng cửa sổ đó.")
            return
        }
        if (penReconnectPending) return
        if (!automaticSession && SessionState.visibleActivity() == null) {
            penStatus("Mở lại ứng dụng để kết nối S Pen Framework.")
        } else {
            schedulePenReconnect(300)
        }
    }

    private fun onPenConnectionLost(retryable: Boolean) {
        penDisconnected()
        if (!SessionState.running) {
            waitingForReconnectedPenData = false
            return
        }
        if (!retryable) {
            waitingForReconnectedPenData = false
            endSession(preservePenStatus = true)
            if (!SessionState.watchingPen) stopSelf()
            return
        }
        val delay = penReconnectBackoff.nextDelayMillis()
        if (delay == null) {
            waitingForReconnectedPenData = false
            penStatus("Đã hết lượt kết nối tự động. Dừng rồi bật lại Air Mouse để thử tiếp.")
            endSession(preservePenStatus = true)
            if (!SessionState.watchingPen) stopSelf()
            return
        }
        penStatus("Sẽ thử kết nối lại S Pen sau ${delay / 1000}s.")
        schedulePenReconnect(delay)
    }

    private fun schedulePenReconnect(delayMillis: Long) {
        main.removeCallbacks(penReconnectTask)
        penReconnectPending = true
        waitingForReconnectedPenData = true
        main.postDelayed(penReconnectTask, delayMillis)
    }

    private fun onPenData() {
        penReconnectBackoff.reset()
        if (!SessionState.penConnected) {
            SessionState.penConnected = true
            SessionState.notifyChanged()
            refreshBatteryIfConnected(force = false)
        }
        if (waitingForReconnectedPenData) {
            waitingForReconnectedPenData = false
            penStatus("Đã nhận lại dữ liệu S Pen.")
        }
    }

    private fun openNextBackend() {
        val service = shell ?: return
        val next = choices.firstOrNull()
        if (next == null) {
            loseOutput("Android chưa nhận được chuột hệ thống qua UHID/uinput.")
            return
        }
        choices = choices.drop(1)
        val name = "S Pen Air Mouse ${UUID.randomUUID().toString().take(8)}"
        pendingName = name
        SessionState.backend = "Đang mở ${next.title} dưới UID 2000…"
        val epoch = outputEpoch
        output.execute {
            if (epoch != outputEpoch) return@execute
            val error = call {
                check(service.uid() == ShellMouse.SHELL_UID)
                service.openDevice(next.title, name)
            }
            main.post {
                if (pendingName != name || epoch != outputEpoch || instance !== this) return@post
                if (error.isNullOrEmpty()) {
                    waitForMouse(name, next, SystemClock.uptimeMillis() + 3500)
                } else {
                    SessionState.log("${next.title} không tạo được chuột: $error")
                    openNextBackend()
                }
            }
        }
    }

    private fun waitForMouse(name: String, backend: Backend, deadline: Long) {
        if (pendingName != name || shell == null) return
        val device = input.inputDeviceIds.asSequence().mapNotNull(input::getInputDevice)
            .firstOrNull { it.name == name && it.supportsSource(InputDevice.SOURCE_MOUSE) && it.isEnabled }
        if (device != null) {
            pendingName = null
            SessionState.mouseId = device.id
            SessionState.backend = "${backend.title} · Android đã nhận chuột #${device.id}"
            SessionState.log(SessionState.backend)
            updateRoute()
        } else if (SystemClock.uptimeMillis() < deadline) {
            main.postDelayed({ waitForMouse(name, backend, deadline) }, 100)
        } else {
            SessionState.log("${backend.title} đã mở thiết bị nhưng Android không nhận SOURCE_MOUSE sau 3,5 giây.")
            openNextBackend()
        }
    }

    private fun loseOutput(message: String) {
        if (instance !== this || !SessionState.running) return
        if (automaticSession) {
            endSession()
            autoPenStatus(message)
            return
        }
        outputEpoch++
        pendingName = null
        closeOutput()
        SessionState.mouseId = null
        SessionState.pointerScale = 1f
        SessionState.displayInches = null
        SessionState.backend = message
        SessionState.routing = "Chưa có chuột để định tuyến"
        SessionState.dragging = false
        buttons = 0
        SessionState.log(message)
    }

    private fun closeOutput() {
        val service = shell
        shell = null
        if (service != null) output.execute { call { service.closeDevice(); "" } }
        val connection = shellConnection ?: return
        shellConnection = null
        runCatching { ShizukuAccess.unbind(args, connection) }
    }

    private fun updateRoute() {
        val service = shell ?: return
        if (SessionState.mouseId == null) return
        val display = desktopDisplay()
        val target = display?.displayId ?: -1
        if (target == lastRoute) {
            updatePointerScale()
            if (!routePending) logPointerPower()
            schedulePointerReveal()
            return
        }
        lastRoute = target
        routePending = true
        main.removeCallbacks(revealPointer)
        if (SessionState.dragging) send(buttons = 0)
        SessionState.dragging = false
        buttons = 0
        main.removeCallbacks(dragTimeout)
        resetInputGesture()
        val epoch = outputEpoch
        output.execute {
            if (epoch != outputEpoch) return@execute
            val error = call { service.route(target) }
            main.post {
                if (instance !== this || epoch != outputEpoch || target != lastRoute) return@post
                val previousDisplay = routedDisplayId
                routedDisplayId = if (error.isNullOrEmpty() && display != null) {
                    display.displayId
                } else {
                    Display.DEFAULT_DISPLAY
                }
                if (routedDisplayId != previousDisplay) initialPointerMotionPending = true
                routePending = false
                updatePointerScale()
                SessionState.routing = when {
                    !error.isNullOrEmpty() && target >= 0 ->
                        "Liên kết màn hình #$target bị từ chối: $error Dùng định tuyến hệ thống."
                    !error.isNullOrEmpty() -> "Không gỡ được liên kết màn hình: $error"
                    display != null -> "Đã gửi yêu cầu định tuyến sang màn hình #$target."
                    else -> "Android tự chọn màn hình con trỏ."
                }
                SessionState.log(SessionState.routing)
                logPointerPower()
                schedulePointerReveal()
            }
        }
    }

    private fun schedulePointerReveal() {
        if (SessionState.mouseId == null || !initialPointerMotionPending || !pointerInteractive() ||
            main.hasCallbacks(revealPointer)) return
        // Allow InputReader to apply the display association before sending the first movement.
        main.postDelayed(revealPointer, 250L)
    }

    private fun updatePointerScale() {
        val phone = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val target = displayManager.getDisplay(routedDisplayId)
        val desktop = target?.takeIf { it.displayId != Display.DEFAULT_DISPLAY }
        pointerExtent = target?.let { display ->
            val mode = display.mode
            when (display.rotation) {
                Surface.ROTATION_90, Surface.ROTATION_270 -> PointerExtent(mode.physicalHeight, mode.physicalWidth)
                else -> PointerExtent(mode.physicalWidth, mode.physicalHeight)
            }.takeIf { it.width > 0 && it.height > 0 }
        }
        val phoneMode = phone?.mode
        SessionState.displayInches = desktop?.estimatedDiagonalInches()
        val width = pointerExtent?.width
        SessionState.pointerScale = if (phoneMode != null && desktop != null && width != null) {
            desktopPointerScale(minOf(phoneMode.physicalWidth, phoneMode.physicalHeight), width,
                phone.estimatedDiagonalInches(), SessionState.displayInches)
        } else {
            1f
        }
    }

    private fun penStatus(message: String) {
        SessionState.pen = message
        SessionState.log(message)
        SessionState.notifyChanged()
    }

    private fun penDisconnected() {
        SessionState.penConnected = false
        batteryEpoch++
        SessionState.updateBattery(null)
        SessionState.penPowerMode = PenPowerMode.ACTIVE
        if (SessionState.calibrating) finishCalibration("Hiệu chỉnh dừng vì mất kết nối S Pen.")
        resetInputGesture()
        setDrag(false)
        if (buttons != 0) {
            buttons = 0
            send(buttons = 0)
        }
        SessionState.notifyChanged()
    }

    private fun onPenPowerModeChanged(mode: PenPowerMode) {
        val previous = SessionState.penPowerMode
        SessionState.penPowerMode = mode
        when (mode) {
            PenPowerMode.LIGHT_STANDBY -> SessionState.log("Chờ nhẹ sau 3 giây. SDK nghe chuyển động theo từng đợt.")
            PenPowerMode.DEEP_STANDBY -> {
                setDrag(false)
                resetInputGesture()
                batteryEpoch++
                SessionState.updateBattery(null)
                SessionState.log("Chờ sâu sau 15 giây. Đã hủy đăng ký nhận chuyển động S Pen.")
            }
            PenPowerMode.ACTIVE -> if (previous == PenPowerMode.DEEP_STANDBY) {
                penStatus("Đã yêu cầu bật lại cảm biến chuyển động S Pen.")
                refreshBatteryIfConnected(force = false)
            }
        }
        SessionState.notifyChanged()
    }

    private fun resetInputGesture() {
        main.removeCallbacks(multiClickTimeout)
        main.removeCallbacks(secondLeftClick)
        penGesture.reset()
        scrollNavigationGesture.reset()
        suppressedPress = false
        motionMapper.reset()
    }

    private fun onMotion(x: Float, y: Float, sampleNanos: Long) {
        if (!x.isFinite() || !y.isFinite() || x !in -1f..1f || y !in -1f..1f) return
        onPenData()
        logPenWhilePhoneDark()
        if (firstMotion) {
            firstMotion = false
            SessionState.log("Đã nhận chuyển động thật từ Samsung SDK.")
        }
        if (SessionState.calibrating) {
            pen.noteActivity()
            val sweep = angularSweep
            if (sweep == null) collectCenter(x, y) else sweep.add(x, y, settings.tuning)
            return
        }
        val tuning = settings.tuning
        if (abs(x - tuning.biasX) > tuning.deadZone || abs(y - tuning.biasY) > tuning.deadZone) pen.noteMotion()
        if (!pointerInteractive()) {
            setDrag(false)
            resetInputGesture()
            return
        }
        when (penGesture.motion(x, y, tuning)) {
            PenMotion.WAIT -> return
            PenMotion.START_DRAG -> setDrag(true)
            PenMotion.MOVE -> Unit
        }
        val now = SystemClock.uptimeMillis()
        val scroll = SessionState.scroll
        if (scroll && penGesture.isPressed) {
            if (!penGesture.allowsScrollGesture) return
            when (scrollNavigationGesture.move(x, y, tuning)) {
                ScrollMotion.WAIT -> return
                ScrollMotion.BACK -> {
                    click(8)
                    return
                }
                ScrollMotion.NEXT -> {
                    click(16)
                    return
                }
                ScrollMotion.VERTICAL -> Unit
            }
        }
        if (now - lastMotion > 160 || scroll != lastMotionWasScroll) motionMapper.reset()
        lastMotion = now
        lastMotionWasScroll = scroll
        val time = if (sampleNanos > 0L) sampleNanos else SystemClock.elapsedRealtimeNanos()
        val report = motionMapper.map(x, y, tuning, scroll, SessionState.pointerScale, time, pointerExtent)
        if (!report.changed()) return
        pen.noteActivity()
        if (SessionState.dragging) restartDragTimeout()
        send(report.x, report.y, report.wheel, buttons)
    }

    private fun onButton(down: Boolean) {
        onPenData()
        logPenWhilePhoneDark()
        if (firstButton) {
            firstButton = false
            SessionState.log("Đã nhận trạng thái nút thật từ Samsung SDK.")
        }
        val sweep = angularSweep
        if (sweep != null) {
            if (down && !sweep.started) {
                sweep.start()
                SessionState.calibration = "Quét ngang khoảng 90° rồi thả nút."
            } else if (!down && sweep.started) {
                val span = sweep.measuredSpan()
                if (span != null) {
                    settings.prefs.edit().putFloat("sweep90", span).apply()
                    finishCalibration("Đã lưu tầm quét ngang 90°.")
                } else {
                    finishCalibration("Chưa đủ dữ liệu. Hãy quét ngang một chiều và thử lại.")
                }
            }
            return
        }
        if (!pointerInteractive()) {
            setDrag(false)
            resetInputGesture()
            return
        }
        if (SessionState.calibrating || suppressedPress) {
            suppressedPress = down
            return
        }
        val now = SystemClock.uptimeMillis()
        val bindings = settings.buttonBindings
        if (down) {
            main.removeCallbacks(multiClickTimeout)
            val pressed = penGesture.press(now, scroll = SessionState.scroll, bindings = bindings)
            if (pressed.flushed != PenGestureEvent.None) {
                applyGestureEvent(pressed.flushed)
            }
            if (!pressed.accepted) return
            scrollNavigationGesture.reset()
        } else if (penGesture.isPressed) {
            val released = penGesture.release(now, bindings = bindings)
            scrollNavigationGesture.reset()
            applyGestureEvent(released.event)
            released.timeoutDelayMillis?.let { delay ->
                main.postDelayed(multiClickTimeout, delay)
            }
        }
    }

    private fun applyGestureEvent(event: PenGestureEvent) {
        when (event) {
            PenGestureEvent.None -> Unit
            PenGestureEvent.DragEnd -> setDrag(false)
            is PenGestureEvent.Triggered -> executeButtonAction(event.action)
        }
    }

    private fun executeButtonAction(action: PenButtonAction) {
        when (action) {
            PenButtonAction.LEFT_CLICK -> click(1)
            PenButtonAction.DOUBLE_CLICK -> doubleClick()
            PenButtonAction.RIGHT_CLICK -> click(2)
            PenButtonAction.MIDDLE_CLICK -> click(4)
            PenButtonAction.TOGGLE_SCROLL -> setScroll(!SessionState.scroll)
            PenButtonAction.BACK -> click(8)
            PenButtonAction.FORWARD -> click(16)
            PenButtonAction.NONE -> Unit
        }
    }

    private fun doubleClick() {
        main.removeCallbacks(secondLeftClick)
        click(1)
        main.postDelayed(secondLeftClick, DOUBLE_CLICK_GAP_MS)
    }

    private fun click(button: Int) {
        send(buttons = button)
        send(buttons = 0)
    }

    private fun setDrag(active: Boolean) {
        if (active && !pointerInteractive()) return
        if (active) {
            main.removeCallbacks(multiClickTimeout)
            main.removeCallbacks(secondLeftClick)
        }
        if (active == SessionState.dragging) return
        SessionState.dragging = active
        buttons = if (active) 1 else 0
        send(buttons = buttons)
        main.removeCallbacks(dragTimeout)
        if (active) restartDragTimeout()
    }

    private fun restartDragTimeout() {
        main.removeCallbacks(dragTimeout)
        main.postDelayed(dragTimeout, 15_000)
    }

    internal fun setScroll(active: Boolean) {
        if (instance !== this || !SessionState.running) return
        setDrag(false)
        resetInputGesture()
        SessionState.scroll = active
        SessionState.notifyChanged()
        ActivityNotifications.update(this, Slot.SPEN, notification())
    }

    internal fun refreshBatteryIfConnected(force: Boolean = false) {
        if (instance !== this || !SessionState.running || !SessionState.penConnected ||
            SessionState.penPowerMode == PenPowerMode.DEEP_STANDBY
        ) {
            return
        }
        val now = SystemClock.uptimeMillis()
        if (!batteryThrottle.shouldQuery(now, force = force)) return
        val epoch = batteryEpoch
        val service = shell
        val appContext = applicationContext
        batteryExecutor.execute {
            if (epoch != batteryEpoch) return@execute
            val localReport = SpenBatteryReader.probeLocal(appContext)
            val remoteReport = if (localReport.percent == null && service != null) {
                runCatching { service.probeSpenBattery() }
                    .getOrNull()
                    ?.let(SpenBatteryProbeReport::deserialize)
            } else {
                null
            }
            val merged = SpenBatteryProbeReport.merge(
                local = localReport,
                remote = remoteReport ?: if (localReport.percent == null && service == null) {
                    SpenBatteryProbeReport(
                        percent = null,
                        source = null,
                        spenFound = false,
                        supportedSources = emptyList(),
                        reason = "shizuku_service_not_bound",
                        probeDetails = listOf("shizuku=not_bound"),
                    )
                } else null,
            )
            main.post {
                if (instance !== this || epoch != batteryEpoch || !SessionState.running || !SessionState.penConnected) {
                    return@post
                }
                SessionState.batteryReport = merged
                SessionState.updateBattery(merged.reading)
                if (!batteryProbeLogged || merged.reading != null) {
                    batteryProbeLogged = true
                    merged.diagnosticLines().forEach { line -> SessionState.log(line) }
                }
            }
        }
    }

    internal fun calibrate() {
        if (!SessionState.running || SessionState.calibrating) return
        setDrag(false)
        val wasHeld = penGesture.isPressed
        resetInputGesture()
        suppressedPress = wasHeld
        centers.clear()
        SessionState.calibrating = true
        SessionState.calibration = "Hướng bút vào tâm và giữ yên, chờ 40 mẫu…"
        main.postDelayed(calibrationTimeout, 8000)
    }

    internal fun calibrateAngle() {
        if (!SessionState.running || SessionState.calibrating) return
        setDrag(false)
        resetInputGesture()
        angularSweep = AngularSweep()
        SessionState.calibrating = true
        SessionState.calibration = "Giữ nút bút, quét ngang khoảng 90° theo một chiều rồi thả."
        main.postDelayed(calibrationTimeout, 12_000)
    }

    private fun collectCenter(x: Float, y: Float) {
        if (abs(x) > 0.08f || abs(y) > 0.08f) centers.clear()
        else centers.add(x to y)
        if (centers.size < 40) {
            SessionState.calibration = "Giữ bút đứng yên · ${centers.size}/40 mẫu"
            return
        }
        val xValues = centers.map { it.first }.sorted()
        val yValues = centers.map { it.second }.sorted()
        if (xValues[35] - xValues[4] > 0.035f || yValues[35] - yValues[4] > 0.035f) {
            centers.clear()
            return
        }
        settings.center(xValues[20], yValues[20])
        finishCalibration("Đã lưu tâm và bù trôi từ 40 mẫu đứng yên.")
    }

    private fun finishCalibration(message: String) {
        main.removeCallbacks(calibrationTimeout)
        centers.clear()
        angularSweep = null
        motionMapper.reset()
        SessionState.calibrating = false
        SessionState.calibration = message
        SessionState.log(message)
    }

    internal fun resetCalibration() {
        settings.center(0f, 0f)
        settings.prefs.edit().remove("sweep90").apply()
        finishCalibration("Đã khôi phục hiệu chỉnh mặc định.")
    }

    private fun displayState(displayId: Int): Int =
        displayManager.getDisplay(displayId)?.state ?: Display.STATE_UNKNOWN

    private fun displayInteractive(displayId: Int): Boolean {
        val handset = displayId == Display.DEFAULT_DISPLAY
        return acceptsMouseInput(
            displayState(displayId),
            isHandset = handset,
            deviceInteractive = !handset || powerManager.isInteractive,
            deviceLocked = keyguardManager.isDeviceLocked
        )
    }

    private fun pointerInteractive(): Boolean = !routePending && displayInteractive(routedDisplayId)

    private fun logPointerPower() {
        val handset = displayState(Display.DEFAULT_DISPLAY)
        if (!isDisplayDark(handset)) reportedPenWhilePhoneDark = false
        val target = routedDisplayId
        val targetState = if (target == Display.DEFAULT_DISPLAY) handset else displayState(target)
        val locked = keyguardManager.isDeviceLocked
        val status = "Màn điện thoại ${displayStateLabel(handset)} · đích #$target ${displayStateLabel(targetState)} · " +
            if (locked) "thiết bị khóa" else "thiết bị đã mở khóa"
        if (status != lastPowerStatus) {
            lastPowerStatus = status
            SessionState.log(status)
        }
    }

    private fun logPenWhilePhoneDark() {
        if (!reportedPenWhilePhoneDark && isDisplayDark(displayState(Display.DEFAULT_DISPLAY))) {
            reportedPenWhilePhoneDark = true
            SessionState.log("Samsung SDK giao sự kiện S Pen khi màn điện thoại đang tắt hoặc ở AOD.")
        }
    }

    private fun send(x: Int = 0, y: Int = 0, wheel: Int = 0, buttons: Int = this.buttons) {
        val service = shell ?: return
        if (SessionState.mouseId == null) return
        val sendsInput = x != 0 || y != 0 || wheel != 0 || buttons != 0
        if (sendsInput && routePending) return
        val target = routedDisplayId
        val mayRevealPointer = initialPointerMotionPending && (x != 0 || y != 0)
        val epoch = outputEpoch
        output.execute {
            if (epoch != outputEpoch) return@execute
            if (sendsInput && !displayInteractive(target)) return@execute
            val error = call { service.report(x, y, wheel, buttons) }
            if (!error.isNullOrEmpty()) {
                main.post { if (epoch == outputEpoch) loseOutput("Không ghi được sự kiện chuột: $error") }
            } else if (mayRevealPointer) {
                main.post {
                    if (epoch == outputEpoch && target == routedDisplayId && !routePending) {
                        initialPointerMotionPending = false
                    }
                }
            }
        }
    }

    override fun onDisplayAdded(displayId: Int) = scheduleRoute()
    override fun onDisplayRemoved(displayId: Int) = scheduleRoute()
    override fun onDisplayChanged(displayId: Int) = scheduleRoute()

    private fun scheduleRoute() {
        main.removeCallbacks(routeUpdate)
        main.postDelayed(routeUpdate, 250)
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        if (key == "autoPenSession" && !settings.autoPenSession && SessionState.watchingPen) stopWatchingPen()
    }

    override fun onInputDeviceAdded(deviceId: Int) = Unit
    override fun onInputDeviceChanged(deviceId: Int) = Unit
    override fun onInputDeviceRemoved(deviceId: Int) {
        if (deviceId == SessionState.mouseId) loseOutput("Android đã gỡ chuột ảo khỏi danh sách thiết bị.")
    }

    private fun endSession(preservePenStatus: Boolean = false) {
        SessionState.starting = false
        if (!SessionState.running) {
            SessionState.notifyChanged()
            return
        }
        SessionState.running = false
        SessionState.penConnected = false
        outputEpoch++
        batteryEpoch++
        batteryThrottle.reset()
        batteryProbeLogged = false
        pen.stop()
        val autoHost = penHost as? PenConnectionActivity
        penHost = null
        autoHost?.finishAndRemoveTask()
        pendingPenHost = null
        automaticSession = false
        penReconnectPending = false
        waitingForReconnectedPenData = false
        penReconnectBackoff.reset()
        main.removeCallbacks(penReconnectTask)
        main.removeCallbacks(routeUpdate)
        main.removeCallbacks(revealPointer)
        main.removeCallbacks(dragTimeout)
        main.removeCallbacks(calibrationTimeout)
        resetInputGesture()
        centers.clear()
        angularSweep = null
        pendingName = null
        lastRoute = null
        routePending = false
        routedDisplayId = Display.DEFAULT_DISPLAY
        pointerExtent = null
        buttons = 0
        firstMotion = true
        firstButton = true
        initialPointerMotionPending = true
        lastPowerStatus = null
        reportedPenWhilePhoneDark = false
        closeOutput()
        CoreServices.resources().release("spen")
        SessionState.dragging = false
        SessionState.scroll = false
        SessionState.calibrating = false
        SessionState.penPowerMode = PenPowerMode.ACTIVE
        SessionState.mouseId = null
        SessionState.pointerScale = 1f
        SessionState.displayInches = null
        SessionState.updateBattery(null)
        SessionState.backend = "Phiên đã dừng"
        if (!preservePenStatus) {
            SessionState.pen = getString(R.string.spen_read_stopped)
        }
        SessionState.routing = "Phiên định tuyến đã dừng"
        SessionState.log("Đã dừng phiên và yêu cầu đóng chuột ảo.")
        SessionState.notifyChanged()
        refreshNotification()
    }

    override fun onDestroy() {
        instance = null
        endSession()
        if (SessionState.watchingPen) unregisterReceiver(dockReceiver)
        SessionState.watchingPen = false
        main.removeCallbacksAndMessages(null)
        shizukuObservation.close()
        settings.prefs.unregisterOnSharedPreferenceChangeListener(this)
        input.unregisterInputDeviceListener(this)
        displayManager.unregisterDisplayListener(this)
        batteryExecutor.shutdownNow()
        output.shutdown()
        ActivityNotifications.stop(this, Slot.SPEN)
        SessionState.notifyChanged()
        super.onDestroy()
        destroyed.countDown()
    }

    private fun refreshNotification() {
        if (instance === this) ActivityNotifications.update(this, Slot.SPEN, notification())
    }

    private fun notification(): ActivityNotifications.Entry {
        val strings = AppLocales.localizedContext(this)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.putExtra(SpenFeatureEntry.OPEN_SPEN, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            PendingIntent.getActivity(this, 0x5350454E, launch, flags)
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(ACTION_STOP), flags)
        val scroll = PendingIntent.getService(this, 2, Intent(this, javaClass).setAction(ACTION_SCROLL), flags)
        val name = strings.getString(R.string.spen_feature_name)
        if (!SessionState.running) {
            val disable = PendingIntent.getService(this, 4, Intent(this, javaClass).setAction(ACTION_DISABLE_AUTO), flags)
            return ActivityNotifications.Entry(name, SessionState.autoPenStatus, open,
                 Notification.Action.Builder(null, strings.getString(R.string.spen_disable_auto), disable).build())
        }
        val detail = strings.getString(if (SessionState.scroll) R.string.spen_scroll_active else R.string.spen_session_active)
        val toggle = strings.getString(if (SessionState.scroll) R.string.spen_pointer_mode else R.string.spen_scroll_mode)
        return ActivityNotifications.Entry(name, detail, open,
            Notification.Action.Builder(null, toggle, scroll).build(),
             Notification.Action.Builder(null, strings.getString(R.string.spen_disable), stop).build())
    }

    private inline fun call(action: () -> String?): String? = try {
        action()
    } catch (failure: Exception) {
        failure.message ?: failure.javaClass.simpleName
    }

    companion object {
        private const val DOUBLE_CLICK_GAP_MS = 40L
        internal const val ACTION_START = "vn.spenairmouse.dex.START"
        internal const val ACTION_WATCH = "vn.spenairmouse.dex.WATCH"
        internal const val ACTION_STOP = "vn.spenairmouse.dex.STOP"
        internal const val ACTION_SCROLL = "vn.spenairmouse.dex.SCROLL"
        private const val ACTION_DISABLE_AUTO = "vn.spenairmouse.dex.DISABLE_AUTO"
        internal const val EXTRA_BACKEND = "backend"
        @Volatile internal var instance: MouseSessionService? = null
            private set

        internal suspend fun prepareForPackageChange(context: Context) = withContext(Dispatchers.IO) {
            val service = instance ?: return@withContext
            context.stopService(Intent(context, MouseSessionService::class.java))
            check(service.destroyed.await(5, TimeUnit.SECONDS) &&
                service.output.awaitTermination(5, TimeUnit.SECONDS)) {
                "S Pen chưa đóng kết nối hoặc chuột ảo."
            }
        }
    }
}
