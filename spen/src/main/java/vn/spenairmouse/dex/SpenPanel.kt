package vn.spenairmouse.dex

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.dexadvanced.notifications.HoverTooltips
import com.dexadvanced.shizuku.DiagnosticLog
import kotlinx.coroutines.launch

internal class SpenPanel(private val host: ComponentActivity, restoredScroll: Int) {
    private val spenHardwareAvailable by lazy { host.hasSpenHardware() }
    private val main = Handler(Looper.getMainLooper())
    private val settings = MouseSettings(host)
    private lateinit var panelContext: Context
    private var panelDark = false
    private var panelAccent = 0
    private var panelOnAccent = 0
    private var panelSurface = 0
    private var vi = false

    private lateinit var statusDot: View
    private lateinit var penStatus: TextView
    private lateinit var modeBadge: TextView
    private lateinit var batteryBadge: LinearLayout
    private lateinit var batteryIcon: BatteryLevelIconView
    private lateinit var batteryText: TextView
    private lateinit var sessionRow: LinearLayout
    private lateinit var sessionSwitch: Switch
    private lateinit var sessionSummary: TextView
    private lateinit var autoRow: LinearLayout
    private lateinit var autoPen: Switch
    private lateinit var autoPenStatus: TextView
    private lateinit var resetDefaultsButton: Button
    private val bindingValueViews = LinkedHashMap<PenButtonTrigger, TextView>()

    private var activeDialog: AlertDialog? = null
    private var rendering = false
    private var page: ScrollView? = null
    private var pageScroll = restoredScroll
    private var started = false
    private var attached = false
    private var updateSensitivity: (() -> Unit)? = null
    private var automaticAfterSettings: Boolean? = null

    private val startGuardTimeout = Runnable {
        if (SessionState.starting && !SessionState.running) {
            SessionState.starting = false
            renderState()
        }
    }

    private val stateListener: () -> Unit = {
        main.post { renderState() }
    }

