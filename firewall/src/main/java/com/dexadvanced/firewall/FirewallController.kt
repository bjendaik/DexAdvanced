package com.dexadvanced.firewall

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.dexadvanced.firewall.FirewallRuleEngine.withEvent
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates Firewall state, serialized Shizuku mutations, strict pre/post verification,
 * CoreServices RecoveryRegistry integration, and diagnostic export.
 */
object FirewallController {
    const val MODULE_ID = FirewallClient.MODULE_ID

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val initialized = AtomicBoolean(false)
    private val recoveryRegistered = AtomicBoolean(false)
    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

    private val _uiState = MutableStateFlow(FirewallUiState())
    val uiState: StateFlow<FirewallUiState> = _uiState.asStateFlow()

    fun ensureInitialized(context: Context) {
        val app = context.applicationContext ?: context
        registerRecoveryProvider()
        if (initialized.compareAndSet(false, true)) {
            val loaded = FirewallStore.load(app)
            _uiState.update { it.copy(store = loaded) }
            scope.launch { refreshAll(app) }
        }
    }

    fun refreshAsync(context: Context) {
        val app = context.applicationContext ?: context
        scope.launch { refreshAll(app) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun updateFilter(filter: FirewallAppFilter) {
        _uiState.update { it.copy(filter = filter) }
    }

    fun cachedIcon(packageName: String): ImageBitmap? = iconCache[packageName]

    suspend fun loadIconIfNeeded(context: Context, packageName: String, userId: Int): ImageBitmap? {
        iconCache[packageName]?.let { return it }
        val app = context.applicationContext ?: context
        val bytes = withContext(Dispatchers.IO) {
            FirewallClient.loadAppIconPng(app, packageName, userId, 72)
        } ?: return null
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull() ?: return null
        iconCache[packageName] = bitmap
        return bitmap
    }

    suspend fun refreshAll(context: Context): FirewallProbeResult = opMutex.withLock {
        val app = context.applicationContext ?: context
        val store = FirewallStore.load(app)
        _uiState.update { it.copy(isBusy = true, store = store) }
        try {
            val shizukuStatus = ShizukuAccess.status()
            if (shizukuStatus != ShizukuStatus.READY) {
                val mapped = mapShizukuState(shizukuStatus)
                val probe = FirewallProbeResult(
                    supportState = mapped,
                    detail = shizukuStatus.name,
                    probedAtMs = System.currentTimeMillis(),
                )
                _uiState.update {
                    it.copy(
                        probe = probe,
                        isBusy = false,
                        busyPackage = null,
                        lastRefreshMs = probe.probedAtMs,
                    )
                }
                return@withLock probe
            }

            val probe = runProbeLocked(app, store)
            val bootReset = FirewallRuleEngine.isPostRebootReset(
                store = store,
                currentBootId = probe.bootId,
                chain3Enabled = probe.chain3Enabled,
                bpfBlockedUids = probe.trafficController.blockedUids,
            )
            val appsJson = FirewallClient.listInstalledApps(app)
            val apps = if (appsJson != null) {
                parseApps(appsJson, probe, store, app.packageName)
            } else {
                _uiState.value.apps.map { old ->
                    recomputeAppState(old, probe, store, app.packageName)
                }
            }

            _uiState.update {
                it.copy(
                    probe = probe,
                    apps = apps,
                    store = store,
                    bootResetDetected = bootReset,
                    isBusy = false,
                    busyPackage = null,
                    lastRefreshMs = System.currentTimeMillis(),
                )
            }
            probe
        } catch (t: Throwable) {
            DiagnosticLog.report(app, MODULE_ID, "refresh", t)
            val fallback = FirewallProbeResult(
                supportState = FirewallSupportState.SERVICE_BIND_FAILED,
                detail = t.javaClass.simpleName,
                probedAtMs = System.currentTimeMillis(),
            )
            _uiState.update { it.copy(probe = fallback, isBusy = false, busyPackage = null) }
            fallback
        }
    }

    data class ToggleOutcome(val success: Boolean, val detail: String)

    suspend fun toggleApp(
        context: Context,
        packageName: String,
        wantBlocked: Boolean,
    ): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        val currentState = _uiState.value
        val targetApp = currentState.apps.firstOrNull { it.packageName == packageName }
            ?: return@withLock ToggleOutcome(false, "app_not_found")

        _uiState.update { it.copy(isBusy = true, busyPackage = packageName) }
        try {
            val shizukuStatus = ShizukuAccess.status()
            if (shizukuStatus != ShizukuStatus.READY) {
                return@withLock finishWithMessage(app, false, "shizuku_${shizukuStatus.name.lowercase()}")
            }

            var store = FirewallStore.load(app)
            val preProbe = runProbeLocked(app, store)
            val preApp = recomputeAppState(targetApp, preProbe, store, app.packageName)
            val decision = FirewallRuleEngine.planBlockApp(preApp, preProbe, store, wantBlocked)
            if (!decision.allowed) {
                store = store.withEvent(
                    FirewallAuditEvent(
                        timestampMs = System.currentTimeMillis(),
                        action = if (wantBlocked) "BLOCK_REFUSED" else "ALLOW_REFUSED",
                        packageName = packageName,
                        uid = targetApp.uid,
                        result = "DENIED",
                        detail = decision.reason,
                    ),
                )
                FirewallStore.save(app, store)
                _uiState.update { it.copy(probe = preProbe, store = store) }
                return@withLock finishWithMessage(app, false, decision.reason)
            }

            val useUserFlag = preProbe.help.supportsUserFlag && preApp.userId != 0
            val initialPkgState = FirewallClient.readPackageFirewallState(
                app,
                preApp.packageName,
                preApp.userId,
                preApp.uid,
                useUserFlag,
            )
            val initialPkgEnabled = initialPkgState?.afterPkgEnabled ?: true
            val initialChain3 = preProbe.chain3Enabled ?: false
            val journalBeforeAction = store
            var activatedChain3Now = false

            // Write-ahead recovery journal BEFORE mutating any system firewall rule.
            if (wantBlocked) {
                val pendingNowMs = System.currentTimeMillis()
                val existingRule = store.ownedRules[preApp.uid]
                val pendingRule = OwnedRule(
                    uid = preApp.uid,
                    userId = preApp.userId,
                    packageName = preApp.packageName,
                    label = preApp.label,
                    initialEnabled = existingRule?.initialEnabled ?: initialPkgEnabled,
                    appliedAtMs = pendingNowMs,
                    verified = false,
                )
                val walStore = store.copy(
                    bootId = preProbe.bootId.ifBlank { store.bootId },
                    initialChain3Enabled = store.initialChain3Enabled ?: initialChain3,
                    moduleActivatedChain3 = store.moduleActivatedChain3 || decision.needsEnableChain3,
                    ownedRules = store.ownedRules + (preApp.uid to pendingRule),
                ).withEvent(
                    FirewallAuditEvent(
                        timestampMs = pendingNowMs,
                        action = "BLOCK_PENDING",
                        packageName = preApp.packageName,
                        uid = preApp.uid,
                        result = "JOURNALED",
                        detail = "enable_chain3=${decision.needsEnableChain3}",
                    ),
                )
                if (FirewallStore.save(app, walStore).isFailure) {
                    return@withLock finishWithMessage(app, false, "journal_write_failed")
                }
                store = walStore
            }

            if (decision.needsEnableChain3) {
                val enableReply = FirewallClient.setChain3Enabled(app, true)
                if (enableReply == null || enableReply.exitCode != 0 || enableReply.afterChain3 != true) {
                    val detail = "chain3_enable_failed:${enableReply?.output ?: "no_reply"}"
                    // Roll back pending journal only if chain3 is confirmed still disabled and no prior owned rule existed.
                    store = if (enableReply?.afterChain3 == false && preApp.uid !in journalBeforeAction.ownedRules) {
                        journalBeforeAction
                    } else {
                        store
                    }.withEvent(
                        FirewallAuditEvent(
                            timestampMs = System.currentTimeMillis(),
                            action = "ENABLE_CHAIN3",
                            packageName = packageName,
                            uid = preApp.uid,
                            result = "FAILED",
                            detail = detail,
                        ),
                    )
                    FirewallStore.save(app, store)
                    return@withLock finishWithMessage(app, false, detail)
                }
                activatedChain3Now = true
            }

            // Execute per-package rule mutation (`false` = block, `true` = allow).
            val targetEnabled = !wantBlocked
            val reply = FirewallClient.setPackageNetworkingEnabled(
                app,
                preApp.packageName,
                preApp.userId,
                preApp.uid,
                targetEnabled,
                useUserFlag,
            )
            if (reply == null) {
                // Roll back chain3 if we just enabled it and nothing else was added.
                if (activatedChain3Now && journalBeforeAction.ownedRules.isEmpty()) {
                    val rb = FirewallClient.setChain3Enabled(app, false)
                    if (rb != null && rb.afterChain3 == false) {
                        store = journalBeforeAction
                        FirewallStore.save(app, store)
                    }
                }
                return@withLock finishWithMessage(app, false, "service_unavailable")
            }

            val verify = FirewallRuleEngine.verifyEffectiveState(
                uid = preApp.uid,
                chain3Enabled = reply.afterChain3,
                packageNetworkingEnabled = reply.afterPkgEnabled,
                trafficController = reply.afterTc,
            )
            val expectedState = if (wantBlocked) NetworkAccessState.BLOCKED else NetworkAccessState.ALLOWED
            val nowMs = System.currentTimeMillis()

            if (!verify.verified || verify.state != expectedState) {
                // Never claim success if post-state verification fails or mismatches!
                var rollbackClean = false
                if (activatedChain3Now && journalBeforeAction.ownedRules.isEmpty()) {
                    val rb = FirewallClient.setChain3Enabled(app, false)
                    rollbackClean = rb != null && rb.afterChain3 == false && preApp.uid !in rb.afterTc.blockedUids
                }
                val baseAfterFailure = if (wantBlocked && rollbackClean && preApp.uid !in journalBeforeAction.ownedRules) {
                    journalBeforeAction
                } else {
                    store
                }
                store = baseAfterFailure.withEvent(
                    FirewallAuditEvent(
                        timestampMs = nowMs,
                        action = if (wantBlocked) "BLOCK" else "ALLOW",
                        packageName = preApp.packageName,
                        uid = preApp.uid,
                        result = "UNVERIFIED",
                        detail = verify.detail,
                    ),
                )
                FirewallStore.save(app, store)
                val postProbe = runProbeLocked(app, store)
                _uiState.update {
                    it.copy(
                        probe = postProbe,
                        store = store,
                        apps = it.apps.map { entry ->
                            if (entry.packageName == packageName) {
                                recomputeAppState(entry, postProbe, store, app.packageName)
                                    .copy(lastError = verify.detail, lastVerifiedAtMs = nowMs)
                            } else {
                                recomputeAppState(entry, postProbe, store, app.packageName)
                            }
                        },
                    )
                }
                return@withLock finishWithMessage(app, false, "verification_failed:${verify.detail}")
            }

            store = if (wantBlocked) {
                FirewallRuleEngine.recordRuleApplied(
                    store = store,
                    bootId = preProbe.bootId,
                    initialChain3BeforeAction = initialChain3,
                    moduleJustActivatedChain3 = activatedChain3Now,
                    app = preApp,
                    initialPackageEnabled = initialPkgEnabled,
                    nowMs = nowMs,
                )
            } else {
                FirewallRuleEngine.recordRuleRemoved(
                    store = store,
                    uid = preApp.uid,
                    packageName = preApp.packageName,
                    nowMs = nowMs,
                )
            }

            // If user just unblocked the very last module-owned rule and module turned chain3 on, restore chain3 off.
            if (!wantBlocked && store.ownedRules.isEmpty()) {
                val restorePlan = FirewallRuleEngine.planRestoreAll(store, reply.afterTc.blockedUids)
                if (restorePlan.disableChain3AfterRestore) {
                    val disableReply = FirewallClient.setChain3Enabled(app, false)
                    if (disableReply != null && disableReply.afterChain3 == false) {
                        store = store.copy(
                            moduleActivatedChain3 = false,
                            initialChain3Enabled = null,
                            bootId = "",
                        ).withEvent(
                            FirewallAuditEvent(
                                timestampMs = nowMs,
                                action = "DISABLE_CHAIN3",
                                result = "VERIFIED",
                                detail = "no_owned_rules_remaining",
                            ),
                        )
                    }
                }
            }

            FirewallStore.save(app, store)
            val postProbe = runProbeLocked(app, store)
            _uiState.update {
                it.copy(
                    probe = postProbe,
                    store = store,
                    bootResetDetected = false,
                    apps = it.apps.map { entry ->
                        recomputeAppState(entry, postProbe, store, app.packageName)
                            .copy(lastError = "", lastVerifiedAtMs = nowMs)
                    },
                )
            }
            finishWithMessage(app, true, verify.detail)
        } catch (t: Throwable) {
            DiagnosticLog.report(app, MODULE_ID, "toggle:$packageName", t)
            finishWithMessage(app, false, t.javaClass.simpleName)
        } finally {
            _uiState.update { it.copy(isBusy = false, busyPackage = null) }
        }
    }

    data class RestoreOutcome(val success: Boolean, val restoredCount: Int, val failedCount: Int, val message: String)

    suspend fun restoreAllOwnedRules(context: Context): RestoreOutcome = opMutex.withLock {
        restoreAllOwnedRulesLocked(context.applicationContext ?: context, reason = "manual_restore")
    }

    private suspend fun restoreAllOwnedRulesLocked(app: Context, reason: String): RestoreOutcome {
        _uiState.update { it.copy(isBusy = true, busyPackage = null) }
        try {
            var store = FirewallStore.load(app)
            if (store.corrupted) {
                return RestoreOutcome(false, 0, 1, "journal_corrupted")
            }
            if (store.ownedRules.isEmpty() && !store.moduleActivatedChain3) {
                return RestoreOutcome(true, 0, 0, "no_owned_rules")
            }

            val shizukuStatus = ShizukuAccess.status()
            if (shizukuStatus != ShizukuStatus.READY) {
                return RestoreOutcome(false, 0, store.ownedRules.size, "shizuku_${shizukuStatus.name.lowercase()}")
            }

            val probe = runProbeLocked(app, store)
            if (!probe.help.allRequiredCommandsPresent || !probe.trafficController.readable) {
                // If device rebooted and chain3 could not be checked, fail safe instead of wiping journal.
                return RestoreOutcome(false, 0, store.ownedRules.size, "support_${probe.supportState.name.lowercase()}")
            }

            // If device rebooted and Android already cleared every owned rule + chain3 is false, finalize cleanly.
            val postRebootCleared = FirewallRuleEngine.isPostRebootReset(
                store = store,
                currentBootId = probe.bootId,
                chain3Enabled = probe.chain3Enabled,
                bpfBlockedUids = probe.trafficController.blockedUids,
            )
            if (postRebootCleared) {
                val clearedCount = store.ownedRules.size
                val nowMs = System.currentTimeMillis()
                store = store.copy(
                    bootId = "",
                    initialChain3Enabled = null,
                    moduleActivatedChain3 = false,
                    ownedRules = emptyMap(),
                ).withEvent(
                    FirewallAuditEvent(
                        timestampMs = nowMs,
                        action = "RESTORE_ALL",
                        result = "CLEARED_ON_REBOOT",
                        detail = "reason=$reason,count=$clearedCount",
                    ),
                )
                FirewallStore.save(app, store)
                _uiState.update {
                    it.copy(
                        probe = probe,
                        store = store,
                        bootResetDetected = false,
                        apps = it.apps.map { entry -> recomputeAppState(entry, probe, store, app.packageName) },
                    )
                }
                return RestoreOutcome(true, clearedCount, 0, "cleared_on_reboot")
            }

            val plan = FirewallRuleEngine.planRestoreAll(store, probe.trafficController.blockedUids)
            var restored = 0
            var failed = 0
            val nowMs = System.currentTimeMillis()

            for (rule in plan.rulesToRestore) {
                val useUserFlag = probe.help.supportsUserFlag && rule.userId != 0
                val stillBlocked = rule.uid in probe.trafficController.blockedUids
                if (!stillBlocked && rule.initialEnabled) {
                    store = FirewallRuleEngine.recordRuleRemoved(
                        store, rule.uid, rule.packageName, nowMs,
                        action = "RESTORE", detail = "already_allowed",
                    )
                    restored++
                    continue
                }
                val reply = FirewallClient.setPackageNetworkingEnabled(
                    app,
                    rule.packageName,
                    rule.userId,
                    rule.uid,
                    rule.initialEnabled,
                    useUserFlag,
                )
                if (reply == null) {
                    failed++
                    continue
                }
                val expectedDenied = !rule.initialEnabled
                val actualDenied = rule.uid in reply.afterTc.blockedUids
                if (reply.afterTc.readable && reply.afterPkgEnabled == rule.initialEnabled && actualDenied == expectedDenied) {
                    store = FirewallRuleEngine.recordRuleRemoved(
                        store, rule.uid, rule.packageName, nowMs,
                        action = "RESTORE", detail = "reason=$reason",
                    )
                    restored++
                } else {
                    failed++
                    store = store.withEvent(
                        FirewallAuditEvent(
                            timestampMs = nowMs,
                            action = "RESTORE",
                            packageName = rule.packageName,
                            uid = rule.uid,
                            result = "FAILED",
                            detail = "pkg=${reply.afterPkgEnabled},bpfDenied=$actualDenied",
                        ),
                    )
                }
            }

            val postProbeBeforeChain = runProbeLocked(app, store)
            if (failed == 0 && store.ownedRules.isEmpty()) {
                val finalPlan = FirewallRuleEngine.planRestoreAll(store, postProbeBeforeChain.trafficController.blockedUids)
                if (finalPlan.disableChain3AfterRestore) {
                    val disableReply = FirewallClient.setChain3Enabled(app, false)
                    if (disableReply != null && disableReply.afterChain3 == false) {
                        store = store.copy(
                            bootId = "",
                            initialChain3Enabled = null,
                            moduleActivatedChain3 = false,
                        ).withEvent(
                            FirewallAuditEvent(
                                timestampMs = nowMs,
                                action = "DISABLE_CHAIN3",
                                result = "VERIFIED",
                                detail = "reason=$reason",
                            ),
                        )
                    } else {
                        failed++
                    }
                } else {
                    store = store.copy(
                        bootId = "",
                        initialChain3Enabled = null,
                        moduleActivatedChain3 = false,
                    ).withEvent(
                        FirewallAuditEvent(
                            timestampMs = nowMs,
                            action = "RESTORE_CHAIN3_SKIPPED",
                            result = "SAFE_KEEP",
                            detail = finalPlan.skipDisableReason,
                        ),
                    )
                }
            }

            FirewallStore.save(app, store)
            val postProbe = runProbeLocked(app, store)
            _uiState.update {
                it.copy(
                    probe = postProbe,
                    store = store,
                    bootResetDetected = false,
                    apps = it.apps.map { entry -> recomputeAppState(entry, postProbe, store, app.packageName) },
                )
            }
            val msg = if (failed == 0) "restored:$restored" else "partial:restored=$restored,failed=$failed"
            return RestoreOutcome(failed == 0, restored, failed, msg)
        } finally {
            _uiState.update { it.copy(isBusy = false, busyPackage = null) }
        }
    }

    suspend fun prepareForRemoval(context: Context) = opMutex.withLock {
        val app = context.applicationContext ?: context
        val outcome = restoreAllOwnedRulesLocked(app, reason = "module_removal")
        FirewallClient.disconnect()
        if (!outcome.success) {
            throw IllegalStateException("Firewall rules could not be restored before removal: ${outcome.message}")
        }
    }

    suspend fun prepareForPackageChange(context: Context) = opMutex.withLock {
        val app = context.applicationContext ?: context
        val outcome = restoreAllOwnedRulesLocked(app, reason = "module_update")
        FirewallClient.disconnect()
        if (!outcome.success) {
            throw IllegalStateException("Firewall rules could not be restored before update: ${outcome.message}")
        }
    }

    fun exportBackup(context: Context): JSONObject {
        val app = context.applicationContext ?: context
        return FirewallStore.encode(FirewallStore.load(app))
    }

    fun applyBackup(context: Context, data: JSONObject) {
        val app = context.applicationContext ?: context
        val decoded = FirewallStore.decode(data.toString())
        if (!decoded.corrupted) {
            // Never auto-block on backup restore in DEV1; store events safely for inspection only.
            FirewallStore.save(app, decoded.copy(ownedRules = emptyMap(), moduleActivatedChain3 = false))
            _uiState.update { it.copy(store = FirewallStore.load(app)) }
        }
    }

    fun collectDiagnostics(context: Context): List<String> {
        val state = _uiState.value
        val p = state.probe
        val s = state.store
        val secureFolderUsers = p.users.filter { it.badge == UserProfileBadge.SECURE_FOLDER }.map { it.userId }
        val lastErr = s.events.firstOrNull { it.result != "VERIFIED" && it.result != "JOURNALED" && it.result != "CLEARED_ON_REBOOT" }
            ?.let { "${it.action}:${it.packageName}:${it.result}(${it.detail})" }
            ?: state.lastMessage.ifBlank { "none" }
        val recent = s.events.take(5).joinToString("; ") { "${it.action}:${it.packageName}:${it.result}" }.ifBlank { "none" }
        val lines = listOf(
            "fw.supportState=${p.supportState.name}; sdk=${p.androidSdk}; oneUi=${p.oneUiPlatform}; detail=${p.detail}",
            "fw.shizuku=${ShizukuAccess.status().name}; shellUid=${p.shellUid}; bind=${FirewallClient.lastBindDiagnostic()}; cmApi=${p.hasConnectivityManagerSetUidFirewallRule}",
            "fw.chain3Enabled=${p.chain3Enabled}; initial=${s.initialChain3Enabled}; activated=${s.moduleActivatedChain3}; bootReset=${state.bootResetDetected}",
            "fw.chain3Raw=${p.rawChain3Output.replace("\n", " ").take(180)}; exitCode=${p.chain3ExitCode}",
            "fw.commands=${p.help.matchedCommands.joinToString(",")}; userFlag=${p.help.supportsUserFlag}",
            "fw.bpfReadable=${p.trafficController.readable}; fmt=${p.trafficController.formatLabel}; entries=${p.trafficController.totalOwnerEntries}; blocked=${p.trafficController.blockedUids.size}; foreign=${p.foreignBlockedUids.size}; tcExit=${p.tcExitCode}",
            "fw.bpfSummary=${p.trafficController.summary.replace("\n", " | ").take(320)}",
            "fw.ownedRules=${s.ownedRules.size}; journalCorrupt=${s.corrupted}; apps=${state.apps.size}; uiBlocked=${state.blockedCount}; uiUnverified=${state.unverifiedCount}",
            "fw.users=${p.users.joinToString(",") { "${it.userId}:${it.badge.name}" }.ifBlank { "none" }}; secureFolder=${secureFolderUsers.joinToString(",").ifBlank { "none" }}",
            "fw.helpExcerpt=${p.help.excerpt.replace("\n", " | ").take(320)}",
            "fw.lastError=${lastErr.replace("\n", " ").take(260)}",
            "fw.recentEvents=${recent.replace("\n", " ").take(260)}",
        )
        return lines.take(12)
    }

    fun recentActivityLogs(): List<String> =
        _uiState.value.store.events.take(20).map { ev ->
            val target = if (ev.packageName.isNotEmpty()) " ${ev.packageName}" else ""
            val detail = if (ev.detail.isNotEmpty()) " (${ev.detail})" else ""
            "[${ev.action}]$target -> ${ev.result}$detail"
        }

    private fun registerRecoveryProvider() {
        if (!recoveryRegistered.compareAndSet(false, true)) return
        CoreServices.recovery().register(object : RecoveryRegistry.Provider {
            override fun moduleId(): String = MODULE_ID

            override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
                val ctx = context as? Context ?: return emptyList()
                val store = FirewallStore.load(ctx)
                if (store.corrupted) {
                    return listOf(
                        RecoveryRegistry.Item(
                            "firewall.journal_corrupted",
                            MODULE_ID,
                            "Firewall recovery journal",
                            "Recovery journal cannot be parsed",
                            true,
                            false,
                            true,
                            "Open Internet Firewall and inspect diagnostics before removing.",
                        ),
                    )
                }
                if (store.ownedRules.isEmpty() && !store.moduleActivatedChain3) {
                    return emptyList()
                }
                val canRecover = ShizukuAccess.status() == ShizukuStatus.READY
                return listOf(
                    RecoveryRegistry.Item(
                        "firewall.active_rules",
                        MODULE_ID,
                        "Firewall active rules (${store.ownedRules.size})",
                        "Active module-owned chain3 rules require restoration",
                        true,
                        canRecover,
                        false,
                        "Start Shizuku and tap Restore All Rules in Internet Firewall.",
                    ),
                )
            }

            override fun recover(context: Any?): String {
                val ctx = context as? Context ?: throw IllegalStateException("Missing context")
                val outcome = runBlocking { restoreAllOwnedRules(ctx) }
                if (!outcome.success) throw IllegalStateException(outcome.message)
                return outcome.message
            }

            override fun canRecoverOnPackageChange(): Boolean = true
        })
    }

