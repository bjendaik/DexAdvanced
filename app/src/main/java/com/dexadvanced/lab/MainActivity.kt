package com.dexadvanced.lab

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuRequest
import com.dexadvanced.shizuku.ShizukuStatus
import com.dexadvanced.shizuku.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : ComponentActivity(), DisplayManager.DisplayListener, HostContext {
    override val activity: ComponentActivity get() = this

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocales.localizedContext(newBase))
    }

    private val appearanceSettings by lazy { AppearanceSettings(applicationContext) }
    private val displays by lazy { getSystemService(DisplayManager::class.java) }

    private var appearance by mutableStateOf(Appearance())
    private var batteryStatus by mutableStateOf(BatteryStatus())
    private var displayStatus by mutableStateOf(DisplayStatus(null, emptyList()))
    private var shizukuStatus by mutableStateOf(ShizukuAccess.status())
    private var installedSpecs by mutableStateOf<List<ModuleRegistry.Spec>>(emptyList())
    private var loadedFeatures by mutableStateOf<Map<String, ModularFeature>>(emptyMap())
    private var pinnedModuleIds by mutableStateOf<List<String>>(emptyList())
    private var requestedPageId by mutableStateOf<String?>(null)
    private var requestedError by mutableStateOf<String?>(null)
    private var moduleRefreshNonce by mutableIntStateOf(0)

    private var pendingDocCallback: ((Uri) -> Unit)? = null
    private var pendingInstallAction: (() -> Unit)? = null

    private lateinit var appearanceObservation: AutoCloseable
    private lateinit var shizukuObservation: AutoCloseable

    private val batteryListener = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            batteryStatus = BatteryStatus.read(intent)
        }
    }

    private val exportConfig = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) writeConfig(uri)
    }

    private val importConfig = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) readConfig(uri)
    }

    private val installSourceSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val action = pendingInstallAction ?: return@registerForActivityResult
        pendingInstallAction = null
        // Settings does not reliably return RESULT_OK. Query the permission itself.
        lifecycleScope.launch {
            lifecycle.withResumed {
                if (packageManager.canRequestPackageInstalls()) action()
                else showMessage(getString(R.string.module_install_permission))
            }
        }
    }

    private fun withInstallPermission(action: () -> Unit) {
        if (pendingInstallAction != null) return
        if (packageManager.canRequestPackageInstalls()) {
            action()
            return
        }
        pendingInstallAction = action
        try {
            installSourceSettings.launch(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null)),
            )
        } catch (_: ActivityNotFoundException) {
            pendingInstallAction = null
            showMessage(getString(R.string.module_install_permission))
        } catch (_: SecurityException) {
            pendingInstallAction = null
            showMessage(getString(R.string.module_install_permission))
        }
    }

    private val featureDocPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val cb = pendingDocCallback
        pendingDocCallback = null
        if (uri != null && cb != null) cb(uri)
    }

    private var packageChangeRevision = ModulePackageChange.revision

    private val installRefresh = Runnable {
        refreshModules()
        val packageChange = com.dexadvanced.sdk.CoreServices.packageChange()
        if (packageChangeRevision != ModulePackageChange.revision) {
            packageChangeRevision = ModulePackageChange.revision
            val removed = ModulePackageChange.finishedRemovalId
            val updated = ModulePackageChange.finishedUpdateId
            if (updated != null && !packageChange.isPreparingFor(updated)) {
                loadedFeatures[updated]?.observeFailure("package.update-finished") { onPackageChangeFinished(this@MainActivity) }
            } else if (removed == null && updated == null && !packageChange.isPreparing) {
                resumeSharedScreenPower()
                loadedFeatures.values.forEach { feature ->
                    if (!packageChange.isPreparingFor(feature.id)) {
                        feature.observeFailure("package.finished") { onPackageChangeFinished(this@MainActivity) }
                    }
                }
            } else if (removed != null && !packageChange.isPreparingFor(removed)) {
                loadedFeatures[removed]?.observeFailure("package.remove-finished") { onRemovalFinished(this@MainActivity) }
            }
        }
        lifecycleScope.launch(Dispatchers.IO) { ModuleUpdates.policyChanged(applicationContext) }
        InstallStatusReceiver.takeUpdateConfirmation()?.let { confirmation ->
            runCatching {
                val target = Intent(confirmation.intent()).apply {
                    selector = null
                    clipData = null
                    removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                }
                @Suppress("DEPRECATION")
                val info = packageManager.resolveActivity(target, PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo
                    ?: throw SecurityException("No system package installer confirmation")
                target.component = ComponentName(info.packageName, info.name)
                startActivity(target)
            }.onFailure { error ->
                ModulePackageChange.fail(this, error)
                runCatching { packageManager.packageInstaller.abandonSession(confirmation.sessionId()) }
                ModuleInstaller.sessionFinished(this, confirmation.sessionId())
                InstallStatusReceiver.refresh()
            }
            return@Runnable
        }
        openNewlyInstalledModule()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        LegacyUpgradeMigration.initialize(this)
        appearance = appearanceSettings.load()
        refreshModules(savedInstanceState)
        if (savedInstanceState == null) {
            handleLaunch(intent)
        }
        // Refresh offers while Lab stays in front; resume and Module Center entry cover the rest.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(ModuleUpdates.FOREGROUND_INTERVAL_MS)
                    withContext(Dispatchers.IO) { ModuleUpdates.check(applicationContext) }
                }
            }
        }
        appearanceObservation = appearanceSettings.observe { appearance = it }
        shizukuObservation = ShizukuAccess.observe { status ->
            shizukuStatus = status
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resumeSharedScreenPower()
            if (status == ShizukuStatus.READY) runAutoRecoveryInBackground()
            DiagnosticLog.event("core", "shizuku.${status.name}")
            val packageChange = com.dexadvanced.sdk.CoreServices.packageChange()
            loadedFeatures.values.forEach {
                if (!packageChange.isPreparingFor(it.id)) {
                    it.observeFailure("shizuku.changed") { onShizukuChanged(this@MainActivity, status) }
                }
            }
        }

        setContent {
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
            val colors = remember(dark) { dexColors(this, dark) }
            DexApp(
                host = this,
                appearance = appearance,
                dark = dark,
                colors = colors,
                displayStatus = displayStatus,
                battery = batteryStatus,
                shizuku = shizukuStatus,
                installedSpecs = installedSpecs,
                loadedFeatures = loadedFeatures,
                pinnedModuleIds = pinnedModuleIds,
                requestedPageId = requestedPageId,
                onPageOpened = { requestedPageId = null },
                onShizuku = ::manageShizuku,
                onRevokeShizuku = { showShizukuLaunchResult(ShizukuAccess.openManager(this)) },
                onAppearance = appearanceSettings::save,
                onExport = { exportConfig.launch("DeXAdvanced-settings.json") },
                onImport = { importConfig.launch(arrayOf("application/json", "text/plain")) },
                onOpenForegroundModule = ::openForegroundActivity,
                onToggleModulePin = { id ->
                    ModulePins.toggle(this, id)
                    pinnedModuleIds = ModulePins.pinned(this)
                },
                onMoveModulePin = { id, targetId -> pinnedModuleIds = ModulePins.move(this, id, targetId) },
                withInstallPermission = ::withInstallPermission,
                onRefreshModules = { refreshModules() },
                moduleRefreshNonce = moduleRefreshNonce,
                requestedError = requestedError,
                onReportOpened = { requestedError = null },
            )
        }
    }

    private fun refreshModules(savedInstanceState: Bundle? = null) {
        val splits = ModuleRegistry.installedIds(this)
        val installed = ModuleRegistry.visibleSpecs(this).filter { it.id in splits }
        if (installed == installedSpecs && installed.none { it.entryClass != null && it.id !in loadedFeatures }) return
        val updated = LinkedHashMap<String, ModularFeature>()
        for (spec in installed) {
            val existing = loadedFeatures[spec.id]
            val feature = existing ?: ModuleRegistry.loadFeature(this, spec, splits)
            if (feature != null) {
                updated[spec.id] = feature
                if (existing == null) {
                    feature.observeFailure("host.create") { onHostCreate(this@MainActivity, savedInstanceState) }
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        feature.observeFailure("host.start") { onHostStart(this@MainActivity) }
                    }
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        feature.observeFailure("host.resume") { onHostResume(this@MainActivity) }
                    }
                }
            }
        }
        for ((id, old) in loadedFeatures) {
            if (id !in updated) {
                old.observeFailure("host.destroy") { onHostDestroy() }
            }
        }
        installedSpecs = installed
        loadedFeatures = updated
        ModulePins.migrateLegacyPins(this, installed)
        pinnedModuleIds = ModulePins.retainInstalled(this, installed.map { it.id }.toSet())
        moduleRefreshNonce++
    }

    private fun openNewlyInstalledModule() {
        val pendingOpenId = InstallStatusReceiver.pendingOpen(this)
            ?: return
        val pendingSpec = installedSpecs.firstOrNull { it.id == pendingOpenId }
        if (pendingSpec == null) {
            InstallStatusReceiver.clearPendingOpen(this)
            return
        }
        val feature = loadedFeatures[pendingSpec.id]
        if (feature == null && pendingSpec.entryClass != null) return
        InstallStatusReceiver.clearPendingOpen(this)
        when {
            pendingSpec.activityClass != null -> openForegroundActivity(pendingSpec)
            feature != null -> requestedPageId = pendingSpec.id
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent) {
        val errorId = intent.getStringExtra(PackageActivityLog.EXTRA_LOG)
        when {
            errorId != null -> {
                requestedError = errorId.take(64)
                requestedPageId = NavIds.SETTINGS
            }
            intent.action == ModuleUpdates.OPEN_MODULES -> requestedPageId = NavIds.MODULES
            else -> resolveRequestedPage(intent)?.let { requestedPageId = it }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            batteryListener,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )?.let { batteryStatus = BatteryStatus.read(it) }
        displays.registerDisplayListener(this, Handler(Looper.getMainLooper()))
        updateDisplays()
        shizukuStatus = ShizukuAccess.status()
        loadedFeatures.values.forEach { it.observeFailure("host.start") { onHostStart(this@MainActivity) } }
    }

    private fun runAutoRecoveryInBackground() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return@launch
            val installed = ModuleRegistry.installedIds(applicationContext)
            if ("displaycontrol" !in installed && "phonemirror" !in installed
                && com.dexadvanced.phonemirror.DexScreenOffService.isEnabled(applicationContext)
            ) {
                com.dexadvanced.phonemirror.DexScreenOffService.setEnabled(applicationContext, false)
            }
            val items = com.dexadvanced.sdk.CoreServices.recovery().inspectAll(applicationContext)
            for (item in items) {
                if (item.pending() && item.recoverableNow() && !item.corrupted()
                    && item.moduleId() != com.dexadvanced.shizuku.DisplayRecoveryProvider.MODULE_ID
                    && item.moduleId() !in installed
                ) {
                    com.dexadvanced.sdk.CoreServices.recovery().recoverModule(applicationContext, item.moduleId())
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) { ModuleUpdates.check(applicationContext) }
        runAutoRecoveryInBackground()
        ModulePackageChange.resume(this)
        com.dexadvanced.shizuku.DexSessionScale.resume(this)
        com.dexadvanced.shizuku.DisplayRecoveryProvider.resume(this)
        InstallStatusReceiver.listener = installRefresh
        com.dexadvanced.shizuku.DisplayRecoveryProvider.addListener(installRefresh)
        shizukuStatus = ShizukuAccess.status()
        installRefresh.run()
        resumeSharedScreenPower()
        val packageChange = com.dexadvanced.sdk.CoreServices.packageChange()
        loadedFeatures.values.forEach {
            if (!packageChange.isPreparingFor(it.id)) {
                it.observeFailure("host.resume") { onHostResume(this@MainActivity) }
            }
        }
    }

    override fun onPause() {
        com.dexadvanced.shizuku.DisplayRecoveryProvider.removeListener(installRefresh)
        if (InstallStatusReceiver.listener === installRefresh) {
            InstallStatusReceiver.listener = null
        }
        loadedFeatures.values.forEach { it.observeFailure("host.pause") { onHostPause(this@MainActivity) } }
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        loadedFeatures.values.forEach { it.observeFailure("host.save-state") { onHostSaveInstanceState(outState) } }
    }

    override fun onStop() {
        loadedFeatures.values.forEach { it.observeFailure("host.stop") { onHostStop(this@MainActivity) } }
        displays.unregisterDisplayListener(this)
        runCatching { unregisterReceiver(batteryListener) }
        super.onStop()
    }

    override fun onDestroy() {
        loadedFeatures.values.forEach { it.observeFailure("host.destroy") { onHostDestroy() } }
        shizukuObservation.close()
        appearanceObservation.close()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateDisplays()
        loadedFeatures.values.forEach { it.observeFailure("host.configuration") { onHostConfigurationChanged() } }
    }

    override fun onDisplayAdded(displayId: Int) {
        updateDisplays()
        com.dexadvanced.shizuku.DexSessionScale.resume(this)
        com.dexadvanced.shizuku.DisplayRecoveryProvider.resume(this)
    }
    override fun onDisplayRemoved(displayId: Int) = updateDisplays()
    override fun onDisplayChanged(displayId: Int) = updateDisplays()

    private fun updateDisplays() {
        displayStatus = DisplayStatus.read(this)
        val packageChange = com.dexadvanced.sdk.CoreServices.packageChange()
        loadedFeatures.values.forEach {
            if (!packageChange.isPreparingFor(it.id)) {
                it.observeFailure("host.displays") { onDisplaysChanged(this@MainActivity) }
            }
        }
    }

    private fun resolveRequestedPage(intent: Intent): String? {
        if (intent.getBooleanExtra(DexScreenOffService.OPEN_SCREEN_POWER, false)) {
            return when {
                loadedFeatures.containsKey("displaycontrol") -> "displaycontrol"
                loadedFeatures.containsKey("phonemirror") -> "phonemirror"
                else -> NavIds.OVERVIEW
            }
        }
        for ((id, feature) in loadedFeatures) {
            if (runCatching { feature.handlesIntent(intent) }.getOrDefault(false)) return id
        }
        return null
    }

    private fun resumeSharedScreenPower() {
        if ("displaycontrol" !in loadedFeatures && "phonemirror" !in loadedFeatures) return
        if (com.dexadvanced.sdk.CoreServices.packageChange().isPreparingFor(DexScreenOffService.RESOURCE_OWNER)) return
        if (DexScreenOffService.isEnabled(this) && ShizukuAccess.status() == ShizukuStatus.READY) {
            runCatching { DexScreenOffService.sync(this) }.onFailure { DiagnosticLog.report(this, "core", "screen-power", it) }
        }
    }

    override fun openFeaturePage(featureId: String) {
        requestedPageId = featureId
    }

    override fun openModuleCenter() {
        requestedPageId = NavIds.MODULES
    }

    override fun manageShizuku() {
        showShizukuLaunchResult(ShizukuAccess.requestPermission(this))
    }

    override fun showMessage(message: String) {
        if (!isDestroyed && message.isNotEmpty()) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun launchDocumentPicker(mimeTypes: Array<String>, onPicked: (Uri) -> Unit) {
        pendingDocCallback = onPicked
        featureDocPicker.launch(mimeTypes)
    }

    private fun openForegroundActivity(spec: ModuleRegistry.Spec) {
        val activityClass = spec.activityClass ?: return
        runCatching {
            startActivity(Intent().setClassName(packageName, activityClass))
        }.onFailure {
            DiagnosticLog.report(this, spec.id, "host.open", it)
            showMessage(getString(R.string.module_open_failed))
        }
    }

    private inline fun ModularFeature.observeFailure(action: String, block: ModularFeature.() -> Unit) {
        runCatching { block() }.onFailure { DiagnosticLog.report(this@MainActivity, id, action, it) }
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

    private fun writeConfig(uri: Uri) = lifecycleScope.launch {
        val result = runCatching {
            val backup = JSONObject()
                .put("version", 1)
                .put("appearance", appearanceSettings.load().export())
            for ((id, feature) in loadedFeatures) {
                feature.exportBackup(this@MainActivity)?.let { backup.put(id, it) }
            }
            withContext(Dispatchers.IO) {
                requireNotNull(contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { writer ->
                    writer.write(backup.toString(2))
                }
            }
        }
        showBackupResult(result, R.string.backup_saved)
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
            val restoredAppearance = Appearance.read(backup.getJSONObject("appearance"))
            val pending = mutableListOf<Runnable>()
            for ((id, feature) in loadedFeatures) {
                LegacyUpgradeMigration.backupPayloadFor(backup, id)?.let { payload ->
                    feature.prepareRestore(this@MainActivity, payload)?.let(pending::add)
                }
            }
            pending.forEach(Runnable::run)
            appearanceSettings.save(restoredAppearance)
        }
        showBackupResult(result, R.string.backup_restored)
    }

    private fun showBackupResult(result: Result<Unit>, success: Int) {
        val error = result.exceptionOrNull()
        if (error is kotlinx.coroutines.CancellationException) throw error
        if (error != null) DiagnosticLog.report(this, "host", "settings.backup", error)
        Toast.makeText(this, if (error == null) success else R.string.backup_failed, Toast.LENGTH_LONG).show()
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

    private companion object {
        const val MAX_BACKUP_SIZE = 65_536
    }
}
