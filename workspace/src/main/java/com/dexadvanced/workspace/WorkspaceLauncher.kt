package com.dexadvanced.workspace

import android.content.Context
import android.os.Build
import android.view.Display
import com.dexadvanced.shizuku.CorePlatform
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-flight workspace launch orchestrator and live layout capturer.
 * Performs preflight validation, target display verification, sequential launch & placement,
 * and honest post-launch reporting without overlapping runs.
 */
object WorkspaceLauncher {
    private const val STAGE2_LAUNCH_GAP_MS = 180L

    private val launching = AtomicBoolean(false)
    private val mutex = Mutex()

    sealed interface LaunchPreflightResult {
        data object NoApps : LaunchPreflightResult
        data class AppLimitExceeded(val appCount: Int, val maxAllowed: Int) : LaunchPreflightResult
        data object AlreadyRunning : LaunchPreflightResult
        data object ShizukuRequired : LaunchPreflightResult
        data class LayoutOverflow(val appCount: Int, val slotCount: Int) : LaunchPreflightResult
        data class DisplayUnavailable(
            val status: WorkspaceDisplayResolver.ResolveStatus,
            val availableDisplays: List<LiveDisplayInfo>,
        ) : LaunchPreflightResult
        data class Ready(
            val targetDisplay: LiveDisplayInfo,
            val plan: WorkspaceLayoutEngine.LayoutPlan,
        ) : LaunchPreflightResult
    }

    sealed interface LaunchExecutionResult {
        data class Blocked(val reason: LaunchPreflightResult) : LaunchExecutionResult
        data class Completed(val report: WorkspaceLaunchReport) : LaunchExecutionResult
    }

    sealed interface CaptureLayoutResult {
        data object ShizukuRequired : CaptureLayoutResult
        data object Unsupported : CaptureLayoutResult
        data class DisplayUnavailable(val status: WorkspaceDisplayResolver.ResolveStatus) : CaptureLayoutResult
        data object NoActiveWindows : CaptureLayoutResult
        data class TooManyWindows(val capturedApps: List<WorkspaceAppEntry>, val maxAllowed: Int) : CaptureLayoutResult
        data class Captured(val apps: List<WorkspaceAppEntry>) : CaptureLayoutResult
    }

    fun isLaunching(): Boolean = launching.get()

    /** Pure preflight validation helper (directly unit-testable). */
    fun evaluatePreflight(
        profile: WorkspaceProfile,
        shizukuReady: Boolean,
        activeDisplays: List<LiveDisplayInfo>,
    ): LaunchPreflightResult {
        if (profile.apps.isEmpty()) return LaunchPreflightResult.NoApps
        if (profile.apps.size > MAX_APPS_PER_PROFILE) {
            return LaunchPreflightResult.AppLimitExceeded(
                appCount = profile.apps.size,
                maxAllowed = MAX_APPS_PER_PROFILE,
            )
        }
        val plan = WorkspaceLayoutEngine.buildPlan(profile)
        if (plan.hasOverflow) {
            return LaunchPreflightResult.LayoutOverflow(
                appCount = profile.apps.size,
                slotCount = profile.layoutType.slotCount,
            )
        }
        if (!shizukuReady) return LaunchPreflightResult.ShizukuRequired

        val displayResolution = WorkspaceDisplayResolver.resolveTargetDisplay(profile.targetDisplay, activeDisplays)
        if (displayResolution.status != WorkspaceDisplayResolver.ResolveStatus.RESOLVED || displayResolution.display == null) {
            return LaunchPreflightResult.DisplayUnavailable(
                status = displayResolution.status,
                availableDisplays = activeDisplays.filter { it.stateOn },
            )
        }
        return LaunchPreflightResult.Ready(
            targetDisplay = displayResolution.display,
            plan = plan,
        )
    }