    private suspend fun runProbeLocked(app: Context, store: FirewallStoreState): FirewallProbeResult {
        val reply = FirewallClient.probeFirewall(app)
        if (!reply.ok || reply.json == null) {
            return FirewallProbeResult(
                supportState = FirewallSupportState.SERVICE_BIND_FAILED,
                detail = reply.error,
                probedAtMs = System.currentTimeMillis(),
            )
        }
        val j = reply.json
        val help = HelpCapabilities(
            hasGetChain3 = j.optBoolean("hasGetChain3", false),
            hasSetChain3 = j.optBoolean("hasSetChain3", false),
            hasGetPackageNetworking = j.optBoolean("hasGetPackageNetworking", false),
            hasSetPackageNetworking = j.optBoolean("hasSetPackageNetworking", false),
            supportsUserFlag = j.optBoolean("supportsUserFlag", false),
            matchedCommands = parseStringList(j.optJSONArray("matchedCommands")),
            excerpt = j.optString("helpExcerpt", ""),
        )
        val chain3 = if (!j.has("chain3Enabled") || j.isNull("chain3Enabled")) null else j.optBoolean("chain3Enabled")
        val tcBlocked = parseIntSet(j.optJSONArray("tcBlockedUids"))
        val tc = TrafficControllerSnapshot(
            readable = j.optBoolean("tcReadable", false),
            hasUidOwnerMap = j.optBoolean("tcHasUidOwnerMap", false),
            chain3FlagEnabled = if (!j.has("tcChain3Flag") || j.isNull("tcChain3Flag")) null else j.optBoolean("tcChain3Flag"),
            blockedUids = tcBlocked,
            formatLabel = j.optString("tcFormat", "unreadable"),
            totalOwnerEntries = j.optInt("tcTotalEntries", 0),
            summary = j.optString("tcSummary", ""),
        )
        val users = parseUsersArray(j.optJSONArray("users"))
        val shellUid = j.optInt("shellUid", -1)
        val foreign = FirewallSafetyPolicy.findForeignBlockedUids(tc.blockedUids, store.ownedRules)
        val supportState = FirewallSafetyPolicy.classifySupportState(
            shellUid = shellUid,
            help = help,
            chain3Enabled = chain3,
            trafficController = tc,
            ownedRules = store.ownedRules,
            corruptedJournal = store.corrupted,
        )
        return FirewallProbeResult(
            supportState = supportState,
            androidSdk = j.optInt("androidSdk", 0),
            oneUiPlatform = j.optInt("oneUiPlatform", 0),
            shellUid = shellUid,
            bootId = j.optString("bootId", ""),
            help = help,
            hasConnectivityManagerSetUidFirewallRule = j.optBoolean("hasConnectivityManagerSetUidFirewallRule", false),
            chain3Enabled = chain3,
            trafficController = tc,
            users = users,
            foreignBlockedUids = foreign,
            rawChain3Output = j.optString("chain3Raw", ""),
            chain3ExitCode = j.optInt("chain3ExitCode", -1),
            tcExitCode = j.optInt("tcExitCode", -1),
            detail = "cmds=${help.matchedCommands.size},tc=${tc.formatLabel},foreign=${foreign.size}",
            probedAtMs = System.currentTimeMillis(),
        )
    }

