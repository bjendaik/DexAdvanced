package com.dexadvanced.workspace

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

const val MAX_APPS_PER_PROFILE = 5

enum class WorkspaceIcon(val key: String) {
    WORK("work"),
    CODE("code"),
    MEDIA("media"),
    STUDY("study"),
    DESIGN("design"),
    TERMINAL("terminal"),
    CHAT("chat"),
    GENERAL("general");

    companion object {
        fun fromKey(key: String?): WorkspaceIcon =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: GENERAL
    }
}

enum class WindowLayoutType(val key: String, val slotCount: Int) {
    FULLSCREEN("fullscreen", 1),
    TWO_COLUMNS("two_columns", 2),
    THREE_COLUMNS("three_columns", 3),
    ONE_MAIN_TWO_SECONDARY("one_main_two_secondary", 3),
    FOUR_WINDOWS("four_windows", 4),
    CUSTOM("custom", MAX_APPS_PER_PROFILE);

    val isPreset: Boolean get() = this != CUSTOM

    companion object {
        fun fromKey(key: String?): WindowLayoutType =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: TWO_COLUMNS
    }
}

enum class TargetDisplayPolicy(val key: String) {
    ACTIVE_DEX("active_dex"),
    SPECIFIC_DISPLAY("specific_display");

    companion object {
        fun fromKey(key: String?): TargetDisplayPolicy =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: ACTIVE_DEX
    }
}

enum class DisplayKind(val key: String) {
    WIRED_DEX("wired_dex"),
    WIRELESS_DEX("wireless_dex"),
    VIRTUAL("virtual"),
    PHONE("phone"),
    UNKNOWN("unknown");

    val isDexCapable: Boolean get() = this == WIRED_DEX || this == WIRELESS_DEX || this == VIRTUAL

    companion object {
        fun fromKey(key: String?): DisplayKind =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: UNKNOWN
    }
}

data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isValid: Boolean get() = right > left && bottom > top

    fun toShortString(): String = "Rect($left,$top-$right,$bottom)"

    companion object {
        fun fromDisplaySize(width: Int, height: Int): PixelRect =
            PixelRect(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
    }
}

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)

    fun clamped(minSize: Float = MIN_SIZE_FRACTION): NormalizedRect {
        val safeMin = minSize.coerceIn(0.05f, 0.5f)
        var l = left.coerceIn(0f, 1f - safeMin)
        var t = top.coerceIn(0f, 1f - safeMin)
        var r = right.coerceIn(l + safeMin, 1f)
        var b = bottom.coerceIn(t + safeMin, 1f)
        if (r - l < safeMin) {
            l = (1f - safeMin).coerceAtLeast(0f)
            r = 1f
        }
        if (b - t < safeMin) {
            t = (1f - safeMin).coerceAtLeast(0f)
            b = 1f
        }
        return NormalizedRect(l, t, r, b)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("left", left.toDouble())
        .put("top", top.toDouble())
        .put("right", right.toDouble())
        .put("bottom", bottom.toDouble())

    companion object {
        const val MIN_SIZE_FRACTION = 0.18f
        val FULL = NormalizedRect(0f, 0f, 1f, 1f)

        fun fromJson(json: JSONObject?): NormalizedRect? {
            if (json == null) return null
            if (!json.has("left") || !json.has("top") || !json.has("right") || !json.has("bottom")) {
                return null
            }
            val l = json.optDouble("left", Double.NaN).toFloat()
            val t = json.optDouble("top", Double.NaN).toFloat()
            val r = json.optDouble("right", Double.NaN).toFloat()
            val b = json.optDouble("bottom", Double.NaN).toFloat()
            if (l.isNaN() || t.isNaN() || r.isNaN() || b.isNaN()) return null
            return NormalizedRect(l, t, r, b).clamped()
        }
    }
}

data class WorkspaceAppEntry(
    val packageName: String,
    val className: String,
    val label: String,
    val slotIndex: Int? = null,
    val customBounds: NormalizedRect? = null,
) {
    val componentKey: String get() = "$packageName/$className"

    fun toJson(): JSONObject = JSONObject()
        .put("packageName", packageName)
        .put("className", className)
        .put("label", label)
        .apply {
            if (slotIndex != null && slotIndex >= 0) put("slotIndex", slotIndex)
            if (customBounds != null) put("customBounds", customBounds.toJson())
        }

    companion object {
        fun fromJson(json: JSONObject?): WorkspaceAppEntry? {
            if (json == null) return null
            val pkg = json.optString("packageName", "").trim()
            val cls = json.optString("className", "").trim()
            if (pkg.isEmpty() || cls.isEmpty()) return null
            val label = json.optString("label", "").trim().ifEmpty { pkg }
            val slot = if (json.has("slotIndex") && !json.isNull("slotIndex")) {
                json.optInt("slotIndex", -1).takeIf { it >= 0 }
            } else null
            val bounds = NormalizedRect.fromJson(json.optJSONObject("customBounds"))
            return WorkspaceAppEntry(
                packageName = pkg,
                className = cls,
                label = label,
                slotIndex = slot,
                customBounds = bounds,
            )
        }
    }
}

