package com.dexadvanced.app

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.chargingdisplay.test.ChargingFeature
import com.chargingdisplay.test.ChargingPanel
import com.dexadvanced.multimonitor.MultiMonitorPage
import com.dexadvanced.multimonitor.syncMultiMonitor
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.phonemirror.PhoneMirrorPanel
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuRequest
import com.dexadvanced.shizuku.ShizukuStatus
import com.nhb.sda.DisplayModule
import com.nhb.sda.DisplayPanel
import dev.dexweb.DexWeb
import dev.dexweb.DexWebPanel
import dev.dexweb.VirtualDisplaySettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import vn.spenairmouse.dex.SpenConfiguration
import vn.spenairmouse.dex.SpenPanelActivity
import vn.spenairmouse.dex.SpenStatus
import vn.spenairmouse.dex.R as SpenResources

class MainActivity : SpenPanelActivity(), DisplayManager.DisplayListener {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.localized(newBase))
    }

    private val appearanceSettings by lazy { AppearanceSettings(applicationContext) }
    private val spenConfiguration by lazy { SpenConfiguration(applicationContext) }
    private val displayModule by lazy { DisplayModule.from(this) }
    private val displayPanel by lazy { DisplayPanel(this) }
    private var dexWebPanel: DexWebPanel? = null
    private val appUpdates: AppUpdates by lazy {
        AppUpdates(this) { intent -> installSourcePermission.launch(intent) }
    }
    private val chargingFeature by lazy { ChargingFeature.from(this) }
    private val chargingPanel by lazy { ChargingPanel(this) }
    private val phoneMirrorPanel by lazy { PhoneMirrorPanel(this) }
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var appearance by mutableStateOf(Appearance())
    private var batteryStatus by mutableStateOf(BatteryStatus())
    private var displayStatus by mutableStateOf(DisplayStatus(null, emptyList()))
    private var shizukuStatus by mutableStateOf(ShizukuAccess.status())
    private var notificationsEnabled by mutableStateOf(false)
    private var requestedPage by mutableStateOf<Destination?>(null)
    private var displayControls by mutableStateOf<DisplayModule.State?>(null)
    private var pen by mutableStateOf(spenStatus())
    private var activityLog by mutableStateOf(emptyList<String>())
    private lateinit var appearanceObservation: AutoCloseable
    private lateinit var shizukuObservation: AutoCloseable
    private lateinit var displayObservation: AutoCloseable
    private val batteryListener = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            batteryStatus = BatteryStatus.read(intent)
        }
    }

    private val exportConfig = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        if (it != null) writeConfig(it)
    }
    private val importConfig = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) readConfig(it)
    }
    private val pickDexWebFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) dexWebPanel?.documentSelected(it)
    }
    private val installSourcePermission: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            appUpdates.resumeInstall()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        appUpdates.restore()
        ReleaseUpdates.schedule(this)
        if (DexWeb.isSupported()) {
            dexWebPanel = DexWebPanel(
                this, savedInstanceState?.getBundle("dexWeb"),
                { pickDexWebFile.launch(arrayOf("*/*")) },
                {
                    displayPanel.selectVirtualDisplay()
                    requestedPage = Destination.DISPLAY
                },
            )
        }
        appearance = appearanceSettings.load()
        if (savedInstanceState == null) requestedPage = destination(intent)
        val module = displayModule
        chargingFeature.observeWiredDisplay({ module.state().wiredDisplayConnected() }, module::observe)
        displayControls = displayModule.state()
        displayObservation = displayModule.observe {
            displayControls = displayModule.state()
            updateChargingAutomation()
        }
        appearanceObservation = appearanceSettings.observe { appearance = it }
        displayPanel.setDexScreenOffControl(
            { DexScreenOffService.isEnabled(this) },
            { enabled ->
                if (enabled && ShizukuAccess.status() != ShizukuStatus.READY) {
                    DexScreenOffService.setEnabled(this, false)
                    displayPanel.refreshDexScreenOff()
                    Toast.makeText(this, getString(com.dexadvanced.phonemirror.R.string.pm_dex_screen_off_need_shizuku), Toast.LENGTH_LONG).show()
                    manageShizuku()
                } else {
                    DexScreenOffService.setEnabled(this, enabled)
                }
            },
        )
        shizukuObservation = ShizukuAccess.observe {
            shizukuStatus = it
            updateChargingAutomation()
            if (it == ShizukuStatus.READY && DexScreenOffService.isEnabled(this)) {
                DexScreenOffService.sync(this)
            }
        }
        setContent {
            LaunchedEffect(shizukuStatus) { syncMultiMonitor(applicationContext, shizukuStatus) }
            val dark = when (appearance.theme) {
                AppTheme.SYSTEM -> isSystemInDarkTheme()
                AppTheme.LIGHT -> false
                AppTheme.DARK -> true
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val colors = dexColors(dark)
            val protection by chargingFeature.status.collectAsState()
            val chargingLog by chargingFeature.logs.collectAsState()
            val dexScreenOffState by DexScreenOffService.statusFlow.collectAsState()
            LaunchedEffect(dexScreenOffState.enabled) {
                displayPanel.refreshDexScreenOff()
            }
            DexApp(
                appearance = appearance,
                dark = dark,
                colors = colors,
                displayStatus = displayStatus,
                displayControls = displayControls,
                battery = batteryStatus,
                protection = protection,
                chargingLog = chargingLog,
                pen = pen.takeIf { spenHardwareAvailable },
                shizuku = shizukuStatus,
                notificationsEnabled = notificationsEnabled,
                requestedPage = requestedPage,
                onPageOpened = { requestedPage = null },
                onToggleDisplay = { displayModule.toggleHighRefresh(this, ::showDisplayResult) },
                makeDisplayView = { context ->
                    displayPanel.createView(context, dark, colors.primary.toArgb(),
                        colors.onPrimary.toArgb(), colors.surface.toArgb(), Destination.DISPLAY.icon,
                        context.getString(dev.dexweb.R.string.web_virtual_settings_title),
                        DexWeb::hasVirtualDisplay,
                        DexWeb::isInternalDisplay,
                        if (DexWeb.isSupported()) java.util.function.Consumer(VirtualDisplaySettings::addTo) else null)
                },
                onToggleSpen = { toggleSpenSession() },
                onToggleProtection = { chargingFeature.toggleProtection(this) },
                chargingContent = {
                    chargingPanel.Content(heading = { PageHeading(Destination.CHARGING) }) { enabled ->
                        chargingFeature.applySettings(chargingFeature.settings.value.copy(autoWithWiredDisplay = enabled))
                        updateChargingAutomation()
                    }
                },
                onShizuku = ::manageShizuku,
                onRevokeShizuku = { showShizukuLaunchResult(ShizukuAccess.openManager(this)) },
                onNotificationSettings = ::openNotificationSettings,
                onAppearance = appearanceSettings::save,
                onLanguage = { it.apply(this) },
                onExport = { exportConfig.launch("DeXAdvanced-settings.json") },
                onImport = { importConfig.launch(arrayOf("application/json", "text/plain")) },
                updateState = appUpdates.state,
                onSoftwareUpdate = appUpdates::update,
                makeSpenView = { context ->
                    spenPage(context, dark, colors.primary.toArgb(), colors.onPrimary.toArgb())
                },
                releaseSpenView = ::releaseSpenPage,
                makeDexWebView = { context ->
                    checkNotNull(dexWebPanel).createView(context, dark, Destination.DEX_WEB.icon)
                },
                releaseDexWebView = { view -> dexWebPanel?.releaseView(view) },
                phoneMirrorContent = {
                    phoneMirrorPanel.Content(
                        shizuku = shizukuStatus,
                        onManageShizuku = ::manageShizuku,
                        heading = { PageHeading(Destination.PHONE_MIRROR) },
                        phonePanelPacingNotice = displayControls?.usesPhonePanelPacing() == true,
                    )
                },
                multiMonitorContent = {
                    val context = LocalContext.current
                    val configuration = LocalConfiguration.current
                    val monitorColors = remember(context, configuration, dark, colors) {
                        val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                        val spenContext = context.createConfigurationContext(Configuration(configuration).apply {
                            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                        })
                        val stroke = Color(spenContext.getColor(SpenResources.color.stroke))
                        colors.copy(
                            surface = Color(spenContext.getColor(SpenResources.color.panel)),
                            onSurface = Color(spenContext.getColor(SpenResources.color.ink)),
                            onSurfaceVariant = Color(spenContext.getColor(SpenResources.color.muted)),
                            outline = stroke,
                            outlineVariant = stroke,
                        )
                    }
                    MaterialTheme(colorScheme = monitorColors) {
                        MultiMonitorPage(
                            shizukuStatus,
                            tooltip = { tip, content -> HoverTooltip(tip, content = content) },
                        ) { PageHeading(Destination.MULTI_MONITOR) }
                    }
                },
                onAnalyzeBug = { context ->
                    analyzeBugReport(
                        context, shizukuStatus, displayStatus.external.size, displayModule.lastFailedOperation(),
                        dexScreenOffState.error.isNotEmpty(),
                        pen.takeIf { spenHardwareAvailable }, protection, chargingLog,
                    )
                },
                activityLog = activityLog
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        destination(intent)?.let { requestedPage = it }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this, batteryListener, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )?.let { batteryStatus = BatteryStatus.read(it) }
        displays.registerDisplayListener(this, Handler(Looper.getMainLooper()))
        updateDisplays()
        shizukuStatus = ShizukuAccess.status()
        displayPanel.setHostStarted(true)
        dexWebPanel?.setHostStarted(true)
        displayModule.start(this)
        if (DexScreenOffService.isEnabled(this)) {
            DexScreenOffService.sync(this)
        }
    }

    override fun onResume() {
        super.onResume()
        shizukuStatus = ShizukuAccess.status()
        notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        appUpdates.checkOnResume()
        updateChargingAutomation()
    }

    override fun onPostResume() {
        super.onPostResume()
        dexWebPanel?.setHostResumed(true)
    }

    override fun onPause() {
        dexWebPanel?.setHostResumed(false)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        dexWebPanel?.let { outState.putBundle("dexWeb", it.saveState()) }
    }

    override fun onStop() {
        dexWebPanel?.setHostStarted(false)
        displayPanel.setHostStarted(false)
        displays.unregisterDisplayListener(this)
        unregisterReceiver(batteryListener)
        super.onStop()
    }

    override fun onDestroy() {
        dexWebPanel?.destroy()
        phoneMirrorPanel.destroy()
        shizukuObservation.close()
        appearanceObservation.close()
        displayObservation.close()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateDisplays()
    }

    override fun onSpenSnapshot(status: SpenStatus, log: List<String>) {
        pen = status
        activityLog = log
    }

    override fun onDisplayAdded(displayId: Int) = updateDisplays()
    override fun onDisplayRemoved(displayId: Int) = updateDisplays()
    override fun onDisplayChanged(displayId: Int) = updateDisplays()

    private fun updateDisplays() {
        displayStatus = DisplayStatus.read(this)
        updateChargingAutomation()
    }

    private fun updateChargingAutomation() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        chargingFeature.onWiredDisplayStatus(this)
    }

    private fun destination(intent: Intent): Destination? = when {
        intent.getBooleanExtra(ReleaseUpdates.OPEN_SETTINGS, false) -> {
            ReleaseUpdates.dismissNotice(this)
            Destination.SETTINGS
        }
        intent.getBooleanExtra(DisplayModule.OPEN_DISPLAY, false) -> Destination.DISPLAY
        spenHardwareAvailable && intent.getBooleanExtra(OPEN_SPEN, false) -> Destination.SPEN
        DexWeb.isSupported() && intent.getBooleanExtra(DexWeb.OPEN_PAGE, false) -> Destination.DEX_WEB
        intent.getBooleanExtra(PhoneMirrorPanel.OPEN_PAGE, false) -> Destination.PHONE_MIRROR
        intent.getBooleanExtra(ChargingFeature.OPEN_CHARGING, false) -> Destination.CHARGING
        else -> null
    }

    private fun manageShizuku() {
        if (ShizukuAccess.status() == ShizukuStatus.READY) displayModule.start(this)
        showShizukuLaunchResult(ShizukuAccess.requestPermission(this))
    }

    private fun showShizukuLaunchResult(result: ShizukuRequest) {
        val message = when (result) {
            ShizukuRequest.MANAGER_MISSING -> try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download")))
                null
            } catch (_: ActivityNotFoundException) {
                getString(R.string.shizuku_install)
            }
            ShizukuRequest.FAILED -> getString(R.string.shizuku_open_failed)
            else -> null
        }
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun openNotificationSettings() {
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun showDisplayResult(result: Bundle) {
        val message = result.getString("message").orEmpty()
        if (!isDestroyed && message.isNotEmpty()) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun writeConfig(uri: Uri) = lifecycleScope.launch {
        val result = runCatching {
            val backup = JSONObject()
                .put("version", 1)
                .put("appearance", appearanceSettings.load().export())
                .apply { if (spenHardwareAvailable) put("spen", spenConfiguration.export()) }
                .put("display", displayModule.exportConfig())
                .put("bypass", chargingFeature.exportConfig())
            withContext(Dispatchers.IO) {
                requireNotNull(contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { writer ->
                    writer.write(backup.toString(2))
                }
            }
        }
        showResult(result, getString(R.string.backup_saved))
    }

    private fun readConfig(uri: Uri) = lifecycleScope.launch {
        val result = runCatching {
            val backup = withContext(Dispatchers.IO) {
                val json = requireNotNull(contentResolver.openInputStream(uri)).bufferedReader().use { reader ->
                    val data = CharArray(MAX_BACKUP_SIZE + 1)
                    val count = reader.readUpTo(data)
                    require(count in 1..MAX_BACKUP_SIZE) { getString(R.string.backup_invalid_size) }
                    String(data, 0, count)
                }
                JSONObject(json)
            }
            require(backup.getInt("version") == 1) { getString(R.string.backup_unsupported) }
            val restored = Appearance.read(backup.getJSONObject("appearance"))
            val spenRestore = if (spenHardwareAvailable && backup.has("spen")) {
                spenConfiguration.prepareRestore(backup.getJSONObject("spen"))
            } else null
            val displayRestore = if (backup.has("display")) {
                displayModule.prepareRestore(backup.getJSONObject("display"))
            } else null
            val chargingRestore = if (backup.has("bypass")) {
                chargingFeature.prepareRestore(backup.getJSONObject("bypass"))
            } else null
            spenRestore?.apply()
            displayRestore?.run()
            chargingRestore?.let(chargingFeature::applySettings)
            appearanceSettings.save(restored)
            resumeSpenWatcherIfConfigured()
            updateChargingAutomation()
        }
        showResult(result, getString(R.string.backup_restored))
    }

    private fun java.io.Reader.readUpTo(data: CharArray): Int {
        var position = 0
        while (position < data.size) {
            val count = read(data, position, data.size - position)
            if (count < 0) break
            position += count
        }
        return position
    }

    private fun showResult(result: Result<Unit>, success: String) {
        val message = result.exceptionOrNull()?.let { getString(R.string.backup_failed, it.localizedMessage.orEmpty()) }
            ?: success
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val MAX_BACKUP_SIZE = 65_536
    }
}