    /** Reads live displays using Shizuku metadata when available, falling back to Android DisplayManager. */
    suspend fun readLiveDisplays(context: Context): List<LiveDisplayInfo> = withContext(Dispatchers.IO) {
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            val viaShell = WorkspaceClient.listDisplays(context)
            if (!viaShell.isNullOrEmpty()) {
                return@withContext viaShell.sortedWith(
                    compareByDescending<LiveDisplayInfo> { it.dexPriority }.thenBy { it.displayId },
                )
            }
        }
        readLocalDisplays(context)
    }

    fun readLocalDisplays(context: Context): List<LiveDisplayInfo> {
        val displays = CorePlatform.publicDisplays(context)
        return displays.mapNotNull { display ->
            val id = display.displayId
            if (display.state != Display.STATE_ON) return@mapNotNull null
            val name = display.name?.takeIf { it.isNotBlank() } ?: "Display #$id"
            val mode = display.mode
            val width = mode?.physicalWidth?.takeIf { it > 0 } ?: 1920
            val height = mode?.physicalHeight?.takeIf { it > 0 } ?: 1080
            val kind = when {
                id == Display.DEFAULT_DISPLAY -> DisplayKind.PHONE
                name.contains("phonemirror", ignoreCase = true) -> return@mapNotNull null
                name.contains("dex web", ignoreCase = true) || name.contains("virtual", ignoreCase = true) -> DisplayKind.VIRTUAL
                name.contains("wifi", ignoreCase = true) || name.contains("wireless", ignoreCase = true) -> DisplayKind.WIRELESS_DEX
                else -> DisplayKind.WIRED_DEX
            }
            val dexPriority = when (kind) {
                DisplayKind.WIRED_DEX -> 3
                DisplayKind.WIRELESS_DEX -> 2
                DisplayKind.VIRTUAL -> 1
                else -> 0
            }
            val unique = if (id == Display.DEFAULT_DISPLAY) "local:default" else "fallback:$id:$name"
            LiveDisplayInfo(
                displayId = id,
                uniqueId = unique,
                name = name,
                kind = kind,
                widthPx = width,
                heightPx = height,
                dpi = context.resources.displayMetrics.densityDpi,
                rotation = display.rotation,
                workArea = PixelRect.fromDisplaySize(width, height),
                workAreaSource = "android_display_manager",
                stateOn = true,
                dexPriority = dexPriority,
            )
        }.sortedWith(compareByDescending<LiveDisplayInfo> { it.dexPriority }.thenBy { it.displayId })
    }

    suspend fun launchProfile(
        context: Context,
        profile: WorkspaceProfile,
        isAutoLaunch: Boolean = false,
        minimizeReport: MinimizeAllReport? = null,
        shouldAbort: (() -> String?)? = null,
        onProgress: (index: Int, total: Int, appLabel: String) -> Unit = { _, _, _ -> },
    ): LaunchExecutionResult {
        if (!isAutoLaunch) {
            WorkspaceAutoLaunchManager.onManualLaunchStarted()
        }
        if (!launching.compareAndSet(false, true)) {
            return LaunchExecutionResult.Blocked(LaunchPreflightResult.AlreadyRunning)
        }
        val startMs = System.currentTimeMillis()
        try {
            if (!mutex.tryLock()) {
                return LaunchExecutionResult.Blocked(LaunchPreflightResult.AlreadyRunning)
            }
            try {
                // --- Stage 1: Prepare immutable profile snapshot, Shizuku, target display, and full bounds plan ---
                val snapshot = profile.copy(apps = profile.apps.toList())
                val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
                val liveDisplays = readLiveDisplays(context)
                val preflight = evaluatePreflight(snapshot, shizukuReady, liveDisplays)
                if (preflight !is LaunchPreflightResult.Ready) {
                    return LaunchExecutionResult.Blocked(preflight)
                }

                val targetDisplay = preflight.targetDisplay
                val assignments = preflight.plan.assignedApps
                val targetWindowingMode = WorkspaceLayoutEngine.targetWindowingMode(
                    layoutType = snapshot.layoutType,
                    targetDisplayKind = targetDisplay.kind,
                )
                val requestedModeName = if (targetWindowingMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM) {
                    "freeform"
                } else {
                    "fullscreen"
                }

                // Verify installed catalog right before launching so uninstalled apps are handled cleanly.
                val catalog = WorkspaceAppCatalog.loadLaunchableApps(context)
                val statuses = WorkspaceAppCatalog.checkInstallStatuses(
                    apps = snapshot.apps,
                    installedCatalog = catalog.apps,
                    catalogComplete = catalog.completeViaShizuku,
                    context = context,
                )

                val total = assignments.size
                val finalBySlot = arrayOfNulls<AppLaunchResult>(total)
                val reconcileSpecs = mutableListOf<Pair<Int, WorkspaceClient.ReconcileItemSpec>>()
                var detectedDeskId = -1
                var abortedReason = ""
                var effectiveMinimizeReport = minimizeReport

                // --- Stage 1.5 (DEV12): Shared Minimize-All for both manual and auto-launch (no phone display, never twice) ---
                val hasInstallableApp = assignments.any { slot ->
                    val entry = slot.app ?: return@any false
                    statuses[entry.componentKey] != AppInstallStatus.UNINSTALLED
                }
                if (
                    WorkspaceMinimizePolicy.shouldMinimizeBeforeLaunch(
                        existingMinimizeReport = effectiveMinimizeReport,
                        targetDisplayId = targetDisplay.displayId,
                        hasInstallableApp = hasInstallableApp,
                    )
                ) {
                    val preMinAbort = shouldAbort?.invoke() ?: checkMidFlightSafety(context, targetDisplay.displayId)
                    if (preMinAbort != null) {
                        abortedReason = preMinAbort
                    } else {
                        val minTag = if (isAutoLaunch) "autolaunch.minimize" else "manual.minimize"
                        DiagnosticLog.event(WorkspaceClient.MODULE_ID, "$minTag.start@d${targetDisplay.displayId}")
                        effectiveMinimizeReport = WorkspaceClient.minimizeVisibleTasks(context, targetDisplay.displayId)
                        DiagnosticLog.event(
                            WorkspaceClient.MODULE_ID,
                            "$minTag.done:status=${effectiveMinimizeReport.status}," +
                                "before=${effectiveMinimizeReport.visibleCount}," +
                                "after=${effectiveMinimizeReport.remainingVisibleCount}," +
                                "ok=${effectiveMinimizeReport.minimizedCount}," +
                                "fail=${effectiveMinimizeReport.failedCount}," +
                                "m=${effectiveMinimizeReport.method}",
                        )
                        val postMinAbort = shouldAbort?.invoke() ?: checkMidFlightSafety(context, targetDisplay.displayId)
                        if (postMinAbort != null) {
                            abortedReason = postMinAbort
                        }
                    }
                }

                // --- Stage 2: Launch / reuse all profile apps with mid-flight Shizuku & display safety checks ---
                for (idx in assignments.indices) {
                    if (abortedReason.isNotEmpty()) break
                    val slot = assignments[idx]
                    val app = slot.app ?: continue
                    onProgress(idx + 1, total, app.label)

                    if (statuses[app.componentKey] == AppInstallStatus.UNINSTALLED) {
                        finalBySlot[idx] = AppLaunchResult(
                            app = app,
                            outcome = AppLaunchOutcome.NOT_INSTALLED,
                            requestedWindowingMode = requestedModeName,
                            classificationReason = "uninstalled_before_launch",
                            detail = "uninstalled_before_launch",
                        )
                        continue
                    }

                    val abortCheck = checkMidFlightSafety(context, targetDisplay.displayId)
                    if (abortCheck != null) {
                        abortedReason = abortCheck
                        finalBySlot[idx] = AppLaunchResult(
                            app = app,
                            outcome = AppLaunchOutcome.LAUNCH_FAILED,
                            requestedWindowingMode = requestedModeName,
                            classificationReason = abortCheck,
                            detail = abortCheck,
                        )
                        break
                    }

                    val pixelBounds = if (targetWindowingMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM) {
                        WorkspaceLayoutEngine.toPixelRect(slot.normalizedRect, targetDisplay.workArea)
                    } else {
                        null
                    }

                    val stage2 = WorkspaceClient.launchAppOnly(
                        context = context,
                        app = app,
                        targetDisplayId = targetDisplay.displayId,
                        targetWindowingMode = targetWindowingMode,
                        requestedBounds = pixelBounds,
                    )
                    if (stage2.targetDeskId > 0) detectedDeskId = stage2.targetDeskId

                    when {
                        !stage2.serviceReachable -> {
                            finalBySlot[idx] = AppLaunchResult(
                                app = app,
                                outcome = AppLaunchOutcome.LAUNCH_FAILED,
                                requestedWindowingMode = requestedModeName,
                                requestedBounds = pixelBounds,
                                classificationReason = "shizuku_service_unavailable",
                                detail = stage2.detail,
                            )
                        }
                        stage2.notInstalled -> {
                            finalBySlot[idx] = AppLaunchResult(
                                app = app,
                                outcome = AppLaunchOutcome.NOT_INSTALLED,
                                requestedWindowingMode = requestedModeName,
                                requestedBounds = pixelBounds,
                                classificationReason = "component_not_installed",
                                detail = stage2.detail,
                            )
                        }
                        else -> {
                            reconcileSpecs.add(
                                idx to WorkspaceClient.ReconcileItemSpec(
                                    app = app,
                                    targetWindowingMode = targetWindowingMode,
                                    requestedBounds = pixelBounds,
                                    stage2 = stage2,
                                ),
                            )
                        }
                    }

                    if (idx < total - 1) {
                        delay(STAGE2_LAUNCH_GAP_MS)
                    }
                }

                // --- Pass 1: Cold/Warm Launch + stabilization + initial placement + reconciliation ---
                var reconcilePasses = 0
                var reconcileAdjustedCount = 0
                var reconcileStopReason = ""
                var finalVerificationStatus = ""
                var deskSource = "none"
                var deskCountOnDisplay = 0
                var deskAmbiguous = false
                var focusedComponent = ""
                var windowReadStatus = "not_checked"
                var displayTransitionActive: Boolean? = null
                var pass1CompletedOk = false
                val pass1ResultsBySlot = mutableMapOf<Int, AppLaunchResult>()

                if (abortedReason.isEmpty() && reconcileSpecs.isNotEmpty()) {
                    val preReconcileAbort = checkMidFlightSafety(context, targetDisplay.displayId)
                    if (preReconcileAbort != null) {
                        abortedReason = preReconcileAbort
                        reconcileStopReason = preReconcileAbort
                        finalVerificationStatus = "aborted:$preReconcileAbort"
                    } else {
                        onProgress(total, total, snapshot.name)
                        val groupRes = WorkspaceClient.reconcileWorkspaceApps(
                            context = context,
                            targetDisplayId = targetDisplay.displayId,
                            targetDeskId = detectedDeskId,
                            workArea = targetDisplay.workArea,
                            items = reconcileSpecs.map { it.second },
                        )
                        if (groupRes.ok && groupRes.results.size == reconcileSpecs.size) {
                            pass1CompletedOk = true
                            if (groupRes.targetDeskId > 0) detectedDeskId = groupRes.targetDeskId
                            deskSource = groupRes.deskSource
                            deskCountOnDisplay = groupRes.deskCountOnDisplay
                            deskAmbiguous = groupRes.deskAmbiguous
                            focusedComponent = groupRes.focusedComponent
                            windowReadStatus = groupRes.windowReadStatus
                            displayTransitionActive = groupRes.displayTransitionActive
                            reconcilePasses = groupRes.reconcilePasses
                            reconcileAdjustedCount = groupRes.reconcileAdjustedCount
                            reconcileStopReason = groupRes.reconcileStopReason
                            finalVerificationStatus = groupRes.finalVerificationStatus
                            if (groupRes.abortedReason.isNotEmpty()) {
                                abortedReason = groupRes.abortedReason
                            }
                            reconcileSpecs.forEachIndexed { specIdx, (slotIdx, _) ->
                                val res = groupRes.results[specIdx]
                                finalBySlot[slotIdx] = res
                                pass1ResultsBySlot[slotIdx] = res
                            }
                        } else {
                            reconcileStopReason = "reconcile_ipc_failed"
                            finalVerificationStatus = "ipc_failed"
                            reconcileSpecs.forEach { (slotIdx, spec) ->
                                finalBySlot[slotIdx] = AppLaunchResult(
                                    app = spec.app,
                                    outcome = if (spec.stage2.started) {
                                        AppLaunchOutcome.LAUNCHED_UNVERIFIED
                                    } else {
                                        AppLaunchOutcome.LAUNCH_FAILED
                                    },
                                    beforeTaskId = spec.stage2.beforeTaskId,
                                    beforeRootTaskId = spec.stage2.beforeRootTaskId,
                                    reusedExistingTask = spec.stage2.reusedExistingTask,
                                    requestedWindowingMode = requestedModeName,
                                    requestedBounds = spec.requestedBounds,
                                    reconcileResult = "ipc_failed",
                                    finalVerificationStatus = "ipc_failed",
                                    classificationReason = if (spec.stage2.started) "reconcile_ipc_failed" else "start_command_failed",
                                    detail = spec.stage2.detail,
                                )
                            }
                        }
                    }
                }
                val firstPassDurationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)

                // --- Settle Wait + Pass 2: Mandatory Warm Placement (runs EVEN if Pass 1 reported all placed!) ---
                var launchPassCount = 1
                var secondPassDurationMs = 0L
                var warmPassExecuted = false
                var warmPassActivatedTasks = 0
                var warmPassPlacedTasks = 0
                var warmPassFailedTasks = 0
                var warmPassSettleWaitMs = 0L
                var warmPassVerificationStatus = "not_run"

                val warmCandidates = if (pass1CompletedOk) {
                    reconcileSpecs.mapNotNull { (slotIdx, spec) ->
                        val p1 = pass1ResultsBySlot[slotIdx] ?: return@mapNotNull null
                        if (!spec.stage2.started && p1.taskId <= 0) return@mapNotNull null
                        slotIdx to WorkspaceClient.WarmPassItemSpec(
                            app = spec.app,
                            targetWindowingMode = spec.targetWindowingMode,
                            requestedBounds = spec.requestedBounds,
                            stage2 = spec.stage2,
                            pass1Result = p1,
                        )
                    }
                } else {
                    emptyList()
                }

                if (WorkspaceDualPassPolicy.shouldRunWarmPass(abortedReason, warmCandidates.size)) {
                    val pass2StartMs = System.currentTimeMillis()
                    // Non-blocking settle delay on coroutine dispatcher so Samsung DeX finishes window transitions.
                    delay(WorkspaceDualPassPolicy.WARM_PASS_INITIAL_SETTLE_MS)
                    val preWarmAbort = checkMidFlightSafety(context, targetDisplay.displayId)
                    if (preWarmAbort != null) {
                        abortedReason = preWarmAbort
                        warmPassVerificationStatus = "aborted:$preWarmAbort"
                        warmPassSettleWaitMs = (System.currentTimeMillis() - pass2StartMs).coerceAtLeast(0L)
                    } else {
                        launchPassCount = 2
                        onProgress(total, total, snapshot.name)
                        val warmRes = WorkspaceClient.warmPlaceWorkspaceApps(
                            context = context,
                            targetDisplayId = targetDisplay.displayId,
                            targetDeskId = detectedDeskId,
                            workArea = targetDisplay.workArea,
                            items = warmCandidates.map { it.second },
                        )
                        if (warmRes.ok && warmRes.results.size == warmCandidates.size) {
                            warmPassExecuted = warmRes.warmPassExecuted
                            warmPassActivatedTasks = warmRes.warmPassActivatedTasks
                            warmPassPlacedTasks = warmRes.warmPassPlacedTasks
                            warmPassFailedTasks = warmRes.warmPassFailedTasks
                            warmPassSettleWaitMs = WorkspaceDualPassPolicy.WARM_PASS_INITIAL_SETTLE_MS + warmRes.warmPassSettleExtraMs
                            warmPassVerificationStatus = warmRes.finalVerificationStatus
                            if (warmRes.targetDeskId > 0) detectedDeskId = warmRes.targetDeskId
                            if (warmRes.deskSource != "none") deskSource = warmRes.deskSource
                            deskCountOnDisplay = warmRes.deskCountOnDisplay
                            deskAmbiguous = warmRes.deskAmbiguous
                            if (warmRes.focusedComponent.isNotEmpty()) focusedComponent = warmRes.focusedComponent
                            windowReadStatus = warmRes.windowReadStatus
                            displayTransitionActive = warmRes.displayTransitionActive
                            finalVerificationStatus = warmRes.finalVerificationStatus
                            if (warmRes.abortedReason.isNotEmpty()) {
                                abortedReason = warmRes.abortedReason
                            }
                            warmCandidates.forEachIndexed { idx, (slotIdx, _) ->
                                finalBySlot[slotIdx] = warmRes.results[idx]
                            }
                        } else {
                            warmPassExecuted = false
                            warmPassFailedTasks = warmCandidates.size
                            warmPassSettleWaitMs = WorkspaceDualPassPolicy.WARM_PASS_INITIAL_SETTLE_MS
                            warmPassVerificationStatus = "warm_ipc_failed"
                            finalVerificationStatus = "warm_ipc_failed"
                            warmCandidates.forEach { (slotIdx, spec) ->
                                finalBySlot[slotIdx] = spec.pass1Result.copy(
                                    outcome = AppLaunchOutcome.LAUNCHED_UNVERIFIED,
                                    classificationReason = "warm_pass_ipc_failed",
                                    warmPassActivated = false,
                                    warmPassPlaced = false,
                                    warmPassResult = "ipc_failed",
                                    finalVerificationStatus = "warm_ipc_failed",
                                )
                            }
                        }
                    }
                    secondPassDurationMs = (System.currentTimeMillis() - pass2StartMs).coerceAtLeast(0L)
                }

                // Fill any remaining slots if aborted mid-flight (never misclassify already-started apps as launch failed).
                if (abortedReason.isNotEmpty()) {
                    if (reconcileStopReason.isEmpty()) reconcileStopReason = abortedReason
                    if (finalVerificationStatus.isEmpty()) finalVerificationStatus = "aborted:$abortedReason"
                    for (idx in assignments.indices) {
                        if (finalBySlot[idx] != null) continue
                        val app = assignments[idx].app ?: continue
                        val spec = reconcileSpecs.firstOrNull { it.first == idx }?.second
                        finalBySlot[idx] = AppLaunchResult(
                            app = app,
                            outcome = if (spec?.stage2?.started == true) {
                                AppLaunchOutcome.LAUNCHED_UNVERIFIED
                            } else {
                                AppLaunchOutcome.LAUNCH_FAILED
                            },
                            beforeTaskId = spec?.stage2?.beforeTaskId ?: -1,
                            beforeRootTaskId = spec?.stage2?.beforeRootTaskId ?: -1,
                            requestedWindowingMode = requestedModeName,
                            requestedBounds = spec?.requestedBounds,
                            reconcileResult = "aborted:$abortedReason",
                            finalVerificationStatus = "aborted:$abortedReason",
                            classificationReason = abortedReason,
                            detail = spec?.stage2?.detail.orEmpty(),
                        )
                    }
                }

                val results = finalBySlot.filterNotNull()
                val restoredTaskCount = results.count {
                    it.reusedExistingTask &&
                        it.outcome != AppLaunchOutcome.NOT_INSTALLED &&
                        it.outcome != AppLaunchOutcome.LAUNCH_FAILED
                }
                val freshLaunchCount = results.count {
                    !it.reusedExistingTask &&
                        it.outcome != AppLaunchOutcome.NOT_INSTALLED &&
                        it.outcome != AppLaunchOutcome.LAUNCH_FAILED
                }
                DiagnosticLog.event(
                    WorkspaceClient.MODULE_ID,
                    "launch.completed:${results.size},dual=$launchPassCount,restored=$restoredTaskCount," +
                        "fresh=$freshLaunchCount,p1Ms=$firstPassDurationMs,p2Ms=$secondPassDurationMs," +
                        "wAct=$warmPassActivatedTasks,wPlaced=$warmPassPlacedTasks," +
                        "wFail=$warmPassFailedTasks,stop=$reconcileStopReason",
                )
                return LaunchExecutionResult.Completed(
                    WorkspaceLaunchReport(
                        profileId = snapshot.id,
                        profileName = snapshot.name,
                        targetDisplayName = targetDisplay.name,
                        targetDisplayId = targetDisplay.displayId,
                        targetDeskId = detectedDeskId,
                        deskSource = deskSource,
                        deskCountOnDisplay = deskCountOnDisplay,
                        deskAmbiguous = deskAmbiguous,
                        focusedComponent = focusedComponent,
                        windowReadStatus = windowReadStatus,
                        displayTransitionActive = displayTransitionActive,
                        results = results,
                        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                        reconcilePasses = reconcilePasses,
                        reconcileAdjustedCount = reconcileAdjustedCount,
                        reconcileStopReason = reconcileStopReason,
                        finalVerificationStatus = finalVerificationStatus,
                        abortedReason = abortedReason,
                        launchPassCount = launchPassCount,
                        firstPassDurationMs = firstPassDurationMs,
                        secondPassDurationMs = secondPassDurationMs,
                        warmPassExecuted = warmPassExecuted,
                        warmPassActivatedTasks = warmPassActivatedTasks,
                        warmPassPlacedTasks = warmPassPlacedTasks,
                        warmPassFailedTasks = warmPassFailedTasks,
                        warmPassSettleWaitMs = warmPassSettleWaitMs,
                        warmPassVerificationStatus = warmPassVerificationStatus,
                        restoredTaskCount = restoredTaskCount,
                        freshLaunchCount = freshLaunchCount,
                        minimizeReport = effectiveMinimizeReport,
                    ),
                )
            } finally {
                mutex.unlock()
            }
        } finally {
            launching.set(false)
        }
    }

    /** Verifies Shizuku permission and target display remain alive during a multi-stage launch. */
    private fun checkMidFlightSafety(context: Context, targetDisplayId: Int): String? {
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return "aborted_shizuku_lost"
        }
        val localDisplays = CorePlatform.publicDisplays(context)
        if (localDisplays.isNotEmpty()) {
            val match = localDisplays.firstOrNull { it.displayId == targetDisplayId }
            if (match == null || match.state != Display.STATE_ON) {
                return "aborted_display_disconnected"
            }
        }
        return null
    }

    /**
     * Captures live visible standard windows on the profile's target display into Custom bounds.
     * Strictly verifies capability before claiming support; never creates fake bounds.
     */
    suspend fun captureCurrentLayout(
        context: Context,
        targetConfig: TargetDisplayConfig,
    ): CaptureLayoutResult {
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return CaptureLayoutResult.ShizukuRequired
        }
        val liveDisplays = readLiveDisplays(context)
        val resolution = WorkspaceDisplayResolver.resolveTargetDisplay(targetConfig, liveDisplays)
        if (resolution.status != WorkspaceDisplayResolver.ResolveStatus.RESOLVED || resolution.display == null) {
            return CaptureLayoutResult.DisplayUnavailable(resolution.status)
        }
        val targetDisplay = resolution.display
        val caps = WorkspaceClient.probeCapabilities(context, targetDisplay.displayId)
        if (!caps.canReadTaskBounds) {
            return CaptureLayoutResult.Unsupported
        }
        val liveTasks = WorkspaceClient.listActiveTasks(context, targetDisplay.displayId)
            ?: return CaptureLayoutResult.Unsupported

        val seenKeys = HashSet<String>()
        val captured = mutableListOf<WorkspaceAppEntry>()
        for (task in liveTasks) {
            if (!task.visible) continue
            if (task.packageName == "com.dexadvanced.app") continue
            if (task.className.isBlank()) continue
            val bounds = task.bounds ?: continue
            val normalized = WorkspaceLayoutEngine.normalizeFromPixelRect(bounds, targetDisplay.workArea)
                ?: continue
            val key = "${task.packageName}/${task.className}"
            if (!seenKeys.add(key)) continue
            captured.add(
                WorkspaceAppEntry(
                    packageName = task.packageName,
                    className = task.className,
                    label = task.label,
                    slotIndex = null,
                    customBounds = normalized,
                ),
            )
        }
        if (captured.isEmpty()) return CaptureLayoutResult.NoActiveWindows
        if (captured.size > MAX_APPS_PER_PROFILE) {
            return CaptureLayoutResult.TooManyWindows(
                capturedApps = captured,
                maxAllowed = MAX_APPS_PER_PROFILE,
            )
        }
        return CaptureLayoutResult.Captured(captured)
    }
}
