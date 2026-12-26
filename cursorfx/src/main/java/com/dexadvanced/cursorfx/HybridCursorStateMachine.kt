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
        NATIVE_FALLBACK("native_fallback"),
        RECOVERY("recovery"),
    }

    data class SystemPopupSnapshot(
        val popupRects: List<TaskbarRegionFallbackPolicy.RectFSimple> = emptyList(),
        val fullDisplayPopupActive: Boolean = false,
        val focusedSystemUiPopup: Boolean = false,
        val activePopupCount: Int = popupRects.size,
        val source: String = "insets_only",
        val capturedAtMs: Long = 0L,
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

    fun reset(initialState: HybridState = HybridState.FULL_OVERLAY, nativeInitiallyHidden: Boolean = false) {
        currentState = initialState
        nativeHiddenConfirmed = nativeInitiallyHidden
        lastEnteredNativeRegionMs = 0L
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
     * with live System Popup window rects reported by Shizuku `WindowManager` inspection.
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
     * Evaluates cursor display position, live taskbar insets, and open system popups to produce
     * an atomic, flicker-free Hybrid state decision.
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
    ): Decision {
        val regions = collectObstructedRegions(geometry, popups)

        // 1. Fault / Recovery always reveals native cursor immediately.
        if (faultActive) {
            return commitDecision(
                nextState = HybridState.RECOVERY,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "recovery_fault",
                nowMs = nowMs,
            )
        }

        // 2. Firmware lacks Full Overlay prerequisites -> stay safely in Native Fallback.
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

        // 3. Cursor moved off the DeX display (e.g., onto phone screen) -> immediately show native cursor.
        if (!inDisplayBounds) {
            return commitDecision(
                nextState = HybridState.NATIVE_SYSTEM_REGION,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "outside_dex_display",
                nowMs = nowMs,
            )
        }

        // 4. Open system popup without exact partial bounds (e.g., expanded Notification Shade /
        // Quick Settings / Calendar / Search panel) -> prefer Native Bitmap while popup is open.
        if (popups.fullDisplayPopupActive || popups.focusedSystemUiPopup) {
            return commitDecision(
                nextState = HybridState.NATIVE_SYSTEM_REGION,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = if (popups.fullDisplayPopupActive) "system_popup_open" else "systemui_focus",
                nowMs = nowMs,
            )
        }

        // 5. Region hit-test with 4px exit hysteresis across BOTH taskbar insets AND live popup rects.
        val inObstructed = if (currentState == HybridState.NATIVE_SYSTEM_REGION) {
            regions.any { it.contains(displayX, displayY, margin = hysteresisPx) }
        } else {
            regions.any { it.contains(displayX, displayY, margin = 0f) }
        }

        if (inObstructed) {
            return commitDecision(
                nextState = HybridState.NATIVE_SYSTEM_REGION,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "taskbar_or_popup_region",
                nowMs = nowMs,
            )
        }

        // 6. Prevent rapid frame-to-frame oscillation when leaving a system region.
        if (currentState == HybridState.NATIVE_SYSTEM_REGION &&
            minReturnDwellMs > 0L &&
            lastEnteredNativeRegionMs > 0L &&
            (nowMs - lastEnteredNativeRegionMs) < minReturnDwellMs
        ) {
            return commitDecision(
                nextState = HybridState.NATIVE_SYSTEM_REGION,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "exit_dwell_debounce",
                nowMs = nowMs,
            )
        }

        // 7. Return to Full Cursor Overlay ONLY when renderer is confirmed healthy.
        if (!rendererHealthy) {
            return commitDecision(
                nextState = HybridState.RECOVERY,
                drawHead = false,
                desiredHidden = false,
                regions = regions,
                reason = "renderer_unhealthy",
                nowMs = nowMs,
            )
        }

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
        if (nextState == HybridState.NATIVE_SYSTEM_REGION && currentState != HybridState.NATIVE_SYSTEM_REGION) {
            lastEnteredNativeRegionMs = nowMs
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
         * Notification Panel, Calendar Popup, Search Menu, Quick Settings, Volume, or IME).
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

            // Samsung DeX system UI popups (Calendar, Search/Finder, Notification/QS sub-panels, Taskbar menus)
            // may use Samsung-specific system window types >= 2000 (or dedicated DeskPanel / Finder windows).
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
                    lowerTitle.contains("popup")
                ) {
                    return true
                }
            }
            return false
        }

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
