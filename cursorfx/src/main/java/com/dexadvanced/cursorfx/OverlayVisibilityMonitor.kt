package com.dexadvanced.cursorfx

/**
 * DEV.8 Pure JVM-testable Overlay Visibility & Z-Order Obstruction Analyzer.
 *
 * Solves real-device Samsung Galaxy S24 Ultra (Android 17 / One UI 9) bugs:
 * - Bug 1: `WindowManager` sets `mIsForceHiddenNonSystemOverlayWindow=true`, `mPolicyVisibility=false`,
 *   `Surface: shown=false`, `isOnScreen=false`, `isVisible=false` when ANY app (e.g. Samsung Settings,
 *   DocumentsUI, PermissionController, Banking/Security apps — even UNFOCUSED!) requests
 *   `HIDE_NON_SYSTEM_OVERLAY_WINDOWS`, while `View.isAttachedToWindow` and `Choreographer` keep firing.
 * - Bug 2: Samsung DeX App Drawer / Apps Menu and Taskbar Popups (Notification, Quick Settings,
 *   Calendar, Search, Wi-Fi/BT/Volume, Context Menus) render ABOVE `DexAdvancedCursorFx` in Z-order
 *   (sometimes without taking window focus).
 * - Bug 3: SAF / DocumentsUI / Samsung My Files file pickers either force-hide overlays or render
 *   above `TYPE_APPLICATION_OVERLAY`.
 *
 * Design guarantees:
 * - Zero hardcoded package allowlists for overlay-hiding apps (handles ANY valid app via real WM state).
 * - Zero per-frame calls, zero render-loop work, zero shell process spawning (`IBinder.dump` runs
 *   in-process on an isolated low-frequency background monitor thread).
 * - Explicitly distinguishes [OverlayVisibility.VISIBLE], [OverlayVisibility.HIDDEN], and
 *   [OverlayVisibility.UNKNOWN], never treating a single transient read failure as hidden.
 */
object OverlayVisibilityMonitor {
    const val OVERLAY_WINDOW_TITLE = "DexAdvancedCursorFx"

    enum class OverlayVisibility(val key: String) {
        VISIBLE("visible"),
        HIDDEN("hidden"),
        UNKNOWN("unknown");

        companion object {
            fun fromKey(key: String?): OverlayVisibility =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: UNKNOWN
        }
    }

    data class OverlayVisibilitySnapshot(
        val visibility: OverlayVisibility = OverlayVisibility.UNKNOWN,
        val reason: String = "not_checked",
        val obstructingRects: List<TaskbarRegionFallbackPolicy.RectFSimple> = emptyList(),
        val fullDisplayObstructed: Boolean = false,
        val focusedSystemUiPopup: Boolean = false,
        val source: String = "none",
        val capturedAtMs: Long = 0L,
    )

    data class ParsedWindowEntry(
        val zIndex: Int,
        val title: String,
        val displayId: Int? = null,
        val packageName: String = "",
        val windowTypeRaw: String = "",
        val windowTypeInt: Int = 0,
        val frame: TaskbarRegionFallbackPolicy.RectFSimple? = null,
        val isForceHiddenNonSystemOverlay: Boolean? = null,
        val policyVisibility: Boolean? = null,
        val appOpVisibility: Boolean? = null,
        val hasSurface: Boolean? = null,
        val isReadyForDisplay: Boolean? = null,
        val surfaceShown: Boolean? = null,
        val drawState: String = "",
        val lastHidden: Boolean? = null,
        val isOnScreen: Boolean? = null,
        val isVisible: Boolean? = null,
        val viewVisibilityHex: Int? = null,
        val focused: Boolean = false,
    ) {
        /** True only when WindowManager confirms this window's surface is genuinely visible on screen. */
        fun isActuallyShownOnScreen(): Boolean {
            if (isForceHiddenNonSystemOverlay == true) return false
            if (policyVisibility == false) return false
            if (appOpVisibility == false) return false
            if (surfaceShown == false) return false
            if (isReadyForDisplay == false) return false
            if (lastHidden == true) return false
            if (isOnScreen == false) return false
            if (isVisible == false) return false
            if (viewVisibilityHex != null && viewVisibilityHex != 0) return false
            // Require at least one positive visibility indicator rather than assuming existence == shown.
            return surfaceShown == true || isOnScreen == true || isVisible == true || drawState == "HAS_DRAWN"
        }

        /** Returns the exact non-blank reason why our overlay window is hidden by WindowManager, or null if visible. */
        fun overlayHiddenReason(): String? = when {
            isForceHiddenNonSystemOverlay == true -> "force_hidden_non_system_overlay"
            policyVisibility == false -> "policy_visibility_false"
            appOpVisibility == false -> "app_op_visibility_false"
            surfaceShown == false -> "surface_not_shown"
            isReadyForDisplay == false -> "not_ready_for_display"
            lastHidden == true -> "last_hidden_true"
            isOnScreen == false -> "not_on_screen"
            isVisible == false -> "window_not_visible"
            viewVisibilityHex != null && viewVisibilityHex != 0 -> "view_visibility_hidden"
            else -> null
        }
    }

