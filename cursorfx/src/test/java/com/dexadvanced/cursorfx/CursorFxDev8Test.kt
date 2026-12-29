package com.dexadvanced.cursorfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive DEV.8 regression tests ("Hybrid Stability & Background Runtime"):
 * - Real Galaxy S24 Ultra Android 17 `dumpsys window` parsing (`mIsForceHiddenNonSystemOverlayWindow=true`,
 *   `mPolicyVisibility=false`, `Surface: shown=false`, `isOnScreen=false`, `isVisible=false`).
 * - Overlay VISIBLE -> HIDDEN -> VISIBLE transitions with whole-display Native fallback.
 * - Unfocused Samsung DeX App Drawer / Taskbar Popups / File Pickers above `DexAdvancedCursorFx` in Z-order.
 * - Persistent hidden containers and phone-display (`mDisplayId=0`) window isolation.
 * - Visibility hysteresis (single transient UNKNOWN held; prolonged UNKNOWN safely reveals Native).
 * - Stale callback rejection (`sessionGeneration`) and UI-destroy background runtime preservation.
 */
class CursorFxDev8Test {

    private val dexGeom = CursorCoordinateMapper.DisplayGeometry(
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

    @Test
    fun bug1ForceHiddenOverlayInWindowDumpTriggersWholeDisplayNativeFallbackAndAutoRecovers() {
        // Exact Android 17 / One UI 9 WindowManager dump captured on Galaxy S24 Ultra when Settings hides overlays!
        val hiddenOverlayDump = """
            Window #4 Window{9a1b2c3 u0 DexAdvancedCursorFx}:
              mDisplayId=12 rootTaskId=-1
              mAttrs={(0,0)(2560x1440) ty=APPLICATION_OVERLAY package=com.dexadvanced.lab}
              Frames: parent=[0,0][2560,1440] display=[0,0][2560,1440] frame=[0,0][2560,1440]
              mIsForceHiddenNonSystemOverlayWindow=true
              mPolicyVisibility=false
              mAppOpVisibility=true
              mHasSurface=true
              isReadyForDisplay()=false
              Surface: shown=false
              mDrawState=READY_TO_SHOW mLastHidden=true
              isOnScreen=false
              isVisible=false
            Hiding System Alert Windows:
              com.android.settings/com.android.settings.Settings
        """.trimIndent()

        val visibleDumpWithoutOverlay = """
            Window #0 Window{111111 u0 Taskbar}:
              mDisplayId=12
              mAttrs={(0,1368)(2560x72) ty=NAVIGATION_BAR_PANEL package=com.android.systemui}
              Frames: frame=[0,1368][2560,1440]
              mPolicyVisibility=true mAppOpVisibility=true Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
            Window #1 Window{222222 u0 com.android.settings/com.android.settings.Settings}:
              mDisplayId=12
              mAttrs={(100,100)(1200x900) ty=1 package=com.android.settings}
              Frames: frame=[100,100][1300,1000]
              mPolicyVisibility=true mAppOpVisibility=true Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
        """.trimIndent()

        val hiddenSnap = OverlayVisibilityMonitor.analyzeWindowDump(
            visibleWindowsDump = visibleDumpWithoutOverlay,
            targetOverlayDump = hiddenOverlayDump,
            targetDexDisplayId = 12,
            nowMs = 1000L,
        )
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.HIDDEN, hiddenSnap.visibility)
        assertEquals("force_hidden_non_system_overlay", hiddenSnap.reason)

        // State machine must IMMEDIATELY switch to NATIVE_OVERLAY_HIDDEN at ANY cursor coordinate (even desktop center!)
        val machine = HybridCursorStateMachine(hysteresisPx = 4f, minReturnDwellMs = 60L)
        machine.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)

