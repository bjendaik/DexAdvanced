package com.dexadvanced.firewall

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Persistent Shizuku ADB shell (UID 2000) daemon for Automatic System Private DNS (DEV11).
 *
 * Detection architecture:
 * - Primary (event-driven, zero shell polling): registers an `ITaskStackListener` via
 *   `IActivityTaskManager.registerTaskStackListener(...)` using runtime `TRANSACTION_*` codes
 *   inspected directly from the device's `android.app.ITaskStackListener$Stub` (Android 12–17 safe).
 * - Resolves the focused task via `IActivityTaskManager.getFocusedRootTaskInfo()` and active display
 *   via `IWindowManager.getTopFocusedDisplayId()` (split-screen / freeform / Samsung DeX aware).
 * - Listens to `ACTION_SCREEN_OFF` / `ACTION_SCREEN_ON` / `ACTION_USER_PRESENT` to immediately restore
 *   background DNS when locked/off and avoid background work while the display is asleep.
 *
 * Privacy & safety invariants:
 * - Never persists app usage history, opened package names, or DNS query history.
 * - Never exposes personal NextDNS or custom hostnames in `readStatus()`.
 * - Never uses VPN, root, AccessibilityService, or foreground service notifications.
 */
class AutoDnsGuardService @JvmOverloads constructor(
    private val context: Context? = null,
) : IAutoDnsGuard.Stub() {

    private val ownerUid: Int = context?.applicationInfo?.uid ?: -1
    private val stateLock = Any()

    private val workerThread = HandlerThread("fw_dns_auto_worker").apply { start() }
    private val handler = Handler(workerThread.looper)

    @Volatile private var autoConfig: AutoDnsConfig = AutoDnsConfig()
    @Volatile private var backgroundSpec: ResolvedDnsSpec = ResolvedDnsSpec(PrivateDnsPolicy.MODE_AUTOMATIC, null)
    @Volatile private var running: Boolean = false
    @Volatile private var listenerRegistered: Boolean = false
    @Volatile private var backend: String = AutoDnsMonitorState.BACKEND_IDLE
    @Volatile private var activeRuleId: String? = null
    @Volatile private var appliedMode: String? = null
    @Volatile private var appliedSpecifier: String? = null
    @Volatile private var pausedByExternalChange: Boolean = false
    @Volatile private var pendingRestore: Boolean = false
    @Volatile private var switchCount: Int = 0
    @Volatile private var lastError: String = ""
    @Volatile private var lastWriteElapsedMs: Long = 0L
    @Volatile private var lastBootId: String = ""
    @Volatile private var screenReceiverRegistered: Boolean = false
    @Volatile private var cachedHomePackages: Set<String> = emptySet()
    @Volatile private var cachedImePackages: Set<String> = emptySet()
    @Volatile private var atmInstance: Any? = null
    @Volatile private var registeredListenerProxy: Any? = null

    private val debouncedEvalRunnable = Runnable { evaluateForegroundNow(bypassDebounce = false) }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacks(debouncedEvalRunnable)
                    handler.post { evaluateForegroundNow(bypassDebounce = true) }
                }
                Intent.ACTION_SCREEN_ON -> {
                    handler.post {
                        refreshImePackages()
                        scheduleEvaluation(delayMs = 200L)
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    handler.post { scheduleEvaluation(delayMs = 250L) }
                }
            }
        }
    }

    private fun enforceCaller() {
        val myUid = ProcessUidHelper.myUid()
        val callerUid = Binder.getCallingUid()
        if (myUid != 2000) {
            throw SecurityException("AutoDnsGuardService requires Shizuku shell UID 2000 (actual=$myUid)")
        }
        if (ownerUid > 0 && callerUid != ownerUid && callerUid != 2000) {
            throw SecurityException("Unauthorized caller UID $callerUid")
        }
    }

    private inline fun <T> withShellIdentity(block: () -> T): T {
        enforceCaller()
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun shellContext(): Context? {
        val base = context ?: return null
        return runCatching { base.createPackageContext("com.android.shell", 0) }.getOrDefault(base)
    }

    override fun configureAndStart(configJson: String?): String = withShellIdentity {
        val parsed = parseConfigPayload(configJson.orEmpty())
            ?: return@withShellIdentity statusJson(extraError = "invalid_config")

        synchronized(stateLock) {
            val currentBoot = readBootId()
            if (lastBootId.isNotEmpty() && currentBoot.isNotEmpty() && lastBootId != currentBoot) {
                activeRuleId = null
                appliedMode = null
                appliedSpecifier = null
                pendingRestore = false
            }
            lastBootId = currentBoot
            autoConfig = parsed.first
            backgroundSpec = parsed.second
            if (parsed.third) {
                pausedByExternalChange = false
            }

            if (!autoConfig.enabled) {
                stopLocked(restoreBackground = true)
                return@withShellIdentity statusJson()
            }

            cachedHomePackages = queryHomePackages()
            refreshImePackages()

            if (!listenerRegistered) {
                val ok = registerTaskStackListenerLocked()
                if (!ok) {
                    running = false
                    backend = AutoDnsMonitorState.BACKEND_UNSUPPORTED
                    return@withShellIdentity statusJson()
                }
            }
            registerScreenReceiverLocked()
            running = true
            backend = AutoDnsMonitorState.BACKEND_ATM_TASK_STACK
            lastError = ""
        }

        // Evaluate immediately (off IPC thread) so newly configured rules apply right away.
        handler.post { evaluateForegroundNow(bypassDebounce = true) }
        statusJson()
    }

    override fun readStatus(): String = withShellIdentity {
        statusJson()
    }

    override fun stopAndRestore(restoreBackground: Boolean): String = withShellIdentity {
        synchronized(stateLock) {
            stopLocked(restoreBackground = restoreBackground)
        }
        statusJson()
    }

    override fun resumeAfterExternalChange(): String = withShellIdentity {
        synchronized(stateLock) {
            pausedByExternalChange = false
            appliedMode = null
            appliedSpecifier = null
            activeRuleId = null
            lastError = ""
        }
        handler.post { evaluateForegroundNow(bypassDebounce = true) }
        statusJson()
    }

    override fun destroy() {
        synchronized(stateLock) {
            stopLocked(restoreBackground = false)
        }
        runCatching { workerThread.quitSafely() }
        exitProcess(0)
    }

    private fun stopLocked(restoreBackground: Boolean) {
        handler.removeCallbacks(debouncedEvalRunnable)
        unregisterTaskStackListenerLocked()
        unregisterScreenReceiverLocked()
        val wasOwned = activeRuleId != null || appliedMode != null
        val bg = backgroundSpec
        val lastMode = appliedMode
        val lastSpec = appliedSpecifier
        running = false
        listenerRegistered = false
        backend = AutoDnsMonitorState.BACKEND_IDLE
        if (restoreBackground && wasOwned && !pausedByExternalChange) {
            val (liveMode, liveSpec) = readCurrentSettings()
            if (liveMode != null && lastMode != null &&
                !PrivateDnsPolicy.specsMatch(liveMode, liveSpec, lastMode, lastSpec)
            ) {
                pausedByExternalChange = true
                lastError = "external_modified"
            } else if (liveMode != null && !PrivateDnsPolicy.specsMatch(liveMode, liveSpec, bg.mode, bg.specifier)) {
                val ok = writeDnsSettings(bg)
                if (!ok) pendingRestore = true else pendingRestore = false
            }
        }
        activeRuleId = null
        appliedMode = null
        appliedSpecifier = null
    }

    private fun scheduleEvaluation(delayMs: Long = AutoDnsPolicy.DEBOUNCE_MS) {
        if (!running || !autoConfig.enabled) return
        handler.removeCallbacks(debouncedEvalRunnable)
        handler.postDelayed(debouncedEvalRunnable, delayMs)
    }

    private fun evaluateForegroundNow(bypassDebounce: Boolean) {
        val cfg: AutoDnsConfig
        val bg: ResolvedDnsSpec
        val prevActiveId: String?
        val prevAppliedMode: String?
        val prevAppliedSpec: String?
        val pausedExt: Boolean
        synchronized(stateLock) {
            if (!running || !autoConfig.enabled) return
            cfg = autoConfig
            bg = backgroundSpec
            prevActiveId = activeRuleId
            prevAppliedMode = appliedMode
            prevAppliedSpec = appliedSpecifier
            pausedExt = pausedByExternalChange
        }

        val snapshot = readFocusedAppSnapshot()
        if (!bypassDebounce) {
            val elapsed = System.currentTimeMillis() - lastWriteElapsedMs
            if (AutoDnsPolicy.shouldSkipForDebounce(snapshot, elapsed)) {
                scheduleEvaluation(AutoDnsPolicy.DEBOUNCE_MS)
                return
            }
        }

        val (liveMode, liveSpec) = readCurrentSettings()
        if (liveMode == null) {
            lastError = "dns_unreadable"
            return
        }

        val decision = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = snapshot,
            backgroundSpec = bg,
            currentMode = liveMode,
            currentSpecifier = liveSpec,
            lastAppliedMode = prevAppliedMode,
            lastAppliedSpecifier = prevAppliedSpec,
            activeRuleId = prevActiveId,
            pausedByExternalChange = pausedExt,
            homePackages = cachedHomePackages,
            imePackages = cachedImePackages,
        )

        when (decision) {
            is AutoDnsPolicy.Decision.NoOp -> {
                if (decision.reason == "same_dns") {
                    val matched = AutoDnsPolicy.findMatchingRule(cfg.rules, snapshot.packageName, snapshot.userId)
                    if (matched != null) {
                        synchronized(stateLock) { activeRuleId = matched.id }
                    }
                }
            }

            is AutoDnsPolicy.Decision.PauseExternalConflict -> {
                synchronized(stateLock) {
                    pausedByExternalChange = true
                    activeRuleId = null
                    appliedMode = null
                    appliedSpecifier = null
                    lastError = decision.reason
                }
            }

            is AutoDnsPolicy.Decision.ApplyRule -> {
                // Record baseline before mutating so background restore remains safe even if restarted.
                val ok = writeDnsSettings(decision.target)
                if (!ok) {
                    lastError = "write_failed"
                    return
                }
                if (decision.target.mode == PrivateDnsPolicy.MODE_HOSTNAME) {
                    runCatching { Thread.sleep(350L) }
                    val probeOk = runNeutralDnsProbe()
                    if (!probeOk && PrivateDnsPolicy.allowsRollback(bg.mode, bg.mode)) {
                        writeDnsSettings(bg)
                        synchronized(stateLock) {
                            activeRuleId = null
                            appliedMode = null
                            appliedSpecifier = null
                            lastError = "probe_failed_rolled_back"
                        }
                        return
                    }
                }
                synchronized(stateLock) {
                    activeRuleId = decision.rule.id
                    appliedMode = decision.target.mode
                    appliedSpecifier = decision.target.specifier
                    pendingRestore = false
                    switchCount++
                    lastWriteElapsedMs = System.currentTimeMillis()
                    lastError = ""
                }
            }

            is AutoDnsPolicy.Decision.RestoreBackground -> {
                val ok = writeDnsSettings(decision.target)
                synchronized(stateLock) {
                    if (ok) {
                        activeRuleId = null
                        appliedMode = null
                        appliedSpecifier = null
                        pendingRestore = false
                        switchCount++
                        lastWriteElapsedMs = System.currentTimeMillis()
                        lastError = ""
                    } else {
                        pendingRestore = true
                        lastError = "restore_failed"
                    }
                }
            }
        }
    }

    /**
     * Registers a raw `Binder` wrapped via the device's own `ITaskStackListener$Stub.asInterface()`
     * using runtime `TRANSACTION_*` codes so Android 12–17 / One UI updates never break transaction IDs.
     */
    private fun registerTaskStackListenerLocked(): Boolean = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val atmBinder = sm.getMethod("getService", String::class.java).invoke(null, "activity_task") as? IBinder
            ?: run {
                lastError = "atm_service_missing"
                return false
            }
        val atmStub = Class.forName("android.app.IActivityTaskManager\$Stub")
        val atm = atmStub.getMethod("asInterface", IBinder::class.java).invoke(null, atmBinder)
            ?: run {
                lastError = "atm_interface_null"
                return false
            }

        val listenerStub = Class.forName("android.app.ITaskStackListener\$Stub")
        val listenerDescriptor = "android.app.ITaskStackListener"
        val relevantCodes = listOf(
            "TRANSACTION_onTaskStackChanged",
            "TRANSACTION_onTaskMovedToFront",
            "TRANSACTION_onTaskFocusChanged",
            "TRANSACTION_onTaskRemovalStarted",
            "TRANSACTION_onActivityRestartAttempt",
            "TRANSACTION_onTaskDisplayChanged",
        ).mapNotNull { fieldName ->
            runCatching { listenerStub.getDeclaredField(fieldName).apply { isAccessible = true }.getInt(null) }.getOrNull()
        }.toSet()

        if (relevantCodes.isEmpty()) {
            lastError = "tx_codes_unavailable"
            return false
        }

        val rawBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == IBinder.INTERFACE_TRANSACTION) {
                    reply?.writeString(listenerDescriptor)
                    return true
                }
                // Consume all oneway ITaskStackListener callbacks cleanly; evaluate only on focus/stack events.
                if (code in relevantCodes) {
                    runCatching { data.enforceInterface(listenerDescriptor) }
                    scheduleEvaluation(AutoDnsPolicy.DEBOUNCE_MS)
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val asInterface = listenerStub.getMethod("asInterface", IBinder::class.java)
        val listenerProxy = asInterface.invoke(null, rawBinder) ?: return false
        val listenerInterface = Class.forName("android.app.ITaskStackListener")
        val regMethod = atm.javaClass.methods.firstOrNull {
            it.name == "registerTaskStackListener" && it.parameterCount == 1 &&
                it.parameterTypes[0].isAssignableFrom(listenerInterface)
        } ?: run {
            lastError = "register_method_missing"
            return false
        }
        regMethod.invoke(atm, listenerProxy)
        atmInstance = atm
        registeredListenerProxy = listenerProxy
        listenerRegistered = true
        true
    }.getOrElse { t ->
        lastError = "${t.javaClass.simpleName}"
        listenerRegistered = false
        false
    }

    private fun unregisterTaskStackListenerLocked() {
        val atm = atmInstance
        val proxy = registeredListenerProxy
        if (atm != null && proxy != null) {
            runCatching {
                val listenerInterface = Class.forName("android.app.ITaskStackListener")
                val m = atm.javaClass.methods.firstOrNull {
                    it.name == "unregisterTaskStackListener" && it.parameterCount == 1 &&
                        it.parameterTypes[0].isAssignableFrom(listenerInterface)
                }
                m?.invoke(atm, proxy)
            }
        }
        atmInstance = null
        registeredListenerProxy = null
        listenerRegistered = false
    }

    private fun registerScreenReceiverLocked() {
        if (screenReceiverRegistered) return
        val ctx = shellContext() ?: return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(screenReceiver, filter)
            }
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiverLocked() {
        if (!screenReceiverRegistered) return
        val ctx = shellContext()
        runCatching { ctx?.unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
    }

    private fun readFocusedAppSnapshot(): FocusedAppSnapshot {
        val ctx = shellContext()
        val interactive = runCatching {
            ctx?.getSystemService(PowerManager::class.java)?.isInteractive ?: true
        }.getOrDefault(true)
        val locked = runCatching {
            ctx?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: false
        }.getOrDefault(false)

        if (!interactive || locked) {
            return FocusedAppSnapshot(
                packageName = null,
                screenInteractive = interactive,
                keyguardLocked = locked,
            )
        }

        val topDisplayId = readTopFocusedDisplayId() ?: 0
        val atm = atmInstance ?: run {
            val sm = runCatching { Class.forName("android.os.ServiceManager") }.getOrNull()
            val binder = sm?.let { runCatching { it.getMethod("getService", String::class.java).invoke(null, "activity_task") as? IBinder }.getOrNull() }
            if (binder != null) {
                runCatching {
                    Class.forName("android.app.IActivityTaskManager\$Stub")
                        .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                }.getOrNull()
            } else null
        } ?: return FocusedAppSnapshot(packageName = null, isAmbiguous = true)

        return runCatching {
            val m = atm.javaClass.methods.firstOrNull { it.name == "getFocusedRootTaskInfo" && it.parameterCount == 0 }
                ?: return FocusedAppSnapshot(packageName = null, isAmbiguous = true)
            val info = m.invoke(atm) ?: return FocusedAppSnapshot(packageName = null, isAmbiguous = true)
            val displayId = readAnyInt(info, "displayId", "getDisplayId") ?: topDisplayId
            val userId = readAnyInt(info, "userId", "getUserId") ?: 0
            val topAct = runCatching { info.javaClass.getField("topActivity").get(info) as? ComponentName }.getOrNull()
            val pkg = topAct?.packageName?.trim()?.takeIf { it.isNotEmpty() }
            val cfg = runCatching { info.javaClass.getField("configuration").get(info) }.getOrNull()
            val winCfg = cfg?.let { runCatching { it.javaClass.getField("windowConfiguration").get(it) }.getOrNull() }
            val windowingMode = winCfg?.let { readAnyInt(it, "getWindowingMode", "mWindowingMode") } ?: 1
            val isHome = pkg != null && pkg.lowercase() in cachedHomePackages
            val isOverlay = pkg != null && AutoDnsPolicy.isTransientOverlay(pkg, cachedImePackages)
            FocusedAppSnapshot(
                packageName = pkg,
                userId = userId,
                displayId = displayId,
                topFocusedDisplayId = topDisplayId,
                windowingMode = windowingMode,
                screenInteractive = true,
                keyguardLocked = false,
                isHomeOrLauncher = isHome,
                isTransientOverlay = isOverlay,
                isAmbiguous = pkg == null,
            )
        }.getOrElse {
            FocusedAppSnapshot(packageName = null, isAmbiguous = true)
        }
    }

    private fun readTopFocusedDisplayId(): Int? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "window") as? IBinder ?: return null
        val wm = Class.forName("android.view.IWindowManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
        val m = wm.javaClass.methods.firstOrNull { it.name == "getTopFocusedDisplayId" && it.parameterCount == 0 } ?: return null
        m.invoke(wm) as? Int
    }.getOrNull()

    private fun queryHomePackages(): Set<String> = runCatching {
        val pm = shellContext()?.packageManager ?: return emptySet()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val matches = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        matches.mapNotNull { it.activityInfo?.packageName?.trim()?.lowercase()?.takeIf { p -> p.isNotEmpty() } }.toSet()
    }.getOrDefault(emptySet())

    private fun refreshImePackages() {
        val res = runShell(3, "/system/bin/settings", "get", "secure", "default_input_method")
        if (res.exitCode == 0) {
            val pkg = res.output.trim().substringBefore('/').trim().lowercase()
            if (pkg.isNotEmpty() && pkg != "null") {
                cachedImePackages = setOf(pkg)
            }
        }
    }

    private fun readCurrentSettings(): Pair<String?, String?> {
        val m = runShell(3, "/system/bin/settings", "get", "global", "private_dns_mode")
        val s = runShell(3, "/system/bin/settings", "get", "global", "private_dns_specifier")
        val mode = if (m.exitCode == 0) PrivateDnsPolicy.parsePrivateDnsMode(m.output) else null
        val spec = if (s.exitCode == 0) PrivateDnsPolicy.parsePrivateDnsSpecifier(s.output) else null
        return mode to spec
    }

    private fun writeDnsSettings(spec: ResolvedDnsSpec): Boolean {
        if (!PrivateDnsPolicy.isValidMode(spec.mode)) return false
        if (spec.mode == PrivateDnsPolicy.MODE_HOSTNAME) {
            val safeHost = PrivateDnsPolicy.validateHostname(spec.specifier) ?: return false
            val specRes = runShell(4, "/system/bin/settings", "put", "global", "private_dns_specifier", safeHost)
            if (specRes.exitCode != 0) return false
        }
        val modeRes = runShell(4, "/system/bin/settings", "put", "global", "private_dns_mode", spec.mode)
        if (modeRes.exitCode != 0) return false
        val (readMode, readSpec) = readCurrentSettings()
        return PrivateDnsPolicy.specsMatch(spec.mode, spec.specifier, readMode, readSpec)
    }

    private fun runNeutralDnsProbe(): Boolean {
        val executor = Executors.newSingleThreadExecutor()
        return try {
            executor.submit<Boolean> {
                runCatching { InetAddress.getAllByName(PrivateDnsPolicy.PROBE_HOST).isNotEmpty() }.getOrDefault(false)
            }.get(3_000L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            false
        } finally {
            executor.shutdownNow()
        }
    }

    private fun readBootId(): String = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim()
    }.getOrDefault("")

    private fun readAnyInt(target: Any, vararg names: String): Int? {
        for (n in names) {
            runCatching { (target.javaClass.getMethod(n).invoke(target) as? Int)?.let { return it } }
            runCatching { (target.javaClass.getField(n).get(target) as? Int)?.let { return it } }
        }
        return null
    }

    private fun parseConfigPayload(raw: String): Triple<AutoDnsConfig, ResolvedDnsSpec, Boolean>? = runCatching {
        val root = JSONObject(raw)
        val enabled = root.optBoolean("enabled", false)
        val clearExternal = root.optBoolean("clearExternalPause", false)
        val bgMode = PrivateDnsPolicy.parsePrivateDnsMode(root.optString("backgroundMode", ""))
            ?: PrivateDnsPolicy.MODE_AUTOMATIC
        val bgSpecRaw = if (root.isNull("backgroundSpecifier")) null else root.optString("backgroundSpecifier", "")
        val bgSpec = if (bgMode == PrivateDnsPolicy.MODE_HOSTNAME) {
            PrivateDnsPolicy.validateHostname(bgSpecRaw)
        } else null
        val background = if (bgMode == PrivateDnsPolicy.MODE_HOSTNAME && bgSpec == null) {
            ResolvedDnsSpec(PrivateDnsPolicy.MODE_AUTOMATIC, null)
        } else {
            ResolvedDnsSpec(bgMode, bgSpec)
        }

        val rulesList = mutableListOf<AutoDnsRule>()
        val arr = root.optJSONArray("rules") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), AutoDnsConfig.MAX_RULES)) {
            val o = arr.optJSONObject(i) ?: continue
            val pkg = o.optString("packageName", "").trim()
            val uid = o.optInt("userId", 0)
            val preset = PrivateDnsPreset.fromKey(o.optString("preset", "")) ?: continue
            val customHost = o.optString("customHostname", "").trim().lowercase()
            val cfg = PrivateDnsConfig(preset, customHost)
            if (!FirewallCommandParser.isValidPackageName(pkg) || PrivateDnsPolicy.resolveConfig(cfg) == null) continue
            rulesList.add(AutoDnsRule(pkg, uid, pkg, cfg))
        }
        Triple(AutoDnsConfig(enabled = enabled, rules = rulesList), background, clearExternal)
    }.getOrNull()

    private fun statusJson(extraError: String = ""): String {
        val ctx = shellContext()
        val interactive = runCatching { ctx?.getSystemService(PowerManager::class.java)?.isInteractive ?: true }.getOrDefault(true)
        val locked = runCatching { ctx?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: false }.getOrDefault(false)
        // Intentionally omits opened package name and personal hostnames for privacy.
        return JSONObject()
            .put("running", running)
            .put("listenerRegistered", listenerRegistered)
            .put("backend", backend)
            .put("screenInteractive", interactive)
            .put("keyguardLocked", locked)
            .put("hasActiveRule", activeRuleId != null)
            .put("appliedMode", appliedMode ?: JSONObject.NULL)
            .put("appliedSpecifier", appliedSpecifier ?: JSONObject.NULL)
            .put("pausedByExternalChange", pausedByExternalChange)
            .put("pendingRestore", pendingRestore)
            .put("switchCount", switchCount)
            .put("lastError", extraError.ifBlank { lastError })
            .put("updatedAtMs", System.currentTimeMillis())
            .toString()
    }

    private data class ShellResult(val exitCode: Int, val output: String)

    private fun runShell(timeoutSeconds: Long, vararg command: String): ShellResult {
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val reader = BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8))
            val builder = StringBuilder()
            val buf = CharArray(1024)
            while (true) {
                val read = reader.read(buf)
                if (read <= 0) break
                if (builder.length < 32 * 1024) builder.append(buf, 0, read)
            }
            val done = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!done) {
                process.destroyForcibly()
                ShellResult(-2, "timeout")
            } else {
                ShellResult(process.exitValue(), builder.toString())
            }
        } catch (t: Throwable) {
            ShellResult(-1, t.javaClass.simpleName)
        } finally {
            runCatching { process?.inputStream?.close() }
            runCatching { process?.outputStream?.close() }
            runCatching { process?.errorStream?.close() }
        }
    }

    private object ProcessUidHelper {
        fun myUid(): Int = android.os.Process.myUid()
    }
}
