package com.dexadvanced.phonemirror

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.dexadvanced.shizuku.DiagnosticLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlin.math.roundToInt

/**
 * Interactive Picture-in-Picture overlay pinned to the bottom-right corner of the DeX display.
 */
class PhoneMirrorOverlayService : Service(), DisplayManager.DisplayListener {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: PhoneMirrorClient
    private lateinit var displayManager: DisplayManager
    private var windowManager: WindowManager? = null
    private var windowContext: Context? = null
    private var overlayRoot: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var viewportFrame: FrameLayout? = null
    private var canvasView: PhoneMirrorCanvasView? = null
    private var statusText: TextView? = null
    private var powerButton: ImageButton? = null
    private var activeSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null

    private var targetDisplayId = Display.INVALID_DISPLAY
    private var preferScreenshot = false
    private var keepScreenOff = false
    private var compactSize = true
    private var desiredLongEdgePx = 0
    private var phoneWidth = 1080
    private var phoneHeight = 2340
    private var phoneDpi = 420
    private var phoneState = Display.STATE_ON
    private var physicalScreenOffActive = false
    private var activeBackend = ""
    private var frameCount = 0L
    private var mirrorJob: Job? = null
    private var pollJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        client = PhoneMirrorClient.shared(this).apply { acquire() }
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(this, null)
        ensureForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || com.dexadvanced.sdk.CoreServices.packageChange().isPreparingFor("phonemirror") ||
            (_active.value && activeService !== this)
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        val requestedDisplay = intent?.getIntExtra(EXTRA_DISPLAY_ID, Display.INVALID_DISPLAY)
            ?: Display.INVALID_DISPLAY
        preferScreenshot = intent?.getBooleanExtra(EXTRA_PREFER_SCREENSHOT, false) ?: false
        keepScreenOff = intent?.getBooleanExtra(EXTRA_KEEP_SCREEN_OFF, false) ?: false
        _keepScreenOffFlow.value = keepScreenOff

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resolvedDisplay = resolveTargetDisplay(requestedDisplay)
        if (resolvedDisplay == null || resolvedDisplay.displayId == Display.DEFAULT_DISPLAY) {
            stopSelf()
            return START_NOT_STICKY
        }
        val overlayConflict = com.dexadvanced.sdk.CoreServices.resources().acquire(
            "phonemirror",
            setOf(com.dexadvanced.sdk.ResourceCatalog.OVERLAY_WINDOW),
        )
        if (overlayConflict != null) {
            Toast.makeText(this, R.string.pm_overlay_unavailable, Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        activeService = this
        _active.value = true
        if (overlayRoot == null || targetDisplayId != resolvedDisplay.displayId) {
            targetDisplayId = resolvedDisplay.displayId
            try {
                attachOverlay(resolvedDisplay)
            } catch (error: RuntimeException) {
                DiagnosticLog.report(this, "phonemirror", "overlay.attach", error)
                Toast.makeText(this, R.string.pm_overlay_unavailable, Toast.LENGTH_SHORT).show()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val tasks = serviceScope.coroutineContext[Job]?.children?.toList().orEmpty()
        serviceScope.cancel()
        runCatching { displayManager.unregisterDisplayListener(this) }
        removeOverlayView()
        activeSurface = null
        activeSurfaceTexture = null
        if (activeService === this) {
            activeService = null
            finishOverlay(applicationContext, client, tasks)
        } else {
            client.releaseRef()
        }
        super.onDestroy()
    }

    override fun onDisplayAdded(displayId: Int) = Unit

    override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY && overlayRoot != null) {
            serviceScope.launch { syncPhoneStateOnce() }
        } else if (displayId == targetDisplayId && overlayRoot != null) {
            updateViewportLayout()
        }
    }

    override fun onDisplayRemoved(displayId: Int) {
        if (displayId == targetDisplayId) {
            stopSelf()
        }
    }

    private fun resolveTargetDisplay(requestedId: Int): Display? {
        if (requestedId > Display.DEFAULT_DISPLAY) {
            displayManager.getDisplay(requestedId)?.let { return it }
        }
        return displayManager.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlay(display: Display) {
        removeOverlayView()
        val winCtx = com.dexadvanced.shizuku.CorePlatform.overlayContext(this, display)
        windowContext = winCtx
        val wm = checkNotNull(winCtx.getSystemService(WindowManager::class.java))
        windowManager = wm

        val container = LinearLayout(winCtx).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(winCtx, 12).toFloat()
            val pad = dp(winCtx, 6)
            setPadding(pad, dp(winCtx, 4), pad, dp(winCtx, 4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(winCtx, 14).toFloat()
                setColor(Color.parseColor("#EC101624"))
                setStroke(dp(winCtx, 1), Color.parseColor("#44577A"))
            }
        }

        val prefs = getSharedPreferences("phonemirror_prefs", Context.MODE_PRIVATE)
        val savedDp = prefs.getInt("pip_long_edge_dp", 0)
        if (savedDp > 0 && desiredLongEdgePx == 0) {
            desiredLongEdgePx = dp(winCtx, savedDp)
        }

        // Top drag bar: [Corner Resize Grip] [Drag Title] [Quick Toggle] [Expand] [Close]
        val header = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(winCtx, 32),
            )
        }
        val resizeGrip = headerIconButton(winCtx, R.drawable.ic_pm_corner_resize, R.string.pm_pip_drag_resize) {}
        var resizeStartRawX = 0f
        var resizeStartRawY = 0f
        var resizeStartW = 0
        var resizeStartH = 0
        resizeGrip.setOnTouchListener { _, event ->
            val frame = viewportFrame ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartRawX = event.rawX
                    resizeStartRawY = event.rawY
                    resizeStartW = frame.width.takeIf { it > 0 } ?: frame.layoutParams.width
                    resizeStartH = frame.height.takeIf { it > 0 } ?: frame.layoutParams.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - resizeStartRawX).roundToInt()
                    val dy = (event.rawY - resizeStartRawY).roundToInt()
                    desiredLongEdgePx = MirrorGeometry.computePipLongEdgeFromDrag(
                        phoneWidth = phoneWidth,
                        phoneHeight = phoneHeight,
                        startWidthPx = resizeStartW,
                        startHeightPx = resizeStartH,
                        dragDeltaX = dx,
                        dragDeltaY = dy,
                    )
                    updateViewportLayout()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val currentW = frame.width.takeIf { it > 0 } ?: frame.layoutParams.width
                    val currentH = frame.height.takeIf { it > 0 } ?: frame.layoutParams.height
                    val longPx = kotlin.math.max(currentW, currentH)
                    desiredLongEdgePx = longPx
                    val density = winCtx.resources.displayMetrics.density.coerceAtLeast(1f)
                    prefs.edit().putInt("pip_long_edge_dp", (longPx / density).roundToInt()).apply()
                    true
                }
                else -> false
            }
        }
        header.addView(resizeGrip)

        val title = TextView(winCtx).apply {
            text = getString(R.string.pm_pip_title)
            textSize = 12f
            setTextColor(Color.parseColor("#E6ECF8"))
            setPadding(dp(winCtx, 4), 0, dp(winCtx, 4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(title)

        header.addView(headerIconButton(winCtx, R.drawable.ic_pm_resize, R.string.pm_pip_resize) {
            compactSize = !compactSize
            desiredLongEdgePx = dp(winCtx, if (compactSize) 460 else 660)
            val density = winCtx.resources.displayMetrics.density.coerceAtLeast(1f)
            prefs.edit().putInt("pip_long_edge_dp", (desiredLongEdgePx / density).roundToInt()).apply()
            updateViewportLayout()
        })
        header.addView(headerIconButton(winCtx, R.drawable.ic_pm_expand, R.string.pm_pip_expand) {
            expandToFullApp()
        })
        header.addView(headerIconButton(winCtx, R.drawable.ic_pm_close, R.string.pm_pip_close) {
            stopSelf()
        })

        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var startParamX = 0
        var startParamY = 0
        title.setOnTouchListener { _, event ->
            val lp = overlayParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    startParamX = lp.x
                    startParamY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - dragStartRawX).roundToInt()
                    val dy = (event.rawY - dragStartRawY).roundToInt()
                    val metrics = currentDisplayMetrics(winCtx)
                    val w = container.width.takeIf { it > 0 } ?: lp.width
                    val h = container.height.takeIf { it > 0 } ?: lp.height
                    // Gravity.BOTTOM | Gravity.END: x increases leftwards, y increases upwards.
                    lp.x = MirrorGeometry.clampBottomRightOffset(startParamX - dx, w, metrics.widthPixels)
                    lp.y = MirrorGeometry.clampBottomRightOffset(startParamY - dy, h, metrics.heightPixels)
                    runCatching { wm.updateViewLayout(container, lp) }
                    true
                }
                else -> false
            }
        }
        container.addView(header)

        val canvas = PhoneMirrorCanvasView(
            context = winCtx,
            onSurfaceAvailable = { st, surface ->
                activeSurfaceTexture = st
                activeSurface = surface
                startMirrorSession()
            },
            onSurfaceSizeChanged = { st ->
                val maxEdge = if (activeBackend == BACKEND_CAPTURE) {
                    MirrorGeometry.CAPTURE_MAX_LONG_EDGE
                } else {
                    MirrorGeometry.VIRTUAL_MAX_LONG_EDGE
                }
                val size = MirrorGeometry.computeMirrorSize(phoneWidth, phoneHeight, maxEdge)
                st.setDefaultBufferSize(size.width, size.height)
                serviceScope.launch {
                    runCatching { client.resizeMirror(size.width, size.height, phoneDpi) }
                }
            },
            onFrameRendered = {
                frameCount++
                statusText?.visibility = View.GONE
            },
            onSurfaceDestroyed = {
                activeSurface = null
                activeSurfaceTexture = null
                canvasView?.inputEnabled = false
                mirrorJob?.cancel()
            },
            onHostDisplayChanged = {},
            onTouchMapped = { action, x, y ->
                client.sendTouch(action, x, y)
            },
            onScrollMapped = { x, y, h, v ->
                client.sendScroll(x, y, h, v)
            },
            onKeyForward = { keyEvent ->
                client.sendKeyEvent(keyEvent)
            },
            onNavAction = { action ->
                client.sendNavAction(action)
            },
            onFocusStateChanged = {},
        )
        val frame = FrameLayout(winCtx)
        canvasView = canvas
        canvas.setBackgroundColor(Color.parseColor("#0A0E17"))
        frame.addView(canvas, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        val overlayStatus = TextView(winCtx).apply {
            text = getString(R.string.pm_status_starting)
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(dp(winCtx, 8), dp(winCtx, 8), dp(winCtx, 8), dp(winCtx, 8))
        }
        statusText = overlayStatus
        frame.addView(overlayStatus, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        viewportFrame = frame
        container.addView(frame, LinearLayout.LayoutParams(dp(winCtx, 220), dp(winCtx, 420)))

        // Compact bottom navigation bar
        val navBar = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(winCtx, 36),
            )
        }
        navBar.addView(navIconButton(winCtx, R.drawable.ic_pm_back, R.string.pm_nav_back) {
            client.sendNavAction(PhoneNavAction.BACK)
        })
        navBar.addView(navIconButton(winCtx, R.drawable.ic_pm_home, R.string.pm_nav_home) {
            client.sendNavAction(PhoneNavAction.HOME)
        })
        navBar.addView(navIconButton(winCtx, R.drawable.ic_pm_recents, R.string.pm_nav_recents) {
            client.sendNavAction(PhoneNavAction.RECENTS)
        })
        val powerBtn = navIconButton(winCtx, R.drawable.ic_pm_power, R.string.pm_screen_off_control) {
            togglePhysicalScreenFromPip()
        }.apply {
            setOnLongClickListener {
                val action = if (phoneState != Display.STATE_ON) PhoneNavAction.WAKE else PhoneNavAction.POWER
                client.sendNavAction(action)
                true
            }
        }
        powerButton = powerBtn
        navBar.addView(powerBtn)
        container.addView(navBar)

        val margin = dp(winCtx, 16)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Pin to bottom-right corner by default.
            gravity = Gravity.BOTTOM or Gravity.END
            x = margin
            y = margin
        }

        overlayRoot = container
        overlayParams = params
        wm.addView(container, params)
        updateViewportLayout()
        startPollingPhoneState()
    }

    private fun updateViewportLayout() {
        val ctx = windowContext ?: return
        val frame = viewportFrame ?: return
        val metrics = currentDisplayMetrics(ctx)
        val chromeW = dp(ctx, 16)
        val chromeH = dp(ctx, 84)
        val maxAvailW = (metrics.widthPixels * 0.85f).roundToInt() - chromeW
        val maxAvailH = (metrics.heightPixels * 0.85f).roundToInt() - chromeH
        val targetLong = if (desiredLongEdgePx > 0) {
            desiredLongEdgePx
        } else {
            dp(ctx, if (compactSize) 460 else 660)
        }
        val minShort = dp(ctx, 140)
        val viewport = MirrorGeometry.computePipViewportByLongEdge(
            phoneWidth = phoneWidth,
            phoneHeight = phoneHeight,
            desiredLongEdgePx = targetLong,
            minShortEdgePx = minShort,
            maxWidthPx = maxAvailW.coerceAtLeast(minShort),
            maxHeightPx = maxAvailH.coerceAtLeast(minShort),
        )
        val lp = frame.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.width != viewport.width || lp.height != viewport.height) {
            lp.width = viewport.width
            lp.height = viewport.height
            frame.layoutParams = lp
            val root = overlayRoot
            val params = overlayParams
            if (root != null && params != null) {
                val estTotalW = viewport.width + chromeW
                val estTotalH = viewport.height + chromeH
                params.x = MirrorGeometry.clampBottomRightOffset(params.x, estTotalW, metrics.widthPixels)
                params.y = MirrorGeometry.clampBottomRightOffset(params.y, estTotalH, metrics.heightPixels)
                runCatching { windowManager?.updateViewLayout(root, params) }
            }
        }
    }

    private fun applyMirrorBufferSize(width: Int, height: Int, dpi: Int) {
        val maxEdge = if (activeBackend == BACKEND_CAPTURE) {
            MirrorGeometry.CAPTURE_MAX_LONG_EDGE
        } else {
            MirrorGeometry.VIRTUAL_MAX_LONG_EDGE
        }
        val size = MirrorGeometry.computeMirrorSize(width, height, maxEdge)
        activeSurfaceTexture?.setDefaultBufferSize(size.width, size.height)
        serviceScope.launch {
            runCatching { client.resizeMirror(size.width, size.height, dpi) }
        }
    }

    private suspend fun syncPhoneStateOnce() {
        runCatching {
            val info = client.getPhoneDisplayInfo()
            val changed = info.width != phoneWidth || info.height != phoneHeight || info.dpi != phoneDpi
            phoneWidth = info.width
            phoneHeight = info.height
            phoneDpi = info.dpi
            phoneState = info.state
            physicalScreenOffActive = info.physicalScreenOff
            updatePowerButtonTint()
            if (changed) {
                canvasView?.updatePhoneDimensions(info.width, info.height)
                updateViewportLayout()
                applyMirrorBufferSize(info.width, info.height, info.dpi)
            }
        }
    }

    private fun startMirrorSession() {
        val previous = mirrorJob
        previous?.cancel()
        mirrorJob = serviceScope.launch {
            previous?.join()
            val surface = activeSurface ?: return@launch
            if (!surface.isValid) return@launch
            frameCount = 0L
            canvasView?.inputEnabled = false
            statusText?.apply {
                text = getString(R.string.pm_status_starting)
                visibility = View.VISIBLE
            }
            runCatching {
                val info = client.getPhoneDisplayInfo()
                phoneWidth = info.width
                phoneHeight = info.height
                phoneDpi = info.dpi
                phoneState = info.state
                canvasView?.updatePhoneDimensions(info.width, info.height)
                updateViewportLayout()

                val shouldKeepScreenOff = keepScreenOff ||
                    info.state != Display.STATE_ON ||
                    info.physicalScreenOff
                if (shouldKeepScreenOff != keepScreenOff) {
                    keepScreenOff = shouldKeepScreenOff
                    _keepScreenOffFlow.value = shouldKeepScreenOff
                }
                if (shouldKeepScreenOff) {
                    val res = client.setPhysicalScreenOff(true)
                    physicalScreenOffActive = res.getBoolean("active", false)
                    updatePowerButtonTint()
                    if (physicalScreenOffActive) {
                        phoneState = Display.STATE_ON
                    }
                }

                val maxEdge = if (preferScreenshot) {
                    MirrorGeometry.CAPTURE_MAX_LONG_EDGE
                } else {
                    MirrorGeometry.VIRTUAL_MAX_LONG_EDGE
                }
                val size = MirrorGeometry.computeMirrorSize(info.width, info.height, maxEdge)
                activeSurfaceTexture?.setDefaultBufferSize(size.width, size.height)

                val started = client.startMirror(surface, size.width, size.height, info.dpi, preferScreenshot)
                activeBackend = started.getString("backend", "")
                canvasView?.inputEnabled = true

                if (activeBackend == BACKEND_VIRTUAL && !preferScreenshot && phoneState == Display.STATE_ON) {
                    delay(1_800L)
                    if (isActive && frameCount == 0L && phoneState == Display.STATE_ON) {
                        preferScreenshot = true
                        startMirrorSession()
                    }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                DiagnosticLog.report(applicationContext, "phonemirror", "overlay.start", error, "startMirrorSession")
                activeBackend = ""
                canvasView?.inputEnabled = false
                statusText?.apply {
                    text = getString(R.string.pm_overlay_unavailable)
                    visibility = View.VISIBLE
                }
            }
        }
    }

    private fun startPollingPhoneState() {
        pollJob?.cancel()
        pollJob = serviceScope.launch {
            while (isActive) {
                syncPhoneStateOnce()
                delay(500L)
            }
        }
    }

    private fun togglePhysicalScreenFromPip() {
        if (DexScreenOffService.isEnabled(this)) {
            Toast.makeText(this, getString(R.string.pm_dex_screen_off_locked_toast), Toast.LENGTH_SHORT).show()
            return
        }
        val nextOff = !physicalScreenOffActive
        keepScreenOff = nextOff
        _keepScreenOffFlow.value = nextOff
        getSharedPreferences("phonemirror_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("keep_screen_off", nextOff).apply()
        serviceScope.launch {
            runCatching {
                val res = client.setPhysicalScreenOff(nextOff)
                physicalScreenOffActive = res.getBoolean("active", false)
                updatePowerButtonTint()
            }
        }
    }

    private fun updatePowerButtonTint() {
        val color = if (physicalScreenOffActive) {
            Color.parseColor("#60A5FA")
        } else {
            Color.parseColor("#E6ECF8")
        }
        powerButton?.setColorFilter(color)
    }

    private fun expandToFullApp() {
        val displayId = targetDisplayId
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(PhoneMirrorPanel.OPEN_PAGE, true)
        }
        stopSelf()
        if (launchIntent != null) {
            val options = ActivityOptions.makeBasic().apply {
                if (displayId > Display.DEFAULT_DISPLAY) setLaunchDisplayId(displayId)
            }
            runCatching { startActivity(launchIntent, options.toBundle()) }
        }
    }

    private fun removeOverlayView() {
        val root = overlayRoot ?: return
        overlayRoot = null
        overlayParams = null
        viewportFrame = null
        canvasView = null
        statusText = null
        powerButton = null
        runCatching { windowManager?.removeViewImmediate(root) }
        windowManager = null
        windowContext = null
    }

    private fun headerIconButton(
        ctx: Context,
        iconRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(ctx).apply {
        setImageResource(iconRes)
        contentDescription = getString(descRes)
        setColorFilter(Color.parseColor("#CBD5E1"))
        background = null
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(ctx, 5)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 28), dp(ctx, 28))
        setOnClickListener { onClick() }
    }

    private fun navIconButton(
        ctx: Context,
        iconRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(ctx).apply {
        setImageResource(iconRes)
        contentDescription = getString(descRes)
        setColorFilter(Color.parseColor("#E6ECF8"))
        background = null
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(ctx, 6)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        setOnClickListener { onClick() }
    }

    private fun currentDisplayMetrics(ctx: Context): DisplayMetrics {
        val metrics = DisplayMetrics()
        val bounds = windowManager?.currentWindowMetrics?.bounds
            ?: ctx.getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            metrics.widthPixels = bounds.width()
            metrics.heightPixels = bounds.height()
        } else {
            metrics.widthPixels = resources.displayMetrics.widthPixels
            metrics.heightPixels = resources.displayMetrics.heightPixels
        }
        return metrics
    }

    private fun ensureForeground() {
        val strings = com.dexadvanced.notifications.AppLocales.localizedContext(this)
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    strings.getString(R.string.pm_pip_button),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val stopIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, PhoneMirrorOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(PhoneMirrorPanel.OPEN_PAGE, true)
        }?.let {
            PendingIntent.getActivity(
                this,
                102,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pm_pip)
            .setContentTitle(strings.getString(R.string.pm_pip_notif_title))
            .setContentText(strings.getString(R.string.pm_pip_notif_body))
            .setOngoing(true)
            .apply {
                if (openIntent != null) setContentIntent(openIntent)
                addAction(
                    Notification.Action.Builder(
                        null,
                        strings.getString(R.string.pm_pip_close),
                        stopIntent,
                    ).build(),
                )
            }
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    companion object {
        private const val CHANNEL_ID = "phonemirror_pip"
        private const val NOTIF_ID = 4102
        private const val ACTION_STOP = "com.dexadvanced.phonemirror.STOP_PIP"
        private const val EXTRA_DISPLAY_ID = "display_id"
        private const val EXTRA_PREFER_SCREENSHOT = "prefer_screenshot"
        private const val EXTRA_KEEP_SCREEN_OFF = "keep_screen_off"
        private const val BACKEND_VIRTUAL = "virtual"
        private const val BACKEND_CAPTURE = "screencap"

        private val _active = MutableStateFlow(false)
        val activeFlow: StateFlow<Boolean> = _active
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private val _keepScreenOffFlow = MutableStateFlow(false)
        val keepScreenOffFlow: StateFlow<Boolean> = _keepScreenOffFlow

        @Volatile
        private var activeService: PhoneMirrorOverlayService? = null

        private fun finishOverlay(app: Context, client: PhoneMirrorClient, tasks: List<Job>) {
            // Keep the ownership visible until the previous Binder work and teardown have finished.
            cleanup.launch {
                try {
                    tasks.joinAll()
                    client.stopMirror()
                } catch (error: RuntimeException) {
                    DiagnosticLog.report(app, "phonemirror", "overlay.stop", error, "finishOverlay")
                } finally {
                    com.dexadvanced.sdk.CoreServices.resources().releaseSpecific(
                        "phonemirror", setOf(com.dexadvanced.sdk.ResourceCatalog.OVERLAY_WINDOW),
                    )
                    client.releaseRef()
                    _active.value = false
                }
            }
        }

        fun updateKeepScreenOff(off: Boolean) {
            _keepScreenOffFlow.value = off
            activeService?.let { service ->
                service.keepScreenOff = off
                service.physicalScreenOffActive = off
                service.updatePowerButtonTint()
            }
        }

        fun start(
            context: Context,
            displayId: Int,
            preferScreenshot: Boolean,
            keepScreenOff: Boolean,
        ) {
            val intent = Intent(context, PhoneMirrorOverlayService::class.java)
                .putExtra(EXTRA_DISPLAY_ID, displayId)
                .putExtra(EXTRA_PREFER_SCREENSHOT, preferScreenshot)
                .putExtra(EXTRA_KEEP_SCREEN_OFF, keepScreenOff)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PhoneMirrorOverlayService::class.java))
        }
    }
}
