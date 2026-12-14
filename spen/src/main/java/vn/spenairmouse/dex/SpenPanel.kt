package vn.spenairmouse.dex

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.dexadvanced.notifications.HoverTooltips
import java.text.NumberFormat
import kotlinx.coroutines.launch

internal class SpenPanel(private val host: ComponentActivity, restoredScroll: Int) {
    private val spenHardwareAvailable by lazy { host.hasSpenHardware() }
    private val main = Handler(Looper.getMainLooper())
    private val settings = MouseSettings(host)
    private lateinit var panelContext: Context
    private var panelAccent = 0
    private var panelOnAccent = 0
    private lateinit var start: Button
    private lateinit var autoPen: Switch
    private lateinit var autoPenStatus: TextView
    private lateinit var penStatus: TextView
    private var rendering = false
    private var page: ScrollView? = null
    private var pageScroll = restoredScroll
    private var started = false
    private var attached = false
    private var updateSensitivity: (() -> Unit)? = null
    private var automaticAfterSettings: Boolean? = null
    // A split can be installed while the host is resumed, so register without
    // binding to a lifecycle owner's pre-STARTED phase and unregister on destroy.
    private val manualPermissions = host.activityResultRegistry.register(
        "lab.spen.manualPermissions", ActivityResultContracts.RequestMultiplePermissions(),
    ) { startSession() }
    private val automaticPermissions = host.activityResultRegistry.register(
        "lab.spen.automaticPermissions", ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        host.startPenWatcher()
        renderState()
    }
    private val nearbySettings = host.activityResultRegistry.register(
        "lab.spen.nearbySettings", ActivityResultContracts.StartActivityForResult(),
    ) {
        val automatic = automaticAfterSettings ?: return@register
        automaticAfterSettings = null
        host.lifecycleScope.launch {
            host.lifecycle.withResumed {
                if (attached && host.hasPenPermission()) prepareSession(automatic)
                else renderState()
            }
        }
    }
    private val refresh = object : Runnable {
        override fun run() {
            renderState()
            main.postDelayed(this, 650)
        }
    }

