package com.dexadvanced.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import com.dexadvanced.shizuku.CorePlatform
import com.dexadvanced.shizuku.DiagnosticLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Always-on-top floating Camera Viewer overlay on Samsung DeX.
 * Supports free independent 4-edge & 4-corner resizing, Fit/Fill/Stretch scale modes,
 * click-to-reveal controls on hover, and automatic 1.5-second fade-out after the pointer leaves
 * without altering image size/ratio.
 */
class CameraOverlayService : Service(), DisplayManager.DisplayListener {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val hideHandler = Handler(Looper.getMainLooper())

    private lateinit var engine: CameraEngine
    private lateinit var prefs: CameraPreferences
    private lateinit var displayManager: DisplayManager
    private var windowManager: WindowManager? = null
    private var windowContext: Context? = null
    private var overlayRoot: OverlayRootLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var chromeOverlay: FrameLayout? = null
    private var previewView: CameraPreviewView? = null
    private var titleView: TextView? = null
    private var statusText: TextView? = null
    private var flipHButton: ImageButton? = null
    private var flipVButton: ImageButton? = null
    private var scaleModeButton: TextView? = null

    private var targetDisplayId = Display.INVALID_DISPLAY

    private var currentSource: CameraSourceDescriptor? = null
    private var currentResolution = CameraResolution(1280, 720)
    private var currentFormat = CameraStreamFormat.AUTO
    private var currentFps: CameraFpsRange? = null
    private var userRotation = 0
    private var flipH = false
    private var flipV = false
    private var scaleMode = CameraScaleMode.FIT
    private var foregroundStarted = false
    private var sessionJob: Job? = null

    private var chromeVisible = true
    private var pointerInsideWindow = false
    private var activeInteractions = 0

