package vn.spenairmouse.dex

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.os.Handler
import android.os.Looper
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
import com.dexadvanced.notifications.HoverTooltips
import com.dexadvanced.shizuku.BilingualMessages
import java.text.NumberFormat

fun localizeSpenMessage(context: Context, message: String): String =
    BilingualMessages.localize(context, R.raw.spen_messages, message)

abstract class SpenPanelActivity : PanelActivity() {
    protected val spenHardwareAvailable by lazy { hasSpenHardware() }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var settings: MouseSettings
    private lateinit var start: Button
    private lateinit var autoPen: Switch
    private lateinit var autoPenStatus: TextView
    private lateinit var penStatus: TextView
    private var rendering = false
    private var page: ScrollView? = null
    private var pageScroll = 0
    private val syncInputs = mutableListOf<() -> Unit>()
    private val manualPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startSession()
    }
    private val automaticPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startPenWatcher()
        renderState()
    }
    private val refresh = object : Runnable {
        override fun run() {
            renderState()
            onSpenSnapshot(spenStatus(), SessionState.recentLog())
            main.postDelayed(this, 650)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = MouseSettings(this)
        pageScroll = savedInstanceState?.getInt(SPEN_SCROLL) ?: 0
    }

    protected fun spenPage(
        context: Context, dark: Boolean, accent: Int, onAccent: Int,
    ): View {
        val config = Configuration(context.resources.configuration)
        val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        panelContext = ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme)
        panelAccent = accent
        panelOnAccent = onAccent
        syncInputs.clear()
        val (scroll, content) = scrollingPage()
        page = scroll
        val restoredScroll = pageScroll
        scroll.post { scroll.scrollTo(0, restoredScroll) }
        scroll.setOnScrollChangeListener { _, _, y, _, _ -> if (page === scroll) pageScroll = y }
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

    protected fun releaseSpenPage(view: View) {
        if (view !== page) return
        pageScroll = page?.scrollY ?: pageScroll
        page = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(SPEN_SCROLL, page?.scrollY ?: pageScroll)
        super.onSaveInstanceState(outState)
    }

    protected fun resumeSpenWatcherIfConfigured() {
        if (!SessionState.watchingPen) startPenWatcher()
    }

    protected fun toggleSpenSession() {
        if (!spenHardwareAvailable) return
        if (SessionState.running) MouseSessionService.instance?.stopActiveSession()
        else prepareSession()
    }

    override fun onStart() {
        super.onStart()
        if (!spenHardwareAvailable) return
        main.post(refresh)
        if (settings.autoPenSession && SpenSource.packaged() && !SessionState.watchingPen) {
            if (hasPenPermission() || !settings.prefs.getBoolean("autoPermissionAsked", false)) {
                prepareSession(automatic = true)
            }
        }
    }

    override fun onStop() {
        main.removeCallbacks(refresh)
        super.onStop()
    }

    private fun prepareSession(automatic: Boolean = false) {
        val needed = mutableListOf<String>()
        if (!hasPenPermission()) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            if (automatic) settings.prefs.edit().putBoolean("autoPermissionAsked", true).apply()
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !settings.prefs.getBoolean("notificationAsked", false)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
            settings.prefs.edit().putBoolean("notificationAsked", true).apply()
        }
        if (needed.isEmpty()) {
            if (automatic) startPenWatcher() else startSession()
        } else {
            val request = if (automatic) automaticPermissions else manualPermissions
            request.launch(needed.toTypedArray())
        }
    }

    private fun startSession() {
        if (!spenHardwareAvailable) return
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            SessionState.pen = getString(R.string.spen_nearby)
            renderState()
            return
        }
        val selected = Backend.entries.getOrNull(settings.prefs.getInt("backend", 0)) ?: Backend.AUTO
        try {
            startForegroundService(
                Intent(this, MouseSessionService::class.java)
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
        syncInputs.forEach { it() }
        start.text = if (SessionState.running) getString(R.string.spen_disable) else getString(R.string.spen_enable)
        autoPen.isEnabled = SpenSource.packaged()
        autoPen.isChecked = settings.autoPenSession
        autoPenStatus.visibility = if (settings.autoPenSession) View.VISIBLE else View.GONE
        autoPenStatus.setIfChanged(if (!hasPenPermission()) {
            getString(R.string.spen_auto_nearby)
        } else localizeSpen(SessionState.autoPenStatus))
        penStatus.setIfChanged(when {
            !SpenSource.packaged() -> getString(R.string.spen_panel_missing_sdk)
            SessionState.penPowerMode == PenPowerMode.LIGHT_STANDBY -> getString(R.string.spen_light_standby)
            SessionState.penPowerMode == PenPowerMode.DEEP_STANDBY -> getString(R.string.spen_deep_standby)
            else -> localizeSpen(SessionState.pen)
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
        syncInputs += {
            val latest = settings.sensitivityPercent
            if (slider.progress != latest) slider.progress = latest
        }
    }

    protected fun spenStatus() = SpenStatus(
        sdkAvailable = SpenSource.packaged(),
        sessionRunning = SessionState.running,
        pointerReady = SessionState.mouseId != null,
        connectionMessage = localizeSpen(SessionState.pen),
    )

    private fun localizeSpen(message: String) = localizeSpenMessage(this, message)

    protected open fun onSpenSnapshot(status: SpenStatus, log: List<String>) = Unit

    companion object {
        const val OPEN_SPEN = "com.dexadvanced.app.OPEN_SPEN"
        private const val SPEN_SCROLL = "spenScroll"
    }
}

data class SpenStatus(
    val sdkAvailable: Boolean,
    val sessionRunning: Boolean,
    val pointerReady: Boolean,
    val connectionMessage: String,
)

abstract class PanelActivity : ComponentActivity() {
    protected lateinit var panelContext: Context
    protected var panelAccent = 0
    protected var panelOnAccent = 0

    private fun color(id: Int): Int = when (id) {
        R.color.accent -> panelAccent
        R.color.on_accent -> panelOnAccent
        else -> panelContext.getColor(id)
    }
    override fun onStart() {
        super.onStart()
        SessionState.visibility(this, true)
        MouseSessionService.instance?.panelStarted(this)
    }

    override fun onStop() {
        SessionState.visibility(this, false)
        super.onStop()
    }

    override fun onDestroy() {
        MouseSessionService.instance?.panelDestroyed(this)
        super.onDestroy()
    }

    protected fun scrollingPage(): Pair<ScrollView, LinearLayout> {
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

    protected fun column() = LinearLayout(panelContext).apply { orientation = LinearLayout.VERTICAL }
    protected fun horizontal() = LinearLayout(panelContext).apply { orientation = LinearLayout.HORIZONTAL }

    protected fun card(parent: LinearLayout, title: String): LinearLayout = column().apply {
        setPadding(dp(16), dp(13), dp(16), dp(15))
        background = rounded(R.color.panel, 18, addStroke = true)
        addView(label(title, 19, true))
        parent.addView(this, item(bottom = 14))
    }

    protected fun action(title: String, primary: Boolean = false, click: () -> Unit): Button =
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

    protected fun toggle(title: String, checked: Boolean, change: (Boolean) -> Unit): Switch =
        Switch(panelContext).apply {
            text = title
            setTextColor(color(R.color.ink))
            minHeight = dp(48)
            isChecked = checked
            setOnCheckedChangeListener { _, value -> change(value) }
        }

    protected fun label(value: String, size: Int, bold: Boolean = false, muted: Boolean = false): TextView =
        TextView(panelContext).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color(if (muted) R.color.muted else R.color.ink))
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    protected fun rounded(color: Int, radius: Int, addStroke: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            setColor(color(color))
            cornerRadius = dp(radius).toFloat()
            if (addStroke) setStroke(dp(1), color(R.color.stroke))
        }

    protected fun item(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    protected fun dp(value: Int) = (panelContext.resources.displayMetrics.density * value + 0.5f).toInt()
}

internal fun TextView.setIfChanged(value: String) {
    if (text.toString() != value) text = value
}
