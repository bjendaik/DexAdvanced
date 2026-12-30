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
    private const val SEQUENTIAL_SETTLE_MS = 220L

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
        onProgress: (index: Int, total: Int, appLabel: String) -> Unit = { _, _, _ -> },
    ): LaunchExecutionResult {
        if (!launching.compareAndSet(false, true)) {
            return LaunchExecutionResult.Blocked(LaunchPreflightResult.AlreadyRunning)
        }
        val startMs = System.currentTimeMillis()
        try {
            if (!mutex.tryLock()) {
                return LaunchExecutionResult.Blocked(LaunchPreflightResult.AlreadyRunning)
            }
            try {
                val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
                val liveDisplays = readLiveDisplays(context)
                val preflight = evaluatePreflight(profile, shizukuReady, liveDisplays)
                if (preflight !is LaunchPreflightResult.Ready) {
                    return LaunchExecutionResult.Blocked(preflight)
                }

                val targetDisplay = preflight.targetDisplay
                val assignments = preflight.plan.assignedApps
                val targetWindowingMode = WorkspaceLayoutEngine.targetWindowingMode(
                    layoutType = profile.layoutType,
                    targetDisplayKind = targetDisplay.kind,
                )

                // Verify installed catalog right before launching so uninstalled apps are handled cleanly.
                val catalog = WorkspaceAppCatalog.loadLaunchableApps(context)
                val statuses = WorkspaceAppCatalog.checkInstallStatuses(
                    apps = profile.apps,
                    installedCatalog = catalog.apps,
                    catalogComplete = catalog.completeViaShizuku,
                    context = context,
                )

                val results = mutableListOf<AppLaunchResult>()
                val total = assignments.size
                assignments.forEachIndexed { idx, slot ->
                    val app = slot.app ?: return@forEachIndexed
                    onProgress(idx + 1, total, app.label)
                    if (statuses[app.componentKey] == AppInstallStatus.UNINSTALLED) {
                        results.add(
                            AppLaunchResult(
                                app = app,
                                outcome = AppLaunchOutcome.NOT_INSTALLED,
                                detail = "uninstalled_before_launch",
                            ),
                        )
                        return@forEachIndexed
                    }

                    val pixelBounds = if (targetWindowingMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM) {
                        WorkspaceLayoutEngine.toPixelRect(slot.normalizedRect, targetDisplay.workArea)
                    } else {
                        null
                    }
                    val outcome = WorkspaceClient.launchAndPlaceApp(
                        context = context,
                        app = app,
                        targetDisplayId = targetDisplay.displayId,
                        targetWindowingMode = targetWindowingMode,
                        requestedBounds = pixelBounds,
                    )
                    results.add(outcome)
                    if (idx < total - 1) {
                        delay(SEQUENTIAL_SETTLE_MS)
                    }
                }

                DiagnosticLog.event(WorkspaceClient.MODULE_ID, "launch.completed:${results.size}")
                return LaunchExecutionResult.Completed(
                    WorkspaceLaunchReport(
                        profileId = profile.id,
                        profileName = profile.name,
                        targetDisplayName = targetDisplay.name,
                        targetDisplayId = targetDisplay.displayId,
                        results = results,
                        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                    ),
                )
            } finally {
                mutex.unlock()
            }
        } finally {
            launching.set(false)
        }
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