    // A split can be installed while the host is resumed, so register without
    // binding to a lifecycle owner's pre-STARTED phase and unregister on destroy.
    private val manualPermissions = host.activityResultRegistry.register(
        "lab.spen.manualPermissions", ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (host.hasPenPermission()) startSession()
        else {
            SessionState.starting = false
            SessionState.pen = getString(R.string.spen_nearby)
            renderState()
        }
    }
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
                else {
                    if (!automatic) SessionState.starting = false
                    renderState()
                }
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
        context: Context, dark: Boolean, accent: Int, onAccent: Int, surfaceColor: Int = 0,
    ): View {
        page?.let(::releaseView)
        panelDark = dark
        panelAccent = accent
        panelOnAccent = onAccent
        vi = SpenStrings.isVietnamese(host)
        val config = Configuration(context.resources.configuration)
        val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        panelContext = ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme)
        panelSurface = if (surfaceColor != 0) surfaceColor else panelContext.getColor(R.color.panel)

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
                dismissActiveDialog()
                updateVisibility()
            }
        })

        // Hero header
        val hero = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        val icon = ImageView(panelContext).apply { setImageResource(R.drawable.ic_pointer) }
        hero.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
        val titleColumn = column()
        titleColumn.addView(label(getString(R.string.spen_feature_name), 24, bold = true))
        titleColumn.addView(label(getString(R.string.spen_subtitle), 13, muted = true))
        hero.addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(hero, item(bottom = 16))

        val columns = SpenColumns(panelContext)
        content.addView(columns, item())

        // Left column · Card 1: Status & session controls
        val statusCard = card(columns.left, SpenStrings.cardMainTitle(vi))
        statusCard.addView(buildStatusBanner(), item(top = 12, bottom = 6))
        statusCard.addView(divider(), dividerParams(top = 8, bottom = 4))

        val (airRow, airSwitch, airSub) = buildSwitchRow(
            title = SpenStrings.switchAirMouseTitle(vi),
            summary = SpenStrings.switchAirMouseSummaryOff(vi),
            checked = false,
            tooltip = getString(R.string.tip_spen_toggle),
            onToggle = ::onSessionSwitchChanged,
        )
        sessionRow = airRow.apply { id = R.id.spen_tour_start_button }
        sessionSwitch = airSwitch
        sessionSummary = airSub
        statusCard.addView(sessionRow, item(top = 2, bottom = 2))

        statusCard.addView(divider(), dividerParams(top = 4, bottom = 4))

        val (autoSwitchRow, autoSwitchControl, _) = buildSwitchRow(
            title = SpenStrings.switchAutoConnectTitle(vi),
            summary = getString(R.string.spen_auto),
            checked = settings.autoPenSession,
            tooltip = getString(R.string.tip_spen_auto),
            onToggle = { enabled ->
                if (!rendering) {
                    settings.prefs.edit().putBoolean("autoPenSession", enabled).apply()
                    if (enabled) prepareSession(automatic = true)
                    renderState()
                }
            },
        )
        autoRow = autoSwitchRow
        autoPen = autoSwitchControl
        statusCard.addView(autoRow, item(top = 2, bottom = 2))

        autoPenStatus = label("", 12, muted = true).apply {
            setPadding(dp(2), 0, dp(2), dp(2))
        }
        statusCard.addView(autoPenStatus, item(bottom = 2))

        // Left column · Card 2: Pointer sensitivity (separate framed card matching Display Control)
        val sensitivityCard = card(columns.left)
        sensitivitySlider(sensitivityCard)

        // Right column · Card 3: S Pen button customization (separate framed card matching Display Control)
        val buttonCard = card(columns.right, SpenStrings.cardButtonCustomizationTitle(vi))
        buttonCard.addView(
            label(SpenStrings.buttonCustomizationHint(vi), 13, muted = true),
            item(top = 4, bottom = 10),
        )
        bindingValueViews.clear()
        PenButtonTrigger.entries.forEachIndexed { index, trigger ->
            if (index > 0) buttonCard.addView(divider(), dividerParams(top = 2, bottom = 2))
            buttonCard.addView(buildTriggerRow(trigger), item(top = 2, bottom = 2))
        }
        val footerRow = horizontal().apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        resetDefaultsButton = secondaryButton(SpenStrings.resetDefaults(vi)) {
            settings.resetButtonBindings()
            renderButtonBindings()
        }
        HoverTooltips.bind(resetDefaultsButton, SpenStrings.tipResetDefaults(vi))
        footerRow.addView(
            resetDefaultsButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        buttonCard.addView(footerRow, item(top = 12))

        renderState()
        return scroll
    }

    private fun buildStatusBanner(): LinearLayout {
        val container = column().apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(subtleSurfaceColor())
                cornerRadius = dp(CARD_RADIUS_DP).toFloat()
                setStroke(dp(1).coerceAtLeast(1), cardBorderColor())
            }
        }

        val statusLine = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        statusDot = View(panelContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.muted))
            }
        }
        statusLine.addView(statusDot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(10) })
        penStatus = label("", 14, bold = true).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        HoverTooltips.bind(penStatus, getString(R.string.tip_spen_status))
        statusLine.addView(penStatus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(statusLine, item())

        val chipsRow = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        modeBadge = TextView(panelContext).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        HoverTooltips.bind(modeBadge, SpenStrings.tipMode(vi))
        chipsRow.addView(
            modeBadge,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(8) },
        )

        batteryBadge = horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillDrawable(subtleChipColor(), strokeColor = cardBorderColor())
            visibility = View.GONE
        }
        batteryIcon = BatteryLevelIconView(panelContext)
        batteryBadge.addView(
            batteryIcon,
            LinearLayout.LayoutParams(dp(22), dp(12)).apply { marginEnd = dp(6) },
        )
        batteryText = label("", 12, bold = true)
        batteryBadge.addView(
            batteryText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        HoverTooltips.bind(batteryBadge, SpenStrings.tipBattery(vi))
        chipsRow.addView(
            batteryBadge,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        container.addView(chipsRow, item(top = 10))
        return container
    }

    private fun buildSwitchRow(
        title: String,
        summary: String,
        checked: Boolean,
        tooltip: String,
        onToggle: (Boolean) -> Unit,
    ): Triple<LinearLayout, Switch, TextView> {
        val row = horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(2), dp(8), dp(2), dp(8))
            background = rowRipple()
            isClickable = true
            isFocusable = true
        }
        val textCol = column()
        val titleView = label(title, 15, bold = true)
        val summaryView = label(summary, 12, muted = true)
        textCol.addView(titleView)
        textCol.addView(summaryView, item(top = 2))
        row.addView(
            textCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) },
        )
        val switchView = Switch(panelContext).apply {
            isChecked = checked
            minHeight = dp(48)
            contentDescription = title
            applySwitchTint(this)
            setOnCheckedChangeListener { _, value -> onToggle(value) }
        }
        row.setOnClickListener {
            if (switchView.isEnabled) switchView.toggle()
        }
        HoverTooltips.bind(row, tooltip)
        HoverTooltips.bind(switchView, tooltip)
        row.addView(
            switchView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return Triple(row, switchView, summaryView)
    }

    private fun buildTriggerRow(trigger: PenButtonTrigger): LinearLayout {
        val row = horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = rowRipple()
            isClickable = true
            isFocusable = true
        }
        val titleView = label(SpenStrings.triggerLabel(vi, trigger), 15, bold = false)
        row.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) },
        )

        val valueView = TextView(panelContext).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(panelAccent)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = pillDrawable(
                fillColor = colorWithAlpha(panelAccent, if (panelDark) 36 else 24),
                strokeColor = colorWithAlpha(panelAccent, if (panelDark) 110 else 80),
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        bindingValueViews[trigger] = valueView
        row.addView(
            valueView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        row.setOnClickListener { showActionPicker(trigger) }
        HoverTooltips.bind(row, SpenStrings.tipTrigger(vi, trigger))
        return row
    }

    private fun canShowDialog(): Boolean {
        if (!attached || host.isFinishing || host.isDestroyed) return false
        val root = page ?: return false
        if (!root.isAttachedToWindow || root.windowToken == null) return false
        val display = host.display
        return display != null && display.isValid
    }

    private fun dialogContext(): Context {
        val themeRes = if (panelDark) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
        return ContextThemeWrapper(host, themeRes)
    }

    private fun dismissActiveDialog() {
        val dialog = activeDialog ?: return
        activeDialog = null
        runCatching { if (dialog.isShowing) dialog.dismiss() }
    }

    private fun showSafeDialog(
        builder: AlertDialog.Builder,
        onUnavailable: () -> Unit = {},
    ) {
        dismissActiveDialog()
        if (!canShowDialog()) {
            onUnavailable()
            return
        }
        try {
            val dialog = builder.create()
            dialog.setOnDismissListener {
                if (activeDialog === dialog) activeDialog = null
            }
            activeDialog = dialog
            dialog.show()
        } catch (failure: WindowManager.BadTokenException) {
            activeDialog = null
            DiagnosticLog.record(host, "spen", "dialog.show", failure)
            onUnavailable()
            showDialogUnavailableToast()
        } catch (failure: WindowManager.InvalidDisplayException) {
            activeDialog = null
            DiagnosticLog.record(host, "spen", "dialog.show", failure)
            onUnavailable()
            showDialogUnavailableToast()
        }
    }

    private fun showDialogUnavailableToast() {
        if (attached && !host.isFinishing && !host.isDestroyed) {
            runCatching {
                Toast.makeText(host, SpenStrings.dialogUnavailable(vi), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showActionPicker(trigger: PenButtonTrigger) {
        if (!canShowDialog()) return
        val actions = PenButtonAction.entries
        val labels = actions.map { SpenStrings.actionLabel(vi, it) }.toTypedArray()
        val currentIndex = actions.indexOf(settings.buttonAction(trigger)).coerceAtLeast(0)
        val builder = AlertDialog.Builder(dialogContext())
            .setTitle(SpenStrings.triggerLabel(vi, trigger))
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                val chosen = actions.getOrNull(which) ?: return@setSingleChoiceItems
                settings.setButtonAction(trigger, chosen)
                renderButtonBindings()
                dialog.dismiss()
            }
            .setNegativeButton(SpenStrings.cancel(vi), null)
        showSafeDialog(builder)
    }

    fun releaseView(view: View) {
        if (view !== page) return
        dismissActiveDialog()
        pageScroll = page?.scrollY ?: pageScroll
        page = null
        attached = false
        updateSensitivity = null
        bindingValueViews.clear()
        updateVisibility()
    }

    fun scrollPosition(): Int = page?.scrollY ?: pageScroll

    private fun onSessionSwitchChanged(enabled: Boolean) {
        if (rendering) return
        if (!spenHardwareAvailable || !SpenSource.packaged()) {
            renderState()
            return
        }
        if (enabled) {
            if (!SessionState.running) prepareSession(automatic = false)
            else renderState()
        } else {
            main.removeCallbacks(startGuardTimeout)
            SessionState.starting = false
            val service = MouseSessionService.instance
            if (service != null) {
                service.stopActiveSession()
            } else if (SessionState.running) {
                runCatching {
                    host.startService(
                        Intent(host, MouseSessionService::class.java)
                            .setAction(MouseSessionService.ACTION_STOP),
                    )
                }
            }
            renderState()
        }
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
        SessionState.removeListener(stateListener)
        if (!started || !attached) return
        SessionState.addListener(stateListener)
        if (spenHardwareAvailable) {
            MouseSessionService.instance?.refreshBatteryIfConnected(force = false)
            main.post(refresh)
        } else {
            renderState()
        }
    }

    fun destroy() {
        main.removeCallbacks(startGuardTimeout)
        dismissActiveDialog()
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
            val revert: () -> Unit = {
                if (!automatic) SessionState.starting = false
                renderState()
            }
            val builder = AlertDialog.Builder(dialogContext())
                .setMessage(R.string.spen_nearby)
                .setNegativeButton(android.R.string.cancel) { _, _ -> revert() }
                .setOnCancelListener { revert() }
                .setPositiveButton(android.R.string.ok) { _, _ -> requestSessionPermissions(automatic) }
            showSafeDialog(builder, onUnavailable = revert)
        } else if (missingNearby && settings.prefs.getBoolean("nearbyPermissionAsked", false)) {
            automaticAfterSettings = automatic
            runCatching {
                nearbySettings.launch(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", host.packageName, null)),
                )
            }.onFailure {
                automaticAfterSettings = null
                if (!automatic) SessionState.starting = false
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
        if (!spenHardwareAvailable || !SpenSource.packaged()) {
            SessionState.starting = false
            renderState()
            return
        }
        if (!host.hasPenPermission()) {
            SessionState.starting = false
            SessionState.pen = getString(R.string.spen_nearby)
            renderState()
            return
        }
        val selected = Backend.entries.getOrNull(settings.prefs.getInt("backend", 0)) ?: Backend.AUTO
        SessionState.starting = true
        main.removeCallbacks(startGuardTimeout)
        main.postDelayed(startGuardTimeout, START_GUARD_TIMEOUT_MS)
        try {
            host.startForegroundService(
                Intent(host, MouseSessionService::class.java)
                    .setAction(MouseSessionService.ACTION_START)
                    .putExtra(MouseSessionService.EXTRA_BACKEND, selected.name),
            )
        } catch (failure: Exception) {
            main.removeCallbacks(startGuardTimeout)
            SessionState.starting = false
            val message = getString(R.string.spen_start_failed, failure.message.orEmpty())
            SessionState.backend = message
            SessionState.pen = message
        }
        renderState()
    }

    private fun renderState() {
        if (page == null || !::sessionSwitch.isInitialized) return
        rendering = true
        updateSensitivity?.invoke()

        val hasPerm = host.hasPenPermission()
        val switchState = SpenUiStateResolver.resolveSessionSwitch(
            hardwareAvailable = spenHardwareAvailable,
            sdkPackaged = SpenSource.packaged(),
            running = SessionState.running,
            starting = SessionState.starting,
        )
        sessionSwitch.isEnabled = switchState.enabled
        sessionRow.isEnabled = switchState.enabled
        sessionRow.alpha = if (switchState.enabled) 1f else 0.55f
        if (sessionSwitch.isChecked != switchState.checked) {
            sessionSwitch.isChecked = switchState.checked
        }
        sessionSummary.setIfChanged(
            when {
                switchState.starting -> SpenStrings.switchAirMouseSummaryStarting(vi)
                SessionState.running -> SpenStrings.switchAirMouseSummaryOn(vi)
                else -> SpenStrings.switchAirMouseSummaryOff(vi)
            },
        )

        autoPen.isEnabled = switchState.enabled
        autoRow.isEnabled = switchState.enabled
        autoRow.alpha = if (switchState.enabled) 1f else 0.55f
        if (autoPen.isChecked != settings.autoPenSession) {
            autoPen.isChecked = settings.autoPenSession
        }
        autoPenStatus.visibility = if (switchState.enabled && settings.autoPenSession) View.VISIBLE else View.GONE
        autoPenStatus.setIfChanged(
            if (!hasPerm) getString(R.string.spen_auto_nearby) else SessionState.autoPenStatus,
        )

        penStatus.setIfChanged(
            when {
                !SpenSource.packaged() -> getString(R.string.spen_panel_missing_sdk)
                !spenHardwareAvailable -> getString(R.string.spen_framework_unsupported)
                !hasPerm -> getString(R.string.spen_nearby)
                SessionState.penPowerMode == PenPowerMode.LIGHT_STANDBY -> getString(R.string.spen_light_standby)
                SessionState.penPowerMode == PenPowerMode.DEEP_STANDBY -> getString(R.string.spen_deep_standby)
                else -> SessionState.pen
            },
        )

        val tone = SpenUiStateResolver.resolveConnectionTone(
            hardwareAvailable = spenHardwareAvailable,
            sdkPackaged = SpenSource.packaged(),
            hasPermission = hasPerm,
            running = SessionState.running,
            starting = SessionState.starting,
            penConnected = SessionState.penConnected,
            powerMode = SessionState.penPowerMode,
        )
        (statusDot.background as? GradientDrawable)?.setColor(
            when (tone) {
                SpenConnectionTone.ACTIVE -> if (panelDark) 0xFF4ADE80.toInt() else 0xFF1E9E63.toInt()
                SpenConnectionTone.BUSY -> if (panelDark) 0xFFFBBF24.toInt() else 0xFFD97706.toInt()
                SpenConnectionTone.IDLE -> color(R.color.muted)
            },
        )

        val pointerMode = SpenUiStateResolver.resolvePointerMode(SessionState.running, SessionState.scroll)
        val scrollActive = pointerMode == SpenPointerMode.SCROLL
        modeBadge.setIfChanged(SpenStrings.modeLabel(vi, scrollActive))
        modeBadge.setTextColor(if (scrollActive) panelAccent else color(R.color.ink))
        modeBadge.background = pillDrawable(
            fillColor = if (scrollActive) colorWithAlpha(panelAccent, if (panelDark) 42 else 28) else subtleChipColor(),
            strokeColor = if (scrollActive) colorWithAlpha(panelAccent, 120) else cardBorderColor(),
        )

        val battery = SpenUiStateResolver.resolveBatteryPercent(
            sessionRunning = SessionState.running,
            penConnected = SessionState.penConnected,
            rawBatteryPercent = SessionState.batteryPercent,
        )
        if (battery != null) {
            batteryBadge.visibility = View.VISIBLE
            batteryBadge.contentDescription = SpenStrings.batteryContentDescription(vi, battery)
            batteryText.setIfChanged("$battery%")
            val lowBattery = battery <= 20
            val fillColor = when {
                lowBattery -> if (panelDark) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
                else -> if (panelDark) 0xFF4ADE80.toInt() else 0xFF1E9E63.toInt()
            }
            batteryText.setTextColor(if (lowBattery) fillColor else color(R.color.ink))
            batteryIcon.update(battery, fillColor, color(R.color.muted))
        } else {
            batteryBadge.visibility = View.GONE
        }

        renderButtonBindings()
        rendering = false
    }

    private fun renderButtonBindings() {
        val bindings = settings.buttonBindings
        for ((trigger, valueView) in bindingValueViews) {
            val actionName = SpenStrings.actionLabel(vi, bindings.actionFor(trigger))
            valueView.setIfChanged("$actionName ▾")
        }
        if (::resetDefaultsButton.isInitialized) {
            val modified = !bindings.isDefault()
            resetDefaultsButton.isEnabled = modified
            resetDefaultsButton.alpha = if (modified) 1f else 0.5f
        }
    }

    private fun sensitivitySlider(section: LinearLayout) {
        val header = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        val name = label(getString(R.string.spen_sensitivity), 18, bold = true)
        val valueBadge = TextView(panelContext).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(panelAccent)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillDrawable(
                fillColor = colorWithAlpha(panelAccent, if (panelDark) 36 else 22),
                strokeColor = colorWithAlpha(panelAccent, 90),
            )
        }
        header.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(
            valueBadge,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        section.addView(header, item(bottom = 8))

        val slider = SeekBar(panelContext).apply {
            contentDescription = getString(R.string.spen_sensitivity)
            HoverTooltips.bind(this, getString(R.string.tip_spen_sensitivity))
            min = 0
            max = SPEN_SENSITIVITY_MAX_STEP
            progress = sensitivityStepFromPercent(settings.sensitivityPercent)
            minimumHeight = dp(48)
            progressTintList = ColorStateList.valueOf(panelAccent)
            thumbTintList = ColorStateList.valueOf(panelAccent)
            progressBackgroundTintList = ColorStateList.valueOf(cardBorderColor())
        }
        fun showMultiplier(percent: Int) {
            val multiplier = formatSpenSensitivity(percent)
            valueBadge.setIfChanged(multiplier)
            slider.stateDescription = multiplier
        }
        showMultiplier(sensitivityPercentFromStep(slider.progress))
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, step: Int, fromUser: Boolean) {
                val percent = sensitivityPercentFromStep(step)
                showMultiplier(percent)
                if (fromUser) settings.prefs.edit().putInt("sensitivity", percent).apply()
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        section.addView(slider)

        val scaleRow = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        val minTick = label(formatSpenSensitivity(SPEN_SENSITIVITY_RANGE.first), 11, muted = true)
        val midTick = label(formatSpenSensitivity(250), 11, muted = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val maxTick = label(formatSpenSensitivity(SPEN_SENSITIVITY_RANGE.last), 11, muted = true).apply { gravity = Gravity.END }
        scaleRow.addView(minTick, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        scaleRow.addView(midTick, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        scaleRow.addView(maxTick, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        section.addView(scaleRow, item(top = 2))

        updateSensitivity = {
            val latestStep = sensitivityStepFromPercent(settings.sensitivityPercent)
            if (slider.progress != latestStep) slider.progress = latestStep
            showMultiplier(sensitivityPercentFromStep(latestStep))
        }
    }

    private fun applySwitchTint(switchView: Switch) {
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked),
        )
        val uncheckedThumb = if (panelDark) 0xFF94A3B8.toInt() else 0xFFFFFFFF.toInt()
        val uncheckedTrack = colorWithAlpha(color(R.color.muted), if (panelDark) 110 else 85)
        switchView.thumbTintList = ColorStateList(states, intArrayOf(panelAccent, uncheckedThumb))
        switchView.trackTintList = ColorStateList(
            states,
            intArrayOf(colorWithAlpha(panelAccent, if (panelDark) 125 else 115), uncheckedTrack),
        )
    }

    private fun color(id: Int): Int = when (id) {
        R.color.accent -> panelAccent
        R.color.on_accent -> panelOnAccent
        else -> panelContext.getColor(id)
    }

    private fun cardBorderColor(): Int = if (panelDark) CARD_BORDER_DARK else CARD_BORDER_LIGHT

    private fun subtleSurfaceColor(): Int =
        if (panelDark) 0xFF172030.toInt() else 0xFFF5F8FD.toInt()

    private fun subtleChipColor(): Int =
        if (panelDark) 0xFF1E293B.toInt() else 0xFFFFFFFF.toInt()

    private fun colorWithAlpha(baseColor: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))

    private fun scrollingPage(): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(panelContext).apply { isFillViewport = true; clipToPadding = false }
        val content = column().apply { setPadding(dp(20), dp(18), dp(20), dp(28)) }
        scroll.addView(
            content,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return scroll to content
    }

    private fun column() = LinearLayout(panelContext).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontal() = LinearLayout(panelContext).apply { orientation = LinearLayout.HORIZONTAL }

    private fun card(parent: LinearLayout, title: String? = null): LinearLayout = column().apply {
        val pad = dp(CARD_PADDING_DP)
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            setColor(panelSurface)
            cornerRadius = dp(CARD_RADIUS_DP).toFloat()
            setStroke(dp(1).coerceAtLeast(1), cardBorderColor())
        }
        if (title != null) addView(label(title, 18, bold = true))
        parent.addView(this, item(bottom = CARD_MARGIN_BOTTOM_DP))
    }

    private fun divider(): View {
        val heightPx = SpenColumns.dividerHeightPx(panelContext.resources.displayMetrics.density)
        return DividerView(panelContext, heightPx).apply {
            layoutParams = dividerParams()
            setBackgroundColor(colorWithAlpha(cardBorderColor(), if (panelDark) 150 else 190))
        }
    }

    private fun dividerParams(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        val heightPx = SpenColumns.dividerHeightPx(panelContext.resources.displayMetrics.density)
        return LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }
    }

    private fun secondaryButton(title: String, click: () -> Unit): Button =
        Button(panelContext).apply {
            text = title
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minimumHeight = dp(42)
            setTextColor(color(R.color.ink))
            background = RippleDrawable(
                ColorStateList.valueOf(colorWithAlpha(panelAccent, 45)),
                pillDrawable(subtleSurfaceColor(), strokeColor = cardBorderColor()),
                null,
            )
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { click() }
        }

    private fun rowRipple(): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(colorWithAlpha(panelAccent, 32)),
        null,
        GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(CARD_RADIUS_DP).toFloat()
        },
    )

    private fun pillDrawable(fillColor: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(999).toFloat()
            if (strokeColor != null) setStroke(dp(1).coerceAtLeast(1), strokeColor)
        }

    private fun label(value: String, size: Int, bold: Boolean = false, muted: Boolean = false): TextView =
        TextView(panelContext).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color(if (muted) R.color.muted else R.color.ink))
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    private fun item(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    private fun dp(value: Int) = (panelContext.resources.displayMetrics.density * value + 0.5f).toInt()
    private fun getString(id: Int, vararg args: Any): String = host.getString(id, *args)

    private companion object {
        const val START_GUARD_TIMEOUT_MS = 2_500L
        const val CARD_RADIUS_DP = 12
        const val CARD_PADDING_DP = 18
        const val CARD_MARGIN_BOTTOM_DP = 14
        val CARD_BORDER_LIGHT = Color.parseColor("#CBD5E1")
        val CARD_BORDER_DARK = Color.parseColor("#3B4454")
    }
}

private class DividerView(context: Context, private val thicknessPx: Int) : View(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = getDefaultSize(suggestedMinimumWidth, widthMeasureSpec)
        setMeasuredDimension(width, thicknessPx)
    }
}

