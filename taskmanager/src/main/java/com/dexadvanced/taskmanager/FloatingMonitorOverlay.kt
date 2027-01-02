package com.dexadvanced.taskmanager

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * In-process floating performance monitor overlay using Android `WindowManager.TYPE_APPLICATION_OVERLAY`.
 *
 * Reuses the immutable Base's existing `SYSTEM_ALERT_WINDOW` and `POST_NOTIFICATIONS` permissions so no
 * module manifest change or Base upgrade is required. Subscribes directly to `TaskManagerController.uiState`
 * (zero duplicate polling) and stops monitoring if closed while the main UI is hidden.
 */
object FloatingMonitorOverlay {
    private const val CHANNEL_ID = "taskmanager_overlay"
    private const val NOTIF_ID = 42_099

    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var displayManager: DisplayManager? = null
    private var rootView: LinearLayout? = null
    private var headerView: LinearLayout? = null
    private var titleView: TextView? = null
    private var rowsContainer: LinearLayout? = null
    private var pinBtn: ImageButton? = null
    private var compactBtn: ImageButton? = null
    private var resizeHandle: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var collectJob: Job? = null
    private var currentPrefs: OverlayPreferences = OverlayPreferences()
    private var currentDark: Boolean = true
    private var displayListener: DisplayManager.DisplayListener? = null
    private var configCallbacks: ComponentCallbacks? = null

    private val metricViews = LinkedHashMap<OverlayMetric, MetricRowHolder>()

    private data class MetricRowHolder(
        val container: LinearLayout,
        val labelView: TextView,
        val bar: ProgressBar?,
        val valueView: TextView,
    )

    fun isShowing(): Boolean = rootView != null

    fun show(context: Context, dark: Boolean = isSystemDark(context)): Boolean {
        val app = context.applicationContext ?: context
        if (!Settings.canDrawOverlays(app)) {
            TaskManagerController.refreshOverlayPermission(app)
            return false
        }
        mainHandler.post {
            showOnMain(app, dark)
        }
        return true
    }

    fun close(context: Context) {
        val app = context.applicationContext ?: context
        mainHandler.post {
            removeOnMain(app)
        }
    }

    fun onPrefsChanged(context: Context, prefs: OverlayPreferences) {
        val app = context.applicationContext ?: context
        mainHandler.post {
            currentPrefs = prefs
            val root = rootView ?: return@post
            root.alpha = prefs.opacity.coerceIn(0.45f, 1.0f)
            updateHeaderIcons()
            rebuildMetricRows(app)
            val params = layoutParams ?: return@post
            params.width = dp(app, prefs.widthDp.coerceIn(180, 420))
            clampParamsToDisplay(app, params)
            runCatching { windowManager?.updateViewLayout(root, params) }
            resizeHandle?.visibility = if (prefs.pinned || prefs.compactMode) View.GONE else View.VISIBLE
            renderState(app, TaskManagerController.uiState.value)
        }
    }

    fun setTheme(dark: Boolean) {
        mainHandler.post {
            val app = appContext ?: return@post
            if (currentDark == dark && rootView != null) return@post
            currentDark = dark
            if (rootView != null) {
                applyThemeColors(app)
                rebuildMetricRows(app)
                renderState(app, TaskManagerController.uiState.value)
            }
        }
    }