    private val hideChromeRunnable = Runnable {
        if (activeInteractions == 0 && !pointerInsideWindow) {
            setChromeVisible(visible = false, animate = true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = CameraEngine.shared(this).apply { acquire() }
        prefs = CameraPreferences(this)
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(this, null)
        foregroundStarted = ensureForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted ||
            intent?.action == ACTION_STOP ||
            CoreServices.packageChange().isPreparingFor(CameraEngine.MODULE_ID) ||
            (_active.value && activeService !== this)
        ) {
            closeOverlay()
            return START_NOT_STICKY
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.cam_err_permission, Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.cam_pip_need_permission, Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val requestedDisplay = intent?.getIntExtra(EXTRA_DISPLAY_ID, Display.INVALID_DISPLAY)
            ?: Display.INVALID_DISPLAY
        val resolvedDisplay = resolveTargetDisplay(requestedDisplay)
        if (resolvedDisplay == null || resolvedDisplay.displayId == Display.DEFAULT_DISPLAY) {
            Toast.makeText(this, R.string.cam_pip_dex_required, Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val sources = engine.refreshSources()
        val requestedSourceId = intent?.getStringExtra(EXTRA_SOURCE_ID)
        val chosenSource = sources.firstOrNull { it.sourceId == requestedSourceId }
            ?: if (requestedSourceId == null) engine.resolvePreferredSource(sources) else null
        if (chosenSource == null) {
            Toast.makeText(this, R.string.cam_err_no_camera, Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }
        loadSourceSettings(chosenSource)

        activeService = this
        _active.value = true
        if (overlayRoot == null || targetDisplayId != resolvedDisplay.displayId) {
            targetDisplayId = resolvedDisplay.displayId
            try {
                attachOverlay(resolvedDisplay)
            } catch (error: RuntimeException) {
                DiagnosticLog.report(this, CameraEngine.MODULE_ID, "overlay.attach", error)
                Toast.makeText(this, R.string.cam_overlay_unavailable, Toast.LENGTH_SHORT).show()
                stopSelf()
                return START_NOT_STICKY
            }
        } else {
            updateHeaderAndTransform()
            startCameraSession()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        hideHandler.removeCallbacksAndMessages(null)
        val tasks = serviceScope.coroutineContext[Job]?.children?.toList().orEmpty()
        serviceScope.cancel()
        runCatching { displayManager.unregisterDisplayListener(this) }
        removeOverlayView()
        if (activeService === this) {
            activeService = null
            finishOverlay(applicationContext, engine, tasks)
        } else {
            engine.releaseRef()
        }
        super.onDestroy()
    }

    override fun onDisplayAdded(displayId: Int) = Unit

    override fun onDisplayChanged(displayId: Int) {
        if (displayId == targetDisplayId && overlayRoot != null) {
            clampCurrentWindowToDisplay()
            applyPreviewTransform()
        }
    }

    override fun onDisplayRemoved(displayId: Int) {
        if (displayId == targetDisplayId) {
            closeOverlay()
        }
    }

    private fun loadSourceSettings(source: CameraSourceDescriptor) {
        currentSource = source
        currentFormat = engine.resolvePreferredFormat(source)
        currentResolution = engine.resolvePreferredResolution(source, currentFormat) ?: CameraResolution(1280, 720)
        currentFps = engine.resolvePreferredFps(source, currentFormat, currentResolution)
        val key = source.preferenceKey
        userRotation = prefs.rotationDegrees(key).takeIf { it != 0 } ?: prefs.rotationDegrees(source.sourceId)
        flipH = prefs.flipHorizontal(key, source.isFrontFacing)
        flipV = prefs.flipVertical(key)
        scaleMode = prefs.scaleMode()
        prefs.setSelectedSourceId(source.sourceId)
    }

    private fun resolveTargetDisplay(requestedId: Int): Display? {
        if (requestedId > Display.DEFAULT_DISPLAY) {
            displayManager.getDisplay(requestedId)?.let { return it }
        }
        return displayManager.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
    }

    private fun resolveInitialBounds(winCtx: Context): OverlayWindowBounds {
        val metrics = currentDisplayMetrics(winCtx)
        val minW = dp(winCtx, CameraGeometry.MIN_OVERLAY_WIDTH_DP)
        val minH = dp(winCtx, CameraGeometry.MIN_OVERLAY_HEIGHT_DP)

        val widthPx: Int
        val heightPx: Int
        if (prefs.hasFreeOverlaySize()) {
            widthPx = dp(winCtx, prefs.overlayWidthDp())
            heightPx = dp(winCtx, prefs.overlayHeightDp())
        } else {
            val legacyLongDp = prefs.legacyOverlayLongEdgeDp()
            if (legacyLongDp > 0) {
                val oriented = orientedStreamSize()
                val migrated = CameraGeometry.sizeFromLegacyLongEdge(
                    contentWidth = oriented.width,
                    contentHeight = oriented.height,
                    longEdgePx = dp(winCtx, legacyLongDp),
                    minWidthPx = minW,
                    minHeightPx = minH,
                    displayWidthPx = metrics.widthPixels,
                    displayHeightPx = metrics.heightPixels,
                )
                widthPx = migrated.width
                heightPx = migrated.height
            } else {
                widthPx = dp(winCtx, CameraGeometry.DEFAULT_OVERLAY_WIDTH_DP)
                heightPx = dp(winCtx, CameraGeometry.DEFAULT_OVERLAY_HEIGHT_DP)
            }
        }

        val xPx: Int
        val yPx: Int
        if (prefs.hasTopLeftOverlayPosition()) {
            xPx = dp(winCtx, prefs.overlayWinXDp())
            yPx = dp(winCtx, prefs.overlayWinYDp())
        } else if (prefs.hasLegacyOverlayPosition()) {
            val margin = dp(winCtx, 16)
            val legacyRightOffset = prefs.legacyOverlayOffsetXPx(margin)
            val legacyBottomOffset = prefs.legacyOverlayOffsetYPx(margin)
            xPx = metrics.widthPixels - legacyRightOffset - widthPx
            yPx = metrics.heightPixels - legacyBottomOffset - heightPx
        } else {
            val margin = dp(winCtx, 16)
            val rightOffset = if (CoreServices.resources().ownerOf(ResourceCatalog.OVERLAY_WINDOW) != null) {
                dp(winCtx, 280)
            } else {
                margin
            }
            xPx = metrics.widthPixels - rightOffset - widthPx
            yPx = metrics.heightPixels - margin - heightPx
        }

        return CameraGeometry.clampWindowBounds(
            x = xPx,
            y = yPx,
            width = widthPx,
            height = heightPx,
            minWidthPx = minW,
            minHeightPx = minH,
            displayWidthPx = metrics.widthPixels,
            displayHeightPx = metrics.heightPixels,
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlay(display: Display) {
        removeOverlayView()
        val winCtx = CorePlatform.overlayContext(this, display)
        windowContext = winCtx
        val wm = checkNotNull(winCtx.getSystemService(WindowManager::class.java))
        windowManager = wm

        val initialBounds = resolveInitialBounds(winCtx)
        val cornerRadiusPx = dp(winCtx, 12).toFloat()

        val root = OverlayRootLayout(
            context = winCtx,
            isChromeVisible = { chromeVisible },
            onPointerEnteredOrMoved = {
                pointerInsideWindow = true
                if (chromeVisible) {
                    cancelHideTimer()
                }
            },
            onPointerExited = {
                pointerInsideWindow = false
                if (activeInteractions == 0) {
                    scheduleHideTimer()
                }
            },
            onTouchWakeChrome = {
                cancelHideTimer()
                setChromeVisible(visible = true, animate = true)
            },
            onTouchEnded = { insideWithMouse ->
                pointerInsideWindow = insideWithMouse
                if (activeInteractions == 0 && !pointerInsideWindow) {
                    scheduleHideTimer()
                }
            },
        ).apply {
            setBackgroundColor(Color.parseColor("#0A0E17"))
            elevation = dp(winCtx, 12).toFloat()
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }

        // Camera preview ALWAYS occupies 100% of the window bounds so showing/hiding chrome never shifts it.
        val preview = CameraPreviewView(
            context = winCtx,
            onSurfaceAvailable = { _, _ -> startCameraSession() },
            onSurfaceSizeChanged = { _ ->
                // Update GPU Matrix only; do not reallocate buffer or restart Camera2 during drag resize.
                applyPreviewTransform()
            },
            onFrameRendered = { texture ->
                engine.notifyFrameRendered(CameraOwnerMode.OVERLAY, texture)
                val state = engine.state.value
                if (previewView?.currentPreviewTarget()?.first === texture && state.owner == CameraOwnerMode.OVERLAY &&
                    state.status == CameraStreamStatus.STREAMING && !state.signalLost) {
                    statusText?.visibility = View.GONE
                }
            },
            onSurfaceDestroyed = { texture ->
                engine.surfaceDestroyed(CameraOwnerMode.OVERLAY, texture)
                sessionJob?.cancel()
            },
            onHostDisplayChanged = { _, _ -> },
        )
        previewView = preview
        root.addView(
            preview,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val localizedStrings = AppLocales.localizedContext(this)
        val overlayStatus = TextView(winCtx).apply {
            text = localizedStrings.getString(
                R.string.cam_status_starting,
                currentSource?.localizedTitle(localizedStrings).orEmpty(),
            )
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(dp(winCtx, 12), dp(winCtx, 12), dp(winCtx, 12), dp(winCtx, 12))
        }
        statusText = overlayStatus
        root.addView(
            overlayStatus,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // Chrome overlay layer (border + top drag/header bar + bottom control bar + 8 resize zones)
        val chrome = FrameLayout(winCtx).apply {
            alpha = 1f
            visibility = View.VISIBLE
        }
        chromeOverlay = chrome

        val borderView = View(winCtx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerRadiusPx
                setColor(Color.TRANSPARENT)
                setStroke(dp(winCtx, 2), Color.parseColor("#9960A5FA"))
            }
        }
        chrome.addView(
            borderView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val edgeHit = dp(winCtx, 10)
        val cornerHit = dp(winCtx, 18)
        val barHorizontalMargin = dp(winCtx, 10)
        val barVerticalMargin = dp(winCtx, 8)

        // Top floating header bar: [Drag Title] [Expand] [Close]
        val header = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(winCtx, 8)
            setPadding(padH, dp(winCtx, 2), padH, dp(winCtx, 2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(winCtx, 10).toFloat()
                setColor(Color.parseColor("#CC101624"))
                setStroke(dp(winCtx, 1), Color.parseColor("#4D5E7CE2"))
            }
        }
        val title = TextView(winCtx).apply {
            text = currentTitleText(localizedStrings)
            textSize = 12f
            setTextColor(Color.parseColor("#E6ECF8"))
            setPadding(dp(winCtx, 4), 0, dp(winCtx, 4), 0)
            maxLines = 1
            pointerIcon = PointerIcon.getSystemIcon(winCtx, PointerIcon.TYPE_GRAB)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = title
        header.addView(title)
        header.addView(headerIconButton(winCtx, R.drawable.ic_cam_expand, R.string.cam_pip_expand) {
            expandToFullApp()
        })
        header.addView(headerIconButton(winCtx, R.drawable.ic_cam_close, R.string.cam_pip_close) {
            closeOverlay()
        })

        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var dragStartBounds = initialBounds
        title.setOnTouchListener { _, event ->
            val lp = overlayParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginInteraction()
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragStartBounds = OverlayWindowBounds(lp.x, lp.y, lp.width, lp.height)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val metrics = currentDisplayMetrics(winCtx)
                    val dx = (event.rawX - dragStartRawX).roundToInt()
                    val dy = (event.rawY - dragStartRawY).roundToInt()
                    val moved = CameraGeometry.moveBounds(
                        start = dragStartBounds,
                        dragDeltaX = dx,
                        dragDeltaY = dy,
                        displayWidthPx = metrics.widthPixels,
                        displayHeightPx = metrics.heightPixels,
                    )
                    applyWindowBounds(moved)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    saveCurrentBounds(winCtx)
                    endInteraction()
                    true
                }
                else -> false
            }
        }
        chrome.addView(
            header,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(winCtx, 32)).apply {
                gravity = Gravity.TOP
                setMargins(barHorizontalMargin, barVerticalMargin, barHorizontalMargin, 0)
            },
        )

        // Bottom floating control bar: [Switch] [Rotate] [Flip H] [Flip V] [Fit/Fill/Stretch]
        val controlBar = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(winCtx, 6)
            setPadding(padH, dp(winCtx, 2), padH, dp(winCtx, 2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(winCtx, 10).toFloat()
                setColor(Color.parseColor("#CC101624"))
                setStroke(dp(winCtx, 1), Color.parseColor("#4D5E7CE2"))
            }
        }
        controlBar.addView(barIconButton(winCtx, R.drawable.ic_cam_switch, R.string.cam_switch) {
            switchToNextSource()
        })
        controlBar.addView(barIconButton(winCtx, R.drawable.ic_cam_rotate, R.string.tip_cam_rotate) {
            rotateNext()
        })
        val fhBtn = barIconButton(winCtx, R.drawable.ic_cam_flip_h, R.string.cam_flip_h) {
            toggleFlipH()
        }
        flipHButton = fhBtn
        controlBar.addView(fhBtn)
        val fvBtn = barIconButton(winCtx, R.drawable.ic_cam_flip_v, R.string.cam_flip_v) {
            toggleFlipV()
        }
        flipVButton = fvBtn
        controlBar.addView(fvBtn)

        val scaleBtn = TextView(winCtx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#E6ECF8"))
            gravity = Gravity.CENTER
            maxLines = 1
            val padH = dp(winCtx, 8)
            val padV = dp(winCtx, 4)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(winCtx, 8).toFloat()
                setColor(Color.parseColor("#FF22304A"))
                setStroke(dp(winCtx, 1), Color.parseColor("#6688B4FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(winCtx, 4)
            }
            pointerIcon = PointerIcon.getSystemIcon(winCtx, PointerIcon.TYPE_HAND)
            setOnClickListener { cycleScaleMode() }
        }
        scaleModeButton = scaleBtn
        controlBar.addView(scaleBtn)

        chrome.addView(
            controlBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(winCtx, 34)).apply {
                gravity = Gravity.BOTTOM
                setMargins(barHorizontalMargin, 0, barHorizontalMargin, barVerticalMargin)
            },
        )

        // Add all 4 edges + 4 corners resize handles along the perimeter of chromeOverlay.
        addResizeHandles(chrome, winCtx, edgeHit, cornerHit)

        root.addView(
            chrome,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val params = WindowManager.LayoutParams(
            initialBounds.width,
            initialBounds.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialBounds.x
            y = initialBounds.y
        }

        overlayRoot = root
        overlayParams = params
        chromeVisible = true
        wm.addView(root, params)
        updateHeaderAndTransform()
        observeEngineErrors()
        scheduleHideTimer()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addResizeHandles(
        chrome: FrameLayout,
        winCtx: Context,
        edgeHit: Int,
        cornerHit: Int,
    ) {
        fun addHandle(edge: ResizeEdge, params: FrameLayout.LayoutParams, pointerType: Int, cornerVisual: Boolean = false) {
            val handle = View(winCtx).apply {
                pointerIcon = PointerIcon.getSystemIcon(winCtx, pointerType)
                if (cornerVisual) {
                    val dotSize = dp(winCtx, 6)
                    foreground = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setSize(dotSize, dotSize)
                        setColor(Color.parseColor("#99E6ECF8"))
                    }
                    foregroundGravity = when (edge) {
                        ResizeEdge.TOP_LEFT -> Gravity.TOP or Gravity.START
                        ResizeEdge.TOP_RIGHT -> Gravity.TOP or Gravity.END
                        ResizeEdge.BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.START
                        ResizeEdge.BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.END
                        else -> Gravity.CENTER
                    }
                }
            }
            var startRawX = 0f
            var startRawY = 0f
            var startBounds = OverlayWindowBounds(0, 0, 0, 0)
            handle.setOnTouchListener { _, event ->
                val lp = overlayParams ?: return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        beginInteraction()
                        startRawX = event.rawX
                        startRawY = event.rawY
                        startBounds = OverlayWindowBounds(lp.x, lp.y, lp.width, lp.height)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val metrics = currentDisplayMetrics(winCtx)
                        val dx = (event.rawX - startRawX).roundToInt()
                        val dy = (event.rawY - startRawY).roundToInt()
                        val next = CameraGeometry.resizeBounds(
                            start = startBounds,
                            edge = edge,
                            dragDeltaX = dx,
                            dragDeltaY = dy,
                            minWidthPx = dp(winCtx, CameraGeometry.MIN_OVERLAY_WIDTH_DP),
                            minHeightPx = dp(winCtx, CameraGeometry.MIN_OVERLAY_HEIGHT_DP),
                            displayWidthPx = metrics.widthPixels,
                            displayHeightPx = metrics.heightPixels,
                        )
                        applyWindowBounds(next)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        saveCurrentBounds(winCtx)
                        endInteraction()
                        true
                    }
                    else -> false
                }
            }
            chrome.addView(handle, params)
        }

        // 4 Edges (span between corners)
        addHandle(
            ResizeEdge.LEFT,
            FrameLayout.LayoutParams(edgeHit, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.START
                setMargins(0, cornerHit, 0, cornerHit)
            },
            PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW,
        )
        addHandle(
            ResizeEdge.RIGHT,
            FrameLayout.LayoutParams(edgeHit, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.END
                setMargins(0, cornerHit, 0, cornerHit)
            },
            PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW,
        )
        addHandle(
            ResizeEdge.TOP,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, edgeHit).apply {
                gravity = Gravity.TOP
                setMargins(cornerHit, 0, cornerHit, 0)
            },
            PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW,
        )
        addHandle(
            ResizeEdge.BOTTOM,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, edgeHit).apply {
                gravity = Gravity.BOTTOM
                setMargins(cornerHit, 0, cornerHit, 0)
            },
            PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW,
        )

        // 4 Corners
        addHandle(
            ResizeEdge.TOP_LEFT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.TOP or Gravity.START),
            PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW,
            cornerVisual = true,
        )
        addHandle(
            ResizeEdge.TOP_RIGHT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.TOP or Gravity.END),
            PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW,
            cornerVisual = true,
        )
        addHandle(
            ResizeEdge.BOTTOM_LEFT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.BOTTOM or Gravity.START),
            PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW,
            cornerVisual = true,
        )
        addHandle(
            ResizeEdge.BOTTOM_RIGHT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.BOTTOM or Gravity.END),
            PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW,
            cornerVisual = true,
        )
    }

    private fun beginInteraction() {
        activeInteractions++
        cancelHideTimer()
        setChromeVisible(visible = true, animate = true)
    }

    private fun endInteraction() {
        if (activeInteractions > 0) activeInteractions--
        if (activeInteractions == 0 && !pointerInsideWindow) {
            scheduleHideTimer()
        }
    }

    private fun cancelHideTimer() {
        hideHandler.removeCallbacks(hideChromeRunnable)
    }

    private fun scheduleHideTimer() {
        hideHandler.removeCallbacks(hideChromeRunnable)
        hideHandler.postDelayed(hideChromeRunnable, AUTO_HIDE_DELAY_MS)
    }

    private fun setChromeVisible(visible: Boolean, animate: Boolean) {
        val chrome = chromeOverlay ?: return
        if (chromeVisible == visible &&
            ((visible && chrome.visibility == View.VISIBLE && chrome.alpha >= 0.99f) ||
                (!visible && chrome.visibility == View.GONE))
        ) {
            return
        }
        chromeVisible = visible
        chrome.animate().cancel()
        if (visible) {
            if (chrome.visibility != View.VISIBLE) {
                chrome.alpha = 0f
                chrome.visibility = View.VISIBLE
            }
            if (animate) {
                chrome.animate()
                    .alpha(1f)
                    .setDuration(FADE_IN_MS)
                    .setListener(null)
                    .start()
            } else {
                chrome.alpha = 1f
            }
        } else {
            if (animate) {
                chrome.animate()
                    .alpha(0f)
                    .setDuration(FADE_OUT_MS)
                    .withEndAction {
                        if (!chromeVisible) {
                            chrome.visibility = View.GONE
                        }
                    }
                    .start()
            } else {
                chrome.alpha = 0f
                chrome.visibility = View.GONE
            }
        }
    }

    private fun applyWindowBounds(bounds: OverlayWindowBounds) {
        val root = overlayRoot ?: return
        val lp = overlayParams ?: return
        if (lp.x == bounds.x && lp.y == bounds.y && lp.width == bounds.width && lp.height == bounds.height) return
        lp.x = bounds.x
        lp.y = bounds.y
        lp.width = bounds.width
        lp.height = bounds.height
        runCatching { windowManager?.updateViewLayout(root, lp) }
    }

    private fun clampCurrentWindowToDisplay() {
        val ctx = windowContext ?: return
        val lp = overlayParams ?: return
        val metrics = currentDisplayMetrics(ctx)
        val clamped = CameraGeometry.clampWindowBounds(
            x = lp.x,
            y = lp.y,
            width = lp.width,
            height = lp.height,
            minWidthPx = dp(ctx, CameraGeometry.MIN_OVERLAY_WIDTH_DP),
            minHeightPx = dp(ctx, CameraGeometry.MIN_OVERLAY_HEIGHT_DP),
            displayWidthPx = metrics.widthPixels,
            displayHeightPx = metrics.heightPixels,
        )
        applyWindowBounds(clamped)
    }

    private fun saveCurrentBounds(winCtx: Context) {
        val lp = overlayParams ?: return
        val density = winCtx.resources.displayMetrics.density.coerceAtLeast(1f)
        prefs.saveOverlayBoundsDp(
            xDp = (lp.x / density).roundToInt(),
            yDp = (lp.y / density).roundToInt(),
            widthDp = (lp.width / density).roundToInt(),
            heightDp = (lp.height / density).roundToInt(),
        )
    }

    private fun observeEngineErrors() {
        serviceScope.launch {
            engine.state.collect { state ->
                val strings = AppLocales.localizedContext(this@CameraOverlayService)
                if (state.owner != CameraOwnerMode.OVERLAY) return@collect
                if (state.status == CameraStreamStatus.STREAMING) {
                    val previousId = currentSource?.sourceId
                    currentSource = state.activeSource ?: currentSource
                    currentResolution = state.activeResolution ?: currentResolution
                    currentFormat = state.activeFormat ?: currentFormat
                    currentFps = state.activeFps
                    updateHeaderAndTransform()
                    if (previousId != currentSource?.sourceId) currentSource?.let(::updateNotification)
                }
                val usbProgress = usbProgressMessage(state)
                val canRetryUsb = state.status == CameraStreamStatus.ERROR &&
                    state.error?.code?.isUsbRetryable == true
                statusText?.apply {
                    setOnClickListener(if (canRetryUsb) View.OnClickListener {
                        serviceScope.launch { engine.retryUsb(CameraOwnerMode.OVERLAY) }
                    } else null)
                    isClickable = canRetryUsb
                }
                when {
                    usbProgress != null -> {
                        statusText?.apply {
                            text = strings.getString(usbProgress)
                            visibility = View.VISIBLE
                        }
                    }
                    state.status == CameraStreamStatus.ERROR && state.error != null -> {
                        statusText?.apply {
                            val message = formatCameraError(strings, state.error)
                            text = if (canRetryUsb) {
                                val label = if (state.error.code.isUsbPermissionError) {
                                    R.string.uvc_grant_usb_permission
                                } else R.string.cam_retry
                                "$message\n${strings.getString(label)}"
                            } else message
                            visibility = View.VISIBLE
                        }
                    }
                    state.owner == CameraOwnerMode.OVERLAY && state.status == CameraStreamStatus.STREAMING && state.signalLost -> {
                        statusText?.apply {
                            text = strings.getString(R.string.uvc_hdmi_signal_lost_hint)
                            visibility = View.VISIBLE
                        }
                    }
                    state.owner == CameraOwnerMode.OVERLAY && state.status == CameraStreamStatus.STREAMING && !state.signalLost -> {
                        statusText?.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun startCameraSession() {
        val source = currentSource ?: return
        val view = previewView ?: return
        val (st, surface) = view.currentPreviewTarget() ?: return
        if (!surface.isValid) return

        val strings = AppLocales.localizedContext(this)
        statusText?.apply {
            text = strings.getString(R.string.cam_status_starting, source.localizedTitle(strings))
            visibility = View.VISIBLE
        }
        sessionJob?.cancel()
        sessionJob = serviceScope.launch {
            engine.startPreview(
                owner = CameraOwnerMode.OVERLAY,
                source = source,
                resolution = currentResolution,
                surfaceTexture = st,
                surface = surface,
                format = currentFormat,
                fpsRange = currentFps,
                replaceTarget = view::replacePreviewTargetForRecovery,
            )
            updateNotification(source)
        }
    }

    private fun switchToNextSource() {
        val sources = engine.refreshSources()
        val next = engine.nextSwitchableSource(currentSource?.sourceId, sources) ?: return
        if (next.sourceId == currentSource?.sourceId) return
        loadSourceSettings(next)
        updateHeaderAndTransform()
        previewView?.replacePreviewTarget()
    }

    private fun rotateNext() {
        val source = currentSource ?: return
        userRotation = CameraGeometry.nextRotation(userRotation)
        prefs.saveRotationDegrees(source.preferenceKey, userRotation)
        updateHeaderAndTransform()
    }

    private fun toggleFlipH() {
        val source = currentSource ?: return
        flipH = !flipH
        prefs.saveFlipHorizontal(source.preferenceKey, flipH)
        updateHeaderAndTransform()
    }

    private fun toggleFlipV() {
        val source = currentSource ?: return
        flipV = !flipV
        prefs.saveFlipVertical(source.preferenceKey, flipV)
        updateHeaderAndTransform()
    }

    private fun cycleScaleMode() {
        scaleMode = scaleMode.next()
        prefs.saveScaleMode(scaleMode)
        updateHeaderAndTransform()
    }

    private fun totalRotation(): Int {
        val sensor = currentSource?.sensorOrientation ?: 90
        return CameraGeometry.totalRotation(
            sensorOrientation = sensor,
            displayRotationDegrees = 0,
            onPhoneDisplay = false,
            userRotationDegrees = userRotation,
        )
    }

    private fun orientedStreamSize(): CameraViewportSize =
        CameraGeometry.orientedSize(currentResolution.width, currentResolution.height, totalRotation())

    private fun applyPreviewTransform() {
        previewView?.updateTransform(
            streamWidth = currentResolution.width,
            streamHeight = currentResolution.height,
            totalRotationDegrees = totalRotation(),
            flipHorizontal = flipH,
            flipVertical = flipV,
            scaleMode = scaleMode,
        )
    }

    private fun updateHeaderAndTransform() {
        val strings = AppLocales.localizedContext(this)
        titleView?.text = currentTitleText(strings)
        flipHButton?.setColorFilter(Color.parseColor(if (flipH) "#60A5FA" else "#E6ECF8"))
        flipVButton?.setColorFilter(Color.parseColor(if (flipV) "#60A5FA" else "#E6ECF8"))
        scaleModeButton?.apply {
            text = scaleModeLabel(strings, scaleMode)
            contentDescription = strings.getString(R.string.tip_cam_scale_mode)
        }
        applyPreviewTransform()
    }

    private fun currentTitleText(strings: Context): String {
        val sourceName = currentSource?.localizedTitle(strings) ?: "Camera"
        return strings.getString(R.string.cam_pip_title, sourceName)
    }

    private fun expandToFullApp() {
        val displayId = targetDisplayId
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(CameraPanel.OPEN_PAGE, true)
        }
        closeOverlay()
        if (launchIntent != null) {
            val options = ActivityOptions.makeBasic().apply {
                if (displayId > Display.DEFAULT_DISPLAY) setLaunchDisplayId(displayId)
            }
            runCatching { startActivity(launchIntent, options.toBundle()) }
        }
    }

    private fun closeOverlay() {
        serviceScope.launch {
            sessionJob?.cancel()
            if (activeService === this@CameraOverlayService) engine.stopIfOwner(CameraOwnerMode.OVERLAY)
            stopSelf()
        }
    }

    private fun removeOverlayView() {
        previewView?.releaseResources()
        chromeOverlay?.animate()?.cancel()
        val root = overlayRoot ?: return
        overlayRoot = null
        overlayParams = null
        chromeOverlay = null
        previewView = null
        titleView = null
        statusText = null
        flipHButton = null
        flipVButton = null
        scaleModeButton = null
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
        contentDescription = AppLocales.localizedContext(this@CameraOverlayService).getString(descRes)
        setColorFilter(Color.parseColor("#CBD5E1"))
        background = null
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(ctx, 5)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 28), dp(ctx, 28))
        setOnClickListener { onClick() }
    }

    private fun barIconButton(
        ctx: Context,
        iconRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(ctx).apply {
        setImageResource(iconRes)
        contentDescription = AppLocales.localizedContext(this@CameraOverlayService).getString(descRes)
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

    private fun buildNotification(source: CameraSourceDescriptor?): Notification {
        val strings = AppLocales.localizedContext(this)
        val stopIntent = PendingIntent.getService(
            this,
            201,
            Intent(this, CameraOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(CameraPanel.OPEN_PAGE, true)
        }?.let {
            PendingIntent.getActivity(
                this,
                202,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val sourceTitle = source?.localizedTitle(strings) ?: strings.getString(R.string.cam_source_back)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cam_pip)
            .setContentTitle(strings.getString(R.string.cam_pip_notif_title))
            .setContentText(strings.getString(R.string.cam_pip_notif_body, sourceTitle))
            .setOngoing(true)
            .apply {
                if (openIntent != null) setContentIntent(openIntent)
                addAction(
                    Notification.Action.Builder(
                        null,
                        strings.getString(R.string.cam_pip_close),
                        stopIntent,
                    ).build(),
                )
            }
            .build()
    }

    private fun updateNotification(source: CameraSourceDescriptor) {
        if (!foregroundStarted) return
        val nm = getSystemService(NotificationManager::class.java)
        runCatching { nm.notify(NOTIF_ID, buildNotification(source)) }
    }

    private fun ensureForeground(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val strings = AppLocales.localizedContext(this)
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    strings.getString(R.string.cam_pip_button),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notif = buildNotification(currentSource)
        return try {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            true
        } catch (error: SecurityException) {
            DiagnosticLog.report(this, CameraEngine.MODULE_ID, "overlay.fgs", error)
            false
        } catch (error: RuntimeException) {
            DiagnosticLog.report(this, CameraEngine.MODULE_ID, "overlay.fgs", error)
            false
        }
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    companion object {
        private const val CHANNEL_ID = "camera_viewer_overlay"
        private const val NOTIF_ID = 4201
        private const val ACTION_STOP = "com.dexadvanced.camera.STOP_OVERLAY"
        private const val EXTRA_DISPLAY_ID = "display_id"
        private const val EXTRA_SOURCE_ID = "source_id"
        internal const val AUTO_HIDE_DELAY_MS = 1_500L
        private const val FADE_IN_MS = 160L
        private const val FADE_OUT_MS = 240L

        private val _active = MutableStateFlow(false)
        val activeFlow: StateFlow<Boolean> = _active
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        @Volatile
        private var activeService: CameraOverlayService? = null

        private fun finishOverlay(app: Context, engine: CameraEngine, tasks: List<Job>) {
            cleanup.launch {
                try {
                    tasks.joinAll()
                    engine.stopIfOwner(CameraOwnerMode.OVERLAY)
                } catch (error: RuntimeException) {
                    DiagnosticLog.report(app, CameraEngine.MODULE_ID, "overlay.stop", error, "finishOverlay")
                } finally {
                    engine.releaseRef()
                    _active.value = false
                }
            }
        }

        fun start(
            context: Context,
            displayId: Int,
            sourceId: String?,
        ) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                return
            }
            val intent = Intent(context, CameraOverlayService::class.java)
                .putExtra(EXTRA_DISPLAY_ID, displayId)
            if (sourceId != null) {
                intent.putExtra(EXTRA_SOURCE_ID, sourceId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val service = activeService
            if (service == null) context.stopService(Intent(context, CameraOverlayService::class.java))
            else service.closeOverlay()
        }
    }
}

/**
 * Root non-focusable container tracking pointer hover & touch to reveal/hide overlay chrome.
 * Hover only tracks the pointer; clicking or touching reveals hidden controls.
 */
@SuppressLint("ViewConstructor")
internal class OverlayRootLayout(
    context: Context,
    private val isChromeVisible: () -> Boolean,
    private val onPointerEnteredOrMoved: () -> Unit,
    private val onPointerExited: () -> Unit,
    private val onTouchWakeChrome: () -> Unit,
    private val onTouchEnded: (insideWithMouse: Boolean) -> Unit,
) : FrameLayout(context) {

    private var wakeTapInProgress = false

    init {
        isFocusable = false
        isFocusableInTouchMode = false
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> onPointerEnteredOrMoved()
            MotionEvent.ACTION_HOVER_EXIT -> onPointerExited()
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val wasHidden = !isChromeVisible()
                onTouchWakeChrome()
                if (wasHidden) {
                    // Reveal chrome on first touch without triggering a previously hidden button.
                    wakeTapInProgress = true
                    return true
                }
                wakeTapInProgress = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (wakeTapInProgress) return true
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                val isMouse = event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
                val inside = event.x >= 0f && event.x < width && event.y >= 0f && event.y < height
                onTouchEnded(isMouse && inside)
                if (wakeTapInProgress) {
                    wakeTapInProgress = false
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = true
}

internal fun scaleModeLabel(context: Context, mode: CameraScaleMode): String = when (mode) {
    CameraScaleMode.FIT -> context.getString(R.string.cam_scale_fit)
    CameraScaleMode.FILL -> context.getString(R.string.cam_scale_fill)
    CameraScaleMode.STRETCH -> context.getString(R.string.cam_scale_stretch)
}

internal fun usbProgressMessage(state: CameraEngineState): Int? = when (state.status) {
    CameraStreamStatus.WAITING_FOR_USB -> R.string.uvc_waiting_for_usb
    CameraStreamStatus.RECONNECTING -> R.string.uvc_waiting_reconnecting
    CameraStreamStatus.REQUESTING_USB_PERMISSION -> R.string.uvc_waiting_usb_permission
    CameraStreamStatus.STOPPING -> R.string.uvc_waiting_usb_teardown.takeIf {
        state.activeSource?.backend == CameraBackend.USB_UVC
    }
    else -> null
}

internal fun formatCameraError(context: Context, error: CameraErrorInfo): String = when (error.code) {
    CameraErrorCode.PERMISSION_DENIED -> context.getString(R.string.cam_err_permission)
    CameraErrorCode.USB_PERMISSION_DENIED -> context.getString(
        R.string.uvc_err_usb_permission,
        error.detail?.takeIf { it.isNotBlank() } ?: context.getString(R.string.uvc_source_usb_generic),
    )
    CameraErrorCode.USB_PERMISSION_REQUEST_FAILED -> context.getString(R.string.uvc_warning_usb_permission_request)
    CameraErrorCode.USB_PERMISSION_TIMEOUT -> context.getString(R.string.uvc_warning_usb_permission_timeout)
    CameraErrorCode.USB_TEARDOWN_BLOCKED -> context.getString(R.string.uvc_warning_usb_teardown_blocked)
    CameraErrorCode.USB_PROCESS_LOST -> context.getString(R.string.uvc_warning_usb_worker_stopped)
    CameraErrorCode.CAMERA_IN_USE -> context.getString(R.string.cam_err_in_use)
    CameraErrorCode.MAX_CAMERAS_IN_USE -> context.getString(R.string.cam_err_max_cameras)
    CameraErrorCode.CAMERA_DISABLED -> context.getString(R.string.cam_err_disabled)
    CameraErrorCode.DISCONNECTED -> context.getString(R.string.cam_err_disconnected)
    CameraErrorCode.NO_CAMERA -> context.getString(R.string.cam_err_no_camera)
    CameraErrorCode.RESOURCE_CONFLICT -> context.getString(R.string.cam_err_resource_conflict)
    CameraErrorCode.INCOMPATIBLE_DEVICE -> context.getString(R.string.uvc_err_incompatible_usb)
    CameraErrorCode.HDMI_NO_SIGNAL -> context.getString(R.string.uvc_err_hdmi_no_signal)
    CameraErrorCode.NO_FRAMES -> context.getString(R.string.uvc_err_no_frames)
    CameraErrorCode.OPEN_FAILED -> context.getString(
        R.string.cam_err_open_failed,
        error.detail?.takeIf { it.isNotBlank() } ?: error.code.name,
    )
}