data class TargetDisplayConfig(
    val policy: TargetDisplayPolicy = TargetDisplayPolicy.ACTIVE_DEX,
    val uniqueId: String = "",
    val displayName: String = "",
    val kind: DisplayKind = DisplayKind.WIRED_DEX,
    val lastKnownDisplayId: Int = -1,
    val lastWidthPx: Int = 1920,
    val lastHeightPx: Int = 1080,
) {
    val previewAspectRatio: Float
        get() = if (lastWidthPx > 0 && lastHeightPx > 0) {
            (lastWidthPx.toFloat() / lastHeightPx.toFloat()).coerceIn(0.42f, 2.8f)
        } else {
            16f / 9f
        }

    fun toJson(): JSONObject = JSONObject()
        .put("policy", policy.key)
        .put("uniqueId", uniqueId)
        .put("displayName", displayName)
        .put("kind", kind.key)
        .put("lastKnownDisplayId", lastKnownDisplayId)
        .put("lastWidthPx", lastWidthPx)
        .put("lastHeightPx", lastHeightPx)

    companion object {
        val DEFAULT_ACTIVE_DEX = TargetDisplayConfig(
            policy = TargetDisplayPolicy.ACTIVE_DEX,
            uniqueId = "",
            displayName = "",
            kind = DisplayKind.WIRED_DEX,
            lastKnownDisplayId = -1,
            lastWidthPx = 1920,
            lastHeightPx = 1080,
        )

        fun fromJson(json: JSONObject?): TargetDisplayConfig {
            if (json == null) return DEFAULT_ACTIVE_DEX
            return TargetDisplayConfig(
                policy = TargetDisplayPolicy.fromKey(json.optString("policy", TargetDisplayPolicy.ACTIVE_DEX.key)),
                uniqueId = json.optString("uniqueId", "").trim(),
                displayName = json.optString("displayName", "").trim(),
                kind = DisplayKind.fromKey(json.optString("kind", DisplayKind.WIRED_DEX.key)),
                lastKnownDisplayId = json.optInt("lastKnownDisplayId", -1),
                lastWidthPx = json.optInt("lastWidthPx", 1920).coerceIn(240, 16384),
                lastHeightPx = json.optInt("lastHeightPx", 1080).coerceIn(240, 16384),
            )
        }
    }
}

data class WorkspaceProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val icon: WorkspaceIcon = WorkspaceIcon.GENERAL,
    val apps: List<WorkspaceAppEntry> = emptyList(),
    val targetDisplay: TargetDisplayConfig = TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
    val layoutType: WindowLayoutType = WindowLayoutType.TWO_COLUMNS,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("icon", icon.key)
        .put("layoutType", layoutType.key)
        .put("targetDisplay", targetDisplay.toJson())
        .put("createdAtMs", createdAtMs)
        .put("updatedAtMs", updatedAtMs)
        .put("apps", JSONArray().apply { apps.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(json: JSONObject?): WorkspaceProfile? {
            if (json == null) return null
            val id = json.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
            val name = json.optString("name", "").trim()
            if (name.isEmpty()) return null
            val icon = WorkspaceIcon.fromKey(json.optString("icon", WorkspaceIcon.GENERAL.key))
            val layoutType = WindowLayoutType.fromKey(json.optString("layoutType", WindowLayoutType.TWO_COLUMNS.key))
            val targetDisplay = TargetDisplayConfig.fromJson(json.optJSONObject("targetDisplay"))
            val appsArray = json.optJSONArray("apps")
            val seenKeys = HashSet<String>()
            val apps = mutableListOf<WorkspaceAppEntry>()
            if (appsArray != null) {
                for (i in 0 until appsArray.length()) {
                    val entry = WorkspaceAppEntry.fromJson(appsArray.optJSONObject(i)) ?: continue
                    if (seenKeys.add(entry.componentKey)) {
                        apps.add(entry)
                    }
                }
            }
            val now = System.currentTimeMillis()
            val created = json.optLong("createdAtMs", now).takeIf { it > 0L } ?: now
            val updated = json.optLong("updatedAtMs", created).takeIf { it > 0L } ?: created
            return WorkspaceProfile(
                id = id,
                name = name,
                icon = icon,
                apps = apps,
                targetDisplay = targetDisplay,
                layoutType = layoutType,
                createdAtMs = created,
                updatedAtMs = updated,
            )
        }
    }
}