    private fun showOnMain(app: Context, dark: Boolean) {
        appContext = app
        currentDark = dark
        currentPrefs = TaskManagerPrefs.loadOverlayPrefs(app)
        if (rootView != null) {
            applyThemeColors(app)
            rebuildMetricRows(app)
            renderState(app, TaskManagerController.uiState.value)
            TaskManagerController.setOverlayVisible(app, true)
            return
        }

        val wm = app.getSystemService(WindowManager::class.java) ?: return
        windowManager = wm
        displayManager = app.getSystemService(DisplayManager::class.java)

        val root = buildOverlayView(app)
        val lp = WindowManager.LayoutParams(
            dp(app, currentPrefs.widthDp.coerceIn(180, 420)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val key = displayKey(app)
            val saved = TaskManagerPrefs.loadOverlayPosition(app, key)
            x = saved?.first ?: dp(app, 16)
            y = saved?.second ?: dp(app, 120)
        }
        clampParamsToDisplay(app, lp)

        val added = runCatching { wm.addView(root, lp) }.isSuccess
        if (!added) {
            rootView = null
            layoutParams = null
            TaskManagerController.setOverlayVisible(app, false)
            return
        }
        rootView = root
        layoutParams = lp
        registerDisplayAndConfigListeners(app)
        postOngoingNotification(app)
        TaskManagerController.setOverlayVisible(app, true)

        collectJob?.cancel()
        collectJob = uiScope.launch {
            TaskManagerController.uiState.collect { state ->
                if (rootView != null) {
                    renderState(app, state)
                }
            }
        }
    }

    private fun removeOnMain(app: Context) {
        collectJob?.cancel(); collectJob = null
        unregisterDisplayAndConfigListeners()
        val view = rootView
        rootView = null
        layoutParams = null
        metricViews.clear()
        if (view != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        cancelOngoingNotification(app)
        TaskManagerController.setOverlayVisible(app, false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildOverlayView(app: Context): LinearLayout {
        val root = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            alpha = currentPrefs.opacity.coerceIn(0.45f, 1.0f)
            setPadding(dp(app, 10), dp(app, 8), dp(app, 10), dp(app, 8))
            elevation = dp(app, 8).toFloat()
        }

        val header = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val title = TextView(app).apply {
            text = app.getString(R.string.tm_overlay_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = title
        header.addView(title)

        val pin = makeHeaderButton(app, R.drawable.ic_tm_pin, app.getString(R.string.tm_overlay_pin)) {
            val next = currentPrefs.copy(pinned = !currentPrefs.pinned)
            TaskManagerController.updateOverlayPrefs(app, next)
        }
        pinBtn = pin
        header.addView(pin)

        val compact = makeHeaderButton(app, R.drawable.ic_tm_collapse, app.getString(R.string.tm_overlay_compact)) {
            val next = currentPrefs.copy(compactMode = !currentPrefs.compactMode)
            TaskManagerController.updateOverlayPrefs(app, next)
        }
        compactBtn = compact
        header.addView(compact)

        val openBtn = makeHeaderButton(app, R.drawable.ic_tm_expand, app.getString(R.string.tm_overlay_open_full)) {
            openMainApp(app)
        }
        header.addView(openBtn)

        val closeBtn = makeHeaderButton(app, R.drawable.ic_tm_close, app.getString(R.string.tm_action_close)) {
            removeOnMain(app)
        }
        header.addView(closeBtn)

        // Touch & mouse drag on header bar when not pinned.
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        header.setOnTouchListener { _, ev ->
            if (currentPrefs.pinned) return@setOnTouchListener false
            val lp = layoutParams ?: return@setOnTouchListener false
            val r = rootView ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (ev.rawX - startRawX).roundToInt()
                    lp.y = startY + (ev.rawY - startRawY).roundToInt()
                    clampParamsToDisplay(app, lp)
                    runCatching { windowManager?.updateViewLayout(r, lp) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    TaskManagerPrefs.saveOverlayPosition(app, displayKey(app), lp.x, lp.y)
                    true
                }
                else -> false
            }
        }

        headerView = header
        root.addView(header)

        val divider = View(app).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(app, 1),
            ).apply {
                topMargin = dp(app, 4)
                bottomMargin = dp(app, 6)
            }
            tag = "divider"
        }
        root.addView(divider)

        val rows = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        rowsContainer = rows
        root.addView(rows)

        // Subtle bottom-right resize handle (hidden when pinned or compact).
        val handleRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(app, 2) }
        }
        val handle = View(app).apply {
            layoutParams = LinearLayout.LayoutParams(dp(app, 28), dp(app, 6))
            visibility = if (currentPrefs.pinned || currentPrefs.compactMode) View.GONE else View.VISIBLE
            contentDescription = app.getString(R.string.tm_overlay_resize)
            var dragStartX = 0f
            var initialWidthPx = 0
            setOnTouchListener { _, ev ->
                if (currentPrefs.pinned) return@setOnTouchListener false
                val lp = this@FloatingMonitorOverlay.layoutParams ?: return@setOnTouchListener false
                val r = rootView ?: return@setOnTouchListener false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartX = ev.rawX
                        initialWidthPx = lp.width
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val minW = dp(app, 180)
                        val maxW = dp(app, 420)
                        lp.width = (initialWidthPx + (ev.rawX - dragStartX).roundToInt()).coerceIn(minW, maxW)
                        clampParamsToDisplay(app, lp)
                        runCatching { windowManager?.updateViewLayout(r, lp) }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val density = app.resources.displayMetrics.density.coerceAtLeast(1f)
                        val nextDp = (lp.width / density).roundToInt().coerceIn(180, 420)
                        val next = currentPrefs.copy(widthDp = nextDp)
                        currentPrefs = next
                        TaskManagerPrefs.saveOverlayPrefs(app, next)
                        TaskManagerController.updateOverlayPrefs(app, next)
                        true
                    }
                    else -> false
                }
            }
        }
        resizeHandle = handle
        handleRow.addView(handle)
        root.addView(handleRow)

        rootView = root
        applyThemeColors(app)
        updateHeaderIcons()
        rebuildMetricRows(app)
        return root
    }

    private fun makeHeaderButton(app: Context, iconRes: Int, desc: String, onClick: () -> Unit): ImageButton =
        ImageButton(app).apply {
            setImageResource(iconRes)
            contentDescription = desc
            background = null
            setPadding(dp(app, 4), dp(app, 4), dp(app, 4), dp(app, 4))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(app, 24), dp(app, 24)).apply {
                marginStart = dp(app, 2)
            }
            setOnClickListener { onClick() }
        }

    private fun applyThemeColors(app: Context) {
        val root = rootView ?: return
        val bg = if (currentDark) Color.parseColor("#181C24") else Color.parseColor("#FFFFFF")
        val stroke = if (currentDark) Color.parseColor("#334155") else Color.parseColor("#CBD5E1")
        val onSurface = if (currentDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (currentDark) Color.parseColor("#94A3B8") else Color.parseColor("#64748B")
        root.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(app, 14).toFloat()
            setColor(bg)
            setStroke(dp(app, 1), stroke)
        }
        titleView?.setTextColor(onSurface)
        root.findViewWithTag<View>("divider")?.setBackgroundColor(stroke)
        resizeHandle?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(app, 3).toFloat()
            setColor(muted)
        }
        val header = headerView ?: return
        for (i in 0 until header.childCount) {
            val child = header.getChildAt(i)
            if (child is ImageButton) child.setColorFilter(muted)
        }
        updateHeaderIcons()
    }

    private fun updateHeaderIcons() {
        val activeTint = if (currentDark) Color.parseColor("#60A5FA") else Color.parseColor("#2563EB")
        val muted = if (currentDark) Color.parseColor("#94A3B8") else Color.parseColor("#64748B")
        pinBtn?.setColorFilter(if (currentPrefs.pinned) activeTint else muted)
        compactBtn?.setImageResource(if (currentPrefs.compactMode) R.drawable.ic_tm_expand else R.drawable.ic_tm_collapse)
    }

    private fun rebuildMetricRows(app: Context) {
        val container = rowsContainer ?: return
        container.removeAllViews()
        metricViews.clear()
        val activeMetrics = if (currentPrefs.compactMode) OverlayPreferences.COMPACT_METRICS else currentPrefs.metrics
        val onSurface = if (currentDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (currentDark) Color.parseColor("#CBD5E1") else Color.parseColor("#475569")

        val order = OverlayMetric.entries.filter { it in activeMetrics }
        for (metric in order) {
            val hasBar = metric == OverlayMetric.CPU || metric == OverlayMetric.RAM ||
                metric == OverlayMetric.ZRAM || metric == OverlayMetric.GPU
            val row = LinearLayout(app).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(app, 4) }
            }
            val label = TextView(app).apply {
                text = metricLabel(app, metric)
                setTextColor(muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    if (hasBar) dp(app, 52) else 0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    if (hasBar) 0f else 1f,
                )
            }
            row.addView(label)

            val bar = if (hasBar) {
                ProgressBar(app, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = 0
                    val barColor = metricAccent(metric)
                    progressTintList = android.content.res.ColorStateList.valueOf(barColor)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(
                        if (currentDark) Color.parseColor("#334155") else Color.parseColor("#E2E8F0"),
                    )
                    layoutParams = LinearLayout.LayoutParams(0, dp(app, 5), 1f).apply {
                        marginStart = dp(app, 4)
                        marginEnd = dp(app, 6)
                    }
                }.also { row.addView(it) }
            } else null

            val value = TextView(app).apply {
                text = TaskFormat.DASH
                setTextColor(onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                gravity = Gravity.END
            }
            row.addView(value)
            container.addView(row)
            metricViews[metric] = MetricRowHolder(row, label, bar, value)
        }
    }

    private fun renderState(app: Context, state: TaskManagerUiState) {
        val baseTitle = app.getString(R.string.tm_overlay_title)
        titleView?.text = when {
            state.isPaused -> "$baseTitle · ${app.getString(R.string.tm_paused_short)}"
            state.shizukuReady && (state.connectionState == BinderConnectionState.RECOVERING ||
                state.connectionState == BinderConnectionState.VERIFYING ||
                state.connectionState == BinderConnectionState.BACKOFF) ->
                "$baseTitle · ${app.getString(R.string.tm_conn_reconnecting_short)}"
            else -> baseTitle
        }

        for ((metric, holder) in metricViews) {
            val (text, pct) = when (metric) {
                OverlayMetric.CPU -> TaskFormat.percent(state.cpu.usagePercent, 0) to state.cpu.usagePercent
                OverlayMetric.CPU_FREQ -> TaskFormat.mhz(state.cpu.currentFreqMhz) to null
                OverlayMetric.RAM -> TaskFormat.percent(state.ram.usagePercent, 0) to state.ram.usagePercent
                OverlayMetric.ZRAM -> (if (state.zram.available) TaskFormat.percent(state.zram.usagePercent, 0) else TaskFormat.DASH) to state.zram.usagePercent
                OverlayMetric.GPU -> (if (state.gpu.available) TaskFormat.percent(state.gpu.usagePercent, 0) else TaskFormat.DASH) to state.gpu.usagePercent
                OverlayMetric.STORAGE_IO -> "R ${shortBytesRate(state.storage.readBytesPerSec)} / W ${shortBytesRate(state.storage.writeBytesPerSec)}" to null
                OverlayMetric.NETWORK_RATE -> "↓ ${TaskFormat.speedMbps(state.network.downloadBytesPerSec)} ↑ ${TaskFormat.speedMbps(state.network.uploadBytesPerSec)}" to null
                OverlayMetric.BATTERY_POWER -> TaskFormat.watts(state.battery.signedPowerWatts, showSign = true) to null
                OverlayMetric.CPU_TEMP -> TaskFormat.temperatureC(state.cpu.temperatureC) to null
                OverlayMetric.GPU_TEMP -> TaskFormat.temperatureC(state.gpu.temperatureC) to null
                OverlayMetric.BATTERY_TEMP -> TaskFormat.temperatureC(state.battery.temperatureC) to null
                OverlayMetric.BATTERY_LEVEL -> (state.battery.percent?.let { "$it%" } ?: TaskFormat.DASH) to null
                OverlayMetric.UPTIME -> (if (state.uptimeMs > 0L) TaskFormat.duration(state.uptimeMs) else TaskFormat.DASH) to null
            }
            holder.valueView.text = text
            holder.bar?.progress = (pct?.coerceIn(0.0, 100.0)?.roundToInt() ?: 0)
        }
    }

    private fun shortBytesRate(bps: Double?): String {
        val v = bps?.takeIf { it.isFinite() && it >= 0.0 } ?: return TaskFormat.DASH
        return when {
            v >= 1_048_576.0 -> String.format(java.util.Locale.US, "%.0fM", v / 1_048_576.0)
            v >= 1024.0 -> String.format(java.util.Locale.US, "%.0fK", v / 1024.0)
            else -> String.format(java.util.Locale.US, "%.0fB", v)
        }
    }

    private fun metricAccent(metric: OverlayMetric): Int = when (metric) {
        OverlayMetric.CPU, OverlayMetric.CPU_FREQ, OverlayMetric.CPU_TEMP ->
            if (currentDark) Color.parseColor("#60A5FA") else Color.parseColor("#2563EB")
        OverlayMetric.RAM, OverlayMetric.ZRAM ->
            if (currentDark) Color.parseColor("#38BDF8") else Color.parseColor("#0284C7")
        OverlayMetric.GPU, OverlayMetric.GPU_TEMP ->
            if (currentDark) Color.parseColor("#C084FC") else Color.parseColor("#7C3AED")
        OverlayMetric.STORAGE_IO ->
            if (currentDark) Color.parseColor("#4ADE80") else Color.parseColor("#15803D")
        OverlayMetric.NETWORK_RATE ->
            if (currentDark) Color.parseColor("#FBBF24") else Color.parseColor("#D97706")
        else ->
            if (currentDark) Color.parseColor("#60A5FA") else Color.parseColor("#2563EB")
    }

    private fun metricLabel(app: Context, metric: OverlayMetric): String = when (metric) {
        OverlayMetric.CPU -> "CPU"
        OverlayMetric.CPU_FREQ -> app.getString(R.string.tm_overlay_m_cpu_freq)
        OverlayMetric.RAM -> "RAM"
        OverlayMetric.ZRAM -> "ZRAM"
        OverlayMetric.GPU -> "GPU"
        OverlayMetric.STORAGE_IO -> app.getString(R.string.tm_perf_storage_title)
        OverlayMetric.NETWORK_RATE -> app.getString(R.string.tm_perf_network_title)
        OverlayMetric.BATTERY_POWER -> app.getString(R.string.tm_overlay_m_power)
        OverlayMetric.CPU_TEMP -> app.getString(R.string.tm_alert_cpu_temp)
        OverlayMetric.GPU_TEMP -> app.getString(R.string.tm_alert_gpu_temp)
        OverlayMetric.BATTERY_TEMP -> app.getString(R.string.tm_alert_bat_temp)
        OverlayMetric.BATTERY_LEVEL -> app.getString(R.string.tm_overlay_m_bat_level)
        OverlayMetric.UPTIME -> app.getString(R.string.tm_uptime_label)
    }

    private fun openMainApp(app: Context) {
        val intent = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { app.startActivity(intent) }
    }

    private fun registerDisplayAndConfigListeners(app: Context) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = reClamp(app)
            override fun onDisplayRemoved(displayId: Int) = reClamp(app)
            override fun onDisplayChanged(displayId: Int) = reClamp(app)
        }
        displayListener = listener
        runCatching { displayManager?.registerDisplayListener(listener, mainHandler) }

        val cb = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) = reClamp(app)
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        }
        configCallbacks = cb
        runCatching { app.registerComponentCallbacks(cb) }
    }

    private fun unregisterDisplayAndConfigListeners() {
        displayListener?.let { runCatching { displayManager?.unregisterDisplayListener(it) } }
        displayListener = null
        configCallbacks?.let { runCatching { appContext?.unregisterComponentCallbacks(it) } }
        configCallbacks = null
    }

    private fun reClamp(app: Context) {
        val lp = layoutParams ?: return
        val r = rootView ?: return
        clampParamsToDisplay(app, lp)
        runCatching { windowManager?.updateViewLayout(r, lp) }
    }

    private fun clampParamsToDisplay(app: Context, lp: WindowManager.LayoutParams) {
        val dm = app.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(320)
        val screenH = dm.heightPixels.coerceAtLeast(320)
        val maxW = (screenW - dp(app, 16)).coerceAtLeast(dp(app, 180))
        if (lp.width > maxW) lp.width = maxW
        val margin = dp(app, 8)
        lp.x = lp.x.coerceIn(margin, (screenW - lp.width - margin).coerceAtLeast(margin))
        val approxH = dp(app, if (currentPrefs.compactMode) 140 else 220)
        lp.y = lp.y.coerceIn(margin, (screenH - approxH).coerceAtLeast(margin))
    }

    private fun displayKey(app: Context): String {
        val dm = app.resources.displayMetrics
        val displayId = if (Build.VERSION.SDK_INT >= 30) {
            runCatching { app.display?.displayId ?: 0 }.getOrDefault(0)
        } else 0
        return "${displayId}_${dm.widthPixels}x${dm.heightPixels}"
    }

    private fun postOngoingNotification(app: Context) {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        app.getString(R.string.tm_overlay_notif_channel),
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                )
            }
            val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pi = launch?.let {
                PendingIntent.getActivity(app, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            val notif = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_taskmanager)
                .setContentTitle(app.getString(R.string.tm_overlay_notif_title))
                .setContentText(app.getString(R.string.tm_overlay_notif_body))
                .setOngoing(true)
                .apply { if (pi != null) setContentIntent(pi) }
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }

    private fun cancelOngoingNotification(app: Context) {
        runCatching {
            app.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
    }

    private fun isSystemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).roundToInt()
}
