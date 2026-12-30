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
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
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
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.dexadvanced.lab.R as AppR
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.notifications.HoverTooltips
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Always-on-top floating Camera Viewer overlay on Samsung DeX.
 * - Both top and bottom toolbars stay INSIDE the 12 dp rounded camera frame with semi-transparent
 *   theme-aware backdrops so showing/hiding controls never alters window size, position, or Surface.
 * - Click-to-reveal controls (hovering when hidden does not reveal chrome; first click reveals only).
 * - Waits 2 seconds after pointer leaves, then fades out smoothly (200 ms Fade In / 250 ms Fade Out).
 * - Free independent 4-edge & 4-corner resizing with Fit/Fill/Stretch scale modes and system cursors.
 * - Close (X) stops the camera cleanly and leaves main UI Stopped; Expand returns to main UI to resume.
 */
class CameraOverlayService : Service(), DisplayManager.DisplayListener {
    private data class CameraOverlayPalette(
        val dark: Boolean,
        val surface: Int,
        val primary: Int,
        val onSurface: Int,
        val onSurfaceVariant: Int,
        val border: Int,
        val barBackdrop: Int,
        val barDivider: Int,
        val activePillBg: Int,
        val activePillBorder: Int,
        val tooltipBg: Int,
        val tooltipFg: Int,
        val frameBackdrop: Int,
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val hideHandler = Handler(Looper.getMainLooper())

    private lateinit var engine: CameraEngine
    private lateinit var prefs: CameraPreferences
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
    private var overlayRoot: OverlayRootLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var chromeOverlay: FrameLayout? = null
    private var borderView: View? = null
    private var headerBar: LinearLayout? = null
    private var controlBar: LinearLayout? = null
    private var dragGripDrawable: DragGripDrawable? = null
    private var dragHandleView: LinearLayout? = null
    private var previewView: CameraPreviewView? = null
    private var titleView: TextView? = null
    private var statusText: TextView? = null
    private var expandButton: ImageButton? = null
    private var closeButton: ImageButton? = null
    private var switchButton: ImageButton? = null
    private var rotateButton: ImageButton? = null
    private var flipHButton: ImageButton? = null
    private var flipVButton: ImageButton? = null
    private var scaleModeButton: LinearLayout? = null
    private var scaleModeIcon: ImageView? = null
    private var scaleModeLabelView: TextView? = null
    private var tooltipManager: CameraOverlayTooltipManager? = null
    private var palette: CameraOverlayPalette? = null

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
    private var isFadingOut = false
    private var pointerInsideWindow = false
    private var activeInteractions = 0
    private var stoppingForExpand = false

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
        appearancePrefs = applicationContext
            .getSharedPreferences(HoverTooltips.PREFS_NAME, Context.MODE_PRIVATE)
            .also { it.registerOnSharedPreferenceChangeListener(appearanceListener) }
        foregroundStarted = ensureForeground()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyThemePalette()
        updateHeaderAndTransform()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted ||
            intent?.action == ACTION_STOP ||
            CoreServices.packageChange().isPreparingFor(CameraEngine.MODULE_ID) ||
            (_active.value && activeService !== this)
        ) {
            closeOverlay(forExpand = false)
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
        stoppingForExpand = false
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
        tooltipManager?.dismiss()
        runCatching { appearancePrefs?.unregisterOnSharedPreferenceChangeListener(appearanceListener) }
        appearancePrefs = null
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
            closeOverlay(forExpand = false)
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
        val initialPalette = resolvePalette(winCtx)
        palette = initialPalette
        val cornerRadiusPx = dp(winCtx, 12).toFloat()
        val borderWidthPx = dp(winCtx, 1)

        val tips = CameraOverlayTooltipManager(
            contextProvider = { windowContext ?: this },
            paletteProvider = { palette ?: resolvePalette(winCtx) },
            metricsProvider = { currentDisplayMetrics(windowContext ?: winCtx) },
        )
        tooltipManager = tips

        val root = OverlayRootLayout(
            context = winCtx,
            isChromeVisible = { chromeVisible && !isFadingOut },
            onPointerEnteredOrMoved = {
                pointerInsideWindow = true
                if (chromeVisible || isFadingOut) {
                    cancelHideTimer()
                    if (isFadingOut) {
                        setChromeVisible(visible = true, animate = true)
                    }
                }
            },
            onPointerExited = {
                pointerInsideWindow = false
                tooltipManager?.dismiss()
                if (activeInteractions == 0 && (chromeVisible || isFadingOut)) {
                    scheduleHideTimer()
                }
            },
            onTouchWakeChrome = {
                cancelHideTimer()
                tooltipManager?.dismiss()
                setChromeVisible(visible = true, animate = true)
            },
            onTouchEnded = { insideWithMouse ->
                pointerInsideWindow = insideWithMouse
                if (activeInteractions == 0 && !pointerInsideWindow && chromeVisible) {
                    scheduleHideTimer()
                }
            },
        ).apply {
            setBackgroundColor(initialPalette.frameBackdrop)
            elevation = dp(winCtx, 8).toFloat()
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }

        // Camera preview ALWAYS fills 100% of the 12 dp rounded window so showing/hiding toolbars
        // never shifts, shrinks, or recreates the Surface.
        val preview = CameraPreviewView(
            context = winCtx,
            onSurfaceAvailable = { _, _ -> startCameraSession() },
            onSurfaceSizeChanged = { _ ->
                // Update GPU Matrix only; do not reallocate buffer or restart Camera2 during resize.
                applyPreviewTransform()
            },
            onFrameRendered = { texture ->
                engine.notifyFrameRendered(CameraOwnerMode.OVERLAY, texture)
                val state = engine.state.value
                if (previewView?.currentPreviewTarget()?.first === texture &&
                    state.owner == CameraOwnerMode.OVERLAY &&
                    state.status == CameraStreamStatus.STREAMING &&
                    !state.signalLost
                ) {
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
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            setPadding(dp(winCtx, 14), dp(winCtx, 14), dp(winCtx, 14), dp(winCtx, 14))
        }
        statusText = overlayStatus
        root.addView(
            overlayStatus,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // In-frame overlaid chrome layer: 1 dp outer frame border + top bar + bottom bar + 8 resize zones.
        val chrome = FrameLayout(winCtx).apply {
            alpha = 1f
            visibility = View.VISIBLE
        }
        chromeOverlay = chrome

        val frameBorder = View(winCtx)
        borderView = frameBorder
        chrome.addView(
            frameBorder,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val edgeHit = dp(winCtx, 6)
        val cornerHit = dp(winCtx, 12)

        // Top in-frame bar overlaid softly on the top edge: [≡ Source name (drag)] [↗ Expand] [× Close]
        val header = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(winCtx, 10), dp(winCtx, 4), dp(winCtx, 10), dp(winCtx, 4))
        }
        headerBar = header

        val gripDrawable = DragGripDrawable(initialPalette.onSurfaceVariant)
        dragGripDrawable = gripDrawable
        val gripView = ImageView(winCtx).apply {
            setImageDrawable(gripDrawable)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(winCtx, 14), dp(winCtx, 14)).apply {
                marginEnd = dp(winCtx, 6)
            }
        }
        val title = TextView(winCtx).apply {
            text = currentTitleText(localizedStrings)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = title

        val dragHandle = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            setPadding(dp(winCtx, 2), dp(winCtx, 2), dp(winCtx, 6), dp(winCtx, 2))
            pointerIcon = PointerIcon.getSystemIcon(winCtx, PointerIcon.TYPE_GRAB)
            contentDescription = localizedStrings.getString(R.string.z_cam_overlay_drag)
            layoutParams = LinearLayout.LayoutParams(0, dp(winCtx, 28), 1f)
            addView(gripView)
            addView(title)
        }
        dragHandleView = dragHandle
        tips.bindHover(dragHandle) { localizedString(R.string.z_cam_overlay_drag) }

        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var dragStartBounds = initialBounds
        dragHandle.setOnTouchListener { _, event ->
            val lp = overlayParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tooltipManager?.dismiss()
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
        header.addView(dragHandle)

        val expandBtn = headerIconButton(
            ctx = winCtx,
            iconRes = R.drawable.ic_cam_expand,
            descRes = R.string.z_cam_overlay_expand_tip,
        ) { expandToFullApp() }
        expandButton = expandBtn
        tips.bindHover(expandBtn) { localizedString(R.string.z_cam_overlay_expand_tip) }
        header.addView(expandBtn)

        val closeBtn = headerIconButton(
            ctx = winCtx,
            iconRes = R.drawable.ic_cam_close,
            descRes = R.string.z_cam_overlay_close_tip,
        ) {
            stoppingForExpand = false
            closeOverlay(forExpand = false)
        }
        closeButton = closeBtn
        tips.bindHover(closeBtn) { localizedString(R.string.z_cam_overlay_close_tip) }
        header.addView(closeBtn)

        chrome.addView(
            header,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(winCtx, 38)).apply {
                gravity = Gravity.TOP
                setMargins(borderWidthPx, borderWidthPx, borderWidthPx, 0)
            },
        )

        // Bottom in-frame bar overlaid softly on the bottom edge: [Switch] [Rotate] [Flip H] [Flip V] [Fit/Fill/Stretch]
        val bottomBar = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(winCtx, 10), dp(winCtx, 4), dp(winCtx, 10), dp(winCtx, 4))
        }
        controlBar = bottomBar