data class WorkspaceStoreState(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val selectedProfileId: String? = null,
    val autoLaunchProfileId: String? = null,
    val profiles: List<WorkspaceProfile> = emptyList(),
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }
}

data class InstalledAppInfo(
    val packageName: String,
    val className: String,
    val label: String,
    val resizeable: Boolean = true,
) {
    val componentKey: String get() = "$packageName/$className"
}

enum class AppInstallStatus {
    INSTALLED,
    UNINSTALLED,
    UNVERIFIED,
}

data class LiveDisplayInfo(
    val displayId: Int,
    val uniqueId: String,
    val name: String,
    val kind: DisplayKind,
    val widthPx: Int,
    val heightPx: Int,
    val dpi: Int,
    val rotation: Int,
    val workArea: PixelRect,
    val workAreaSource: String,
    val stateOn: Boolean = true,
    val dexPriority: Int = 0,
) {
    val aspectRatio: Float
        get() = if (widthPx > 0 && heightPx > 0) {
            (widthPx.toFloat() / heightPx.toFloat()).coerceIn(0.42f, 2.8f)
        } else {
            16f / 9f
        }
}

data class WorkspaceCapabilities(
    val shizukuConnected: Boolean = false,
    val shellUid: Int = -1,
    val androidSdk: Int = 0,
    val oneUiPlatform: Int = 0,
    val dexSessionState: String = "UNKNOWN",
    val dumpsysActivitiesReadable: Boolean = false,
    val canReadTaskBounds: Boolean = false,
    val canMoveTaskToDesk: Boolean = false,
    val canResizeTaskBinder: Boolean = false,
    val canSetWindowingModeBinder: Boolean = false,
    val canStartActivityWithOptions: Boolean = false,
    val windowInsetsReadable: Boolean = false,
    val activeDeskCount: Int = 0,
    val allDeskCount: Int = 0,
    val deskIdsSummary: String = "",
    val canReadWindowFrames: Boolean = false,
    val canReadFocusedWindow: Boolean = false,
    val detail: String = "",
) {
    companion object {
        fun fromJson(raw: String?): WorkspaceCapabilities {
            if (raw.isNullOrBlank()) return WorkspaceCapabilities()
            return runCatching {
                val json = JSONObject(raw)
                WorkspaceCapabilities(
                    shizukuConnected = json.optBoolean("ok", false),
                    shellUid = json.optInt("shellUid", -1),
                    androidSdk = json.optInt("androidSdk", 0),
                    oneUiPlatform = json.optInt("oneUiPlatform", 0),
                    dexSessionState = json.optString("dexSessionState", "UNKNOWN"),
                    dumpsysActivitiesReadable = json.optBoolean("dumpsysActivitiesReadable", false),
                    canReadTaskBounds = json.optBoolean("canReadTaskBounds", false),
                    canMoveTaskToDesk = json.optBoolean("canMoveTaskToDesk", false),
                    canResizeTaskBinder = json.optBoolean("canResizeTaskBinder", false),
                    canSetWindowingModeBinder = json.optBoolean("canSetWindowingModeBinder", false),
                    canStartActivityWithOptions = json.optBoolean("canStartActivityWithOptions", false),
                    windowInsetsReadable = json.optBoolean("windowInsetsReadable", false),
                    activeDeskCount = json.optInt("activeDeskCount", 0),
                    allDeskCount = json.optInt("allDeskCount", 0),
                    deskIdsSummary = json.optString("deskIdsSummary", ""),
                    canReadWindowFrames = json.optBoolean("canReadWindowFrames", false),
                    canReadFocusedWindow = json.optBoolean("canReadFocusedWindow", false),
                    detail = json.optString("detail", ""),
                )
            }.getOrDefault(WorkspaceCapabilities())
        }
    }
}

enum class AppLaunchOutcome {
    LAUNCHED_AND_PLACED,
    LAUNCHED_MISPLACED,
    LAUNCHED_SIZE_CONSTRAINED,
    LAUNCHED_WRONG_DISPLAY,
    LAUNCHED_UNVERIFIED,
    NOT_INSTALLED,
    LAUNCH_FAILED;

    val isSuccess: Boolean get() = this == LAUNCHED_AND_PLACED
    val isPartialSuccess: Boolean
        get() = this == LAUNCHED_MISPLACED || this == LAUNCHED_SIZE_CONSTRAINED
}

