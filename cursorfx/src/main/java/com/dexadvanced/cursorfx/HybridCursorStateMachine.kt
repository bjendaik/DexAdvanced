package com.dexadvanced.cursorfx

/**
 * Pure JVM-testable **Automatic Hybrid Cursor State Machine** & System Popup Region Classifier (DEV.5).
 *
 * Internal states:
 * - [HybridState.FULL_OVERLAY]: Custom contextual cursor & ANI animation rendered in Full Cursor Overlay
 *   with `forceHideCursor(true)`.
 * - [HybridState.NATIVE_SYSTEM_REGION]: Cursor is over the DeX taskbar, Notification Panel, Calendar Popup,
 *   Search Menu, Quick Settings, IME, or another system popup above `TYPE_APPLICATION_OVERLAY` (or off-display),
 *   so overlay cursor head pauses and cached Native Bitmap cursor is shown via `forceHideCursor(false)`.
 * - [HybridState.NATIVE_FALLBACK]: Firmware does not support safe Full Overlay -> Native Bitmap + Effects.
 * - [HybridState.RECOVERY]: Watchdog / health fault or unready renderer -> native cursor forced visible.
 *
 * Guarantees:
 * - Zero hardcoded taskbar heights or popup dimensions/coordinates.
 * - Transition-only `binderHideChange` (zero per-frame `forceHideCursor` calls).
 * - Boundary hysteresis (`4px`) + minimum dwell guard prevent edge flicker or frame-to-frame thrashing.
 */