        val switchBtn = barIconButton(winCtx, R.drawable.ic_cam_switch, R.string.cam_switch) {
            switchToNextSource()
        }
        switchButton = switchBtn
        tips.bindHover(switchBtn) { localizedString(R.string.cam_switch) }
        bottomBar.addView(switchBtn)

        val rotateBtn = barIconButton(winCtx, R.drawable.ic_cam_rotate, R.string.tip_cam_rotate) {
            rotateNext()
        }
        rotateButton = rotateBtn
        tips.bindHover(rotateBtn) { localizedString(R.string.tip_cam_rotate) }
        bottomBar.addView(rotateBtn)

        val fhBtn = barIconButton(winCtx, R.drawable.ic_cam_flip_h, R.string.cam_flip_h) {
            toggleFlipH()
        }
        flipHButton = fhBtn
        tips.bindHover(fhBtn) { localizedString(R.string.cam_flip_h) }
        bottomBar.addView(fhBtn)

        val fvBtn = barIconButton(winCtx, R.drawable.ic_cam_flip_v, R.string.cam_flip_v) {
            toggleFlipV()
        }
        flipVButton = fvBtn
        tips.bindHover(fvBtn) { localizedString(R.string.cam_flip_v) }
        bottomBar.addView(fvBtn)

        val scaleIcon = ImageView(winCtx).apply {
            setImageResource(R.drawable.ic_cam_resize)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(dp(winCtx, 15), dp(winCtx, 15))
        }
        scaleModeIcon = scaleIcon