    private val WINDOW_HEADER_REGEX = Regex("""^\s*Window #(\d+)\s+Window\{[^\s]+\s+u\d+\s+([^}]+)\}:""")
    private val DISPLAY_ID_REGEX = Regex("""\bmDisplayId=(-?\d+)""")
    private val PACKAGE_REGEX = Regex("""\bpackage=([^\s,}]+)""")
    private val TYPE_REGEX = Regex("""\bty=([^\s,)]+)""")
    private val FRAME_REGEX = Regex("""\b(?:mFrame|frame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    private val FORCE_HIDDEN_REGEX = Regex("""\bmIsForceHiddenNonSystemOverlayWindow=(true|false)""")
    private val POLICY_VIS_REGEX = Regex("""\bmPolicyVisibility=(true|false)""")
    private val APP_OP_VIS_REGEX = Regex("""\bmAppOpVisibility=(true|false)""")
    private val HAS_SURFACE_REGEX = Regex("""\bmHasSurface=(true|false)""")
    private val READY_FOR_DISPLAY_REGEX = Regex("""\bisReadyForDisplay\(\)=(true|false)""")
    private val SURFACE_SHOWN_REGEX = Regex("""Surface:.*?\bshown=(true|false)""")
    private val DRAW_STATE_REGEX = Regex("""\bmDrawState=([A-Z_]+)""")
    private val LAST_HIDDEN_REGEX = Regex("""\bmLastHidden=(true|false)""")
    private val ON_SCREEN_REGEX = Regex("""\bisOnScreen=(true|false)""")
    private val IS_VISIBLE_REGEX = Regex("""\bisVisible=(true|false)""")
    private val VIEW_VIS_REGEX = Regex("""\bmViewVisibility=0x([0-9a-fA-F]+)""")

    private val IGNORED_DECOR_TITLES = setOf(
        OVERLAY_WINDOW_TITLE,
        "ImageWallpaper",
        "Wallpaper",
        "DesktopWallpaper",
        "NavigationBarBackground",
        "EdgeLighting",
        "ScreenDecorOverlay",
        "PointerLocation",
        "Letterbox",
        "DisplayCutout",
    )

    private val EXPLICIT_FULLSCREEN_POPUP_HINTS = setOf(
        "allapps",
        "appdrawer",
        "apps_tray",
        "appstray",
        "dexapps",
        "applist",
        "finder",
        "search",
        "notificationshade",
        "quicksetting",
        "qs_panel",
        "calendar",
        "documentsui",
        "myfiles",
        "picker",
        "chooser",
        "permission",
    )

    /** Parses `WindowManagerService.dump("windows", ...)` text into ordered Z-index [ParsedWindowEntry] items. */
    fun parseWindowDumpEntries(dumpText: String): List<ParsedWindowEntry> {
        if (dumpText.isBlank()) return emptyList()
        val entries = ArrayList<ParsedWindowEntry>(16)

        var curZ = -1
        var curTitle = ""
        var curDisplayId: Int? = null
        var curPkg = ""
        var curTypeRaw = ""
        var curTypeInt = 0
        var curFrame: TaskbarRegionFallbackPolicy.RectFSimple? = null
        var curForceHidden: Boolean? = null
        var curPolicyVis: Boolean? = null
        var curAppOpVis: Boolean? = null
        var curHasSurface: Boolean? = null
        var curReady: Boolean? = null
        var curSurfaceShown: Boolean? = null
        var curDrawState = ""
        var curLastHidden: Boolean? = null
        var curOnScreen: Boolean? = null
        var curIsVisible: Boolean? = null
        var curViewVis: Int? = null
        var inWindowBlock = false

        fun flushCurrent() {
            if (!inWindowBlock || curZ < 0) return
            entries.add(
                ParsedWindowEntry(
                    zIndex = curZ,
                    title = curTitle,
                    displayId = curDisplayId,
                    packageName = curPkg,
                    windowTypeRaw = curTypeRaw,
                    windowTypeInt = curTypeInt,
                    frame = curFrame,
                    isForceHiddenNonSystemOverlay = curForceHidden,
                    policyVisibility = curPolicyVis,
                    appOpVisibility = curAppOpVis,
                    hasSurface = curHasSurface,
                    isReadyForDisplay = curReady,
                    surfaceShown = curSurfaceShown,
                    drawState = curDrawState,
                    lastHidden = curLastHidden,
                    isOnScreen = curOnScreen,
                    isVisible = curIsVisible,
                    viewVisibilityHex = curViewVis,
                ),
            )
            inWindowBlock = false
        }

        for (rawLine in dumpText.lineSequence()) {
            val header = WINDOW_HEADER_REGEX.find(rawLine)
            if (header != null) {
                flushCurrent()
                curZ = header.groupValues[1].toIntOrNull() ?: -1
                curTitle = header.groupValues[2].trim()
                curDisplayId = null
                curPkg = ""
                curTypeRaw = ""
                curTypeInt = 0
                curFrame = null
                curForceHidden = null
                curPolicyVis = null
                curAppOpVis = null
                curHasSurface = null
                curReady = null
                curSurfaceShown = null
                curDrawState = ""
                curLastHidden = null
                curOnScreen = null
                curIsVisible = null
                curViewVis = null
                inWindowBlock = true
                continue
            }
            if (rawLine.startsWith("Hiding System Alert Windows:") ||
                rawLine.startsWith("WINDOW MANAGER ")
            ) {
                flushCurrent()
                continue
            }
            if (!inWindowBlock) continue

            if (curDisplayId == null) {
                DISPLAY_ID_REGEX.find(rawLine)?.groupValues?.get(1)?.toIntOrNull()?.let { curDisplayId = it }
            }
            if (curPkg.isEmpty()) {
                PACKAGE_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curPkg = it }
            }
            if (curTypeRaw.isEmpty()) {
                TYPE_REGEX.find(rawLine)?.groupValues?.get(1)?.let { raw ->
                    curTypeRaw = raw
                    curTypeInt = parseWindowTypeInt(raw)
                }
            }
            if (curFrame == null && (rawLine.contains("frame=[") || rawLine.contains("mFrame=["))) {
                FRAME_REGEX.find(rawLine)?.let { m ->
                    val l = m.groupValues[1].toFloatOrNull()
                    val t = m.groupValues[2].toFloatOrNull()
                    val r = m.groupValues[3].toFloatOrNull()
                    val b = m.groupValues[4].toFloatOrNull()
                    if (l != null && t != null && r != null && b != null && r > l && b > t) {
                        curFrame = TaskbarRegionFallbackPolicy.RectFSimple(l, t, r, b)
                    }
                }
            }
            FORCE_HIDDEN_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curForceHidden = it == "true" }
            POLICY_VIS_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curPolicyVis = it == "true" }
            APP_OP_VIS_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curAppOpVis = it == "true" }
            HAS_SURFACE_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curHasSurface = it == "true" }
            READY_FOR_DISPLAY_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curReady = it == "true" }
            SURFACE_SHOWN_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curSurfaceShown = it == "true" }
            DRAW_STATE_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curDrawState = it }
            LAST_HIDDEN_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curLastHidden = it == "true" }
            ON_SCREEN_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curOnScreen = it == "true" }
            IS_VISIBLE_REGEX.find(rawLine)?.groupValues?.get(1)?.let { curIsVisible = it == "true" }
            VIEW_VIS_REGEX.find(rawLine)?.groupValues?.get(1)?.toIntOrNull(16)?.let { curViewVis = it }
        }
        flushCurrent()
        return entries
    }

    /**
     * Evaluates a parsed WindowManager dump for [targetDexDisplayId]:
     * 1. Checks exact visibility of our overlay window (`DexAdvancedCursorFx`).
     * 2. Collects every genuinely shown window layered ABOVE our overlay in Z-order on [targetDexDisplayId]
     *    (capturing DeX App Drawer, Taskbar, Notification/QS/Calendar/Search/Volume popups, and File Pickers
     *    even when unfocused — while ignoring hidden persistent containers and phone-display windows!).
     */
    fun analyzeWindowDump(
        visibleWindowsDump: String,
        targetOverlayDump: String?,
        targetDexDisplayId: Int,
        displayWidth: Int = 0,
        displayHeight: Int = 0,
        focusedWindowTitle: String = "",
        nowMs: Long = 0L,
    ): OverlayVisibilitySnapshot {
        if (targetDexDisplayId <= 0) {
            return OverlayVisibilitySnapshot(
                visibility = OverlayVisibility.UNKNOWN,
                reason = "no_dex_display",
                source = "wm_dump",
                capturedAtMs = nowMs,
            )
        }

        val visibleEntries = parseWindowDumpEntries(visibleWindowsDump)
        val ourVisibleEntry = visibleEntries.firstOrNull { entry ->
            entry.title.contains(OVERLAY_WINDOW_TITLE, ignoreCase = true) &&
                (entry.displayId == null || entry.displayId == targetDexDisplayId)
        }

        // If our overlay isn't in `windows visible` (or shows hidden flags), verify via targeted overlay dump!
        val ourEntry = if (ourVisibleEntry != null && ourVisibleEntry.overlayHiddenReason() == null) {
            ourVisibleEntry
        } else {
            val targetEntries = targetOverlayDump?.let { parseWindowDumpEntries(it) }.orEmpty()
            targetEntries.firstOrNull { entry ->
                entry.title.contains(OVERLAY_WINDOW_TITLE, ignoreCase = true) &&
                    (entry.displayId == null || entry.displayId == targetDexDisplayId)
            } ?: ourVisibleEntry
        }

        if (ourEntry == null) {
            // If we got a valid non-empty window dump of DeX/system windows, yet our overlay is NOT present
            // even in targeted `windows DexAdvancedCursorFx`, report HIDDEN or UNKNOWN appropriately.
            val hasDumpContent = visibleEntries.isNotEmpty() || !targetOverlayDump.isNullOrBlank()
            return OverlayVisibilitySnapshot(
                visibility = if (hasDumpContent && targetOverlayDump != null) OverlayVisibility.HIDDEN else OverlayVisibility.UNKNOWN,
                reason = if (hasDumpContent && targetOverlayDump != null) "overlay_window_missing_from_wm" else "wm_dump_empty",
                source = "wm_dump",
                capturedAtMs = nowMs,
            )
        }

        // Step 1: Authoritative check of our own overlay window visibility!
        val hiddenReason = ourEntry.overlayHiddenReason()
        if (hiddenReason != null || !ourEntry.isActuallyShownOnScreen()) {
            return OverlayVisibilitySnapshot(
                visibility = OverlayVisibility.HIDDEN,
                reason = hiddenReason ?: "overlay_not_shown_on_screen",
                source = "wm_dump",
                capturedAtMs = nowMs,
            )
        }

        // Step 2: Inspect EVERY genuinely visible window layered ABOVE our overlay on targetDexDisplayId!
        val effW = if (displayWidth > 0) displayWidth else (ourEntry.frame?.width?.toInt() ?: 0)
        val effH = if (displayHeight > 0) displayHeight else (ourEntry.frame?.height?.toInt() ?: 0)
        val ourZ = ourVisibleEntry?.zIndex ?: Int.MAX_VALUE

        val obstructingRects = ArrayList<TaskbarRegionFallbackPolicy.RectFSimple>(4)
        var fullDisplayObstructed = false

        for (win in visibleEntries) {
            if (win.zIndex >= ourZ) continue // Layered AT OR BELOW our overlay -> we draw on top!
            if (win.displayId != null && win.displayId != targetDexDisplayId) continue // Wrong display (phone)!
            if (!win.isActuallyShownOnScreen()) continue // Persistent hidden container -> ignore!
            if (isIgnoredDecorOrOwnWindow(win.packageName, win.title, win.windowTypeInt)) continue

            val frame = win.frame
            val isWinFocused = win.focused ||
                (focusedWindowTitle.isNotBlank() && win.title.contains(focusedWindowTitle, ignoreCase = true))

            if (frame != null && !frame.isEmpty) {
                // Skip tiny degenerate slivers (< 4px)
                if (frame.width < 4f || frame.height < 4f) continue
                val coversWholeDisplay = effW > 0 && effH > 0 &&
                    frame.width >= effW * 0.92f && frame.height >= effH * 0.92f
                if (coversWholeDisplay) {
                    // Full-screen window ABOVE our overlay: treat as full-display obstruction ONLY if focused
                    // or explicitly a drawn popup/drawer/picker/dialog (never an invisible background shell).
                    val lowerTitle = win.title.lowercase()
                    val lowerPkg = win.packageName.lowercase()
                    val looksLikePopup = EXPLICIT_FULLSCREEN_POPUP_HINTS.any {
                        lowerTitle.contains(it) || lowerPkg.contains(it)
                    }
                    if (isWinFocused || looksLikePopup || win.windowTypeInt == HybridCursorStateMachine.TYPE_QS_DIALOG ||
                        win.windowTypeInt == HybridCursorStateMachine.TYPE_SYSTEM_DIALOG ||
                        win.windowTypeInt == HybridCursorStateMachine.TYPE_INPUT_METHOD_DIALOG
                    ) {
                        fullDisplayObstructed = true
                    }
                } else {
                    // Partial bounds window ABOVE our overlay (App Drawer, Calendar, Notification, Quick Settings,
                    // Search, Volume, Taskbar, Context Menu, IME, File Picker) -> exact pixel region fallback!
                    obstructingRects.add(frame)
                }
            } else if (isWinFocused) {
                // Confirmed obstructing window ABOVE our overlay without readable bounds -> safe full fallback!
                fullDisplayObstructed = true
            }
        }

        return OverlayVisibilitySnapshot(
            visibility = OverlayVisibility.VISIBLE,
            reason = "wm_verified_shown",
            obstructingRects = obstructingRects,
            fullDisplayObstructed = fullDisplayObstructed,
            focusedSystemUiPopup = false,
            source = "wm_dump",
            capturedAtMs = nowMs,
        )
    }

    /**
     * Stateful hysteresis tracker ensuring:
     * - A single transient read failure (`UNKNOWN`) preserves the previous stable visibility state
     *   (Section 4: "Không coi một lần đọc thất bại là overlay bị ẩn").
     * - Prolonged inability to verify visibility (`>= maxConsecutiveUnknown` consecutive UNKNOWN reads)
     *   escalates cleanly to `UNKNOWN` so Hybrid reveals Native cursor safely instead of staying blind.
     * - Explicit `HIDDEN` (e.g. `mIsForceHiddenNonSystemOverlayWindow=true`) takes effect IMMEDIATELY
     *   with zero artificial delay so cursor never stays invisible!
     */
    class VisibilityHysteresisTracker(
        private val maxConsecutiveUnknown: Int = DEFAULT_MAX_CONSECUTIVE_UNKNOWN,
        private val missingListConfirmCount: Int = 2,
    ) {
        private var lastConfirmedVisibility: OverlayVisibility = OverlayVisibility.VISIBLE
        private var consecutiveUnknownCount: Int = 0
        private var consecutiveMissingFromVisibleList: Int = 0
        private var overlayEverSeenInVisibleList: Boolean = false

        fun reset() {
            lastConfirmedVisibility = OverlayVisibility.VISIBLE
            consecutiveUnknownCount = 0
            consecutiveMissingFromVisibleList = 0
            overlayEverSeenInVisibleList = false
        }

        /** Updates tracker from a Tier-1 `wm_dump` or local view/surface snapshot. */
        fun reconcile(raw: OverlayVisibilitySnapshot): OverlayVisibilitySnapshot {
            return when (raw.visibility) {
                OverlayVisibility.VISIBLE -> {
                    lastConfirmedVisibility = OverlayVisibility.VISIBLE
                    consecutiveUnknownCount = 0
                    consecutiveMissingFromVisibleList = 0
                    raw
                }
                OverlayVisibility.HIDDEN -> {
                    lastConfirmedVisibility = OverlayVisibility.HIDDEN
                    consecutiveUnknownCount = 0
                    raw
                }
                OverlayVisibility.UNKNOWN -> {
                    consecutiveUnknownCount++
                    if (consecutiveUnknownCount < maxConsecutiveUnknown) {
                        raw.copy(
                            visibility = lastConfirmedVisibility,
                            reason = "transient_unknown_hold($consecutiveUnknownCount/${maxConsecutiveUnknown}:${raw.reason})",
                        )
                    } else {
                        raw.copy(
                            visibility = OverlayVisibility.UNKNOWN,
                            reason = "unknown_timeout($consecutiveUnknownCount:${raw.reason})",
                        )
                    }
                }
            }
        }

        /**
         * Tier-2 fallback self-calibrating check when `SemWindowManager.getVisibleWindowInfoList()`
         * is used without `wm_dump`: only declares `HIDDEN` if our overlay was previously observed in
         * the visible list and then vanished for [missingListConfirmCount] consecutive non-empty reads.
         */
        fun evaluateVisibleListPresence(
            listNonEmpty: Boolean,
            overlayPresentInList: Boolean,
        ): OverlayVisibility {
            if (!listNonEmpty) return OverlayVisibility.UNKNOWN
            if (overlayPresentInList) {
                overlayEverSeenInVisibleList = true
                consecutiveMissingFromVisibleList = 0
                return OverlayVisibility.VISIBLE
            }
            if (!overlayEverSeenInVisibleList) {
                // Firmware's visible list may omit TYPE_APPLICATION_OVERLAY altogether -> don't guess HIDDEN.
                return OverlayVisibility.UNKNOWN
            }
            consecutiveMissingFromVisibleList++
            return if (consecutiveMissingFromVisibleList >= missingListConfirmCount) {
                OverlayVisibility.HIDDEN
            } else {
                OverlayVisibility.VISIBLE
            }
        }

        companion object {
            const val DEFAULT_MAX_CONSECUTIVE_UNKNOWN = 4
        }
    }

    /**
     * Compact wire encoding for `ICursorFxService.readOverlayVisibilityAndPopups`:
     * Format: `"v2|vis(visible/hidden/unknown)|reason|source|fullObstruct(0/1)|focusedSysUi(0/1)|l,t,r,b;..."`
     */
    fun encodePayload(snapshot: OverlayVisibilitySnapshot): String {
        val safeReason = snapshot.reason.replace('|', '_').replace('\n', ' ').take(64)
        val safeSource = snapshot.source.replace('|', '_').take(32)
        val rects = snapshot.obstructingRects.joinToString(";") { r ->
            "${r.left.toInt()},${r.top.toInt()},${r.right.toInt()},${r.bottom.toInt()}"
        }
        return "v2|${snapshot.visibility.key}|$safeReason|$safeSource|${if (snapshot.fullDisplayObstructed) "1" else "0"}|${if (snapshot.focusedSystemUiPopup) "1" else "0"}|$rects"
    }

    fun decodePayload(raw: String?, nowMs: Long = 0L): OverlayVisibilitySnapshot {
        if (raw.isNullOrBlank()) return OverlayVisibilitySnapshot(capturedAtMs = nowMs)
        val parts = raw.split('|')
        if (parts.isNotEmpty() && parts[0] == "v2" && parts.size >= 6) {
            val vis = OverlayVisibility.fromKey(parts[1])
            val reason = parts[2].ifBlank { "unknown" }
            val source = parts[3].ifBlank { "unknown" }
            val fullObstruct = parts[4] == "1"
            val focusedSysUi = parts[5] == "1"
            val rects = parseRectsField(parts.getOrNull(6))
            return OverlayVisibilitySnapshot(
                visibility = vis,
                reason = reason,
                obstructingRects = rects,
                fullDisplayObstructed = fullObstruct,
                focusedSystemUiPopup = focusedSysUi,
                source = source,
                capturedAtMs = nowMs,
            )
        }
        // Backward compatibility with legacy v1 `"source|full|focused|rects"` payloads
        if (parts.size >= 3) {
            return OverlayVisibilitySnapshot(
                visibility = OverlayVisibility.UNKNOWN,
                reason = "legacy_v1",
                obstructingRects = parseRectsField(parts.getOrNull(3)),
                fullDisplayObstructed = parts[1] == "1",
                focusedSystemUiPopup = parts[2] == "1",
                source = parts[0].ifBlank { "legacy" },
                capturedAtMs = nowMs,
            )
        }
        return OverlayVisibilitySnapshot(capturedAtMs = nowMs)
    }

    private fun parseRectsField(field: String?): List<TaskbarRegionFallbackPolicy.RectFSimple> {
        if (field.isNullOrBlank()) return emptyList()
        val out = ArrayList<TaskbarRegionFallbackPolicy.RectFSimple>(4)
        for (token in field.split(';')) {
            val coords = token.split(',')
            if (coords.size == 4) {
                val l = coords[0].toFloatOrNull() ?: continue
                val t = coords[1].toFloatOrNull() ?: continue
                val r = coords[2].toFloatOrNull() ?: continue
                val b = coords[3].toFloatOrNull() ?: continue
                if (r > l && b > t) {
                    out.add(TaskbarRegionFallbackPolicy.RectFSimple(l, t, r, b))
                }
            }
        }
        return out
    }

    private fun isIgnoredDecorOrOwnWindow(pkg: String, title: String, winType: Int): Boolean {
        if (pkg.startsWith("com.dexadvanced")) return true
        if (winType == 2013 /* TYPE_WALLPAPER */) return true
        return IGNORED_DECOR_TITLES.any { title.contains(it, ignoreCase = true) }
    }

    private fun parseWindowTypeInt(raw: String): Int {
        raw.toIntOrNull()?.let { return it }
        return when (raw.uppercase()) {
            "STATUS_BAR" -> HybridCursorStateMachine.TYPE_STATUS_BAR
            "SYSTEM_ALERT" -> HybridCursorStateMachine.TYPE_SYSTEM_ALERT
            "SYSTEM_OVERLAY" -> HybridCursorStateMachine.TYPE_SYSTEM_OVERLAY
            "SYSTEM_DIALOG" -> HybridCursorStateMachine.TYPE_SYSTEM_DIALOG
            "KEYGUARD_DIALOG" -> HybridCursorStateMachine.TYPE_KEYGUARD_DIALOG
            "INPUT_METHOD" -> HybridCursorStateMachine.TYPE_INPUT_METHOD
            "INPUT_METHOD_DIALOG" -> HybridCursorStateMachine.TYPE_INPUT_METHOD_DIALOG
            "WALLPAPER" -> 2013
            "STATUS_BAR_PANEL" -> HybridCursorStateMachine.TYPE_STATUS_BAR_PANEL
            "DRAG" -> HybridCursorStateMachine.TYPE_DRAG
            "STATUS_BAR_SUB_PANEL" -> HybridCursorStateMachine.TYPE_STATUS_BAR_SUB_PANEL
            "NAVIGATION_BAR" -> HybridCursorStateMachine.TYPE_NAVIGATION_BAR
            "VOLUME_OVERLAY" -> HybridCursorStateMachine.TYPE_VOLUME_OVERLAY
            "NAVIGATION_BAR_PANEL" -> HybridCursorStateMachine.TYPE_NAVIGATION_BAR_PANEL
            "MAGNIFICATION_OVERLAY" -> HybridCursorStateMachine.TYPE_MAGNIFICATION_OVERLAY
            "ACCESSIBILITY_OVERLAY" -> HybridCursorStateMachine.TYPE_ACCESSIBILITY_OVERLAY
            "QS_DIALOG" -> HybridCursorStateMachine.TYPE_QS_DIALOG
            "APPLICATION_OVERLAY" -> HybridCursorStateMachine.TYPE_APPLICATION_OVERLAY
            "NOTIFICATION_SHADE" -> HybridCursorStateMachine.TYPE_NOTIFICATION_SHADE
            "STATUS_BAR_ADDITIONAL" -> HybridCursorStateMachine.TYPE_STATUS_BAR_ADDITIONAL
            else -> 0
        }
    }
}
