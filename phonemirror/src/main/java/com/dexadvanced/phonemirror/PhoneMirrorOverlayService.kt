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
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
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

/**
 * Interactive Picture-in-Picture overlay pinned to the DeX display with auto-hiding toolbars
 * that expand strictly outside the phone viewport without shifting or resizing the mirrored frame.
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
    private var headerBar: LinearLayout? = null
    private var topDivider: View? = null
    private var viewportFrame: FrameLayout? = null
    private var bottomDivider: View? = null
    private var navBar: LinearLayout? = null
    private var canvasView: PhoneMirrorCanvasView? = null
    private var statusText: TextView? = null
    private var dragIcon: ImageView? = null
    private var dragHandleView: View? = null
    private var resizeGripButton: ImageButton? = null
    private var quickResizeButton: ImageButton? = null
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
    private var compactSize = true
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
    private var pointerInsideOverlay = false
    private var isDraggingWindow = false
    private var isResizingWindow = false
    private var isChromeButtonPressed = false
    private var isKeyHeld = false
    private val hideChromeRunnable = Runnable {
        if (canAutoHideChrome()) {
            setChromeVisible(false)
        }
    }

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

        borderPx = dp(winCtx, 1)
        cornerRadiusPx = dp(winCtx, 12).toFloat()
        innerCornerRadiusPx = (cornerRadiusPx - borderPx).coerceAtLeast(0f)
        topBarHeightPx = dp(winCtx, 32)
        bottomBarHeightPx = dp(winCtx, 34)
        chromeVisible = true
        pointerInsideOverlay = false
        isDraggingWindow = false
        isResizingWindow = false
        isChromeButtonPressed = false
        isKeyHeld = false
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

        // Top toolbar: [Drag Move ≡ (flexible area)] [Drag Resize] [Quick Size] [Expand] [Close]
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

        val resizeGrip = headerIconButton(winCtx, R.drawable.ic_pm_corner_resize, R.string.pm_pip_drag_resize) {}
        resizeGripButton = resizeGrip
        tips.bindHover(resizeGrip) { localizedString(R.string.pm_pip_drag_resize) }
        var resizeStartRawX = 0f
        var resizeStartRawY = 0f
        var resizeStartW = 0
        var resizeStartH = 0
        resizeGrip.setOnTouchListener { v, event ->
            val frame = viewportFrame ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tooltipManager?.dismiss()
                    isResizingWindow = true
                    v.isPressed = true
                    cancelHideChrome()
                    resizeStartRawX = event.rawX
                    resizeStartRawY = event.rawY
                    resizeStartW = frame.width.takeIf { it > 0 } ?: viewportWidthPx
                    resizeStartH = frame.height.takeIf { it > 0 } ?: viewportHeightPx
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
                    v.isPressed = false
                    isResizingWindow = false
                    val longPx = max(viewportWidthPx, viewportHeightPx)
                    if (longPx > 0) {
                        desiredLongEdgePx = longPx
                        val density = winCtx.resources.displayMetrics.density.coerceAtLeast(1f)
                        prefs.edit().putInt("pip_long_edge_dp", (longPx / density).roundToInt()).apply()
                    }
                    if (!pointerInsideOverlay) {
                        scheduleHideChrome(hideDelayForEvent(event))
                    }
                    true
                }
                else -> false
            }
        }
        header.addView(resizeGrip)

        val quickResize = headerIconButton(winCtx, R.drawable.ic_pm_resize, R.string.pm_pip_resize) {
            compactSize = !compactSize
            desiredLongEdgePx = dp(winCtx, if (compactSize) 460 else 660)
            val density = winCtx.resources.displayMetrics.density.coerceAtLeast(1f)
            prefs.edit().putInt("pip_long_edge_dp", (desiredLongEdgePx / density).roundToInt()).apply()
            updateViewportLayout()
        }
        quickResizeButton = quickResize
        tips.bindHover(quickResize) { localizedString(R.string.pm_pip_resize) }
        header.addView(quickResize)

        val expandBtn = headerIconButton(winCtx, R.drawable.ic_pm_expand, R.string.pm_pip_expand) {
            expandToFullApp()
        }
        expandButton = expandBtn
        tips.bindHover(expandBtn) { localizedString(R.string.pm_pip_expand) }
        header.addView(expandBtn)

        val closeBtn = headerIconButton(winCtx, R.drawable.ic_pm_close, R.string.pm_pip_close) {
            stopSelf()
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
        wm.addView(container, params)
        updateViewportLayout()
        startPollingPhoneState()
        // Brief initial reveal so controls are discoverable, then auto-hide cleanly if pointer is outside.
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
        if (chromeVisible && canAutoHideChrome()) {
            root.postDelayed(hideChromeRunnable, delayMs)
        }
    }

    private fun hideDelayForEvent(event: MotionEvent): Long =
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) HIDE_CHROME_MOUSE_DELAY_MS else HIDE_CHROME_TOUCH_DELAY_MS

    /**
     * Toggles top and bottom toolbars strictly outside the mirrored viewport, updating window
     * height and bottom-right Y offset atomically so the phone image stays fixed in place.
     */
    private fun setChromeVisible(visible: Boolean) {
        if (chromeVisible == visible) return
        chromeVisible = visible
        if (!visible) {
            tooltipManager?.dismiss()
        }
        val barVis = if (visible) View.VISIBLE else View.GONE
        headerBar?.visibility = barVis
        topDivider?.visibility = barVis
        bottomDivider?.visibility = barVis
        navBar?.visibility = barVis
        // Smooth rounded corners directly on the video frame when toolbars hide; sharp inside when unified block shows.
        canvasView?.setCornerRadius(if (visible) 0f else innerCornerRadiusPx)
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

    private fun updateViewportLayout() {
        val ctx = windowContext ?: return
        val frame = viewportFrame ?: return
        val metrics = currentDisplayMetrics(ctx)
        val maxAvailW = (metrics.widthPixels * 0.85f).roundToInt() - borderPx * 2
        val maxAvailH = (metrics.heightPixels * 0.85f).roundToInt() - (borderPx * 2 + topChromePx + bottomChromePx)
        val targetLong = if (desiredLongEdgePx > 0) {
            desiredLongEdgePx
        } else {
            dp(ctx, if (compactSize) 460 else 660)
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

        root.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(p.surface)
        }
        root.foreground = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.TRANSPARENT)
            setStroke(borderPx, p.border)
        }
        headerBar?.setBackgroundColor(p.surface)
        navBar?.setBackgroundColor(p.surface)
        topDivider?.setBackgroundColor(p.border)
        bottomDivider?.setBackgroundColor(p.border)
        canvasView?.setBackgroundColor(p.screenBackdrop)

        val headerIconTint = iconTintStateList(p.onSurfaceVariant, p.onSurface)
        val navIconTint = iconTintStateList(p.onSurface, p.primary)

        dragIcon?.imageTintList = headerIconTint
        dragHandleView?.background = interactiveIconBackground(ctx, p)
        listOfNotNull(resizeGripButton, quickResizeButton, expandButton, closeButton).forEach { btn ->
            btn.imageTintList = headerIconTint
            btn.background = interactiveIconBackground(ctx, p)
        }
        listOfNotNull(backButton, homeButton, recentsButton).forEach { btn ->
            btn.imageTintList = navIconTint
            btn.background = interactiveIconBackground(ctx, p)
        }
        powerButton?.background = interactiveIconBackground(ctx, p)
        updatePowerButtonTint()
    }

    private fun refreshLocalizedLabels() {
        dragHandleView?.contentDescription = localizedString(R.string.z_pm_pip_drag_move)
        resizeGripButton?.contentDescription = localizedString(R.string.pm_pip_drag_resize)
        quickResizeButton?.contentDescription = localizedString(R.string.pm_pip_resize)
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
                text = localizedString(R.string.pm_status_starting)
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
        root.removeCallbacks(hideChromeRunnable)
        tooltipManager?.dismiss()
        tooltipManager = null
        overlayRoot = null
        overlayParams = null
        headerBar = null
        topDivider = null
        viewportFrame = null
        bottomDivider = null
        navBar = null
        canvasView = null
        statusText = null
        dragIcon = null
        dragHandleView = null
        resizeGripButton = null
        quickResizeButton = null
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
                if (!pointerInsideOverlay) {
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
     * Root container observing hover, touch, and keyboard activity across the entire PiP block
     * without interfering with child input listeners or tooltips.
     */
    private inner class PipOverlayRootView(context: Context) : LinearLayout(context) {
        override fun dispatchHoverEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER,
                MotionEvent.ACTION_HOVER_MOVE -> {
                    pointerInsideOverlay = true
                    cancelHideChrome()
                    if (!chromeVisible) {
                        setChromeVisible(true)
                    }
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    pointerInsideOverlay = false
                    scheduleHideChrome(HIDE_CHROME_MOUSE_DELAY_MS)
                }
            }
            return super.dispatchHoverEvent(event)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val isMouse = ev.isFromSource(InputDevice.SOURCE_MOUSE)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tooltipManager?.dismiss()
                    if (!isMouse && !chromeVisible) {
                        val edgeZone = dp(context, 24).toFloat()
                        if (ev.y <= edgeZone || ev.y >= height - edgeZone) {
                            cancelHideChrome()
                            post {
                                if (!chromeVisible) setChromeVisible(true)
                            }
                        }
                    } else if (!isMouse && chromeVisible) {
                        cancelHideChrome()
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!isMouse && !chromeVisible && ev.pointerCount >= 2) {
                        cancelHideChrome()
                        post {
                            if (!chromeVisible) setChromeVisible(true)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isMouse && chromeVisible && !pointerInsideOverlay) {
                        scheduleHideChrome(HIDE_CHROME_TOUCH_DELAY_MS)
                    }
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
                        setChromeVisible(true)
                    }
                }
                KeyEvent.ACTION_UP -> {
                    isKeyHeld = false
                    if (!pointerInsideOverlay && chromeVisible) {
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
        private const val HIDE_CHROME_MOUSE_DELAY_MS = 200L
        private const val HIDE_CHROME_TOUCH_DELAY_MS = 2_500L
        private const val HIDE_CHROME_INITIAL_DELAY_MS = 1_800L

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