private class BatteryLevelIconView(context: Context) : View(context) {
    private var percent = 0
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bodyRect = RectF()
    private val fillRect = RectF()
    private val capRect = RectF()

    fun update(level: Int, fillColor: Int, strokeColor: Int) {
        val clamped = level.coerceIn(0, 100)
        if (percent == clamped && fillPaint.color == fillColor && outlinePaint.color == strokeColor) return
        percent = clamped
        fillPaint.color = fillColor
        outlinePaint.color = strokeColor
        capPaint.color = strokeColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val stroke = (h * 0.13f).coerceAtLeast(1.5f)
        outlinePaint.strokeWidth = stroke
        val capWidth = (w * 0.10f).coerceAtLeast(2f)
        val capGap = stroke * 0.6f
        val bodyRight = w - capWidth - capGap
        val halfStroke = stroke / 2f
        val radius = h * 0.22f

        bodyRect.set(halfStroke, halfStroke, bodyRight - halfStroke, h - halfStroke)
        canvas.drawRoundRect(bodyRect, radius, radius, outlinePaint)

        val capTop = h * 0.28f
        val capBottom = h * 0.72f
        capRect.set(bodyRight + capGap * 0.5f, capTop, w, capBottom)
        canvas.drawRoundRect(capRect, capWidth * 0.5f, capWidth * 0.5f, capPaint)

        val inset = stroke + (h * 0.08f)
        val innerWidth = (bodyRight - inset * 2f).coerceAtLeast(0f)
        if (percent > 0 && innerWidth > 0f) {
            val fillWidth = (innerWidth * (percent / 100f)).coerceAtLeast(h * 0.14f).coerceAtMost(innerWidth)
            fillRect.set(inset, inset, inset + fillWidth, h - inset)
            canvas.drawRoundRect(fillRect, radius * 0.5f, radius * 0.5f, fillPaint)
        }
    }
}

internal fun TextView.setIfChanged(value: String) {
    if (text.toString() != value) text = value
}