    private fun parseApps(
        json: JSONObject,
        probe: FirewallProbeResult,
        store: FirewallStoreState,
        selfPkg: String,
    ): List<FirewallAppEntry> {
        val arr = json.optJSONArray("apps") ?: return emptyList()
        val result = ArrayList<FirewallAppEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pkg = o.optString("packageName", "").trim()
            if (!FirewallCommandParser.isValidPackageName(pkg)) continue
            val uid = o.optInt("uid", -1)
            val userId = o.optInt("userId", FirewallSafetyPolicy.userIdOf(uid))
            val badgeName = o.optString("userBadge", UserProfileBadge.PRIMARY.name)
            val badge = UserProfileBadge.entries.firstOrNull { it.name == badgeName } ?: UserProfileBadge.PRIMARY
            val rawEntry = FirewallAppEntry(
                packageName = pkg,
                label = o.optString("label", pkg).ifBlank { pkg },
                uid = uid,
                userId = userId,
                appId = o.optInt("appId", FirewallSafetyPolicy.appIdOf(uid)),
                userBadge = badge,
                userLabel = o.optString("userLabel", ""),
                isSystemApp = o.optBoolean("isSystemApp", false),
                isPersistent = o.optBoolean("isPersistent", false),
                holdsInternetPermission = o.optBoolean("holdsInternetPermission", true),
                sharedUidPackages = parseStringList(o.optJSONArray("sharedUidPackages")),
                installedUserIds = parseIntList(o.optJSONArray("installedUserIds")),
            )
            result.add(recomputeAppState(rawEntry, probe, store, selfPkg))
        }
        return result.sortedWith(
            compareByDescending<FirewallAppEntry> { it.networkState == NetworkAccessState.BLOCKED }
                .thenBy { it.isProtected }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label },
        )
    }

    private fun recomputeAppState(
        entry: FirewallAppEntry,
        probe: FirewallProbeResult,
        store: FirewallStoreState,
        selfPkg: String,
    ): FirewallAppEntry {
        val managed = entry.uid in store.ownedRules.keys
        val foreign = entry.uid in probe.foreignBlockedUids
        val protection = FirewallSafetyPolicy.evaluateProtection(
            packageName = entry.packageName,
            uid = entry.uid,
            userId = entry.userId,
            isPersistent = entry.isPersistent,
            holdsInternetPermission = entry.holdsInternetPermission,
            sharedUidPackages = entry.sharedUidPackages,
            installedUserIds = entry.installedUserIds,
            supportsUserFlag = probe.help.supportsUserFlag,
            isForeignRule = foreign,
            selfPackage = selfPkg,
        )
        val netState = FirewallRuleEngine.deriveDisplayState(
            uid = entry.uid,
            chain3Enabled = probe.chain3Enabled,
            trafficController = probe.trafficController,
        )
        return entry.copy(
            protectionReason = protection,
            networkState = netState,
            managedByModule = managed,
            foreignRule = foreign,
        )
    }

    private fun finishWithMessage(app: Context, success: Boolean, detail: String): ToggleOutcome {
        _uiState.update { it.copy(lastMessage = detail) }
        return ToggleOutcome(success, detail)
    }

    private fun mapShizukuState(status: ShizukuStatus): FirewallSupportState = when (status) {
        ShizukuStatus.DISCONNECTED -> FirewallSupportState.SHIZUKU_DISCONNECTED
        ShizukuStatus.PERMISSION_NEEDED -> FirewallSupportState.SHIZUKU_PERMISSION_NEEDED
        ShizukuStatus.UNSUPPORTED_VERSION -> FirewallSupportState.SHIZUKU_UNSUPPORTED_VERSION
        ShizukuStatus.UNSUPPORTED_UID -> FirewallSupportState.SHIZUKU_UNSUPPORTED_UID
        ShizukuStatus.UNAVAILABLE -> FirewallSupportState.SHIZUKU_UNAVAILABLE
        ShizukuStatus.READY -> FirewallSupportState.PROBING
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) add(s)
            }
        }
    }

    private fun parseIntList(arr: JSONArray?): List<Int> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) add(arr.optInt(i))
        }
    }

    private fun parseIntSet(arr: JSONArray?): Set<Int> {
        if (arr == null) return emptySet()
        val set = LinkedHashSet<Int>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optInt(i, -1)
            if (v >= 0) set.add(v)
        }
        return set
    }

    private fun parseUsersArray(arr: JSONArray?): List<AndroidUserInfo> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val badgeName = o.optString("badge", UserProfileBadge.PRIMARY.name)
                val badge = UserProfileBadge.entries.firstOrNull { it.name == badgeName }
                    ?: UserProfileBadge.CLONE_OR_SECONDARY
                add(
                    AndroidUserInfo(
                        userId = o.optInt("userId", 0),
                        name = o.optString("name", ""),
                        flagsHex = o.optString("flagsHex", ""),
                        badge = badge,
                    ),
                )
            }
        }
    }
}
