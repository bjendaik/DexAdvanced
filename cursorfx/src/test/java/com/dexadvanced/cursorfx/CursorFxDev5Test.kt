package com.dexadvanced.cursorfx

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorFxDev5Test {

    // ---- 1. Hybrid Cursor State Machine & System Popup Coverage ----

    @Test
    fun hybridStateMachineSwitchesSmoothlyAcrossDesktopTaskbarAndSystemPopups() {
        val geom = CursorCoordinateMapper.DisplayGeometry(
            displayId = 12,
            logicalWidth = 2560,
            logicalHeight = 1440,
            physicalWidth = 2560,
            physicalHeight = 1440,
            rotation = 0,
            densityDpi = 149,
            refreshRateHz = 60f,
            navBarInsets = CursorCoordinateMapper.InsetsRect(bottom = 72),
        )
        val machine = HybridCursorStateMachine(hysteresisPx = 4f, minReturnDwellMs = 60L)
        machine.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)

        val noPopups = HybridCursorStateMachine.SystemPopupSnapshot()

        // 1. Desktop / app window -> FULL_OVERLAY, zero redundant Binder call
        val dDesktop = machine.evaluate(1200f, 600f, true, geom, noPopups, true, true, false, nowMs = 1000L)
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, dDesktop.state)
        assertTrue(dDesktop.drawOverlayHead)
        assertNull(dDesktop.binderHideChange)

        // 2. Notification / Calendar popup opens with real bounds [1900, 500, 2540, 1360] -> cursor enters popup
        val popupSnap = HybridCursorStateMachine.decodePopupPayload("visible_window_info|0|0|1900,500,2540,1360", nowMs = 1100L)
        assertEquals(1, popupSnap.popupRects.size)
        val dInPopup = machine.evaluate(2100f, 900f, true, geom, popupSnap, true, true, false, nowMs = 1100L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_PROTECTED_WINDOW, dInPopup.state)
        assertFalse(dInPopup.drawOverlayHead)
        assertEquals(false, dInPopup.binderHideChange) // Show cached Native Bitmap cursor ONCE
        machine.commitBinderHideState(false)

        // 3. Moving around inside popup -> ZERO further Binder calls
        val dMovePopup = machine.evaluate(2200f, 1000f, true, geom, popupSnap, true, true, false, nowMs = 1130L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_PROTECTED_WINDOW, dMovePopup.state)
        assertNull(dMovePopup.binderHideChange)

        // 4. Leaving popup within 4px hysteresis edge (x=1898) -> stays in NATIVE_PROTECTED_WINDOW (no edge flicker!)
        val dEdge = machine.evaluate(1898f, 900f, true, geom, popupSnap, true, true, false, nowMs = 1200L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_PROTECTED_WINDOW, dEdge.state)
        assertNull(dEdge.binderHideChange)

        // 5. Clearly back on Desktop after dwell (x=1500, t=1250ms) -> restores FULL_OVERLAY with ONE hide call
        val dBack = machine.evaluate(1500f, 900f, true, geom, popupSnap, true, true, false, nowMs = 1250L)
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, dBack.state)
        assertTrue(dBack.drawOverlayHead)
        assertEquals(true, dBack.binderHideChange)
        machine.commitBinderHideState(true)

        // 6. Full-display popup without partial bounds (e.g. expanded Notification Shade / Quick Settings) -> safe NATIVE_PROTECTED_WINDOW everywhere!
        val fullShade = HybridCursorStateMachine.decodePopupPayload("statusbar_panel|1|0|", nowMs = 1400L)
        val dShade = machine.evaluate(400f, 400f, true, geom, fullShade, true, true, false, nowMs = 1400L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_PROTECTED_WINDOW, dShade.state)
        assertFalse(dShade.drawOverlayHead)
        assertEquals(false, dShade.binderHideChange)
        machine.commitBinderHideState(false)

        // 7. Firmware lacking Full Overlay capability -> NATIVE_FALLBACK; fault -> RECOVERY
        val dNoCap = machine.evaluate(400f, 400f, true, geom, noPopups, fullOverlayCapable = false, rendererHealthy = true, faultActive = false, nowMs = 1600L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_FALLBACK, dNoCap.state)
        val dFault = machine.evaluate(400f, 400f, true, geom, noPopups, fullOverlayCapable = true, rendererHealthy = true, faultActive = true, nowMs = 1700L)
        assertEquals(HybridCursorStateMachine.HybridState.RECOVERY, dFault.state)
        assertFalse(dFault.drawOverlayHead)
    }

    @Test
    fun systemPopupWindowClassifierDetectsDexPopupsAndIgnoresNormalAppsAndOwnOverlay() {
        // Must detect system windows above TYPE_APPLICATION_OVERLAY (2038) and Samsung DeX taskbar popups
        assertTrue(HybridCursorStateMachine.isObstructingSystemPopupWindow(HybridCursorStateMachine.TYPE_NOTIFICATION_SHADE, "com.android.systemui", "NotificationShade"))
        assertTrue(HybridCursorStateMachine.isObstructingSystemPopupWindow(HybridCursorStateMachine.TYPE_NAVIGATION_BAR_PANEL, "com.android.systemui", "CalendarPopup"))
        assertTrue(HybridCursorStateMachine.isObstructingSystemPopupWindow(HybridCursorStateMachine.TYPE_QS_DIALOG, "com.android.systemui", "QuickSettings"))
        assertTrue(HybridCursorStateMachine.isObstructingSystemPopupWindow(HybridCursorStateMachine.TYPE_INPUT_METHOD, "com.samsung.android.honeyboard", "InputMethod"))
        assertTrue(HybridCursorStateMachine.isObstructingSystemPopupWindow(2005, "com.samsung.android.app.galaxyfinder", "FinderSearchPopup"))

        // Must IGNORE our own overlay, wallpaper, and standard app windows!
        assertFalse(HybridCursorStateMachine.isObstructingSystemPopupWindow(HybridCursorStateMachine.TYPE_APPLICATION_OVERLAY, "com.dexadvanced.lab", "DexAdvancedCursorFx"))
        assertFalse(HybridCursorStateMachine.isObstructingSystemPopupWindow(2013, "com.android.systemui", "ImageWallpaper"))
        assertFalse(HybridCursorStateMachine.isObstructingSystemPopupWindow(1, "com.android.chrome", "Chrome"))
        assertFalse(HybridCursorStateMachine.isObstructingSystemPopupWindow(2, "com.google.android.apps.maps", "Maps"))
    }

    @Test
    fun dev6UnfocusedPersistentSamsungSystemWindowsNeverLockHybridInNative() {
        // Regression test for DEV.5 bug: SemWindowManager.VisibleWindowInfo returns persistent
        // unfocused NotificationShade (2040), NavigationBarPanel (2024), StatusBar (2000), etc.
        // with bounds=null. These MUST be ignored so Full Cursor Overlay stays active on Desktop/apps!
        val dexId = 12
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.Ignore,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NOTIFICATION_SHADE,
                packageName = "com.android.systemui",
                windowTitle = "NotificationShade",
                focused = false,
                windowDisplayId = null,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = null,
            ),
        )
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.Ignore,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NAVIGATION_BAR_PANEL,
                packageName = "com.android.systemui",
                windowTitle = "Taskbar",
                focused = false,
                windowDisplayId = dexId,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = null,
            ),
        )
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.Ignore,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_STATUS_BAR_SUB_PANEL,
                packageName = "com.sec.android.desktopmode.uiservice",
                windowTitle = "DeskStatusBar",
                focused = false,
                windowDisplayId = dexId,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = null,
            ),
        )

        // Unfocused full-screen invisible shade shell with bounds covering whole screen -> Ignore!
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.Ignore,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NOTIFICATION_SHADE,
                packageName = "com.android.systemui",
                windowTitle = "NotificationShade",
                focused = false,
                windowDisplayId = dexId,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = TaskbarRegionFallbackPolicy.RectFSimple(0f, 0f, 2560f, 1440f),
                displayWidth = 2560,
                displayHeight = 1440,
            ),
        )

        // Phone-display focused SystemUI popup MUST NEVER affect DeX display!
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.Ignore,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NOTIFICATION_SHADE,
                packageName = "com.android.systemui",
                windowTitle = "NotificationShade",
                focused = true,
                windowDisplayId = 0,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = 0,
                bounds = null,
            ),
        )
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.Ignore,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NOTIFICATION_SHADE,
                packageName = "com.android.systemui",
                windowTitle = "NotificationShade",
                focused = true,
                windowDisplayId = null,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = 0, // Phone is top-focused display, NOT DeX!
                bounds = null,
            ),
        )

        // Genuine FOCUSED DeX taskbar popups (Notification Panel, Calendar, Search, Quick Settings)
        // MUST trigger FocusedPopup -> Native Bitmap while open!
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.FocusedPopup,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NOTIFICATION_SHADE,
                packageName = "com.android.systemui",
                windowTitle = "NotificationShade",
                focused = true,
                windowDisplayId = null,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = null,
            ),
        )
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.FocusedPopup,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NAVIGATION_BAR_PANEL,
                packageName = "com.android.systemui",
                windowTitle = "CalendarPopup",
                focused = true,
                windowDisplayId = dexId,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = null,
            ),
        )
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.FocusedPopup,
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = 2005,
                packageName = "com.samsung.android.app.galaxyfinder",
                windowTitle = "FinderSearchPopup",
                focused = true,
                windowDisplayId = dexId,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = null,
            ),
        )

        // Partial bounds popup on DeX display -> PartialRect (Native inside popup, Full Overlay outside!)
        val calRect = TaskbarRegionFallbackPolicy.RectFSimple(1900f, 600f, 2540f, 1360f)
        assertEquals(
            HybridCursorStateMachine.PopupWindowDecision.PartialRect(calRect),
            HybridCursorStateMachine.classifyVisibleWindowForPopup(
                windowType = HybridCursorStateMachine.TYPE_NAVIGATION_BAR_PANEL,
                packageName = "com.android.systemui",
                windowTitle = "CalendarPopup",
                focused = true,
                windowDisplayId = dexId,
                targetDexDisplayId = dexId,
                topFocusedDisplayId = dexId,
                bounds = calRect,
                displayWidth = 2560,
                displayHeight = 1440,
            ),
        )
    }

    @Test
    fun dev7SafePassThroughOverlayAlphaStaysStrictlyBelowAndroidLimit() {
        // Android 12-17 InputManager.getMaximumObscuringOpacityForTouch() default is 0.8f:
        // overlay alpha MUST stay strictly below limit so left/right clicks & hover never get dropped!
        assertEquals(0.79f, HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(0.8f), 0.0001f)
        assertEquals(0.79f, HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(null), 0.0001f)
        assertEquals(0.79f, HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(1.0f), 0.0001f)
        assertEquals(0.49f, HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(0.5f), 0.0001f)
        assertTrue(HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(0.8f) < 0.8f)
    }

    // ---- 2. Two-Way Samsung Pointer Size Sync (`mouse_pointer_size_step`) ----

    @Test
    fun samsungPointerSizeFormulaAndTwoWaySyncGuardPreventLoops() {
        // Verified Samsung formula: scale = (step + 1) / 2
        assertEquals(1.0f, SamsungPointerSizeSync.scaleForStep(1), 0.0001f)
        assertEquals(1.5f, SamsungPointerSizeSync.scaleForStep(2), 0.0001f)
        assertEquals(2.0f, SamsungPointerSizeSync.scaleForStep(3), 0.0001f)
        assertEquals(100, SamsungPointerSizeSync.scalePercentForStep(1))
        assertEquals(150, SamsungPointerSizeSync.scalePercentForStep(2))
        assertEquals(200, SamsungPointerSizeSync.scalePercentForStep(3))

        // DEV.14: Fixed CursorFX scale multiplier 0.9f applied once relative to Samsung scale
        assertEquals(0.9f, SamsungPointerSizeSync.CURSORFX_SCALE_FACTOR, 0.0001f)
        assertEquals(0.9f, SamsungPointerSizeSync.effectiveCursorScaleForStep(1), 0.0001f)
        assertEquals(1.35f, SamsungPointerSizeSync.effectiveCursorScaleForStep(2), 0.0001f)
        assertEquals(1.8f, SamsungPointerSizeSync.effectiveCursorScaleForStep(3), 0.0001f)
        assertEquals(90, SamsungPointerSizeSync.effectiveCursorPercentForStep(1))
        assertEquals(135, SamsungPointerSizeSync.effectiveCursorPercentForStep(2))
        assertEquals(180, SamsungPointerSizeSync.effectiveCursorPercentForStep(3))

        // Unified effective pixel sizes for Preview, Custom Bitmap, Full Overlay & Native fallback
        assertEquals(43, SamsungPointerSizeSync.effectiveSizePxForStep(1))
        assertEquals(65, SamsungPointerSizeSync.effectiveSizePxForStep(2))
        assertEquals(86, SamsungPointerSizeSync.effectiveSizePxForStep(3))
        assertEquals(1, SamsungPointerSizeSync.clampUiStep(0))
        assertEquals(1, SamsungPointerSizeSync.clampUiStep(-3))
        assertEquals(3, SamsungPointerSizeSync.clampUiStep(5))

        // Two-way anti-loop guard: local write suppresses its own echo, accepts genuine external change
        val guard = SamsungPointerSizeSync.TwoWaySyncGuard(echoWindowMs = 1_500L)
        guard.recordLocalWrite(step = 2, nowMs = 5_000L)
        assertFalse("Must suppress echo of own write", guard.shouldAcceptExternalChange(observedStep = 2, currentAppStep = 2, nowMs = 5_200L))
        assertTrue("Must accept external change from Samsung Settings", guard.shouldAcceptExternalChange(observedStep = 3, currentAppStep = 2, nowMs = 5_400L))
        assertFalse("Must ignore no-op same step", guard.shouldAcceptExternalChange(observedStep = 3, currentAppStep = 3, nowMs = 8_000L))
    }

    // ---- 3. Faithful Original Cursor Artwork & DEV.4 -> DEV.5 Migration ----

    @Test
    fun normalizedForDev5PreservesOriginalImportedArtworkAndAutoAnimatesAni() {
        val messyLegacy = CursorAppearanceConfig(
            sourceKind = CursorSourceKind.IMPORTED_ANI,
            assetFile = "busy_1234.ani",
            sizePx = 40,
            keepAspectRatio = false,
            widthScale = 1.4f,
            heightScale = 0.7f,
            tintImported = true,
            opacity = 0.5f,
            borderEnabled = true,
            shadowEnabled = true,
            rotationDegrees = 45f,
            hotspotNormX = 0.25f,
            hotspotNormY = 0.25f,
            aniPlaybackMode = AniPlaybackMode.STATIC_FRAME,
        )
        val clean = messyLegacy.normalizedForDev5(SamsungPointerSizeSync.effectiveSizePxForStep(2))
        assertEquals(65, clean.sizePx)
        assertTrue(clean.keepAspectRatio)
        assertEquals(1.0f, clean.widthScale, 0.0001f)
        assertEquals(1.0f, clean.heightScale, 0.0001f)
        assertFalse(clean.tintImported)
        assertEquals(1.0f, clean.opacity, 0.0001f)
        assertFalse(clean.borderEnabled)
        assertFalse(clean.shadowEnabled)
        assertEquals(0f, clean.rotationDegrees, 0.0001f)
        assertEquals(AniPlaybackMode.ANIMATED_SYSTEM, clean.aniPlaybackMode)
        // Hotspot preserved untouched
        assertEquals(0.25f, clean.hotspotNormX, 0.0001f)
        assertEquals(0.25f, clean.hotspotNormY, 0.0001f)
    }

    @Test
    fun dev4SettingsAndThemesMigrateCleanlyToDev5() {
        val dev4Json = JSONObject()
            .put("enabled", true)
            .put("autoApplyOnDexConnect", true)
            .put("restoreOnDisconnect", true)
            .put("defaultProfileId", "prof_win11")
            .put("activeProfileId", "prof_win11")
            .put("renderingMode", "full_overlay_experimental")
            .put("autoSystemRegionFallback", true)
        val migrated = CursorFxSettings.fromJson(dev4Json)
        assertEquals(true, migrated.autoApplyOnDexConnect)
        assertEquals("prof_win11", migrated.activeProfileId)
        assertEquals(SamsungPointerSizeSync.DEFAULT_STEP, migrated.pointerSizeStep)

        val roundTrip = CursorFxSettings.fromJson(migrated.copy(pointerSizeStep = 3).toJson())
        assertEquals(3, roundTrip.pointerSizeStep)
    }
}