    fun createView(
        context: Context, dark: Boolean, accent: Int, onAccent: Int,
    ): View {
        page?.let(::releaseView)
        panelAccent = accent
        panelOnAccent = onAccent
        val config = Configuration(context.resources.configuration)
        val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        panelContext = ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme)
        val (scroll, content) = scrollingPage()
        page = scroll
        val restoredScroll = pageScroll
        scroll.post { scroll.scrollTo(0, restoredScroll) }
        scroll.setOnScrollChangeListener { _, _, y, _, _ -> if (page === scroll) pageScroll = y }
        scroll.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (view !== page) return
                attached = true
                updateVisibility()
            }

            override fun onViewDetachedFromWindow(view: View) {
                if (view !== page) return
                attached = false
                updateVisibility()
            }
        })
        val hero = horizontal()
        hero.gravity = Gravity.CENTER_VERTICAL
        val icon = ImageView(panelContext).apply { setImageResource(R.drawable.ic_pointer) }
        hero.addView(icon, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(14) })
        val title = column()
        title.addView(label(getString(R.string.spen_feature_name), 26, true))
        title.addView(label(getString(R.string.spen_subtitle), 14, muted = true))
        hero.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(hero, item(bottom = 18))

        val session = card(content, getString(R.string.spen_connection))
        penStatus = label("", 14)
        HoverTooltips.bind(penStatus, getString(R.string.tip_spen_status))
        session.addView(penStatus, item(top = 8, bottom = 8))
        start = action(getString(R.string.spen_enable), primary = true) {
            toggleSpenSession()
        }
        HoverTooltips.bind(start, getString(R.string.tip_spen_toggle))
        start.id = R.id.spen_tour_start_button
        session.addView(start, item(top = 4))
        autoPen = toggle(getString(R.string.spen_auto), settings.autoPenSession) { enabled ->
            if (!rendering) {
                settings.prefs.edit().putBoolean("autoPenSession", enabled).apply()
                if (enabled) prepareSession(automatic = true)
                renderState()
            }
        }
        HoverTooltips.bind(autoPen, getString(R.string.tip_spen_auto))
        session.addView(autoPen, item(top = 6))
        autoPenStatus = label("", 14, muted = true)
        session.addView(autoPenStatus, item(top = 4))
        val controls = card(content, getString(R.string.spen_sensitivity))
        sensitivitySlider(controls)

        renderState()
        return scroll
    }

    fun releaseView(view: View) {
        if (view !== page) return
        pageScroll = page?.scrollY ?: pageScroll
        page = null
        attached = false
        updateSensitivity = null
        updateVisibility()
    }

    fun scrollPosition(): Int = page?.scrollY ?: pageScroll

    private fun toggleSpenSession() {
        if (!spenHardwareAvailable) return
        if (SessionState.running) MouseSessionService.instance?.stopActiveSession()
        else prepareSession()
    }

    fun setHostStarted(value: Boolean) {
        if (started == value) return
        started = value
        SessionState.visibility(host, value)
        if (value) MouseSessionService.instance?.panelStarted(host)
        updateVisibility()
    }

    private fun updateVisibility() {
        main.removeCallbacks(refresh)
        if (!started || !attached || !spenHardwareAvailable) return
        main.post(refresh)
    }

    fun destroy() {
        setHostStarted(false)
        page?.let(::releaseView)
        MouseSessionService.instance?.panelDestroyed(host)
        manualPermissions.unregister()
        automaticPermissions.unregister()
        nearbySettings.unregister()
    }

    private fun prepareSession(automatic: Boolean = false) {
        val missingNearby = !host.hasPenPermission()
        val nearby = Manifest.permission.BLUETOOTH_CONNECT
        if (missingNearby && host.shouldShowRequestPermissionRationale(nearby)) {
            AlertDialog.Builder(host)
                .setMessage(R.string.spen_nearby)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ -> requestSessionPermissions(automatic) }
                .show()
        } else if (missingNearby && settings.prefs.getBoolean("nearbyPermissionAsked", false)) {
            automaticAfterSettings = automatic
            runCatching {
                nearbySettings.launch(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", host.packageName, null)),
                )
            }.onFailure {
                automaticAfterSettings = null
                SessionState.pen = getString(R.string.spen_nearby)
                renderState()
            }
        } else {
            requestSessionPermissions(automatic)
        }
    }

    private fun requestSessionPermissions(automatic: Boolean) {
        val needed = mutableListOf<String>()
        if (!host.hasPenPermission()) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            settings.prefs.edit().putBoolean("nearbyPermissionAsked", true).apply()
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !settings.prefs.getBoolean("notificationAsked", false)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
            settings.prefs.edit().putBoolean("notificationAsked", true).apply()
        }
        if (needed.isEmpty()) {
            if (automatic) host.startPenWatcher() else startSession()
        } else {
            val request = if (automatic) automaticPermissions else manualPermissions
            request.launch(needed.toTypedArray())
        }
    }

    private fun startSession() {
        if (!spenHardwareAvailable) return
        if (!host.hasPenPermission()) {
            SessionState.pen = getString(R.string.spen_nearby)
            renderState()
            return
        }
        val selected = Backend.entries.getOrNull(settings.prefs.getInt("backend", 0)) ?: Backend.AUTO
        try {
            host.startForegroundService(
                Intent(host, MouseSessionService::class.java)
                    .setAction(MouseSessionService.ACTION_START)
                    .putExtra(MouseSessionService.EXTRA_BACKEND, selected.name)
            )
        } catch (failure: Exception) {
            SessionState.backend = getString(R.string.spen_start_failed, failure.message.orEmpty())
        }
        renderState()
    }

    private fun renderState() {
        if (page == null || !::start.isInitialized) return
        rendering = true
        updateSensitivity?.invoke()
        start.text = if (SessionState.running) getString(R.string.spen_disable) else getString(R.string.spen_enable)
        start.isEnabled = spenHardwareAvailable && SpenSource.packaged()
        autoPen.isEnabled = start.isEnabled
        autoPen.isChecked = settings.autoPenSession
        autoPenStatus.visibility = if (start.isEnabled && settings.autoPenSession) View.VISIBLE else View.GONE
        autoPenStatus.setIfChanged(if (!host.hasPenPermission()) {
            getString(R.string.spen_auto_nearby)
        } else SessionState.autoPenStatus)
        penStatus.setIfChanged(when {
            !SpenSource.packaged() -> getString(R.string.spen_panel_missing_sdk)
            !spenHardwareAvailable -> getString(R.string.spen_framework_unsupported)
            !host.hasPenPermission() -> getString(R.string.spen_nearby)
            SessionState.penPowerMode == PenPowerMode.LIGHT_STANDBY -> getString(R.string.spen_light_standby)
            SessionState.penPowerMode == PenPowerMode.DEEP_STANDBY -> getString(R.string.spen_deep_standby)
            else -> SessionState.pen
        })
        rendering = false
    }

    private fun sensitivitySlider(section: LinearLayout) {
        val name = label("", 14, true)
        section.addView(name, item(top = 10))
        val slider = SeekBar(panelContext).apply {
            contentDescription = getString(R.string.spen_sensitivity)
            HoverTooltips.bind(this, getString(R.string.tip_spen_sensitivity))
            min = SPEN_SENSITIVITY_RANGE.first
            max = SPEN_SENSITIVITY_RANGE.last
            progress = settings.sensitivityPercent
            minimumHeight = dp(48)
        }
        val format = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }
        fun showMultiplier(percent: Int) {
            val multiplier = "×${format.format(percent / 100.0)}"
            name.text = getString(R.string.spen_sensitivity_value, multiplier)
            slider.stateDescription = multiplier
        }
        showMultiplier(slider.progress)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                showMultiplier(value)
                if (fromUser) settings.prefs.edit().putInt("sensitivity", value).apply()
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        section.addView(slider)
        updateSensitivity = {
            val latest = settings.sensitivityPercent
            if (slider.progress != latest) slider.progress = latest
        }
    }

    private fun color(id: Int): Int = when (id) {
        R.color.accent -> panelAccent
        R.color.on_accent -> panelOnAccent
        else -> panelContext.getColor(id)
    }
    private fun scrollingPage(): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(panelContext).apply { isFillViewport = true; clipToPadding = false }
        val frame = FrameLayout(panelContext)
        val content = column().apply { setPadding(dp(20), dp(18), dp(20), dp(28)) }
        frame.addView(content, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        frame.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left == oldRight - oldLeft) return@addOnLayoutChangeListener
            val desired = (right - left).coerceAtMost(dp(780))
            if (content.layoutParams.width != desired) {
                content.layoutParams = (content.layoutParams as FrameLayout.LayoutParams).apply { width = desired }
            }
        }
        scroll.addView(frame)
        return scroll to content
    }

    private fun column() = LinearLayout(panelContext).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontal() = LinearLayout(panelContext).apply { orientation = LinearLayout.HORIZONTAL }

    private fun card(parent: LinearLayout, title: String): LinearLayout = column().apply {
        setPadding(dp(16), dp(13), dp(16), dp(15))
        background = rounded(R.color.panel, 18, addStroke = true)
        addView(label(title, 19, true))
        parent.addView(this, item(bottom = 14))
    }

    private fun action(title: String, primary: Boolean = false, click: () -> Unit): Button =
        Button(panelContext).apply {
            text = title
            isAllCaps = false
            minimumHeight = dp(48)
            setTextColor(color(if (primary) R.color.on_accent else R.color.ink))
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(color(if (primary) R.color.stroke else R.color.accent_panel)),
                rounded(if (primary) R.color.accent else R.color.panel, 11, addStroke = !primary),
                null
            )
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { click() }
        }

    private fun toggle(title: String, checked: Boolean, change: (Boolean) -> Unit): Switch =
        Switch(panelContext).apply {
            text = title
            setTextColor(color(R.color.ink))
            minHeight = dp(48)
            isChecked = checked
            setOnCheckedChangeListener { _, value -> change(value) }
        }

    private fun label(value: String, size: Int, bold: Boolean = false, muted: Boolean = false): TextView =
        TextView(panelContext).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color(if (muted) R.color.muted else R.color.ink))
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    private fun rounded(color: Int, radius: Int, addStroke: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            setColor(color(color))
            cornerRadius = dp(radius).toFloat()
            if (addStroke) setStroke(dp(1), color(R.color.stroke))
        }

    private fun item(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    private fun dp(value: Int) = (panelContext.resources.displayMetrics.density * value + 0.5f).toInt()
    private fun getString(id: Int, vararg args: Any): String = host.getString(id, *args)
}

internal fun TextView.setIfChanged(value: String) {
    if (text.toString() != value) text = value
}
