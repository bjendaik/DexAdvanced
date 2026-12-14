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
 * Always-on-top floating Camera Viewer overlay on the Samsung DeX display.
 * Uses FLAG_NOT_FOCUSABLE so DeX keyboard/mouse focus in other apps is never disturbed,
 * and uses Core's `camera.preview` lease without blocking PhoneMirror's `overlay.window`.
 */
class CameraOverlayService : Service(), DisplayManager.DisplayListener {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var engine: CameraEngine
    private lateinit var prefs: CameraPreferences
    private lateinit var displayManager: DisplayManager
    private var windowManager: WindowManager? = null
    private var windowContext: Context? = null
    private var overlayRoot: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var viewportFrame: FrameLayout? = null
    private var previewView: CameraPreviewView? = null
    private var titleView: TextView? = null
    private var statusText: TextView? = null
    private var flipHButton: ImageButton? = null
    private var flipVButton: ImageButton? = null

    private var activeSurfaceTexture: SurfaceTexture? = null
    private var activeSurface: Surface? = null
    private var targetDisplayId = Display.INVALID_DISPLAY
    private var compactSize = true
    private var desiredLongEdgePx = 0

    private var currentSource: CameraSourceDescriptor? = null
    private var currentResolution = CameraResolution(1280, 720)
    private var userRotation = 0
    private var flipH = false
    private var flipV = false
    private var foregroundStarted = false
    private var sessionJob: Job? = null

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
            stopSelf()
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
            ?: engine.resolvePreferredSource(sources)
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
        val tasks = serviceScope.coroutineContext[Job]?.children?.toList().orEmpty()
        serviceScope.cancel()
        runCatching { displayManager.unregisterDisplayListener(this) }
        removeOverlayView()
        activeSurface = null
        activeSurfaceTexture = null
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
            updateViewportLayout()
            applyPreviewTransform()
        }
    }

    override fun onDisplayRemoved(displayId: Int) {
        if (displayId == targetDisplayId) {
            stopSelf()
        }
    }

    private fun loadSourceSettings(source: CameraSourceDescriptor) {
        currentSource = source
        currentResolution = engine.resolvePreferredResolution(source) ?: CameraResolution(1280, 720)
        userRotation = prefs.rotationDegrees(source.sourceId)
        flipH = prefs.flipHorizontal(source.sourceId, source.isFrontFacing)
        flipV = prefs.flipVertical(source.sourceId)
        prefs.setSelectedSourceId(source.sourceId)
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
        val winCtx = CorePlatform.overlayContext(this, display)
        windowContext = winCtx
        val wm = checkNotNull(winCtx.getSystemService(WindowManager::class.java))
        windowManager = wm

        compactSize = prefs.overlayCompact()
        val savedDp = prefs.overlayLongEdgeDp()
        if (savedDp > 0 && desiredLongEdgePx == 0) {
            desiredLongEdgePx = dp(winCtx, savedDp)
        }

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

        val header = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(winCtx, 32),
            )
        }

        val resizeGrip = headerIconButton(winCtx, R.drawable.ic_cam_corner_resize, R.string.cam_pip_drag_resize) {}
        var resizeStartRawX = 0f
        var resizeStartRawY = 0f
        var resizeStartW = 0
        var resizeStartH = 0
        resizeGrip.setOnTouchListener { _, event ->
            val frame = viewportFrame ?: return@setOnTouchListener false
            val oriented = orientedStreamSize()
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
                    desiredLongEdgePx = CameraGeometry.computeOverlayLongEdgeFromDrag(
                        contentWidth = oriented.width,
                        contentHeight = oriented.height,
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
                    prefs.saveOverlayLongEdgeDp((longPx / density).roundToInt())
                    true
                }
                else -> false
            }
        }
        header.addView(resizeGrip)

        val localizedStrings = AppLocales.localizedContext(this)
        val title = TextView(winCtx).apply {
            text = currentTitleText(localizedStrings)
            textSize = 12f
            setTextColor(Color.parseColor("#E6ECF8"))
            setPadding(dp(winCtx, 4), 0, dp(winCtx, 4), 0)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = title
        header.addView(title)

        header.addView(headerIconButton(winCtx, R.drawable.ic_cam_resize, R.string.cam_pip_resize) {
            compactSize = !compactSize
            val targetDp = if (compactSize) CameraGeometry.OVERLAY_COMPACT_DP else CameraGeometry.OVERLAY_LARGE_DP
            desiredLongEdgePx = dp(winCtx, targetDp)
            prefs.saveOverlayCompact(compactSize)
            prefs.saveOverlayLongEdgeDp(targetDp)
            updateViewportLayout()
        })
        header.addView(headerIconButton(winCtx, R.drawable.ic_cam_expand, R.string.cam_pip_expand) {
            expandToFullApp()
        })
        header.addView(headerIconButton(winCtx, R.drawable.ic_cam_close, R.string.cam_pip_close) {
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
                    lp.x = CameraGeometry.clampBottomRightOffset(startParamX - dx, w, metrics.widthPixels)
                    lp.y = CameraGeometry.clampBottomRightOffset(startParamY - dy, h, metrics.heightPixels)
                    runCatching { wm.updateViewLayout(container, lp) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.saveOverlayPosition(lp.x, lp.y)
                    true
                }
                else -> false
            }
        }
        container.addView(header)

        val preview = CameraPreviewView(
            context = winCtx,
            onSurfaceAvailable = { st, surface ->
                activeSurfaceTexture = st
                activeSurface = surface
                startCameraSession()
            },
            onSurfaceSizeChanged = { st ->
                st.setDefaultBufferSize(currentResolution.width, currentResolution.height)
                applyPreviewTransform()
            },
            onFrameRendered = {
                statusText?.visibility = View.GONE
            },
            onSurfaceDestroyed = {
                activeSurface = null
                activeSurfaceTexture = null
                sessionJob?.cancel()
                serviceScope.launch { engine.stopIfOwner(CameraOwnerMode.OVERLAY) }
            },
            onHostDisplayChanged = { _, _ -> },
        )
        previewView = preview
        preview.setBackgroundColor(Color.parseColor("#0A0E17"))

        val frame = FrameLayout(winCtx)
        frame.addView(preview, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        val overlayStatus = TextView(winCtx).apply {
            text = localizedStrings.getString(
                R.string.cam_status_starting,
                currentSource?.localizedTitle(localizedStrings).orEmpty(),
            )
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
        container.addView(frame, LinearLayout.LayoutParams(dp(winCtx, 220), dp(winCtx, 360)))

        val controlBar = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(winCtx, 36),
            )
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
        container.addView(controlBar)

        val margin = dp(winCtx, 16)
        // Offset slightly if PhoneMirror already owns the default bottom-right spot and no position was saved yet.
        val defaultX = if (!prefs.hasOverlayPosition() &&
            CoreServices.resources().ownerOf(ResourceCatalog.OVERLAY_WINDOW) != null
        ) {
            dp(winCtx, 280)
        } else {
            margin
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = prefs.overlayOffsetX(defaultX)
            y = prefs.overlayOffsetY(margin)
        }

        overlayRoot = container
        overlayParams = params
        wm.addView(container, params)
        updateHeaderAndTransform()
        updateViewportLayout()
        observeEngineErrors()
    }

    private fun observeEngineErrors() {
        serviceScope.launch {
            engine.state.collect { state ->
                if (state.owner == CameraOwnerMode.NONE && state.status == CameraStreamStatus.ERROR && state.error != null) {
                    val strings = AppLocales.localizedContext(this@CameraOverlayService)
                    statusText?.apply {
                        text = formatCameraError(strings, state.error)
                        visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun startCameraSession() {
        val source = currentSource ?: return
        val st = activeSurfaceTexture ?: return
        val surface = activeSurface ?: return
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
        updateViewportLayout()
        startCameraSession()
    }

    private fun rotateNext() {
        val source = currentSource ?: return
        userRotation = CameraGeometry.nextRotation(userRotation)
        prefs.saveRotationDegrees(source.sourceId, userRotation)
        updateHeaderAndTransform()
        updateViewportLayout()
    }

    private fun toggleFlipH() {
        val source = currentSource ?: return
        flipH = !flipH
        prefs.saveFlipHorizontal(source.sourceId, flipH)
        updateHeaderAndTransform()
    }

    private fun toggleFlipV() {
        val source = currentSource ?: return
        flipV = !flipV
        prefs.saveFlipVertical(source.sourceId, flipV)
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
        )
    }

    private fun updateHeaderAndTransform() {
        val strings = AppLocales.localizedContext(this)
        titleView?.text = currentTitleText(strings)
        flipHButton?.setColorFilter(Color.parseColor(if (flipH) "#60A5FA" else "#E6ECF8"))
        flipVButton?.setColorFilter(Color.parseColor(if (flipV) "#60A5FA" else "#E6ECF8"))
        applyPreviewTransform()
    }

    private fun currentTitleText(strings: Context): String {
        val sourceName = currentSource?.localizedTitle(strings) ?: "Camera"
        return strings.getString(R.string.cam_pip_title, sourceName)
    }

    private fun updateViewportLayout() {
        val ctx = windowContext ?: return
        val frame = viewportFrame ?: return
        val metrics = currentDisplayMetrics(ctx)
        val chromeW = dp(ctx, 16)
        val chromeH = dp(ctx, 84)
        val maxAvailW = (metrics.widthPixels * 0.85f).roundToInt() - chromeW
        val maxAvailH = (metrics.heightPixels * 0.85f).roundToInt() - chromeH
        val defaultDp = if (compactSize) CameraGeometry.OVERLAY_COMPACT_DP else CameraGeometry.OVERLAY_LARGE_DP
        val targetLong = if (desiredLongEdgePx > 0) desiredLongEdgePx else dp(ctx, defaultDp)
        val minShort = dp(ctx, 140)
        val oriented = orientedStreamSize()
        val viewport = CameraGeometry.computeOverlayViewportByLongEdge(
            contentWidth = oriented.width,
            contentHeight = oriented.height,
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
        }
        val root = overlayRoot
        val params = overlayParams
        if (root != null && params != null) {
            val estTotalW = viewport.width + chromeW
            val estTotalH = viewport.height + chromeH
            params.x = CameraGeometry.clampBottomRightOffset(params.x, estTotalW, metrics.widthPixels)
            params.y = CameraGeometry.clampBottomRightOffset(params.y, estTotalH, metrics.heightPixels)
            runCatching { windowManager?.updateViewLayout(root, params) }
        }
    }

    private fun expandToFullApp() {
        val displayId = targetDisplayId
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(CameraPanel.OPEN_PAGE, true)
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
        previewView?.releaseResources()
        val root = overlayRoot ?: return
        overlayRoot = null
        overlayParams = null
        viewportFrame = null
        previewView = null
        titleView = null
        statusText = null
        flipHButton = null
        flipVButton = null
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
            activeService?.stopSelf()
            context.stopService(Intent(context, CameraOverlayService::class.java))
        }
    }
}

internal fun formatCameraError(context: Context, error: CameraErrorInfo): String = when (error.code) {
    CameraErrorCode.PERMISSION_DENIED -> context.getString(R.string.cam_err_permission)
    CameraErrorCode.CAMERA_IN_USE -> context.getString(R.string.cam_err_in_use)
    CameraErrorCode.MAX_CAMERAS_IN_USE -> context.getString(R.string.cam_err_max_cameras)
    CameraErrorCode.CAMERA_DISABLED -> context.getString(R.string.cam_err_disabled)
    CameraErrorCode.DISCONNECTED -> context.getString(R.string.cam_err_disconnected)
    CameraErrorCode.NO_CAMERA -> context.getString(R.string.cam_err_no_camera)
    CameraErrorCode.RESOURCE_CONFLICT -> context.getString(R.string.cam_err_resource_conflict)
    CameraErrorCode.OPEN_FAILED -> context.getString(
        R.string.cam_err_open_failed,
        error.detail?.takeIf { it.isNotBlank() } ?: error.code.name,
    )
}