        val scaleText = TextView(winCtx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(winCtx, 5)
            }
        }
        scaleModeLabelView = scaleText

        val scaleBtn = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            setPadding(dp(winCtx, 8), dp(winCtx, 4), dp(winCtx, 8), dp(winCtx, 4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(winCtx, 28),
            ).apply {
                marginStart = dp(winCtx, 4)
            }
            pointerIcon = PointerIcon.getSystemIcon(winCtx, PointerIcon.TYPE_HAND)
            addView(scaleIcon)
            addView(scaleText)
            setOnClickListener { cycleScaleMode() }
        }
        bindInteractionTracking(scaleBtn)
        scaleModeButton = scaleBtn
        tips.bindHover(scaleBtn) {
            "${localizedString(R.string.tip_cam_scale_mode)} (${scaleModeLabel(AppLocales.localizedContext(this), scaleMode)})"
        }
        bottomBar.addView(scaleBtn)

        chrome.addView(
            bottomBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(winCtx, 40)).apply {
                gravity = Gravity.BOTTOM
                setMargins(borderWidthPx, 0, borderWidthPx, borderWidthPx)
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
        isFadingOut = false
        pointerInsideWindow = false
        activeInteractions = 0
        applyThemePalette()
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
        fun addHandle(edge: ResizeEdge, params: FrameLayout.LayoutParams, pointerType: Int) {
            val handle = View(winCtx).apply {
                pointerIcon = PointerIcon.getSystemIcon(winCtx, pointerType)
            }
            var startRawX = 0f
            var startRawY = 0f
            var startBounds = OverlayWindowBounds(0, 0, 0, 0)
            handle.setOnTouchListener { _, event ->
                val lp = overlayParams ?: return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        tooltipManager?.dismiss()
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

        // 4 Corners (clean invisible grab zones with desktop diagonal resize cursors)
        addHandle(
            ResizeEdge.TOP_LEFT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.TOP or Gravity.START),
            PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW,
        )
        addHandle(
            ResizeEdge.TOP_RIGHT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.TOP or Gravity.END),
            PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW,
        )
        addHandle(
            ResizeEdge.BOTTOM_LEFT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.BOTTOM or Gravity.START),
            PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW,
        )
        addHandle(
            ResizeEdge.BOTTOM_RIGHT,
            FrameLayout.LayoutParams(cornerHit, cornerHit, Gravity.BOTTOM or Gravity.END),
            PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW,
        )
    }

    private fun resolvePalette(context: Context): CameraOverlayPalette {
        val shared = context.applicationContext
            .getSharedPreferences(HoverTooltips.PREFS_NAME, Context.MODE_PRIVATE)
        val themePref = shared.getString("theme", null)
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
        val surface = themed.getColor(AppR.color.dex_surface)
        val primary = themed.getColor(AppR.color.dex_primary)
        val onSurface = themed.getColor(AppR.color.dex_on_surface)
        val onSurfaceVariant = themed.getColor(AppR.color.dex_on_surface_variant)
        val border = if (dark) Color.parseColor("#3B4454") else Color.parseColor("#CBD5E1")
        return CameraOverlayPalette(
            dark = dark,
            surface = surface,
            primary = primary,
            onSurface = onSurface,
            onSurfaceVariant = onSurfaceVariant,
            border = border,
            barBackdrop = withAlpha(surface, if (dark) 212 else 228),
            barDivider = withAlpha(border, if (dark) 175 else 195),
            activePillBg = withAlpha(primary, if (dark) 56 else 38),
            activePillBorder = withAlpha(primary, if (dark) 145 else 120),
            tooltipBg = if (dark) Color.parseColor("#E6E1E5") else Color.parseColor("#313033"),
            tooltipFg = if (dark) Color.parseColor("#1C1B1F") else Color.parseColor("#F4EFF4"),
            frameBackdrop = Color.parseColor("#0A0E17"),
        )
    }

    private fun applyThemePalette() {
        val ctx = windowContext ?: return
        val p = resolvePalette(ctx)
        palette = p

        val outerRadius = dp(ctx, 12).toFloat()
        val innerRadius = dp(ctx, 11).toFloat()
        val borderPx = dp(ctx, 1)

        overlayRoot?.setBackgroundColor(p.frameBackdrop)
        borderView?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = outerRadius
            setColor(Color.TRANSPARENT)
            setStroke(borderPx, p.border)
        }

        // Top in-frame bar: semi-transparent surface + subtle bottom separator inside the frame
        headerBar?.background = inFrameBarDrawable(
            bgColor = p.barBackdrop,
            dividerColor = p.barDivider,
            radii = floatArrayOf(innerRadius, innerRadius, innerRadius, innerRadius, 0f, 0f, 0f, 0f),
            dividerOnTop = false,
            dividerPx = borderPx,
        )
        // Bottom in-frame bar: semi-transparent surface + subtle top separator inside the frame
        controlBar?.background = inFrameBarDrawable(
            bgColor = p.barBackdrop,
            dividerColor = p.barDivider,
            radii = floatArrayOf(0f, 0f, 0f, 0f, innerRadius, innerRadius, innerRadius, innerRadius),
            dividerOnTop = true,
            dividerPx = borderPx,
        )

        dragGripDrawable?.setGripColor(p.onSurfaceVariant)
        titleView?.setTextColor(p.onSurface)

        val iconTint = iconTintStateList(p.onSurface, p.primary)
        expandButton?.apply {
            imageTintList = iconTint
            background = interactiveIconBackground(ctx, p)
        }
        closeButton?.apply {
            imageTintList = iconTint
            background = interactiveIconBackground(ctx, p)
        }
        switchButton?.apply {
            imageTintList = iconTint
            background = interactiveIconBackground(ctx, p)
        }
        rotateButton?.apply {
            imageTintList = iconTint
            background = interactiveIconBackground(ctx, p)
        }
        scaleModeIcon?.imageTintList = ColorStateList.valueOf(p.onSurface)
        scaleModeLabelView?.setTextColor(p.onSurface)
        scaleModeButton?.background = scaleModePillBackground(ctx, p)
        updateFlipButtonStyles()
    }

    private fun updateFlipButtonStyles() {
        val ctx = windowContext ?: return
        val p = palette ?: resolvePalette(ctx)
        fun applyFlipStyle(button: ImageButton?, active: Boolean) {
            button ?: return
            button.imageTintList = ColorStateList.valueOf(if (active) p.primary else p.onSurface)
            button.background = if (active) activeToggleBackground(ctx, p) else interactiveIconBackground(ctx, p)
        }
        applyFlipStyle(flipHButton, flipH)
        applyFlipStyle(flipVButton, flipV)
    }

    private fun inFrameBarDrawable(
        bgColor: Int,
        dividerColor: Int,
        radii: FloatArray,
        dividerOnTop: Boolean,
        dividerPx: Int,
    ): Drawable {
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(bgColor)
        }
        val divider = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(dividerColor)
        }
        return LayerDrawable(arrayOf(fill, divider)).apply {
            setLayerGravity(1, if (dividerOnTop) Gravity.TOP else Gravity.BOTTOM)
            setLayerHeight(1, dividerPx)
        }
    }

    private fun interactiveIconBackground(ctx: Context, p: CameraOverlayPalette): StateListDrawable {
        val radius = dp(ctx, 8).toFloat()
        fun pill(alpha: Int, baseColor: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(withAlpha(baseColor, alpha))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill(46, p.onSurface))
            addState(intArrayOf(android.R.attr.state_hovered), pill(26, p.onSurface))
            addState(intArrayOf(android.R.attr.state_focused), pill(34, p.primary))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
    }

    private fun activeToggleBackground(ctx: Context, p: CameraOverlayPalette): StateListDrawable {
        val radius = dp(ctx, 8).toFloat()
        val borderPx = dp(ctx, 1)
        fun pill(fillColor: Int, strokeColor: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fillColor)
            setStroke(borderPx, strokeColor)
        }
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                pill(withAlpha(p.primary, if (p.dark) 82 else 60), p.activePillBorder),
            )
            addState(
                intArrayOf(android.R.attr.state_hovered),
                pill(withAlpha(p.primary, if (p.dark) 70 else 48), p.activePillBorder),
            )
            addState(intArrayOf(), pill(p.activePillBg, p.activePillBorder))
        }
    }

    private fun scaleModePillBackground(ctx: Context, p: CameraOverlayPalette): StateListDrawable {
        val radius = dp(ctx, 8).toFloat()
        val borderPx = dp(ctx, 1)
        fun pill(bgColor: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(bgColor)
            setStroke(borderPx, withAlpha(p.border, if (p.dark) 210 else 230))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill(withAlpha(p.onSurface, 42)))
            addState(intArrayOf(android.R.attr.state_hovered), pill(withAlpha(p.onSurface, 24)))
            addState(intArrayOf(), pill(withAlpha(p.onSurface, if (p.dark) 16 else 12)))
        }
    }

    private fun iconTintStateList(normalColor: Int, activeColor: Int): ColorStateList {
        val disabledColor = withAlpha(normalColor, 97)
        return ColorStateList(
            arrayOf(
                intArrayOf(-android.R.attr.state_enabled),
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(),
            ),
            intArrayOf(disabledColor, activeColor, normalColor),
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun localizedString(resId: Int): String =
        AppLocales.localizedContext(this).getString(resId)

    private fun areAnimationsEnabled(ctx: Context): Boolean = runCatching {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)

    private fun beginInteraction() {
        activeInteractions++
        cancelHideTimer()
        setChromeVisible(visible = true, animate = true)
    }

    private fun endInteraction() {
        if (activeInteractions > 0) activeInteractions--
        if (activeInteractions == 0 && !pointerInsideWindow && chromeVisible) {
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
        val ctx = windowContext ?: this
        val shouldAnimate = animate && areAnimationsEnabled(ctx)
        if (visible && chromeVisible && !isFadingOut && chrome.visibility == View.VISIBLE && chrome.alpha >= 0.99f) {
            return
        }
        if (!visible && !chromeVisible && !isFadingOut && chrome.visibility == View.GONE) {
            return
        }

        chrome.animate().cancel()
        if (visible) {
            chromeVisible = true
            isFadingOut = false
            if (chrome.visibility != View.VISIBLE) {
                chrome.alpha = 0f
                chrome.visibility = View.VISIBLE
            }
            if (shouldAnimate) {
                val remaining = ((1f - chrome.alpha).coerceIn(0f, 1f) * FADE_IN_MS)
                    .roundToLong()
                    .coerceAtLeast(1L)
                chrome.animate()
                    .alpha(1f)
                    .setDuration(remaining)
                    .setInterpolator(DecelerateInterpolator())
                    .setListener(null)
                    .start()
            } else {
                chrome.alpha = 1f
            }
        } else {
            tooltipManager?.dismiss()
            chromeVisible = false
            if (shouldAnimate && chrome.visibility == View.VISIBLE && chrome.alpha > 0.001f) {
                isFadingOut = true
                val remaining = (chrome.alpha.coerceIn(0f, 1f) * FADE_OUT_MS)
                    .roundToLong()
                    .coerceAtLeast(1L)
                chrome.animate()
                    .alpha(0f)
                    .setDuration(remaining)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        if (!chromeVisible && isFadingOut) {
                            isFadingOut = false
                            chrome.visibility = View.GONE
                        }
                    }
                    .start()
            } else {
                isFadingOut = false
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
                    setOnClickListener(
                        if (canRetryUsb) {
                            View.OnClickListener {
                                serviceScope.launch { engine.retryUsb(CameraOwnerMode.OVERLAY) }
                            }
                        } else {
                            null
                        },
                    )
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
                                } else {
                                    R.string.cam_retry
                                }
                                "$message\n${strings.getString(label)}"
                            } else {
                                message
                            }
                            visibility = View.VISIBLE
                        }
                    }
                    state.owner == CameraOwnerMode.OVERLAY &&
                        state.status == CameraStreamStatus.STREAMING &&
                        state.signalLost -> {
                        statusText?.apply {
                            text = strings.getString(R.string.uvc_hdmi_signal_lost_hint)
                            visibility = View.VISIBLE
                        }
                    }
                    state.owner == CameraOwnerMode.OVERLAY &&
                        state.status == CameraStreamStatus.STREAMING &&
                        !state.signalLost -> {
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
        dragHandleView?.contentDescription = strings.getString(R.string.z_cam_overlay_drag)
        expandButton?.contentDescription = strings.getString(R.string.z_cam_overlay_expand_tip)
        closeButton?.contentDescription = strings.getString(R.string.z_cam_overlay_close_tip)
        switchButton?.contentDescription = strings.getString(R.string.cam_switch)
        rotateButton?.contentDescription = strings.getString(R.string.tip_cam_rotate)
        flipHButton?.contentDescription = strings.getString(R.string.cam_flip_h)
        flipVButton?.contentDescription = strings.getString(R.string.cam_flip_v)
        scaleModeLabelView?.text = scaleModeLabel(strings, scaleMode)
        scaleModeButton?.contentDescription = strings.getString(R.string.tip_cam_scale_mode)
        updateFlipButtonStyles()
        applyPreviewTransform()
    }

    private fun currentTitleText(strings: Context): String =
        currentSource?.localizedTitle(strings) ?: strings.getString(R.string.z_cam_card_controls_title)

    private fun expandToFullApp() {
        val source = currentSource
        val engineState = engine.state.value
        val liveRes = engineState.activeResolution?.takeIf { engineState.owner == CameraOwnerMode.OVERLAY }
            ?: currentResolution
        val liveFormat = engineState.activeFormat?.takeIf { engineState.owner == CameraOwnerMode.OVERLAY }
            ?: currentFormat
        val liveFps = engineState.activeFps?.takeIf { engineState.owner == CameraOwnerMode.OVERLAY }
            ?: currentFps

        if (source != null) {
            val key = source.preferenceKey
            prefs.setSelectedSourceId(source.sourceId)
            prefs.saveFormat(key, liveFormat)
            prefs.saveResolution(key, liveRes)
            liveFps?.let { prefs.saveFps(key, it) }
            prefs.saveRotationDegrees(key, userRotation)
            prefs.saveFlipHorizontal(key, flipH)
            prefs.saveFlipVertical(key, flipV)
            prefs.saveScaleMode(scaleMode)
        }

        val handoff = source?.let {
            CameraExpandHandoff(
                id = nextExpandHandoffId(),
                sourceId = it.sourceId,
                preferenceKey = it.preferenceKey,
                resolution = liveRes,
                format = liveFormat,
                fpsRange = liveFps,
                userRotation = userRotation,
                flipH = flipH,
                flipV = flipV,
                scaleMode = scaleMode,
            )
        }

        stoppingForExpand = true
        tooltipManager?.dismiss()
        if (handoff != null) {
            beginExpandHandoff(handoff)
        } else {
            notifyExpandResume()
        }

        val displayId = targetDisplayId
        val launcherIntent = packageManager.getLaunchIntentForPackage(packageName)
        val launchIntent = launcherIntent?.component?.let { component ->
            Intent().apply {
                setComponent(component)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                putExtra(CameraPanel.OPEN_PAGE, true)
            }
        } ?: launcherIntent?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(CameraPanel.OPEN_PAGE, true)
        }

        if (launchIntent == null) {
            stoppingForExpand = false
            cancelExpandHandoff(handoff?.id)
            return
        }

        val options = ActivityOptions.makeBasic().apply {
            if (displayId > Display.DEFAULT_DISPLAY) setLaunchDisplayId(displayId)
        }
        val launched = runCatching { startActivity(launchIntent, options.toBundle()) }.isSuccess
        if (!launched) {
            stoppingForExpand = false
            cancelExpandHandoff(handoff?.id)
            return
        }
        if (handoff == null) {
            closeOverlay(forExpand = true)
        }
    }

    private fun finishExpandHandoffClose() {
        stoppingForExpand = true
        hideHandler.removeCallbacksAndMessages(null)
        tooltipManager?.dismiss()
        sessionJob?.cancel()
        removeOverlayView()
        stopSelf()
    }

    private fun closeOverlay(forExpand: Boolean = false) {
        if (!forExpand && !stoppingForExpand) {
            notifyCloseStop()
        }
        tooltipManager?.dismiss()
        serviceScope.launch {
            sessionJob?.cancel()
            if (activeService === this@CameraOverlayService) engine.stopIfOwner(CameraOwnerMode.OVERLAY)
            stopSelf()
        }
    }

    private fun removeOverlayView() {
        tooltipManager?.dismiss()
        tooltipManager = null
        previewView?.releaseResources()
        chromeOverlay?.animate()?.cancel()
        val root = overlayRoot ?: return
        overlayRoot = null
        overlayParams = null
        chromeOverlay = null
        borderView = null
        headerBar = null
        controlBar = null
        dragGripDrawable = null
        dragHandleView = null
        previewView = null
        titleView = null
        statusText = null
        expandButton = null
        closeButton = null
        switchButton = null
        rotateButton = null
        flipHButton = null
        flipVButton = null
        scaleModeButton = null
        scaleModeIcon = null
        scaleModeLabelView = null
        palette = null
        isFadingOut = false
        runCatching { windowManager?.removeViewImmediate(root) }
        windowManager = null
        windowContext = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindInteractionTracking(view: View) {
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tooltipManager?.dismiss()
                    beginInteraction()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    endInteraction()
                }
            }
            false
        }
    }

    private fun headerIconButton(
        ctx: Context,
        iconRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(ctx).apply {
        setImageResource(iconRes)
        contentDescription = localizedString(descRes)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(ctx, 5)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 28), dp(ctx, 28)).apply {
            marginStart = dp(ctx, 2)
        }
        pointerIcon = PointerIcon.getSystemIcon(ctx, PointerIcon.TYPE_HAND)
        setOnClickListener { onClick() }
        bindInteractionTracking(this)
    }

    private fun barIconButton(
        ctx: Context,
        iconRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(ctx).apply {
        setImageResource(iconRes)
        contentDescription = localizedString(descRes)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(ctx, 5)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 28), 1f).apply {
            marginEnd = dp(ctx, 2)
        }
        pointerIcon = PointerIcon.getSystemIcon(ctx, PointerIcon.TYPE_HAND)
        setOnClickListener { onClick() }
        bindInteractionTracking(this)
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

    /**
     * Crisp 3-bar drag grip (`≡`) drawn programmatically so no additional drawable resource IDs
     * are introduced into the published split APK resource table.
     */
    private class DragGripDrawable(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = color
        }

        fun setGripColor(color: Int) {
            if (paint.color != color) {
                paint.color = color
                invalidateSelf()
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val strokeH = (h * 0.13f).coerceAtLeast(1.5f)
            val radius = strokeH / 2f
            val padX = w * 0.12f
            val left = b.left + padX
            val right = b.right - padX
            val centers = floatArrayOf(b.top + h * 0.25f, b.top + h * 0.50f, b.top + h * 0.75f)
            for (cy in centers) {
                canvas.drawRoundRect(left, cy - radius, right, cy + radius, radius, radius, paint)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Non-blocking screen-anchored Hover Tooltip manager for floating TYPE_APPLICATION_OVERLAY controls.
     * Respects HoverTooltips preference and anchors directly next to hovered overlay buttons on DeX.
     */
    private class CameraOverlayTooltipManager(
        private val contextProvider: () -> Context,
        private val paletteProvider: () -> CameraOverlayPalette,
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
                if (!anchor.isAttachedToWindow || !anchor.isShown || !HoverTooltips.isEnabled(contextProvider())) {
                    return@Runnable
                }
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
        private const val CHANNEL_ID = "camera_viewer_overlay"
        private const val NOTIF_ID = 4201
        private const val ACTION_STOP = "com.dexadvanced.camera.STOP_OVERLAY"
        private const val EXTRA_DISPLAY_ID = "display_id"
        private const val EXTRA_SOURCE_ID = "source_id"
        internal const val AUTO_HIDE_DELAY_MS = 2_000L
        internal const val FADE_IN_MS = 200L
        internal const val FADE_OUT_MS = 250L

        private val _active = MutableStateFlow(false)
        val activeFlow: StateFlow<Boolean> = _active
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private val _closeStopNonce = MutableStateFlow(0L)
        val closeStopNonceFlow: StateFlow<Long> = _closeStopNonce

        private val _expandResumeNonce = MutableStateFlow(0L)
        val expandResumeNonceFlow: StateFlow<Long> = _expandResumeNonce

        private val pendingExpandResume = AtomicBoolean(false)
        private val expandHandoffIds = AtomicLong(0L)
        private val _pendingExpandHandoff = MutableStateFlow<CameraExpandHandoff?>(null)
        internal val pendingExpandHandoffFlow: StateFlow<CameraExpandHandoff?> = _pendingExpandHandoff

        @Volatile
        private var activeService: CameraOverlayService? = null

        internal fun nextExpandHandoffId(): Long = expandHandoffIds.incrementAndGet()

        internal fun notifyCloseStop() {
            _pendingExpandHandoff.value = null
            pendingExpandResume.set(false)
            _closeStopNonce.value = _closeStopNonce.value + 1L
        }

        internal fun notifyExpandResume() {
            pendingExpandResume.set(true)
            _expandResumeNonce.value = _expandResumeNonce.value + 1L
        }

        internal fun beginExpandHandoff(handoff: CameraExpandHandoff) {
            _pendingExpandHandoff.value = handoff
            pendingExpandResume.set(true)
            _expandResumeNonce.value = _expandResumeNonce.value + 1L
        }

        internal fun completeExpandHandoff(handoffId: Long) {
            if (_pendingExpandHandoff.value?.id == handoffId) {
                _pendingExpandHandoff.value = null
            }
            pendingExpandResume.set(false)
            activeService?.finishExpandHandoffClose()
        }

        internal fun cancelExpandHandoff(handoffId: Long? = null) {
            if (handoffId == null || _pendingExpandHandoff.value?.id == handoffId) {
                _pendingExpandHandoff.value = null
                pendingExpandResume.set(false)
            }
        }

        fun consumePendingExpandResume(): Boolean = pendingExpandResume.getAndSet(false)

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
            if (service == null) {
                notifyCloseStop()
                context.stopService(Intent(context, CameraOverlayService::class.java))
            } else {
                service.closeOverlay(forExpand = false)
            }
        }
    }
}

internal data class CameraExpandHandoff(
    val id: Long,
    val sourceId: String,
    val preferenceKey: String,
    val resolution: CameraResolution,
    val format: CameraStreamFormat,
    val fpsRange: CameraFpsRange?,
    val userRotation: Int,
    val flipH: Boolean,
    val flipV: Boolean,
    val scaleMode: CameraScaleMode,
)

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