data class AppLaunchResult(
    val app: WorkspaceAppEntry,
    val outcome: AppLaunchOutcome,
    val taskId: Int = -1,
    val beforeTaskId: Int = -1,
    val beforeRootTaskId: Int = -1,
    val actualRootTaskId: Int = -1,
    val rootTaskChanges: Int = 0,
    val rootTaskHistory: String = "",
    val deskId: Int = -1,
    val reusedExistingTask: Boolean = false,
    val actualComponent: String = "",
    val actualDisplayId: Int = -1,
    val requestedWindowingMode: String = "",
    val actualWindowingMode: String = "",
    val requestedBounds: PixelRect? = null,
    val actualBounds: PixelRect? = null,
    val windowFrame: PixelRect? = null,
    val windowFrameStatus: String = "unreadable",
    val windowFocused: Boolean? = null,
    val windowTransitionActive: Boolean? = null,
    val activationMethod: String = "",
    val activationCount: Int = 0,
    val resizeMethod: String = "",
    val resizeMethods: String = "",
    val fallbackResult: String = "",
    val stabilizeWaitMs: Long = 0L,
    val taskIdChanges: Int = 0,
    val componentChanges: Int = 0,
    val stabilityResetReasons: String = "",
    val postPlacementStable: Boolean = false,
    val postPlacementResetReasons: String = "",
    val boundsHistory: String = "",
    val reconcileResult: String = "",
    val finalVerificationStatus: String = "",
    val classificationReason: String = "",
    val detail: String = "",
    val pass1TaskId: Int = -1,
    val pass1RootTaskId: Int = -1,
    val pass1DisplayId: Int = -1,
    val pass1BeforeBounds: PixelRect? = null,
    val pass1AfterBounds: PixelRect? = null,
    val pass2BeforeBounds: PixelRect? = null,
    val pass2AfterBounds: PixelRect? = null,
    val warmPassActivated: Boolean = false,
    val warmPassPlaced: Boolean = false,
    val warmPassResult: String = "not_run",
)

data class MinimizeAllReport(
    val displayId: Int = -1,
    val status: String = "not_run",
    val visibleCount: Int = 0,
    val remainingVisibleCount: Int = 0,
    val minimizedCount: Int = 0,
    val minDeskCount: Int = 0,
    val hiddenCount: Int = 0,
    val failedCount: Int = 0,
    val missingCount: Int = 0,
    val method: String = "none",
    val availableApis: String = "",
    val wmShellCommands: String = "",
    val failureReason: String = "",
    val durationMs: Long = 0L,
    val detail: String = "",
)

data class WorkspaceLaunchReport(
    val profileId: String,
    val profileName: String,
    val targetDisplayName: String,
    val targetDisplayId: Int,
    val targetDeskId: Int = -1,
    val deskSource: String = "none",
    val deskCountOnDisplay: Int = 0,
    val deskAmbiguous: Boolean = false,
    val focusedComponent: String = "",
    val windowReadStatus: String = "not_checked",
    val displayTransitionActive: Boolean? = null,
    val results: List<AppLaunchResult>,
    val durationMs: Long,
    val reconcilePasses: Int = 0,
    val reconcileAdjustedCount: Int = 0,
    val reconcileStopReason: String = "",
    val finalVerificationStatus: String = "",
    val abortedReason: String = "",
    val launchPassCount: Int = 1,
    val firstPassDurationMs: Long = 0L,
    val secondPassDurationMs: Long = 0L,
    val warmPassExecuted: Boolean = false,
    val warmPassActivatedTasks: Int = 0,
    val warmPassPlacedTasks: Int = 0,
    val warmPassFailedTasks: Int = 0,
    val warmPassSettleWaitMs: Long = 0L,
    val warmPassVerificationStatus: String = "not_run",
    val restoredTaskCount: Int = 0,
    val freshLaunchCount: Int = 0,
    val minimizeReport: MinimizeAllReport? = null,
) {
    val allPlacedCleanly: Boolean
        get() = abortedReason.isEmpty() &&
            results.isNotEmpty() &&
            results.all { it.outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED }

    val warningOrFailureCount: Int
        get() = results.count { it.outcome != AppLaunchOutcome.LAUNCHED_AND_PLACED }
}

internal fun rectWithinTolerance(requested: PixelRect, actual: PixelRect, tolerancePx: Int): Boolean {
    val dl = kotlin.math.abs(requested.left - actual.left)
    val dt = kotlin.math.abs(requested.top - actual.top)
    val dr = kotlin.math.abs(requested.right - actual.right)
    val db = kotlin.math.abs(requested.bottom - actual.bottom)
    return max(max(dl, dt), max(dr, db)) <= min(tolerancePx.coerceAtLeast(0), 120)
}