        val dHidden = machine.evaluate(
            displayX = 400f, // Far away from Settings and far away from Taskbar!
            displayY = 300f,
            inDisplayBounds = true,
            geometry = dexGeom,
            popups = HybridCursorStateMachine.fromVisibilitySnapshot(hiddenSnap),
            fullOverlayCapable = true,
            rendererHealthy = true,
            faultActive = false,
            nowMs = 1000L,
        )
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_OVERLAY_HIDDEN, dHidden.state)
        assertFalse(dHidden.drawOverlayHead)
        assertEquals(false, dHidden.binderHideChange) // Reveals cached Native Bitmap cursor immediately!
        machine.commitBinderHideState(false)

        // After closing Samsung Settings -> overlay returns to Surface: shown=true, isVisible=true, isOnScreen=true!
        val recoveredVisibleDump = """
            Window #0 Window{111111 u0 Taskbar}:
              mDisplayId=12
              mAttrs={(0,1368)(2560x72) ty=NAVIGATION_BAR_PANEL package=com.android.systemui}
              Frames: frame=[0,1368][2560,1440]
              mPolicyVisibility=true mAppOpVisibility=true Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
            Window #1 Window{9a1b2c3 u0 DexAdvancedCursorFx}:
              mDisplayId=12
              mAttrs={(0,0)(2560x1440) ty=APPLICATION_OVERLAY package=com.dexadvanced.lab}
              Frames: frame=[0,0][2560,1440]
              mIsForceHiddenNonSystemOverlayWindow=false
              mPolicyVisibility=true mAppOpVisibility=true mHasSurface=true isReadyForDisplay()=true
              Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
        """.trimIndent()

        val visibleSnap = OverlayVisibilityMonitor.analyzeWindowDump(
            visibleWindowsDump = recoveredVisibleDump,
            targetOverlayDump = null,
            targetDexDisplayId = 12,
            nowMs = 2000L,
        )
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, visibleSnap.visibility)

        // Automatically recovers FULL_OVERLAY with zero user toggle!
        val dRecovered = machine.evaluate(
            displayX = 400f,
            displayY = 300f,
            inDisplayBounds = true,
            geometry = dexGeom,
            popups = HybridCursorStateMachine.fromVisibilitySnapshot(visibleSnap),
            fullOverlayCapable = true,
            rendererHealthy = true,
            faultActive = false,
            nowMs = 2000L,
        )
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, dRecovered.state)
        assertTrue(dRecovered.drawOverlayHead)
        assertEquals(true, dRecovered.binderHideChange)
    }

    @Test
    fun bug2UnfocusedDexAppDrawerAboveOverlayGetsExactBoundsAndIgnoresHiddenContainersAndPhoneWindows() {
        // Z-order dump with:
        // - Window #0: Phone-display NotificationShade (mDisplayId=0) -> MUST BE IGNORED on DeX #12!
        // - Window #1: Hidden persistent NotificationShade on DeX #12 (shown=false, isVisible=false) -> MUST BE IGNORED!
        // - Window #2: Unfocused Samsung DeX Apps Menu ABOVE DexAdvancedCursorFx with frame=[0,420][780,1368] -> DETECTED!
        // - Window #3: DexAdvancedCursorFx (VISIBLE)
        // - Window #4: Normal Chrome app BELOW DexAdvancedCursorFx -> MUST BE IGNORED!
        val dump = """
            Window #0 Window{aaa u0 NotificationShade}:
              mDisplayId=0
              mAttrs={(0,0)(1440x3120) ty=NOTIFICATION_SHADE package=com.android.systemui}
              Frames: frame=[0,0][1440,3120]
              mPolicyVisibility=true Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false isOnScreen=true isVisible=true
            Window #1 Window{bbb u0 NotificationShade}:
              mDisplayId=12
              mAttrs={(0,0)(2560x1440) ty=NOTIFICATION_SHADE package=com.android.systemui}
              Frames: frame=[0,0][2560,1440]
              mPolicyVisibility=false Surface: shown=false mDrawState=NO_SURFACE mLastHidden=true isOnScreen=false isVisible=false
            Window #2 Window{ccc u0 DexAllAppsPopup}:
              mDisplayId=12
              mAttrs={(0,420)(780x948) ty=2226 package=com.sec.android.app.desktoplauncher}
              Frames: frame=[0,420][780,1368]
              mPolicyVisibility=true mAppOpVisibility=true Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
            Window #3 Window{ddd u0 DexAdvancedCursorFx}:
              mDisplayId=12
              mAttrs={(0,0)(2560x1440) ty=APPLICATION_OVERLAY package=com.dexadvanced.lab}
              Frames: frame=[0,0][2560,1440]
              mIsForceHiddenNonSystemOverlayWindow=false mPolicyVisibility=true mAppOpVisibility=true
              Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false isOnScreen=true isVisible=true
            Window #4 Window{eee u0 com.android.chrome/Main}:
              mDisplayId=12
              mAttrs={(800,100)(1600x1100) ty=1 package=com.android.chrome}
              Frames: frame=[800,100][2400,1200]
              mPolicyVisibility=true Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false isOnScreen=true isVisible=true
        """.trimIndent()

        val snap = OverlayVisibilityMonitor.analyzeWindowDump(
            visibleWindowsDump = dump,
            targetOverlayDump = null,
            targetDexDisplayId = 12,
            nowMs = 3000L,
        )
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, snap.visibility)
        assertFalse(snap.fullDisplayObstructed)
        assertEquals(1, snap.obstructingRects.size)
        assertEquals(TaskbarRegionFallbackPolicy.RectFSimple(0f, 420f, 780f, 1368f), snap.obstructingRects[0])

        val machine = HybridCursorStateMachine(hysteresisPx = 4f, minReturnDwellMs = 60L)
        machine.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)
        val popups = HybridCursorStateMachine.fromVisibilitySnapshot(snap)

        // Hovering inside App Drawer -> NATIVE_PROTECTED_WINDOW (Native Bitmap visible on App Drawer!)
        val dAppDrawer = machine.evaluate(350f, 800f, true, dexGeom, popups, true, true, false, nowMs = 3000L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_PROTECTED_WINDOW, dAppDrawer.state)
        assertFalse(dAppDrawer.drawOverlayHead)
        assertEquals(false, dAppDrawer.binderHideChange)
        machine.commitBinderHideState(false)

        // Moving onto Chrome window outside App Drawer -> FULL_OVERLAY resumes cleanly!
        val dChrome = machine.evaluate(1500f, 600f, true, dexGeom, popups, true, true, false, nowMs = 3150L)
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, dChrome.state)
        assertTrue(dChrome.drawOverlayHead)
        assertEquals(true, dChrome.binderHideChange)
    }

    @Test
    fun bug3FilePickerHidingOrCoveringOverlayRecoversCleanlyOnClose() {
        val pickerOverlayHidden = OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
            visibility = OverlayVisibilityMonitor.OverlayVisibility.HIDDEN,
            reason = "force_hidden_non_system_overlay",
            source = "wm_dump",
            capturedAtMs = 4000L,
        )
        val pickerClosedVisible = OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
            visibility = OverlayVisibilityMonitor.OverlayVisibility.VISIBLE,
            reason = "wm_verified_shown",
            source = "wm_dump",
            capturedAtMs = 4500L,
        )

        val machine = HybridCursorStateMachine()
        machine.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)

        val dOpen = machine.evaluate(1000f, 500f, true, dexGeom, HybridCursorStateMachine.fromVisibilitySnapshot(pickerOverlayHidden), true, true, false, nowMs = 4000L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_OVERLAY_HIDDEN, dOpen.state)
        assertEquals(false, dOpen.binderHideChange)
        machine.commitBinderHideState(false)

        val dClosed = machine.evaluate(1000f, 500f, true, dexGeom, HybridCursorStateMachine.fromVisibilitySnapshot(pickerClosedVisible), true, true, false, nowMs = 4500L)
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, dClosed.state)
        assertEquals(true, dClosed.binderHideChange)
    }

    @Test
    fun visibilityHysteresisIgnoresSingleTransientUnknownAndEscalatesOnProlongedUnknown() {
        val tracker = OverlayVisibilityMonitor.VisibilityHysteresisTracker(maxConsecutiveUnknown = 4)

        val okVis = OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
            visibility = OverlayVisibilityMonitor.OverlayVisibility.VISIBLE,
            reason = "wm_verified_shown",
        )
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, tracker.reconcile(okVis).visibility)

        val unknown = OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
            visibility = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN,
            reason = "transient_timeout",
        )
        // 1st, 2nd, 3rd consecutive UNKNOWN -> holds previous VISIBLE (never panics on a single read failure!)
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, tracker.reconcile(unknown).visibility)
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, tracker.reconcile(unknown).visibility)
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, tracker.reconcile(unknown).visibility)
        // 4th consecutive UNKNOWN -> escalates to UNKNOWN so Hybrid reveals Native cursor safely!
        val escalated = tracker.reconcile(unknown)
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN, escalated.visibility)

        val machine = HybridCursorStateMachine()
        machine.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)
        val dUnknown = machine.evaluate(1200f, 600f, true, dexGeom, HybridCursorStateMachine.fromVisibilitySnapshot(escalated), true, true, false, nowMs = 5000L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_OVERLAY_HIDDEN, dUnknown.state)
        assertEquals(false, dUnknown.binderHideChange)
    }

    @Test
    fun payloadV2RoundTripAndTier2SelfCalibratingVisibleListPresence() {
        val original = OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
            visibility = OverlayVisibilityMonitor.OverlayVisibility.VISIBLE,
            reason = "wm_verified_shown",
            obstructingRects = listOf(
                TaskbarRegionFallbackPolicy.RectFSimple(0f, 400f, 800f, 1368f),
                TaskbarRegionFallbackPolicy.RectFSimple(0f, 1368f, 2560f, 1440f),
            ),
            fullDisplayObstructed = false,
            focusedSystemUiPopup = false,
            source = "wm_dump",
            capturedAtMs = 9000L,
        )
        val encoded = OverlayVisibilityMonitor.encodePayload(original)
        val decoded = OverlayVisibilityMonitor.decodePayload(encoded, nowMs = 9000L)
        assertEquals(original.visibility, decoded.visibility)
        assertEquals(original.reason, decoded.reason)
        assertEquals(original.source, decoded.source)
        assertEquals(original.obstructingRects, decoded.obstructingRects)

        val tracker = OverlayVisibilityMonitor.VisibilityHysteresisTracker(missingListConfirmCount = 2)
        // Before ever observing overlay in visible list, absence is UNKNOWN (not false HIDDEN)
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN, tracker.evaluateVisibleListPresence(listNonEmpty = true, overlayPresentInList = false))
        // Once observed present -> VISIBLE
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, tracker.evaluateVisibleListPresence(listNonEmpty = true, overlayPresentInList = true))
        // 1st missing read -> still holds VISIBLE
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, tracker.evaluateVisibleListPresence(listNonEmpty = true, overlayPresentInList = false))
        // 2nd consecutive missing read -> confirmed HIDDEN!
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.HIDDEN, tracker.evaluateVisibleListPresence(listNonEmpty = true, overlayPresentInList = false))
    }

    @Test
    fun backgroundRuntimePreservedOnUiDestroyAndStaleCallbacksRejected() {
        // Activity close (X) MUST keep runtime alive when session or background service is running
        assertTrue(CursorFxController.shouldKeepRuntimeAliveOnUiDestroy(runtimeActive = true, runtimeServiceRunning = false))
        assertTrue(CursorFxController.shouldKeepRuntimeAliveOnUiDestroy(runtimeActive = false, runtimeServiceRunning = true))
        assertTrue(CursorFxController.shouldKeepRuntimeAliveOnUiDestroy(runtimeActive = true, runtimeServiceRunning = true))
        // When completely inactive, UI detach can release idle Shizuku binding
        assertFalse(CursorFxController.shouldKeepRuntimeAliveOnUiDestroy(runtimeActive = false, runtimeServiceRunning = false))

        // Stale callbacks from old sessionGeneration or old sessionId MUST be rejected!
        assertTrue(CursorFxController.isCallbackForCurrentSession(callbackGeneration = 5L, currentGeneration = 5L, callbackSessionId = "cfx_new", activeSessionId = "cfx_new"))
        assertFalse(CursorFxController.isCallbackForCurrentSession(callbackGeneration = 4L, currentGeneration = 5L, callbackSessionId = "cfx_new", activeSessionId = "cfx_new"))
        assertFalse(CursorFxController.isCallbackForCurrentSession(callbackGeneration = 5L, currentGeneration = 5L, callbackSessionId = "cfx_old", activeSessionId = "cfx_new"))
        assertFalse(CursorFxController.isCallbackForCurrentSession(callbackGeneration = 5L, currentGeneration = 5L, callbackSessionId = "cfx_new", activeSessionId = null))

        // Surface destroyed / unhealthy renderer -> RECOVERY immediately reveals native cursor!
        val machine = HybridCursorStateMachine()
        machine.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)
        val dSurfaceDestroyed = machine.evaluate(
            displayX = 1200f,
            displayY = 600f,
            inDisplayBounds = true,
            geometry = dexGeom,
            popups = HybridCursorStateMachine.SystemPopupSnapshot(),
            fullOverlayCapable = true,
            rendererHealthy = false,
            faultActive = false,
            nowMs = 6000L,
        )
        assertEquals(HybridCursorStateMachine.HybridState.RECOVERY, dSurfaceDestroyed.state)
        assertFalse(dSurfaceDestroyed.drawOverlayHead)
        assertEquals(false, dSurfaceDestroyed.binderHideChange)
    }
}
