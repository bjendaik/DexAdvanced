package com.dexadvanced.phonemirror

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import com.dexadvanced.lab.R as AppR
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.notifications.HoverTooltips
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
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Interactive Picture-in-Picture overlay pinned to the DeX display.
 * - Click-to-show toolbars (hovering when hidden does not reveal chrome; first click reveals chrome only).
 * - Auto-hides 2 seconds after pointer leaves with smooth 200 ms Fade In / 250 ms Fade Out.
 * - 8-way desktop-style edge and corner resize preserving phone aspect ratio with system resize cursors.
 * - Native Display 0 portrait/landscape screen rotation via Shizuku WindowManager IPC.
 * - Close (X) stops the mirroring session completely; Expand returns to the main UI to resume.
 */
class PhoneMirrorOverlayService : Service(), DisplayManager.DisplayListener {
    private data class PipPalette(
        val dark: Boolean,
        val surface: Int,
        val primary: Int,
        val onSurface: Int,
        val onSurfaceVariant: Int,
        val border: Int,
        val tooltipBg: Int,
        val tooltipFg: Int,
        val screenBackdrop: Int,
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: PhoneMirrorClient
    private lateinit var displayManager: DisplayManager
    private lateinit var rotationController: PhoneRotationController
    private var appearancePrefs: SharedPreferences? = null
    private val appearanceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "theme" || key == HoverTooltips.KEY_ENABLED) {
            if (key == HoverTooltips.KEY_ENABLED && !HoverTooltips.isEnabled(this)) {
                tooltipManager?.dismiss()
            }
            applyThemePalette()
        }
    }

    private var windowManager: WindowManager? = null
    private var windowContext: Context? = null
    private var overlayRoot: PipOverlayRootView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var outerBorderDrawable: GradientDrawable? = null
    private var viewportBorderDrawable: GradientDrawable? = null
    private var headerBar: LinearLayout? = null
    private var topDivider: View? = null
    private var viewportFrame: FrameLayout? = null
    private var bottomDivider: View? = null
    private var navBar: LinearLayout? = null
    private var canvasView: PhoneMirrorCanvasView? = null
    private var statusText: TextView? = null
    private var dragIcon: ImageView? = null
    private var dragHandleView: View? = null
    private var rotateButton: ImageButton? = null
    private var expandButton: ImageButton? = null
    private var closeButton: ImageButton? = null
    private var backButton: ImageButton? = null
    private var homeButton: ImageButton? = null
    private var recentsButton: ImageButton? = null
    private var powerButton: ImageButton? = null
    private var tooltipManager: PipTooltipManager? = null
    private var activeSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null

    private var palette: PipPalette? = null
    private var targetDisplayId = Display.INVALID_DISPLAY
    private var preferScreenshot = false
    private var keepScreenOff = false
    private var desiredLongEdgePx = 0
    private var viewportWidthPx = 0
    private var viewportHeightPx = 0
    private var frameRightOffsetPx = 0
    private var frameBottomOffsetPx = 0
    private var frameAnchorInitialized = false

    private var borderPx = 1
    private var cornerRadiusPx = 12f
    private var innerCornerRadiusPx = 11f
    private var topBarHeightPx = 32
    private var bottomBarHeightPx = 34
    private val topChromePx: Int get() = topBarHeightPx + borderPx
    private val bottomChromePx: Int get() = borderPx + bottomBarHeightPx

    private var chromeVisible = true
    private var chromeProgress = 1f
    private var isFadingOut = false
    private var chromeAnimator: ValueAnimator? = null
    private var pointerInsideOverlay = false
    private var isDraggingWindow = false
    private var isResizingWindow = false
    private var activeResizeEdge = MirrorGeometry.RESIZE_EDGE_NONE
    private var resizeStartRawX = 0f
    private var resizeStartRawY = 0f
    private var resizeStartViewportW = 0
    private var resizeStartViewportH = 0
    private var resizeStartFrameRight = 0
    private var resizeStartFrameBottom = 0
    private var isChromeButtonPressed = false
    private var isKeyHeld = false
    private var consumingRevealGesture = false
    private var stoppingForExpand = false

    private val hideChromeRunnable = Runnable {
        if (canAutoHideChrome()) {
            hideChromeAnimated()
        }
    }

    private var phoneWidth = 1080
    private var phoneHeight = 2340
    private var phoneDpi = 420
    private var phoneRotation = Surface.ROTATION_0
    private var phoneState = Display.STATE_ON
    private var physicalScreenOffActive = false
    private var activeBackend = ""
    private var lastMirrorBufferW = 0
    private var lastMirrorBufferH = 0
    private var lastMirrorBufferDpi = 0
    private var frameCount = 0L
    private var mirrorJob: Job? = null
    private var pollJob: Job? = null
    private var rotateJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        client = PhoneMirrorClient.shared(this).apply { acquire() }
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(this, null)
        rotationController = PhoneRotationController.shared(this)
        appearancePrefs = applicationContext.getSharedPreferences(HoverTooltips.PREFS_NAME, Context.MODE_PRIVATE).also {
            it.registerOnSharedPreferenceChangeListener(appearanceListener)
        }
        ensureForeground()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyThemePalette()
        refreshLocalizedLabels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || com.dexadvanced.sdk.CoreServices.packageChange().isPreparingFor("phonemirror") ||
            (_active.value && activeService !== this)
        ) {
            if (intent?.action == ACTION_STOP) {
                notifyCloseStop()
            }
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
            Toast.makeText(this, localizedString(R.string.pm_overlay_unavailable), Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        activeService = this
        stoppingForExpand = false
        _active.value = true
        if (overlayRoot == null || targetDisplayId != resolvedDisplay.displayId) {
            targetDisplayId = resolvedDisplay.displayId
            try {
                attachOverlay(resolvedDisplay)
            } catch (error: RuntimeException) {
                DiagnosticLog.report(this, "phonemirror", "overlay.attach", error)
                Toast.makeText(this, localizedString(R.string.pm_overlay_unavailable), Toast.LENGTH_SHORT).show()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val tasks = serviceScope.coroutineContext[Job]?.children?.toList().orEmpty()
        serviceScope.cancel()
        runCatching { appearancePrefs?.unregisterOnSharedPreferenceChangeListener(appearanceListener) }
        appearancePrefs = null
        runCatching { displayManager.unregisterDisplayListener(this) }
        removeOverlayView()
        activeSurface = null
        activeSurfaceTexture = null
        if (activeService === this) {
            activeService = null
            if (!stoppingForExpand) {
                notifyCloseStop()
            }
            finishOverlay(
                app = applicationContext,
                client = client,
                rotationController = rotationController,
                restoreAutoRotate = !stoppingForExpand,
                tasks = tasks,
            )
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

        borderPx = dp(winCtx, 1)
        cornerRadiusPx = dp(winCtx, 12).toFloat()
        innerCornerRadiusPx = (cornerRadiusPx - borderPx).coerceAtLeast(0f)
        topBarHeightPx = dp(winCtx, 32)
        bottomBarHeightPx = dp(winCtx, 34)
        chromeVisible = true
        chromeProgress = 1f
        isFadingOut = false
        pointerInsideOverlay = false
        isDraggingWindow = false
        isResizingWindow = false
        activeResizeEdge = MirrorGeometry.RESIZE_EDGE_NONE
        isChromeButtonPressed = false
        isKeyHeld = false
        consumingRevealGesture = false
        frameAnchorInitialized = false

        val initialPalette = resolvePalette(winCtx)
        palette = initialPalette
        val tips = PipTooltipManager(
            contextProvider = { windowContext ?: this },
            paletteProvider = { palette ?: resolvePalette(winCtx) },
            metricsProvider = { currentDisplayMetrics(windowContext ?: winCtx) },
        )
        tooltipManager = tips

        val container = PipOverlayRootView(winCtx).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(winCtx, 10).toFloat()
            setPadding(borderPx, borderPx, borderPx, borderPx)
            background = ColorDrawable(Color.TRANSPARENT)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }

        val prefs = getSharedPreferences("phonemirror_prefs", Context.MODE_PRIVATE)
        val savedDp = prefs.getInt("pip_long_edge_dp", 0)
        if (savedDp > 0 && desiredLongEdgePx == 0) {
            desiredLongEdgePx = dp(winCtx, savedDp)
        }

        // Top toolbar: [Drag Move ≡ (flexible area)] [Rotate Screen ⟳] [Expand ↗] [Close ×]
        val header = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                topBarHeightPx,
            )
            setPadding(dp(winCtx, 4), 0, dp(winCtx, 4), 0)
        }
        headerBar = header

        val dragIconView = ImageView(winCtx).apply {
            setImageResource(R.drawable.z_ic_pm_drag)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = FrameLayout.LayoutParams(dp(winCtx, 16), dp(winCtx, 16)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = dp(winCtx, 6)
            }
        }
        dragIcon = dragIconView

        val dragHandle = FrameLayout(winCtx).apply {
            isClickable = true
            isFocusable = false
            minimumWidth = dp(winCtx, 28)
            contentDescription = localizedString(R.string.z_pm_pip_drag_move)
            tooltipText = null
            layoutParams = LinearLayout.LayoutParams(0, dp(winCtx, 28), 1f)
            addView(dragIconView)
        }
        dragHandleView = dragHandle
        tips.bindHover(dragHandle) { localizedString(R.string.z_pm_pip_drag_move) }

        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var dragStartFrameRight = 0
        var dragStartFrameBottom = 0
        dragHandle.setOnTouchListener { v, event ->
            val root = overlayRoot ?: return@setOnTouchListener false
            val lp = overlayParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tooltipManager?.dismiss()
                    isDraggingWindow = true
                    v.isPressed = true
                    cancelHideChrome()
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragStartFrameRight = frameRightOffsetPx
                    dragStartFrameBottom = frameBottomOffsetPx
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - dragStartRawX).roundToInt()
                    val dy = (event.rawY - dragStartRawY).roundToInt()
                    val metrics = currentDisplayMetrics(winCtx)
                    // Gravity.BOTTOM | Gravity.END: right-offset increases leftwards, bottom-offset increases upwards.
                    val frame = MirrorGeometry.computePipWindowFrame(
                        viewportWidth = viewportWidthPx,
                        viewportHeight = viewportHeightPx,
                        borderPx = borderPx,
                        topChromePx = topChromePx,
                        bottomChromePx = bottomChromePx,
                        desiredFrameRightOffset = dragStartFrameRight - dx,
                        desiredFrameBottomOffset = dragStartFrameBottom - dy,
                        displayWidth = metrics.widthPixels,
                        displayHeight = metrics.heightPixels,
                        chromeVisible = chromeVisible,
                    )
                    frameRightOffsetPx = frame.frameRightOffset
                    frameBottomOffsetPx = frame.frameBottomOffset
                    lp.width = frame.windowWidth
                    lp.height = frame.windowHeight
                    lp.x = frame.x
                    lp.y = frame.y
                    runCatching { wm.updateViewLayout(root, lp) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    isDraggingWindow = false
                    if (!pointerInsideOverlay) {
                        scheduleHideChrome(hideDelayForEvent(event))
                    }
                    true
                }
                else -> false
            }
        }
        header.addView(dragHandle)

        val rotateBtn = headerIconButton(winCtx, R.drawable.z_ic_pm_rotate, R.string.z_pm_pip_rotate) {
            requestPhoneRotation()
        }
        rotateButton = rotateBtn
        tips.bindHover(rotateBtn) { localizedString(R.string.z_pm_pip_rotate) }
        header.addView(rotateBtn)

        val expandBtn = headerIconButton(winCtx, R.drawable.ic_pm_expand, R.string.pm_pip_expand) {
            expandToFullApp()
        }
        expandButton = expandBtn
        tips.bindHover(expandBtn) { localizedString(R.string.pm_pip_expand) }
        header.addView(expandBtn)

        val closeBtn = headerIconButton(winCtx, R.drawable.ic_pm_close, R.string.pm_pip_close) {
            closeAndStopSession()
        }
        closeButton = closeBtn
        tips.bindHover(closeBtn) { localizedString(R.string.pm_pip_close) }
        header.addView(closeBtn)

        container.addView(header)

        val topDiv = View(winCtx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, borderPx)
        }
        topDivider = topDiv
        container.addView(topDiv)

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
                // Avoid redundant capture/encoder resizes while dragging PiP window edges; only resize when mirror buffer changes.
                if (size.width != lastMirrorBufferW || size.height != lastMirrorBufferH || phoneDpi != lastMirrorBufferDpi) {
                    lastMirrorBufferW = size.width
                    lastMirrorBufferH = size.height
                    lastMirrorBufferDpi = phoneDpi
                    serviceScope.launch {
                        runCatching { client.resizeMirror(size.width, size.height, phoneDpi) }
                    }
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
        canvas.setBackgroundColor(initialPalette.screenBackdrop)
        canvas.setCornerRadius(0f)
        frame.addView(
            canvas,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        val overlayStatus = TextView(winCtx).apply {
            text = localizedString(R.string.pm_status_starting)
            textSize = 11f
            setTextColor(Color.parseColor("#E2E8F4"))
            gravity = Gravity.CENTER
            setPadding(dp(winCtx, 8), dp(winCtx, 8), dp(winCtx, 8), dp(winCtx, 8))
        }
        statusText = overlayStatus
        frame.addView(
            overlayStatus,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        viewportFrame = frame
        viewportWidthPx = dp(winCtx, 220)
        viewportHeightPx = dp(winCtx, 420)
        container.addView(frame, LinearLayout.LayoutParams(viewportWidthPx, viewportHeightPx))

        val bottomDiv = View(winCtx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, borderPx)
        }
        bottomDivider = bottomDiv
        container.addView(bottomDiv)

        // Compact bottom navigation bar: 4 icons only (Back, Home, Recents, Power/Screen-off)
        val bottomNav = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                bottomBarHeightPx,
            )
            setPadding(dp(winCtx, 4), 0, dp(winCtx, 4), 0)
        }
        navBar = bottomNav

        val backBtn = navIconButton(winCtx, R.drawable.ic_pm_back, R.string.pm_nav_back) {
            client.sendNavAction(PhoneNavAction.BACK)
        }
        backButton = backBtn
        tips.bindHover(backBtn) { localizedString(R.string.pm_nav_back) }
        bottomNav.addView(backBtn)

        val homeBtn = navIconButton(winCtx, R.drawable.ic_pm_home, R.string.pm_nav_home) {
            client.sendNavAction(PhoneNavAction.HOME)
        }
        homeButton = homeBtn
        tips.bindHover(homeBtn) { localizedString(R.string.pm_nav_home) }
        bottomNav.addView(homeBtn)

        val recentsBtn = navIconButton(winCtx, R.drawable.ic_pm_recents, R.string.pm_nav_recents) {
            client.sendNavAction(PhoneNavAction.RECENTS)
        }
        recentsButton = recentsBtn
        tips.bindHover(recentsBtn) { localizedString(R.string.pm_nav_recents) }
        bottomNav.addView(recentsBtn)

        val powerBtn = navIconButton(winCtx, R.drawable.ic_pm_power, R.string.z_pm_pip_power_tip) {
            togglePhysicalScreenFromPip()
        }.apply {
            setOnLongClickListener {
                val action = if (phoneState != Display.STATE_ON) PhoneNavAction.WAKE else PhoneNavAction.POWER
                client.sendNavAction(action)
                true
            }
        }
        powerButton = powerBtn
        tips.bindHover(powerBtn) { localizedString(R.string.z_pm_pip_power_tip) }
        bottomNav.addView(powerBtn)

        container.addView(bottomNav)

        val margin = dp(winCtx, 16)
        frameRightOffsetPx = margin + borderPx
        frameBottomOffsetPx = margin + borderPx + bottomChromePx
        frameAnchorInitialized = true

        val metrics = currentDisplayMetrics(winCtx)
        val initialWindow = MirrorGeometry.computePipWindowFrame(
            viewportWidth = viewportWidthPx,
            viewportHeight = viewportHeightPx,
            borderPx = borderPx,
            topChromePx = topChromePx,
            bottomChromePx = bottomChromePx,
            desiredFrameRightOffset = frameRightOffsetPx,
            desiredFrameBottomOffset = frameBottomOffsetPx,
            displayWidth = metrics.widthPixels,
            displayHeight = metrics.heightPixels,
            chromeVisible = chromeVisible,
        )
        frameRightOffsetPx = initialWindow.frameRightOffset
        frameBottomOffsetPx = initialWindow.frameBottomOffset

        val params = WindowManager.LayoutParams(
            initialWindow.windowWidth,
            initialWindow.windowHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = initialWindow.x
            y = initialWindow.y
        }

        overlayRoot = container
        overlayParams = params
        applyThemePalette()
        applyChromeVisualProgress(1f, barsExpanded = true)
        wm.addView(container, params)
        updateViewportLayout()
        startPollingPhoneState()
        // Initial reveal settles into clean frameless PiP after 2 seconds if pointer is outside.
        scheduleHideChrome(HIDE_CHROME_INITIAL_DELAY_MS)
    }

    private fun canAutoHideChrome(): Boolean =
        !pointerInsideOverlay && !isDraggingWindow && !isResizingWindow && !isChromeButtonPressed && !isKeyHeld

    private fun cancelHideChrome() {
        overlayRoot?.removeCallbacks(hideChromeRunnable)
    }

    private fun scheduleHideChrome(delayMs: Long) {
        val root = overlayRoot ?: return
        root.removeCallbacks(hideChromeRunnable)
        if (chromeVisible && !isFadingOut && canAutoHideChrome()) {
            root.postDelayed(hideChromeRunnable, delayMs)
        }
    }

    private fun hideDelayForEvent(event: MotionEvent): Long =
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) HIDE_CHROME_MOUSE_DELAY_MS else HIDE_CHROME_TOUCH_DELAY_MS

    private fun areAnimationsEnabled(ctx: Context): Boolean = runCatching {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)

    private fun applyChromeVisualProgress(progress: Float, barsExpanded: Boolean) {
        val clamped = progress.coerceIn(0f, 1f)
        chromeProgress = clamped
        headerBar?.alpha = clamped
        topDivider?.alpha = clamped
        bottomDivider?.alpha = clamped
        navBar?.alpha = clamped
        // Smooth corner transition directly on the mirrored frame: 11 dp when hidden, 0 dp when unified block shows.
        canvasView?.setCornerRadius(innerCornerRadiusPx * (1f - clamped))
        if (barsExpanded) {
            outerBorderDrawable?.alpha = (clamped * 255f).roundToInt()
            viewportBorderDrawable?.alpha = ((1f - clamped) * 255f).roundToInt()
        } else {
            outerBorderDrawable?.alpha = 255
            viewportBorderDrawable?.alpha = 0
        }
    }

    /**
     * Reveals top and bottom toolbars smoothly (200 ms Fade In) outside the mirrored viewport
     * without shifting, scaling, or recreating the mirror Surface.
     */
    private fun showChromeAnimated() {
        val ctx = windowContext ?: return
        cancelHideChrome()
        chromeAnimator?.cancel()
        chromeAnimator = null
        isFadingOut = false

        val wasHidden = !chromeVisible
        if (wasHidden) {
            chromeVisible = true
            headerBar?.visibility = View.VISIBLE
            topDivider?.visibility = View.VISIBLE
            bottomDivider?.visibility = View.VISIBLE
            navBar?.visibility = View.VISIBLE
            applyChromeVisualProgress(0f, barsExpanded = true)
            applyWindowFrame()
        }

        if (!areAnimationsEnabled(ctx)) {
            applyChromeVisualProgress(1f, barsExpanded = true)
            overlayRoot?.invalidateOutline()
            return
        }

        val startProgress = chromeProgress
        if (startProgress >= 0.999f) {
            applyChromeVisualProgress(1f, barsExpanded = true)
            overlayRoot?.invalidateOutline()
            return
        }
        val duration = ((1f - startProgress) * FADE_IN_DURATION_MS).roundToLong().coerceAtLeast(1L)
        var canceled = false
        chromeAnimator = ValueAnimator.ofFloat(startProgress, 1f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                applyChromeVisualProgress(anim.animatedValue as Float, barsExpanded = true)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (chromeAnimator === animation) chromeAnimator = null
                    if (!canceled) {
                        applyChromeVisualProgress(1f, barsExpanded = true)
                        overlayRoot?.invalidateOutline()
                    }
                }
            })
            start()
        }
    }

    /**
     * Fades toolbars out smoothly (250 ms Fade Out), then shrinks the WindowManager window
     * to match the rounded phone viewport so no invisible click-blocking region remains.
     */
    private fun hideChromeAnimated() {
        val ctx = windowContext ?: return
        if (!chromeVisible || isFadingOut || !canAutoHideChrome()) return
        tooltipManager?.dismiss()
        chromeAnimator?.cancel()
        chromeAnimator = null
        isFadingOut = true

        if (!areAnimationsEnabled(ctx)) {
            finalizeChromeHidden()
            return
        }

        val startProgress = chromeProgress
        if (startProgress <= 0.001f) {
            finalizeChromeHidden()
            return
        }
        val duration = (startProgress * FADE_OUT_DURATION_MS).roundToLong().coerceAtLeast(1L)
        var canceled = false
        chromeAnimator = ValueAnimator.ofFloat(startProgress, 0f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                applyChromeVisualProgress(anim.animatedValue as Float, barsExpanded = true)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (chromeAnimator === animation) chromeAnimator = null
                    if (!canceled && canAutoHideChrome()) {
                        finalizeChromeHidden()
                    } else if (!canceled) {
                        isFadingOut = false
                        showChromeAnimated()
                    }
                }
            })
            start()
        }
    }

    private fun finalizeChromeHidden() {
        isFadingOut = false
        chromeVisible = false
        headerBar?.visibility = View.GONE
        topDivider?.visibility = View.GONE
        bottomDivider?.visibility = View.GONE
        navBar?.visibility = View.GONE
        applyChromeVisualProgress(0f, barsExpanded = false)
        applyWindowFrame()
        overlayRoot?.invalidateOutline()
    }

    private fun applyWindowFrame() {
        val ctx = windowContext ?: return
        val root = overlayRoot ?: return
        val params = overlayParams ?: return
        val metrics = currentDisplayMetrics(ctx)
        val windowFrame = MirrorGeometry.computePipWindowFrame(
            viewportWidth = viewportWidthPx,
            viewportHeight = viewportHeightPx,
            borderPx = borderPx,
            topChromePx = topChromePx,
            bottomChromePx = bottomChromePx,
            desiredFrameRightOffset = frameRightOffsetPx,
            desiredFrameBottomOffset = frameBottomOffsetPx,
            displayWidth = metrics.widthPixels,
            displayHeight = metrics.heightPixels,
            chromeVisible = chromeVisible,
        )
        frameRightOffsetPx = windowFrame.frameRightOffset
        frameBottomOffsetPx = windowFrame.frameBottomOffset
        if (params.width != windowFrame.windowWidth ||
            params.height != windowFrame.windowHeight ||
            params.x != windowFrame.x ||
            params.y != windowFrame.y
        ) {
            params.width = windowFrame.windowWidth
            params.height = windowFrame.windowHeight
            params.x = windowFrame.x
            params.y = windowFrame.y
            runCatching { windowManager?.updateViewLayout(root, params) }
        }
    }

    private fun beginEdgeResizeDrag(edgeMask: Int, rawX: Float, rawY: Float) {
        tooltipManager?.dismiss()
        cancelHideChrome()
        isResizingWindow = true
        activeResizeEdge = edgeMask
        resizeStartRawX = rawX
        resizeStartRawY = rawY
        resizeStartViewportW = viewportWidthPx
        resizeStartViewportH = viewportHeightPx
        resizeStartFrameRight = frameRightOffsetPx
        resizeStartFrameBottom = frameBottomOffsetPx
    }

    private fun applyEdgeResizeDrag(rawX: Float, rawY: Float) {
        val ctx = windowContext ?: return
        val frame = viewportFrame ?: return
        val root = overlayRoot ?: return
        val params = overlayParams ?: return
        val metrics = currentDisplayMetrics(ctx)
        val maxAvailW = (metrics.widthPixels * 0.85f).roundToInt() - borderPx * 2
        val maxAvailH = (metrics.heightPixels * 0.85f).roundToInt() - (borderPx * 2 + topChromePx + bottomChromePx)
        val minShort = dp(ctx, 152)

        val result = MirrorGeometry.computePipResizeResult(
            edgeMask = activeResizeEdge,
            phoneWidth = phoneWidth,
            phoneHeight = phoneHeight,
            startViewportWidth = resizeStartViewportW,
            startViewportHeight = resizeStartViewportH,
            startFrameRightOffset = resizeStartFrameRight,
            startFrameBottomOffset = resizeStartFrameBottom,
            dragDeltaX = (rawX - resizeStartRawX).roundToInt(),
            dragDeltaY = (rawY - resizeStartRawY).roundToInt(),
            borderPx = borderPx,
            topChromePx = topChromePx,
            bottomChromePx = bottomChromePx,
            minShortEdgePx = minShort,
            maxViewportWidthPx = maxAvailW.coerceAtLeast(minShort),
            maxViewportHeightPx = maxAvailH.coerceAtLeast(minShort),
            displayWidth = metrics.widthPixels,
            displayHeight = metrics.heightPixels,
            chromeVisible = chromeVisible,
        )

        desiredLongEdgePx = result.desiredLongEdgePx
        viewportWidthPx = result.viewportWidth
        viewportHeightPx = result.viewportHeight
        frameRightOffsetPx = result.frame.frameRightOffset
        frameBottomOffsetPx = result.frame.frameBottomOffset

        val lp = frame.layoutParams as? LinearLayout.LayoutParams
        if (lp != null && (lp.width != result.viewportWidth || lp.height != result.viewportHeight)) {
            lp.width = result.viewportWidth
            lp.height = result.viewportHeight
            frame.layoutParams = lp
        }
        if (params.width != result.frame.windowWidth ||
            params.height != result.frame.windowHeight ||
            params.x != result.frame.x ||
            params.y != result.frame.y
        ) {
            params.width = result.frame.windowWidth
            params.height = result.frame.windowHeight
            params.x = result.frame.x
            params.y = result.frame.y
            runCatching { windowManager?.updateViewLayout(root, params) }
        }
    }

    private fun finishEdgeResizeDrag(event: MotionEvent) {
        val ctx = windowContext
        isResizingWindow = false
        activeResizeEdge = MirrorGeometry.RESIZE_EDGE_NONE
        val longPx = max(viewportWidthPx, viewportHeightPx)
        if (ctx != null && longPx > 0) {
            desiredLongEdgePx = longPx
            val density = ctx.resources.displayMetrics.density.coerceAtLeast(1f)
            getSharedPreferences("phonemirror_prefs", Context.MODE_PRIVATE)
                .edit()
                .putInt("pip_long_edge_dp", (longPx / density).roundToInt())
                .apply()
        }
        if (!pointerInsideOverlay && chromeVisible) {
            scheduleHideChrome(hideDelayForEvent(event))
        }
    }

    private fun detectEdgeForPointer(x: Float, y: Float): Int {
        val ctx = windowContext ?: return MirrorGeometry.RESIZE_EDGE_NONE
        val root = overlayRoot ?: return MirrorGeometry.RESIZE_EDGE_NONE
        val hSlop = dp(ctx, if (chromeVisible) 7 else 8)
        val vSlop = dp(ctx, if (chromeVisible) 5 else 8)
        val cSlop = dp(ctx, if (chromeVisible) 9 else 14)
        return MirrorGeometry.detectPipResizeEdge(
            x = x,
            y = y,
            windowWidth = root.width,
            windowHeight = root.height,
            horizontalEdgePx = hSlop,
            verticalEdgePx = vSlop,
            cornerEdgePx = cSlop,
        )
    }

    private fun pointerIconForEdge(ctx: Context, edgeMask: Int): PointerIcon? {
        val hasLeft = (edgeMask and MirrorGeometry.RESIZE_EDGE_LEFT) != 0
        val hasRight = (edgeMask and MirrorGeometry.RESIZE_EDGE_RIGHT) != 0
        val hasTop = (edgeMask and MirrorGeometry.RESIZE_EDGE_TOP) != 0
        val hasBottom = (edgeMask and MirrorGeometry.RESIZE_EDGE_BOTTOM) != 0
        val iconType = when {
            (hasLeft && hasTop) || (hasRight && hasBottom) -> PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW
            (hasRight && hasTop) || (hasLeft && hasBottom) -> PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW
            hasLeft || hasRight -> PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW
            hasTop || hasBottom -> PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW
            else -> return null
        }
        return PointerIcon.getSystemIcon(ctx, iconType)
    }

    private fun updateViewportLayout() {
        val ctx = windowContext ?: return
        val frame = viewportFrame ?: return
        val metrics = currentDisplayMetrics(ctx)
        val maxAvailW = (metrics.widthPixels * 0.85f).roundToInt() - borderPx * 2
        val maxAvailH = (metrics.heightPixels * 0.85f).roundToInt() - (borderPx * 2 + topChromePx + bottomChromePx)
        val targetLong = if (desiredLongEdgePx > 0) {
            desiredLongEdgePx
        } else {
            dp(ctx, 460)
        }
        val minShort = dp(ctx, 152)
        val viewport = MirrorGeometry.computePipViewportByLongEdge(
            phoneWidth = phoneWidth,
            phoneHeight = phoneHeight,
            desiredLongEdgePx = targetLong,
            minShortEdgePx = minShort,
            maxWidthPx = maxAvailW.coerceAtLeast(minShort),
            maxHeightPx = maxAvailH.coerceAtLeast(minShort),
        )
        val lp = frame.layoutParams as? LinearLayout.LayoutParams ?: return
        val sizeChanged = lp.width != viewport.width || lp.height != viewport.height
        viewportWidthPx = viewport.width
        viewportHeightPx = viewport.height
        if (sizeChanged) {
            lp.width = viewport.width
            lp.height = viewport.height
            frame.layoutParams = lp
        }
        if (frameAnchorInitialized) {
            applyWindowFrame()
        }
    }

    private fun applyThemePalette() {
        val ctx = windowContext ?: return
        val p = resolvePalette(ctx)
        palette = p
        val root = overlayRoot ?: return

        val outerBorder = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.TRANSPARENT)
            setStroke(borderPx, p.border)
        }
        outerBorderDrawable = outerBorder
        root.foreground = outerBorder

        val vpBorder = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = innerCornerRadiusPx
            setColor(Color.TRANSPARENT)
            setStroke(borderPx, p.border)
        }
        viewportBorderDrawable = vpBorder
        viewportFrame?.foreground = vpBorder

        headerBar?.setBackgroundColor(p.surface)
        navBar?.setBackgroundColor(p.surface)
        topDivider?.setBackgroundColor(p.border)
        bottomDivider?.setBackgroundColor(p.border)
        canvasView?.setBackgroundColor(p.screenBackdrop)

        val headerIconTint = iconTintStateList(p.onSurfaceVariant, p.onSurface)
        val navIconTint = iconTintStateList(p.onSurface, p.primary)

        dragIcon?.imageTintList = headerIconTint
        dragHandleView?.background = interactiveIconBackground(ctx, p)
        listOfNotNull(rotateButton, expandButton, closeButton).forEach { btn ->
            btn.imageTintList = headerIconTint
            btn.background = interactiveIconBackground(ctx, p)
        }
        listOfNotNull(backButton, homeButton, recentsButton).forEach { btn ->
            btn.imageTintList = navIconTint
            btn.background = interactiveIconBackground(ctx, p)
        }
        powerButton?.background = interactiveIconBackground(ctx, p)
        updatePowerButtonTint()
        applyChromeVisualProgress(chromeProgress, barsExpanded = chromeVisible)
    }

    private fun refreshLocalizedLabels() {
        dragHandleView?.contentDescription = localizedString(R.string.z_pm_pip_drag_move)
        rotateButton?.contentDescription = localizedString(R.string.z_pm_pip_rotate)
        expandButton?.contentDescription = localizedString(R.string.pm_pip_expand)
        closeButton?.contentDescription = localizedString(R.string.pm_pip_close)
        backButton?.contentDescription = localizedString(R.string.pm_nav_back)
        homeButton?.contentDescription = localizedString(R.string.pm_nav_home)
        recentsButton?.contentDescription = localizedString(R.string.pm_nav_recents)
        powerButton?.contentDescription = localizedString(R.string.z_pm_pip_power_tip)
    }

    private fun resolvePalette(context: Context): PipPalette {
        val prefs = context.applicationContext.getSharedPreferences(HoverTooltips.PREFS_NAME, Context.MODE_PRIVATE)
        val themePref = prefs.getString("theme", null)
        val dark = when (themePref) {
            "DARK", "AMOLED" -> true
            "LIGHT" -> false
            else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
        val config = Configuration(context.resources.configuration).apply {
            val nightMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
        }
        val themed = context.createConfigurationContext(config)
        return PipPalette(
            dark = dark,
            surface = themed.getColor(AppR.color.dex_surface),
            primary = themed.getColor(AppR.color.dex_primary),
            onSurface = themed.getColor(AppR.color.dex_on_surface),
            onSurfaceVariant = themed.getColor(AppR.color.dex_on_surface_variant),
            border = if (dark) Color.parseColor("#3B4454") else Color.parseColor("#CBD5E1"),
            tooltipBg = if (dark) Color.parseColor("#E6E1E5") else Color.parseColor("#313033"),
            tooltipFg = if (dark) Color.parseColor("#1C1B1F") else Color.parseColor("#F4EFF4"),
            screenBackdrop = Color.parseColor("#0A0E17"),
        )
    }

    private fun interactiveIconBackground(ctx: Context, p: PipPalette): StateListDrawable {
        val radius = dp(ctx, 6).toFloat()
        fun pill(alpha: Int, baseColor: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(withAlpha(baseColor, alpha))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill(42, p.onSurface))
            addState(intArrayOf(android.R.attr.state_hovered), pill(24, p.onSurface))
            addState(intArrayOf(android.R.attr.state_focused), pill(32, p.primary))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
    }

    private fun iconTintStateList(normalColor: Int, activeColor: Int): ColorStateList {
        val disabledColor = withAlpha(normalColor, 97)
        return ColorStateList(
            arrayOf(
                intArrayOf(-android.R.attr.state_enabled),
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(android.R.attr.state_hovered),
                intArrayOf(),
            ),
            intArrayOf(disabledColor, activeColor, activeColor, normalColor),
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun requestPhoneRotation() {
        if (rotateJob?.isActive == true) return
        rotateButton?.isEnabled = false
        rotateJob = serviceScope.launch {
            try {
                val ok = rotationController.togglePhoneOrientation(
                    currentRotation = phoneRotation,
                    phoneWidth = phoneWidth,
                    phoneHeight = phoneHeight,
                )
                if (!ok) {
                    Toast.makeText(
                        this@PhoneMirrorOverlayService,
                        localizedString(R.string.z_pm_pip_rotate_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    // Refresh display metrics promptly so PiP aspect ratio and capture buffer track the new orientation.
                    for (waitMs in longArrayOf(150L, 250L, 400L)) {
                        delay(waitMs)
                        syncPhoneStateOnce()
                    }
                }
            } finally {
                rotateButton?.isEnabled = true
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
        lastMirrorBufferW = size.width
        lastMirrorBufferH = size.height
        lastMirrorBufferDpi = dpi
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
            phoneRotation = info.rotation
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
                text = localizedString(R.string.pm_status_starting)
                visibility = View.VISIBLE
            }
            runCatching {
                val info = client.getPhoneDisplayInfo()
                phoneWidth = info.width
                phoneHeight = info.height
                phoneDpi = info.dpi
                phoneRotation = info.rotation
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
                lastMirrorBufferW = size.width
                lastMirrorBufferH = size.height
                lastMirrorBufferDpi = info.dpi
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
                    text = localizedString(R.string.pm_overlay_unavailable)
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
            Toast.makeText(this, localizedString(R.string.pm_dex_screen_off_locked_toast), Toast.LENGTH_SHORT).show()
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
        val btn = powerButton ?: return
        val p = palette ?: return
        val lockedByDex = DexScreenOffService.isEnabled(this)
        val tintColor = when {
            lockedByDex -> withAlpha(p.onSurfaceVariant, 128)
            physicalScreenOffActive -> p.primary
            else -> p.onSurface
        }
        btn.imageTintList = ColorStateList.valueOf(tintColor)
    }

    private fun closeAndStopSession() {
        stoppingForExpand = false
        notifyCloseStop()
        stopSelf()
    }

    private fun expandToFullApp() {
        stoppingForExpand = true
        notifyExpandResume()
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
        chromeAnimator?.cancel()
        chromeAnimator = null
        val root = overlayRoot ?: return
        root.removeCallbacks(hideChromeRunnable)
        tooltipManager?.dismiss()
        tooltipManager = null
        overlayRoot = null
        overlayParams = null
        outerBorderDrawable = null
        viewportBorderDrawable = null
        headerBar = null
        topDivider = null
        viewportFrame = null
        bottomDivider = null
        navBar = null
        canvasView = null
        statusText = null
        dragIcon = null
        dragHandleView = null
        rotateButton = null
        expandButton = null
        closeButton = null
        backButton = null
        homeButton = null
        recentsButton = null
        powerButton = null
        palette = null
        runCatching { windowManager?.removeViewImmediate(root) }
        windowManager = null
        windowContext = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun headerIconButton(
        ctx: Context,
        iconRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(ctx).apply {
        setImageResource(iconRes)
        contentDescription = localizedString(descRes)
        tooltipText = null
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(ctx, 5)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 28), dp(ctx, 28))
        setOnClickListener {
            tooltipManager?.dismiss()
            onClick()
        }
        setOnTouchListener { _, event ->
            trackChromeButtonTouch(event)
            false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun navIconButton(
        ctx: Context,
        iconRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(ctx).apply {
        setImageResource(iconRes)
        contentDescription = localizedString(descRes)
        tooltipText = null
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(ctx, 7)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 30), 1f)
        setOnClickListener {
            tooltipManager?.dismiss()
            onClick()
        }
        setOnTouchListener { _, event ->
            trackChromeButtonTouch(event)
            false
        }
    }

    private fun trackChromeButtonTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tooltipManager?.dismiss()
                isChromeButtonPressed = true
                cancelHideChrome()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isChromeButtonPressed = false
                if (!pointerInsideOverlay && chromeVisible) {
                    scheduleHideChrome(hideDelayForEvent(event))
                }
            }
        }
    }

    private fun localizedString(resId: Int): String =
        AppLocales.localizedContext(this).getString(resId)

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
        val strings = AppLocales.localizedContext(this)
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

    /**
     * Root container enforcing:
     * - Click-to-show when chrome is hidden (hovering does not auto-show; 1st click is consumed to show chrome only).
     * - 2-second mouse exit delay with smooth Fade In/Fade Out reversal if pointer re-enters.
     * - 8-way edge and corner resize with system desktop resize cursors inside the visible window bounds.
     */
    private inner class PipOverlayRootView(context: Context) : LinearLayout(context) {
        override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? {
            if (isResizingWindow && activeResizeEdge != MirrorGeometry.RESIZE_EDGE_NONE) {
                return pointerIconForEdge(context, activeResizeEdge)
            }
            val edge = detectEdgeForPointer(event.getX(pointerIndex), event.getY(pointerIndex))
            if (edge != MirrorGeometry.RESIZE_EDGE_NONE) {
                return pointerIconForEdge(context, edge)
            }
            return super.onResolvePointerIcon(event, pointerIndex)
        }

        override fun dispatchHoverEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER,
                MotionEvent.ACTION_HOVER_MOVE -> {
                    pointerInsideOverlay = true
                    if (chromeVisible) {
                        cancelHideChrome()
                        if (isFadingOut) {
                            showChromeAnimated()
                        }
                    }
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    pointerInsideOverlay = false
                    if (chromeVisible && !isFadingOut) {
                        scheduleHideChrome(HIDE_CHROME_MOUSE_DELAY_MS)
                    }
                }
            }
            return super.dispatchHoverEvent(event)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (isResizingWindow) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> applyEdgeResizeDrag(ev.rawX, ev.rawY)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishEdgeResizeDrag(ev)
                }
                return true
            }

            if (consumingRevealGesture) {
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    consumingRevealGesture = false
                    if (!pointerInsideOverlay && chromeVisible) {
                        scheduleHideChrome(hideDelayForEvent(ev))
                    }
                }
                return true
            }

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tooltipManager?.dismiss()
                    val edge = detectEdgeForPointer(ev.x, ev.y)
                    if (edge != MirrorGeometry.RESIZE_EDGE_NONE) {
                        beginEdgeResizeDrag(edge, ev.rawX, ev.rawY)
                        return true
                    }
                    if (!chromeVisible || isFadingOut) {
                        // First click on hidden/fading viewport reveals toolbars only; do not forward to phone app.
                        consumingRevealGesture = true
                        showChromeAnimated()
                        return true
                    }
                    cancelHideChrome()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val handled = super.dispatchTouchEvent(ev)
                    if (!pointerInsideOverlay && chromeVisible && !isFadingOut) {
                        scheduleHideChrome(hideDelayForEvent(ev))
                    }
                    return handled
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    isKeyHeld = true
                    cancelHideChrome()
                    if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_F10) {
                        showChromeAnimated()
                    }
                }
                KeyEvent.ACTION_UP -> {
                    isKeyHeld = false
                    if (!pointerInsideOverlay && chromeVisible && !isFadingOut) {
                        scheduleHideChrome(HIDE_CHROME_TOUCH_DELAY_MS)
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }
    }

    /**
     * Non-blocking screen-anchored Hover Tooltip manager for floating TYPE_APPLICATION_OVERLAY controls.
     * Respects HoverTooltips preference and uses getLocationOnScreen so tooltips anchor directly next
     * to hovered PiP buttons regardless of where the PiP window is docked on DeX.
     */
    private class PipTooltipManager(
        private val contextProvider: () -> Context,
        private val paletteProvider: () -> PipPalette,
        private val metricsProvider: () -> DisplayMetrics,
    ) {
        private var popup: PopupWindow? = null
        private var pendingAnchor: View? = null
        private var pendingRunnable: Runnable? = null

        fun bindHover(anchor: View, textSupplier: () -> CharSequence) {
            anchor.tooltipText = null
            anchor.setOnHoverListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER -> schedule(v, textSupplier)
                    MotionEvent.ACTION_HOVER_EXIT -> dismiss()
                }
                false
            }
        }

        private fun schedule(anchor: View, textSupplier: () -> CharSequence) {
            dismiss()
            val ctx = contextProvider()
            if (!HoverTooltips.isEnabled(ctx) || !anchor.isAttachedToWindow) return
            val runnable = Runnable {
                if (!anchor.isAttachedToWindow || !anchor.isShown || !HoverTooltips.isEnabled(contextProvider())) return@Runnable
                val tip = textSupplier()
                if (tip.isNotEmpty()) {
                    show(anchor, tip)
                }
            }
            pendingAnchor = anchor
            pendingRunnable = runnable
            anchor.postDelayed(runnable, HoverTooltips.HOVER_DELAY_MS)
        }

        private fun show(anchor: View, tip: CharSequence) {
            dismiss()
            val ctx = contextProvider()
            val p = paletteProvider()
            val density = ctx.resources.displayMetrics.density.coerceAtLeast(1f)
            fun px(dpVal: Int) = (dpVal * density).roundToInt().coerceAtLeast(1)

            val tv = TextView(ctx).apply {
                text = tip
                setTextColor(p.tooltipFg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxWidth = px(240)
                setPadding(px(10), px(6), px(10), px(6))
                background = GradientDrawable().apply {
                    setColor(p.tooltipBg)
                    cornerRadius = px(8).toFloat()
                }
            }

            val metrics = metricsProvider()
            val margin = px(8)
            val maxMeasureW = max(px(120), minOf(px(240), metrics.widthPixels - margin * 2))
            tv.measure(
                View.MeasureSpec.makeMeasureSpec(maxMeasureW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val tipW = tv.measuredWidth
            val tipH = tv.measuredHeight

            val loc = IntArray(2)
            anchor.getLocationOnScreen(loc)
            val gap = px(6)
            val rawX = loc[0] + (anchor.width - tipW) / 2
            val minX = margin
            val maxX = max(minX, metrics.widthPixels - margin - tipW)
            val x = rawX.coerceIn(minX, maxX)

            val aboveY = loc[1] - tipH - gap
            val belowY = loc[1] + anchor.height + gap
            val minY = margin
            val maxY = max(minY, metrics.heightPixels - margin - tipH)
            val y = if (aboveY >= minY) aboveY else belowY.coerceAtMost(maxY)

            val window = PopupWindow(
                tv,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                false,
            ).apply {
                isTouchable = false
                isFocusable = false
                isOutsideTouchable = false
                isClippingEnabled = true
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                elevation = px(4).toFloat()
            }
            runCatching {
                window.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
                popup = window
            }
        }

        fun dismiss() {
            pendingRunnable?.let { pendingAnchor?.removeCallbacks(it) }
            pendingRunnable = null
            pendingAnchor = null
            popup?.let {
                runCatching { if (it.isShowing) it.dismiss() }
            }
            popup = null
        }
    }

    companion object {
        private const val CHANNEL_ID = "phonemirror_pip"
        private const val NOTIF_ID = 4102
        private const val ACTION_STOP = "com.dexadvanced.phonemirror.STOP_PIP"
        private const val EXTRA_DISPLAY_ID = "display_id"
        private const val EXTRA_PREFER_SCREENSHOT = "prefer_screenshot"
        private const val EXTRA_KEEP_SCREEN_OFF = "keep_screen_off"
        private const val BACKEND_VIRTUAL = "virtual"
        private const val BACKEND_CAPTURE = "screencap"
        private const val HIDE_CHROME_MOUSE_DELAY_MS = 2_000L
        private const val HIDE_CHROME_TOUCH_DELAY_MS = 2_500L
        private const val HIDE_CHROME_INITIAL_DELAY_MS = 2_000L
        private const val FADE_IN_DURATION_MS = 200L
        private const val FADE_OUT_DURATION_MS = 250L

        private val _active = MutableStateFlow(false)
        val activeFlow: StateFlow<Boolean> = _active
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private val _keepScreenOffFlow = MutableStateFlow(false)
        val keepScreenOffFlow: StateFlow<Boolean> = _keepScreenOffFlow

        private val _closeStopNonce = MutableStateFlow(0L)
        val closeStopNonceFlow: StateFlow<Long> = _closeStopNonce

        private val _expandResumeNonce = MutableStateFlow(0L)
        val expandResumeNonceFlow: StateFlow<Long> = _expandResumeNonce

        private val pendingExpandResume = java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        private var activeService: PhoneMirrorOverlayService? = null

        private fun notifyCloseStop() {
            pendingExpandResume.set(false)
            _closeStopNonce.value = _closeStopNonce.value + 1L
        }

        private fun notifyExpandResume() {
            pendingExpandResume.set(true)
            _expandResumeNonce.value = _expandResumeNonce.value + 1L
        }

        fun consumePendingExpandResume(): Boolean = pendingExpandResume.getAndSet(false)

        private fun finishOverlay(
            app: Context,
            client: PhoneMirrorClient,
            rotationController: PhoneRotationController,
            restoreAutoRotate: Boolean,
            tasks: List<Job>,
        ) {
            // Keep ownership visible until previous Binder work, auto-rotate restore, and teardown finish.
            cleanup.launch {
                try {
                    tasks.joinAll()
                    if (restoreAutoRotate) {
                        runCatching { rotationController.restoreAutoRotateIfNeeded() }
                    }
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
            notifyCloseStop()
            context.stopService(Intent(context, PhoneMirrorOverlayService::class.java))
        }
    }
}