class HybridCursorStateMachine(
    private val hysteresisPx: Float = DEFAULT_HYSTERESIS_PX,
    private val minReturnDwellMs: Long = DEFAULT_RETURN_DWELL_MS,
) {
    enum class HybridState(val key: String) {
        FULL_OVERLAY("full_overlay"),
        NATIVE_SYSTEM_REGION("native_system_region"),
        NATIVE_PROTECTED_WINDOW("native_protected_window"),
        NATIVE_OVERLAY_HIDDEN("native_overlay_hidden"),
        NATIVE_FALLBACK("native_fallback"),
        RECOVERY("recovery");

        fun isNativeState(): Boolean = this != FULL_OVERLAY
    }

    data class SystemPopupSnapshot(
        val popupRects: List<TaskbarRegionFallbackPolicy.RectFSimple> = emptyList(),
        val fullDisplayPopupActive: Boolean = false,
        val focusedSystemUiPopup: Boolean = false,
        val activePopupCount: Int = popupRects.size,
        val source: String = "insets_only",
        val capturedAtMs: Long = 0L,
        val overlayVisibility: OverlayVisibilityMonitor.OverlayVisibility = OverlayVisibilityMonitor.OverlayVisibility.VISIBLE,
        val overlayVisibilityReason: String = "",
    )

    data class Decision(
        val state: HybridState,
        val drawOverlayHead: Boolean,
        val desiredNativeHidden: Boolean,
        val binderHideChange: Boolean?,
        val obstructedRegions: List<TaskbarRegionFallbackPolicy.RectFSimple>,
        val reason: String,
    )

    sealed class PopupWindowDecision {
        data object Ignore : PopupWindowDecision()
        data class PartialRect(val rect: TaskbarRegionFallbackPolicy.RectFSimple) : PopupWindowDecision()
        data object FocusedPopup : PopupWindowDecision()
    }

    private val taskbarPolicy = TaskbarRegionFallbackPolicy(hysteresisPx = hysteresisPx)
    private var currentState: HybridState = HybridState.FULL_OVERLAY
    private var nativeHiddenConfirmed: Boolean = false
    private var lastEnteredNativeRegionMs: Long = 0L
    private var lastFallbackReason: String = ""

    fun reset(initialState: HybridState = HybridState.FULL_OVERLAY, nativeInitiallyHidden: Boolean = false) {
        currentState = initialState
        nativeHiddenConfirmed = nativeInitiallyHidden
        lastEnteredNativeRegionMs = 0L
        lastFallbackReason = ""
        taskbarPolicy.reset(nativeInitiallyHidden = nativeInitiallyHidden)
    }

    fun currentState(): HybridState = currentState

    fun isNativeHiddenConfirmed(): Boolean = nativeHiddenConfirmed

    fun commitBinderHideState(hiddenNow: Boolean) {
        nativeHiddenConfirmed = hiddenNow
        taskbarPolicy.commitBinderHideState(hiddenNow)
    }

    /**
     * Combines dynamic WindowInsets regions (taskbar, auto-hide bar, IME, overlay bounds gap)
     * with live System Popup / Z-order window rects reported by Shizuku `WindowManager` inspection.
     */
    fun collectObstructedRegions(
        geometry: CursorCoordinateMapper.DisplayGeometry,
        popups: SystemPopupSnapshot,
    ): List<TaskbarRegionFallbackPolicy.RectFSimple> {
        val base = taskbarPolicy.computeObstructedRegions(geometry)
        if (popups.popupRects.isEmpty()) return base
        val combined = ArrayList<TaskbarRegionFallbackPolicy.RectFSimple>(base.size + popups.popupRects.size)
        combined.addAll(base)
        for (r in popups.popupRects) {
            if (!r.isEmpty) combined.add(r)
        }
        return combined
    }

    /**
     * Evaluates overlay system visibility, renderer health, obstructing popups/protected windows,
     * taskbar insets, and multi-display shared edges in strict priority order:
     * 1. Overlay hidden by system (`HIDDEN` or prolonged `UNKNOWN`) -> `NATIVE_OVERLAY_HIDDEN` (whole display!).
     * 2. Fault or unhealthy/destroyed renderer/surface -> `RECOVERY`.
     * 3. Firmware lacks Full Overlay prerequisites -> `NATIVE_FALLBACK`.
     * 4. Popup / protected window / App Drawer / File Picker covering overlay -> `NATIVE_PROTECTED_WINDOW`.
     * 5. Cursor over Taskbar / IME / multi-display shared edge / outside DeX display -> `NATIVE_SYSTEM_REGION`.
     * 6. Desktop & normal app windows (only when overlay confirmed `VISIBLE` & healthy) -> `FULL_OVERLAY`.
     */
    fun evaluate(
        displayX: Float,
        displayY: Float,
        inDisplayBounds: Boolean,
        geometry: CursorCoordinateMapper.DisplayGeometry,
        popups: SystemPopupSnapshot,
        fullOverlayCapable: Boolean,
        rendererHealthy: Boolean,
        faultActive: Boolean,
        nowMs: Long,
        overlayVisibility: OverlayVisibilityMonitor.OverlayVisibility = popups.overlayVisibility,
        displayEdgeRegions: List<TaskbarRegionFallbackPolicy.RectFSimple> = emptyList(),
    ): Decision {
        val taskbarRegions = taskbarPolicy.computeObstructedRegions(geometry)
        val popupRegions = popups.popupRects.filter { !it.isEmpty }
        val regions = if (popupRegions.isEmpty()) taskbarRegions else (taskbarRegions + popupRegions)

        // Priority 1: Overlay is hidden by Android/Samsung WindowManager (e.g. mIsForceHiddenNonSystemOverlayWindow,
        // mPolicyVisibility=false, Surface shown=false) OR visibility stayed UNKNOWN past safety grace ->
        // WHOLE-DISPLAY Native Bitmap fallback independent of cursor coordinates!
        if (overlayVisibility == OverlayVisibilityMonitor.OverlayVisibility.HIDDEN ||
            overlayVisibility == OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN
        ) {
            val why = if (overlayVisibility == OverlayVisibilityMonitor.OverlayVisibility.HIDDEN) {
                popups.overlayVisibilityReason.ifBlank { "overlay_hidden_by_system" }
            } else {
                popups.overlayVisibilityReason.ifBlank { "overlay_visibility_unknown_safe_native" }
            }
            return commitDecision(
                nextState = HybridState.NATIVE_OVERLAY_HIDDEN,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = why,
                nowMs = nowMs,
            )
        }

        // Priority 2: Fault or unhealthy renderer/Surface -> RECOVERY (immediately show native cursor!).
        if (faultActive || !rendererHealthy) {
            return commitDecision(
                nextState = HybridState.RECOVERY,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = if (faultActive) "recovery_fault" else "renderer_unhealthy",
                nowMs = nowMs,
            )
        }

        // Priority 2b: Firmware lacks Full Overlay prerequisites -> stay safely in Native Fallback.
        if (!fullOverlayCapable) {
            return commitDecision(
                nextState = HybridState.NATIVE_FALLBACK,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "capability_native_fallback",
                nowMs = nowMs,
            )
        }

        // Priority 3a: Cursor moved off the DeX display (e.g., onto another monitor or phone screen) ->
        // immediately show/keep native cursor without dropping the session.
        if (!inDisplayBounds) {
            return commitDecision(
                nextState = HybridState.NATIVE_SYSTEM_REGION,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = REASON_OUTSIDE_DISPLAY,
                nowMs = nowMs,
            )
        }

        // Priority 3b: Full-display obstructing popup / protected window / App Drawer / File Picker without partial bounds.
        if (popups.fullDisplayPopupActive || popups.focusedSystemUiPopup) {
            return commitDecision(
                nextState = HybridState.NATIVE_PROTECTED_WINDOW,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = if (popups.fullDisplayPopupActive) "protected_or_system_popup_open" else "systemui_focus",
                nowMs = nowMs,
            )
        }

        // Priority 3c: Cursor inside a live partial popup / App Drawer / File Picker rect (with 4px exit hysteresis).
        val inPopupRect = if (currentState == HybridState.NATIVE_PROTECTED_WINDOW || currentState == HybridState.NATIVE_SYSTEM_REGION) {
            popupRegions.any { it.contains(displayX, displayY, margin = hysteresisPx) }
        } else {
            popupRegions.any { it.contains(displayX, displayY, margin = 0f) }
        }
        if (inPopupRect) {
            return commitDecision(
                nextState = HybridState.NATIVE_PROTECTED_WINDOW,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "obstructing_popup_region",
                nowMs = nowMs,
            )
        }

        // Priority 4a: Cursor over Taskbar / IME / uncovered display edge (with 4px exit hysteresis).
        val inTaskbar = if (currentState == HybridState.NATIVE_SYSTEM_REGION || currentState == HybridState.NATIVE_PROTECTED_WINDOW) {
            taskbarRegions.any { it.contains(displayX, displayY, margin = hysteresisPx) }
        } else {
            taskbarRegions.any { it.contains(displayX, displayY, margin = 0f) }
        }
        if (inTaskbar) {
            return commitDecision(
                nextState = HybridState.NATIVE_SYSTEM_REGION,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "taskbar_or_insets_region",
                nowMs = nowMs,
            )
        }

        // Priority 4b (DEV.11 Rework): Cursor approaching a multi-display shared edge -> reuse the EXACT
        // same NATIVE_SYSTEM_REGION fallback so `forceHideCursor(false)` allows Samsung PointerChoreographer
        // and Multi Monitor (including 1000ms window drag RESET) to cross displays freely!
        if (displayEdgeRegions.isNotEmpty()) {
            val edgeMargin = if (currentState == HybridState.NATIVE_SYSTEM_REGION &&
                (lastFallbackReason == REASON_DISPLAY_EDGE || lastFallbackReason == REASON_OUTSIDE_DISPLAY)
            ) {
                EDGE_EXIT_HYSTERESIS_PX
            } else {
                0f
            }
            if (displayEdgeRegions.any { !it.isEmpty && it.contains(displayX, displayY, margin = edgeMargin) }) {
                return commitDecision(
                    nextState = HybridState.NATIVE_SYSTEM_REGION,
                    drawHead = false,
                    desiredHidden = false,
                    regions = regions,
                    reason = REASON_DISPLAY_EDGE,
                    nowMs = nowMs,
                )
            }
        }

        // Exit dwell debounce prevents rapid frame-to-frame flicker when leaving taskbar, popup, or shared display edge.
        val requiredDwellMs = if (lastFallbackReason == REASON_DISPLAY_EDGE || lastFallbackReason == REASON_OUTSIDE_DISPLAY) {
            maxOf(minReturnDwellMs, EDGE_RETURN_DWELL_MS)
        } else {
            minReturnDwellMs
        }
        if ((currentState == HybridState.NATIVE_SYSTEM_REGION || currentState == HybridState.NATIVE_PROTECTED_WINDOW) &&
            requiredDwellMs > 0L &&
            lastEnteredNativeRegionMs > 0L &&
            (nowMs - lastEnteredNativeRegionMs) < requiredDwellMs
        ) {
            return commitDecision(
                nextState = currentState,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "exit_dwell_debounce",
                nowMs = nowMs,
            )
        }

        // Priority 5: Desktop & normal app windows with overlay confirmed VISIBLE & renderer healthy -> FULL_OVERLAY!
        return commitDecision(
            nextState = HybridState.FULL_OVERLAY,
            drawHead = true,
            desiredHidden = true,
            regions = regions,
            reason = "desktop_or_app_overlay",
            nowMs = nowMs,
        )
    }

    private fun commitDecision(
        nextState: HybridState,
        drawHead: Boolean,
        desiredHidden: Boolean,
        regions: List<TaskbarRegionFallbackPolicy.RectFSimple>,
        reason: String,
        nowMs: Long,
    ): Decision {
        if ((nextState == HybridState.NATIVE_SYSTEM_REGION || nextState == HybridState.NATIVE_PROTECTED_WINDOW) &&
            currentState != HybridState.NATIVE_SYSTEM_REGION &&
            currentState != HybridState.NATIVE_PROTECTED_WINDOW
        ) {
            lastEnteredNativeRegionMs = nowMs
        }
        if (nextState == HybridState.FULL_OVERLAY) {
            lastFallbackReason = ""
        } else if (reason != "exit_dwell_debounce") {
            lastFallbackReason = reason
        }
        currentState = nextState
        val binderChange = if (desiredHidden != nativeHiddenConfirmed) desiredHidden else null
        return Decision(
            state = nextState,
            drawOverlayHead = drawHead,
            desiredNativeHidden = desiredHidden,
            binderHideChange = binderChange,
            obstructedRegions = regions,
            reason = reason,
        )
    }

    companion object {
        const val DEFAULT_HYSTERESIS_PX = 4f
        const val DEFAULT_RETURN_DWELL_MS = 60L
        const val EDGE_EXIT_HYSTERESIS_PX = 24f
        const val EDGE_RETURN_DWELL_MS = 220L
        const val REASON_DISPLAY_EDGE = "display_edge_crossing_fallback"
        const val REASON_OUTSIDE_DISPLAY = "outside_dex_display"

        // Android WindowManager.LayoutParams type constants
        const val TYPE_FIRST_SYSTEM_WINDOW = 2000
        const val TYPE_STATUS_BAR = 2000
        const val TYPE_SYSTEM_ALERT = 2003
        const val TYPE_SYSTEM_OVERLAY = 2006
        const val TYPE_SYSTEM_DIALOG = 2008
        const val TYPE_KEYGUARD_DIALOG = 2009
        const val TYPE_INPUT_METHOD = 2011
        const val TYPE_INPUT_METHOD_DIALOG = 2012
        const val TYPE_STATUS_BAR_PANEL = 2014
        const val TYPE_DRAG = 2016
        const val TYPE_STATUS_BAR_SUB_PANEL = 2017
        const val TYPE_NAVIGATION_BAR = 2019
        const val TYPE_VOLUME_OVERLAY = 2020
        const val TYPE_NAVIGATION_BAR_PANEL = 2024
        const val TYPE_MAGNIFICATION_OVERLAY = 2027
        const val TYPE_ACCESSIBILITY_OVERLAY = 2032
        const val TYPE_QS_DIALOG = 2035
        const val TYPE_APPLICATION_OVERLAY = 2038
        const val TYPE_NOTIFICATION_SHADE = 2040
        const val TYPE_STATUS_BAR_ADDITIONAL = 2041

        private val DEX_SYSTEM_POPUP_PACKAGES = setOf(
            "com.android.systemui",
            "com.sec.android.desktopmode.uiservice",
            "com.samsung.android.app.galaxyfinder",
            "com.samsung.android.desktopsystemui",
            "com.samsung.android.honeyboard",
            "com.samsung.android.app.cocktailbarservice",
            "com.samsung.android.app.smartcapture",
            "com.sec.android.app.desktoplauncher",
            "com.sec.android.app.launcher",
            "com.honeyspace.dexservice",
            "com.google.android.documentsui",
            "com.android.documentsui",
            "com.sec.android.app.myfiles",
        )

        private val IGNORED_BACKGROUND_TITLES = setOf(
            "DexAdvancedCursorFx",
            "ImageWallpaper",
            "Wallpaper",
            "DesktopWallpaper",
            "NavigationBarBackground",
            "EdgeLighting",
            "ScreenDecorOverlay",
            "PointerLocation",
        )

        /**
         * Pure JVM-testable classifier determining whether a visible window on the DeX display
         * sits above `TYPE_APPLICATION_OVERLAY` (or is a Samsung DeX taskbar system popup such as
         * App Drawer, Notification Panel, Calendar Popup, Search Menu, Quick Settings, Volume, IME,
         * or SAF File Picker).
         */
        fun isObstructingSystemPopupWindow(
            windowType: Int,
            packageName: String?,
            windowTitle: String?,
        ): Boolean {
            val title = windowTitle.orEmpty()
            if (IGNORED_BACKGROUND_TITLES.any { title.contains(it, ignoreCase = true) }) {
                return false
            }
            val pkg = packageName.orEmpty()
            if (pkg.startsWith("com.dexadvanced")) return false

            // Wallpaper & normal app windows NEVER sit above TYPE_APPLICATION_OVERLAY (2038).
            if (windowType == 2013 /* TYPE_WALLPAPER */) return false

            // System windows explicitly layered above TYPE_APPLICATION_OVERLAY on Android / One UI.
            val highSystemTypes = setOf(
                TYPE_STATUS_BAR,
                TYPE_SYSTEM_OVERLAY,
                TYPE_SYSTEM_DIALOG,
                TYPE_KEYGUARD_DIALOG,
                TYPE_INPUT_METHOD,
                TYPE_INPUT_METHOD_DIALOG,
                TYPE_STATUS_BAR_PANEL,
                TYPE_DRAG,
                TYPE_STATUS_BAR_SUB_PANEL,
                TYPE_NAVIGATION_BAR,
                TYPE_VOLUME_OVERLAY,
                TYPE_NAVIGATION_BAR_PANEL,
                TYPE_MAGNIFICATION_OVERLAY,
                TYPE_ACCESSIBILITY_OVERLAY,
                TYPE_QS_DIALOG,
                TYPE_NOTIFICATION_SHADE,
                TYPE_STATUS_BAR_ADDITIONAL,
            )
            if (windowType in highSystemTypes || windowType > TYPE_APPLICATION_OVERLAY) {
                return true
            }

            // Samsung DeX system UI popups (App Drawer, Calendar, Search/Finder, Notification/QS,
            // Wi-Fi/Bluetooth/Volume flyouts, Taskbar menus, SAF File Pickers).
            // Note: Normal Desktop Launcher (`TYPE_BASE_APPLICATION = 1` with plain LauncherActivity title)
            // is NEVER matched here so the DeX desktop remains in FULL_OVERLAY!
            if (pkg in DEX_SYSTEM_POPUP_PACKAGES) {
                if (windowType >= TYPE_FIRST_SYSTEM_WINDOW) return true
                val lowerTitle = title.lowercase()
                if (lowerTitle.contains("notification") ||
                    lowerTitle.contains("calendar") ||
                    lowerTitle.contains("quicksetting") ||
                    lowerTitle.contains("qs") ||
                    lowerTitle.contains("finder") ||
                    lowerTitle.contains("search") ||
                    lowerTitle.contains("taskbar") ||
                    lowerTitle.contains("deskpanel") ||
                    lowerTitle.contains("allapps") ||
                    lowerTitle.contains("appdrawer") ||
                    lowerTitle.contains("apps_tray") ||
                    lowerTitle.contains("appstray") ||
                    lowerTitle.contains("dexapps") ||
                    lowerTitle.contains("applist") ||
                    lowerTitle.contains("appswindow") ||
                    lowerTitle.contains("appsoverlay") ||
                    lowerTitle.contains("volume") ||
                    lowerTitle.contains("bluetooth") ||
                    lowerTitle.contains("wifi") ||
                    lowerTitle.contains("picker") ||
                    lowerTitle.contains("documentsui") ||
                    lowerTitle.contains("popup")
                ) {
                    return true
                }
            }
            return false
        }

        /** Converts a reconciled [OverlayVisibilityMonitor.OverlayVisibilitySnapshot] into a [SystemPopupSnapshot]. */
        fun fromVisibilitySnapshot(snap: OverlayVisibilityMonitor.OverlayVisibilitySnapshot): SystemPopupSnapshot =
            SystemPopupSnapshot(
                popupRects = snap.obstructingRects,
                fullDisplayPopupActive = snap.fullDisplayObstructed,
                focusedSystemUiPopup = snap.focusedSystemUiPopup,
                activePopupCount = snap.obstructingRects.size,
                source = snap.source,
                capturedAtMs = snap.capturedAtMs,
                overlayVisibility = snap.visibility,
                overlayVisibilityReason = snap.reason,
            )

        /**
         * DEV.6 strict visible-window popup classifier for Samsung `SemWindowManager.VisibleWindowInfo`
         * and `IWindowManager` entries:
         * - Persistent UNFOCUSED system containers (`NotificationShade`, `NavigationBarPanel`,
         *   `StatusBar`, `Taskbar`) that lack explicit partial bounds MUST NEVER force full-display
         *   Native fallback (taskbar & IME strips are already handled by live `WindowInsets`).
         * - Enforces display scoping via `windowDisplayId` or `topFocusedDisplayId` so phone-screen
         *   SystemUI windows never suppress Full Cursor Overlay on the Samsung DeX display.
         * - Genuine focused DeX system popups (Notification Panel, Calendar Popup, Search Menu,
         *   Quick Settings, Volume, IME) switch cleanly to cached Native Bitmap until focus leaves.
         */
        fun classifyVisibleWindowForPopup(
            windowType: Int,
            packageName: String?,
            windowTitle: String?,
            focused: Boolean,
            windowDisplayId: Int?,
            targetDexDisplayId: Int,
            topFocusedDisplayId: Int? = null,
            bounds: TaskbarRegionFallbackPolicy.RectFSimple? = null,
            displayWidth: Int = 0,
            displayHeight: Int = 0,
        ): PopupWindowDecision {
            if (targetDexDisplayId <= 0) return PopupWindowDecision.Ignore

            // 1. Strict display scoping: ignore windows belonging to the phone or another display.
            if (windowDisplayId != null && windowDisplayId != targetDexDisplayId) {
                return PopupWindowDecision.Ignore
            }
            if (windowDisplayId == null && topFocusedDisplayId != null && topFocusedDisplayId != targetDexDisplayId) {
                return PopupWindowDecision.Ignore
            }

            if (!isObstructingSystemPopupWindow(windowType, packageName, windowTitle)) {
                return PopupWindowDecision.Ignore
            }

            // 2. Window reports real non-empty bounds: prefer per-pixel region fallback when partial.
            if (bounds != null && !bounds.isEmpty) {
                val coversWholeDisplay = displayWidth > 0 && displayHeight > 0 &&
                    bounds.width >= displayWidth * 0.92f && bounds.height >= displayHeight * 0.92f
                if (coversWholeDisplay) {
                    // Unfocused full-screen shade/shell container is NOT an open popup!
                    return if (focused) PopupWindowDecision.FocusedPopup else PopupWindowDecision.Ignore
                }
                if (windowDisplayId == targetDexDisplayId || focused) {
                    return PopupWindowDecision.PartialRect(bounds)
                }
                return PopupWindowDecision.Ignore
            }

            // 3. No bounds exposed (Samsung SemWindowManager.VisibleWindowInfo):
            //    ONLY treat as an active popup when ACTUALLY FOCUSED!
            if (!focused) {
                return PopupWindowDecision.Ignore
            }
            return PopupWindowDecision.FocusedPopup
        }

        /**
         * Computes a safe `WindowManager.LayoutParams.alpha` strictly below Android 12–17's
         * `InputManager.getMaximumObscuringOpacityForTouch()` (`0.8f` default) so `TYPE_APPLICATION_OVERLAY`
         * with `FLAG_NOT_TOUCHABLE` never triggers InputDispatcher untrusted-touch blocking, lost
         * left/right clicks, lost hover context, or "App is not optimized for Android" toasts.
         */
        fun computeSafePassThroughOverlayAlpha(maxObscuringOpacity: Float?): Float {
            val limit = maxObscuringOpacity
                ?.takeIf { it.isFinite() && it > 0.05f && it <= 1.0f }
                ?: 0.8f
            // Subtract 0.01f safety margin so float rounding never hits > limit in SurfaceFlinger/InputDispatcher.
            return (limit - 0.01f).coerceIn(0.1f, 0.79f)
        }

        /**
         * Decodes a compact pipe/semicolon payload from `ICursorFxService.readSystemPopupRegions`:
         * Format: `"source|fullPopup(0/1)|focusedSysUi(0/1)|l,t,r,b;l,t,r,b"`
         */
        fun decodePopupPayload(raw: String?, nowMs: Long = 0L): SystemPopupSnapshot {
            if (raw.isNullOrBlank()) return SystemPopupSnapshot(capturedAtMs = nowMs)
            val parts = raw.split('|')
            if (parts.size < 3) return SystemPopupSnapshot(capturedAtMs = nowMs)
            val source = parts[0].ifBlank { "unknown" }
            val fullPopup = parts[1] == "1"
            val focusedSysUi = parts[2] == "1"
            val rects = mutableListOf<TaskbarRegionFallbackPolicy.RectFSimple>()
            if (parts.size >= 4 && parts[3].isNotBlank()) {
                for (token in parts[3].split(';')) {
                    val coords = token.split(',')
                    if (coords.size == 4) {
                        val l = coords[0].toFloatOrNull() ?: continue
                        val t = coords[1].toFloatOrNull() ?: continue
                        val r = coords[2].toFloatOrNull() ?: continue
                        val b = coords[3].toFloatOrNull() ?: continue
                        if (r > l && b > t) {
                            rects.add(TaskbarRegionFallbackPolicy.RectFSimple(l, t, r, b))
                        }
                    }
                }
            }
            return SystemPopupSnapshot(
                popupRects = rects,
                fullDisplayPopupActive = fullPopup,
                focusedSystemUiPopup = focusedSysUi,
                activePopupCount = rects.size,
                source = source,
                capturedAtMs = nowMs,
            )
        }
    }
}
