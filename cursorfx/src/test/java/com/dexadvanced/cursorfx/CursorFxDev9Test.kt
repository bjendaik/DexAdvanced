package com.dexadvanced.cursorfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DEV.9 Regression Tests:
 * A. Background Frame Scheduler (Samsung CoreRune.SYSPERF_ACTIVE_APP_BBA_ENABLE Choreographer stall,
 *    refresh-rate-aware monotonic fallback pacing, automatic VSYNC_PRIMARY probe recovery, generation
 *    guards, valid idle sleep, strict cursor-head frame validation).
 * B. Hybrid Frame Readiness Handshake & Controlled Independent Session Recovery (never hide native
 *    before a genuine cursor-head frame draws; bounded backoff recovery independent of Activity).
 * C. Samsung DeX App Drawer ("Tất cả ứng dụng") detection (full-screen touchable scrim above overlay,
 *    SkRegion touchable region expansion/collapse, content/visible insets, missing bounds, unfocused
 *    drawer, moved/resized bounds, zero false positive on normal Desktop Launcher or phone display).
 */
class CursorFxDev9Test {

    private fun sampleGeometry(displayId: Int = 24, width: Int = 2560, height: Int = 1440): CursorCoordinateMapper.DisplayGeometry =
        CursorCoordinateMapper.DisplayGeometry(
            displayId = displayId,
            logicalWidth = width,
            logicalHeight = height,
            physicalWidth = width,
            physicalHeight = height,
            rotation = 0,
            densityDpi = 149,
            refreshRateHz = 60f,
            overlayWidth = width,
            overlayHeight = height,
            usableWidth = width,
            usableHeight = height - 72,
            navBarInsets = CursorCoordinateMapper.InsetsRect(bottom = 72),
        )

    // =========================================================================
    // A. FRAME SCHEDULER TESTS
    // =========================================================================

    @Test
    fun frameScheduler_staysOnVsyncPrimaryWhenChoreographerIsHealthy() {
        val policy = CursorFrameScheduler.Policy()
        val g1 = policy.start(nowMs = 1_000L)
        assertEquals(CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY, policy.mode())
        assertTrue(policy.isValidCallback(g1, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY))

        // Choreographer fires every ~16ms on 60Hz display
        policy.recordTickExecuted(1_016L, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY)
        policy.recordScheduled(1_016L, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY)
        assertFalse(
            policy.shouldSwitchToBackgroundFallback(
                nowMs = 1_032L,
                refreshRateHz = 60f,
                overlayVisible = true,
                hasPendingWork = true,
            ),
        )
        assertEquals(CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY, policy.mode())
        assertEquals(0, policy.fallbackSwitchCount())
    }

    @Test
    fun frameScheduler_switchesToBackgroundFallbackOnSamsungBbaStallAndRecoversToVsync() {
        val policy = CursorFrameScheduler.Policy(
            probeIntervalMs = 1_000L,
            minFallbackDwellMs = 1_000L,
            requiredHealthyProbes = 2,
        )
        val primaryGen = policy.start(nowMs = 1_000L)

        // Samsung BBA suppresses CALLBACK_ANIMATION (1): no doFrame arrives for > 51ms (60Hz threshold)
        assertTrue(
            policy.shouldSwitchToBackgroundFallback(
                nowMs = 1_060L,
                refreshRateHz = 60f,
                overlayVisible = true,
                hasPendingWork = true,
            ),
        )

        val fallbackGen = policy.switchToBackgroundFallback(1_060L, "choreographer_bba_stall")
        assertEquals(CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK, policy.mode())
        assertEquals(1, policy.fallbackSwitchCount())
        // Stale VSYNC_PRIMARY generation MUST be rejected -> never two schedulers rendering at once!
        assertFalse(policy.isValidCallback(primaryGen, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY))
        assertFalse(policy.isValidCallback(fallbackGen, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY))
        assertTrue(policy.isValidCallback(fallbackGen, CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK))

        // Fallback ticks using real 120Hz display refresh rate (8ms period, NOT hardcoded 60Hz!)
        assertEquals(8L, CursorFrameScheduler.framePeriodMs(120f))
        assertEquals(11L, CursorFrameScheduler.framePeriodMs(90f))
        assertEquals(17L, CursorFrameScheduler.framePeriodMs(60f))

        policy.recordTickExecuted(1_060L, CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK)
        assertEquals(1_068L, policy.nextFallbackScheduleTimeMs(1_062L, refreshRateHz = 120f))
        // If frame ran late (1_090L > 1_068L), monotonic pacer schedules at nowMs (zero frame burst queue!)
        assertEquals(1_090L, policy.nextFallbackScheduleTimeMs(1_090L, refreshRateHz = 120f))

        // Before minFallbackDwellMs, no probe yet (anti-flapping)
        assertNull(policy.maybeBeginVsyncRecoveryProbe(1_500L, 60f))

        // After dwell + probe interval, Choreographer recovers (e.g. user reopened app or state resumed)
        val probe1 = policy.maybeBeginVsyncRecoveryProbe(2_100L, 60f)
        assertNotNull(probe1)
        // First healthy probe alone does not switch yet (requires 2 consecutive healthy probes)
        assertNull(policy.onVsyncProbeFired(probe1!!, 2_112L, 60f))
        assertEquals(CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK, policy.mode())

        val probe2 = policy.maybeBeginVsyncRecoveryProbe(2_250L, 60f)
        assertNotNull(probe2)
        val recoveredGen = policy.onVsyncProbeFired(probe2!!, 2_262L, 60f)
        assertNotNull(recoveredGen)
        assertEquals(CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY, policy.mode())
        assertEquals(1, policy.primaryRecoveryCount())
        // Old fallback generation is now cleanly rejected!
        assertFalse(policy.isValidCallback(fallbackGen, CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK))
        assertTrue(policy.isValidCallback(recoveredGen!!, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY))
    }

    @Test
    fun frameScheduler_legitimateIdleSleepIsNeverTreatedAsStall() {
        val policy = CursorFrameScheduler.Policy()
        policy.start(nowMs = 1_000L)
        policy.recordTickExecuted(1_016L, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY)
        policy.enterIdleSleep()
        assertTrue(policy.isSleepingIdle())

        // Stationary cursor for 5 seconds -> NOT a stall!
        assertFalse(
            policy.shouldSwitchToBackgroundFallback(
                nowMs = 6_000L,
                refreshRateHz = 60f,
                overlayVisible = true,
                hasPendingWork = false,
            ),
        )
        // Wake on mouse movement / ANI resumes cleanly
        val wake = policy.wakeFromIdle(6_000L)
        assertNotNull(wake)
        assertFalse(policy.isSleepingIdle())
    }

    @Test
    fun cursorHeadFrameValidation_rejectsInvalidFramesAndAllowsGenuineHeadOrTypeNull() {
        // Genuine bitmap draw in current session -> valid
        assertTrue(
            CursorFrameScheduler.isCursorHeadFrameValid(
                bitmapPresent = true,
                bitmapRecycled = false,
                headSuppressed = false,
                hasValidSample = true,
                surfaceAvailable = true,
                sessionMatches = true,
                isValidTypeNull = false,
            ),
        )
        // Valid TYPE_NULL request from app -> valid
        assertTrue(
            CursorFrameScheduler.isCursorHeadFrameValid(
                bitmapPresent = false,
                bitmapRecycled = true,
                headSuppressed = false,
                hasValidSample = true,
                surfaceAvailable = true,
                sessionMatches = true,
                isValidTypeNull = true,
            ),
        )
        // Null bitmap (effect-only draw), recycled bitmap, suppressed head, lost surface, or stale session -> REJECTED!
        assertFalse(CursorFrameScheduler.isCursorHeadFrameValid(false, false, false, true, true, true, false))
        assertFalse(CursorFrameScheduler.isCursorHeadFrameValid(true, true, false, true, true, true, false))
        assertFalse(CursorFrameScheduler.isCursorHeadFrameValid(true, false, true, true, true, true, false))
        assertFalse(CursorFrameScheduler.isCursorHeadFrameValid(true, false, false, false, true, true, false))
        assertFalse(CursorFrameScheduler.isCursorHeadFrameValid(true, false, false, true, false, true, false))
        assertFalse(CursorFrameScheduler.isCursorHeadFrameValid(true, false, false, true, true, false, false))
    }

    // =========================================================================
    // B. FRAME READINESS HANDSHAKE & INDEPENDENT SESSION RECOVERY TESTS
    // =========================================================================

    @Test
    fun frameReadinessHandshake_blocksNativeHideUntilPostHandshakeCursorHeadActuallyDraws() {
        val handshake = CursorFrameScheduler.FrameReadinessHandshake(timeoutMs = 400L)
        // Suppose overlay had drawn seq=42 BEFORE Samsung Settings opened (mDrawState=HAS_DRAWN!)
        handshake.begin(nowMs = 10_000L, currentDrawSeq = 42L)

        // Even though seq=42 exists (HAS_DRAWN), no NEW frame drew after 10_000L -> MUST WAIT (keep Native visible!)
        assertEquals(
            CursorFrameScheduler.HandshakeOutcome.WAITING,
            handshake.evaluate(
                nowMs = 10_050L,
                currentDrawSeq = 42L,
                lastActualCursorHeadDrawMs = 8_500L,
                overlayVisible = true,
                surfaceAlive = true,
            ),
        )

        // Renderer draws fresh cursor head at 10_090L (seq=43) via BACKGROUND_FALLBACK -> READY!
        assertEquals(
            CursorFrameScheduler.HandshakeOutcome.READY_TO_HIDE_NATIVE,
            handshake.evaluate(
                nowMs = 10_095L,
                currentDrawSeq = 43L,
                lastActualCursorHeadDrawMs = 10_090L,
                overlayVisible = true,
                surfaceAlive = true,
            ),
        )
        assertFalse(handshake.isPending())
    }

    @Test
    fun frameReadinessHandshake_timesOutOrCancelsSafelyWithoutHidingNative() {
        val handshake = CursorFrameScheduler.FrameReadinessHandshake(timeoutMs = 300L)
        handshake.begin(nowMs = 5_000L, currentDrawSeq = 10L)

        // If overlay gets hidden again mid-handshake -> cancelled immediately!
        assertEquals(
            CursorFrameScheduler.HandshakeOutcome.CANCELLED_OVERLAY_UNAVAILABLE,
            handshake.evaluate(5_050L, 10L, 4_000L, overlayVisible = false, surfaceAlive = true),
        )

        // If renderer never draws within 300ms -> TIMED_OUT (native stays visible, never hidden!)
        handshake.begin(nowMs = 6_000L, currentDrawSeq = 10L)
        assertEquals(
            CursorFrameScheduler.HandshakeOutcome.TIMED_OUT,
            handshake.evaluate(6_350L, 10L, 4_000L, overlayVisible = true, surfaceAlive = true),
        )
    }

    @Test
    fun sessionRecoveryPolicy_boundsRetriesAndResetsAfterHealthySession() {
        val policy = CursorFrameScheduler.SessionRecoveryPolicy(
            backoffScheduleMs = longArrayOf(1_500L, 4_000L, 10_000L),
            healthyResetMs = 15_000L,
        )

        // 3 bounded background recovery attempts
        assertEquals(1_500L, policy.consumeNextBackoffDelayMs(true, false, false, 24, true, true, "handshake_frame_timeout"))
        assertEquals(4_000L, policy.consumeNextBackoffDelayMs(true, false, false, 24, true, true, "handshake_frame_timeout"))
        assertEquals(10_000L, policy.consumeNextBackoffDelayMs(true, false, false, 24, true, true, "handshake_frame_timeout"))
        // 4th attempt MUST return null -> never infinite retry!
        assertNull(policy.consumeNextBackoffDelayMs(true, false, false, 24, true, true, "handshake_frame_timeout"))

        // After a session runs healthily for >= 15s, retry budget resets cleanly
        policy.recordHealthySessionIfElapsed(sessionStartedAtMs = 10_000L, nowMs = 30_000L)
        assertEquals(0, policy.consecutiveFailures())

        // Respects manual disable, display removal, Shizuku loss, and teardown
        assertNull(policy.consumeNextBackoffDelayMs(false, false, false, 24, true, true, "fault"))
        assertNull(policy.consumeNextBackoffDelayMs(true, true, false, 24, true, true, "fault"))
        assertNull(policy.consumeNextBackoffDelayMs(true, false, true, 24, true, true, "fault"))
        assertNull(policy.consumeNextBackoffDelayMs(true, false, false, 24, true, true, "display_removed"))
        assertNull(policy.consumeNextBackoffDelayMs(true, false, false, 24, false, true, "fault"))
    }

    // =========================================================================
    // C. SAMSUNG DEX APP DRAWER DETECTION TESTS
    // =========================================================================

    @Test
    fun dexAppDrawer_fullscreenTouchableBackdropAboveOverlayDetectedRegardlessOfTitle() {
        val dumpOpen = """
            Window #0 Window{aa11 u0 HoneySpaceAppsContainer}:
              mDisplayId=24 package=com.sec.android.app.launcher
              mAttrs={(0,0)(2560x1440) ty=2024 fl=0x1820120 fmt=TRANSLUCENT}
              Frames: parent=[0,0][2560,1440] display=[0,0][2560,1440] frame=[0,0][2560,1440]
              mViewVisibility=0x0 mHasSurface=true isReadyForDisplay()=true
              Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
            Window #1 Window{bb22 u0 DexAdvancedCursorFx}:
              mDisplayId=24 package=com.dexadvanced.app
              mAttrs={(0,0)(2560x1440) ty=APPLICATION_OVERLAY fl=0x1820138}
              Frames: frame=[0,0][2560,1440]
              mIsForceHiddenNonSystemOverlayWindow=false mPolicyVisibility=true mAppOpVisibility=true
              Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
            Window #2 Window{cc33 u0 com.sec.android.app.launcher/com.sec.android.app.launcher.activities.LauncherActivity}:
              mDisplayId=24 package=com.sec.android.app.launcher
              mAttrs={(0,0)(2560x1440) ty=1 fl=0x1810100}
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
        """.trimIndent()

        // App Drawer open -> full-display touchable window ABOVE our overlay triggers Native Bitmap!
        val snapOpen = OverlayVisibilityMonitor.analyzeWindowDump(
            visibleWindowsDump = dumpOpen,
            targetOverlayDump = null,
            targetDexDisplayId = 24,
            displayWidth = 2560,
            displayHeight = 1440,
            nowMs = 1_000L,
        )
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, snapOpen.visibility)
        assertTrue(snapOpen.fullDisplayObstructed)

        val machine = HybridCursorStateMachine(minReturnDwellMs = 0L)
        val geom = sampleGeometry(displayId = 24)
        val dOpen = machine.evaluate(
            displayX = 600f,
            displayY = 500f,
            inDisplayBounds = true,
            geometry = geom,
            popups = HybridCursorStateMachine.fromVisibilitySnapshot(snapOpen),
            fullOverlayCapable = true,
            rendererHealthy = true,
            faultActive = false,
            nowMs = 1_000L,
        )
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_PROTECTED_WINDOW, dOpen.state)
        assertFalse(dOpen.desiredNativeHidden)

        // App Drawer closes -> ONLY normal Desktop Launcher (Window #2, BELOW DexAdvancedCursorFx!) remains -> FULL_OVERLAY!
        val dumpClosed = """
            Window #1 Window{bb22 u0 DexAdvancedCursorFx}:
              mDisplayId=24 package=com.dexadvanced.app
              mAttrs={(0,0)(2560x1440) ty=APPLICATION_OVERLAY fl=0x1820138}
              Frames: frame=[0,0][2560,1440]
              mIsForceHiddenNonSystemOverlayWindow=false mPolicyVisibility=true mAppOpVisibility=true
              Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
            Window #2 Window{cc33 u0 com.sec.android.app.launcher/com.sec.android.app.launcher.activities.LauncherActivity}:
              mDisplayId=24 package=com.sec.android.app.launcher
              mAttrs={(0,0)(2560x1440) ty=1 fl=0x1810100}
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
              isOnScreen=true isVisible=true
        """.trimIndent()
        val snapClosed = OverlayVisibilityMonitor.analyzeWindowDump(
            visibleWindowsDump = dumpClosed,
            targetOverlayDump = null,
            targetDexDisplayId = 24,
            displayWidth = 2560,
            displayHeight = 1440,
            nowMs = 1_500L,
        )
        assertFalse(snapClosed.fullDisplayObstructed)
        assertTrue(snapClosed.obstructingRects.isEmpty())

        val dClosed = machine.evaluate(
            displayX = 600f,
            displayY = 500f,
            inDisplayBounds = true,
            geometry = geom,
            popups = HybridCursorStateMachine.fromVisibilitySnapshot(snapClosed),
            fullOverlayCapable = true,
            rendererHealthy = true,
            faultActive = false,
            nowMs = 1_500L,
        )
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, dClosed.state)
        assertTrue(dClosed.desiredNativeHidden)
    }

    @Test
    fun dexAppDrawer_skRegionTaskbarOverlayTracksExactBoundsWhenOpenedAndClosed() {
        // Closed TaskbarOverlay: full-screen frame [0,0][2560,1440] with SkRegion ONLY on taskbar strip
        val dumpTaskbarOnly = """
            Window #0 Window{t1 u0 Taskbar}:
              mDisplayId=31 package=com.sec.android.app.launcher
              mAttrs={(0,0)(2560x1440) ty=2024 fl=0x1820128}
              Frames: frame=[0,0][2560,1440]
              mTouchableInsets=3 mGivenInsetsPending=false
              touchable region=SkRegion((0,1368,2560,1440))
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
            Window #1 Window{c1 u0 DexAdvancedCursorFx}:
              mDisplayId=31 package=com.dexadvanced.app
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
        """.trimIndent()

        val snapClosed = OverlayVisibilityMonitor.analyzeWindowDump(dumpTaskbarOnly, null, 31, 2560, 1440)
        assertFalse(snapClosed.fullDisplayObstructed)
        assertEquals(1, snapClosed.obstructingRects.size)
        assertEquals(1368f, snapClosed.obstructingRects[0].top, 0.1f)

        // Opened App Drawer inside TaskbarOverlay: SkRegion expands to include App Drawer grid [40,360,1140,1368]
        val dumpDrawerExpanded = """
            Window #0 Window{t1 u0 Taskbar}:
              mDisplayId=31 package=com.sec.android.app.launcher
              mAttrs={(0,0)(2560x1440) ty=2024 fl=0x1820128}
              Frames: frame=[0,0][2560,1440]
              mTouchableInsets=3 mGivenInsetsPending=false
              touchable region=SkRegion((40,360,1140,1368)(0,1368,2560,1440))
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
            Window #1 Window{c1 u0 DexAdvancedCursorFx}:
              mDisplayId=31 package=com.dexadvanced.app
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
        """.trimIndent()

        val snapOpen = OverlayVisibilityMonitor.analyzeWindowDump(dumpDrawerExpanded, null, 31, 2560, 1440)
        assertFalse(snapOpen.fullDisplayObstructed)
        assertEquals(2, snapOpen.obstructingRects.size)

        val machine = HybridCursorStateMachine(minReturnDwellMs = 0L)
        val geom = sampleGeometry(displayId = 31)
        val popSnap = HybridCursorStateMachine.fromVisibilitySnapshot(snapOpen)

        // Inside App Drawer grid -> NATIVE_PROTECTED_WINDOW
        val insideDrawer = machine.evaluate(500f, 800f, true, geom, popSnap, true, true, false, 2_000L)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_PROTECTED_WINDOW, insideDrawer.state)

        // Outside App Drawer grid on desktop (right half) -> FULL_OVERLAY!
        val outsideDrawer = machine.evaluate(1_900f, 700f, true, geom, popSnap, true, true, false, 2_200L)
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, outsideDrawer.state)
    }

    @Test
    fun dexAppDrawer_passiveNonTouchableOrEmptySkRegionOrPhoneDisplayNeverLocksNative() {
        val dump = """
            Window #0 Window{p1 u0 AllAppsDrawer}:
              mDisplayId=0 package=com.sec.android.app.launcher
              mAttrs={(0,0)(1440x3120) ty=2024 fl=0x1820120}
              Frames: frame=[0,0][1440,3120]
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
            Window #1 Window{n1 u0 PassiveSystemLayer}:
              mDisplayId=24 package=com.android.systemui
              mAttrs={(0,0)(2560x1440) ty=2024 fl=0x1820138}
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
            Window #2 Window{e1 u0 CollapsedOverlayHost}:
              mDisplayId=24 package=com.sec.android.app.launcher
              mAttrs={(0,0)(2560x1440) ty=2024 fl=0x1820120}
              Frames: frame=[0,0][2560,1440]
              mTouchableInsets=3 touchable region=SkRegion()
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
            Window #3 Window{z1 u0 ZeroAlphaShell}:
              mDisplayId=24 package=com.android.systemui
              mAttrs={(0,0)(2560x1440) ty=2040 fl=0x1820120}
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true alpha=0.0 mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
            Window #4 Window{c1 u0 DexAdvancedCursorFx}:
              mDisplayId=24 package=com.dexadvanced.app
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
        """.trimIndent()

        val snap = OverlayVisibilityMonitor.analyzeWindowDump(dump, null, 24, 2560, 1440)
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, snap.visibility)
        assertFalse(snap.fullDisplayObstructed)
        assertTrue(snap.obstructingRects.isEmpty())
    }

    @Test
    fun dexAppDrawer_withoutReadableBoundsFallsBackSafelyToFullDisplayNativeUntilClosed() {
        val dumpNoBounds = """
            Window #0 Window{d1 u0 PopupWindow:89ab}:
              mDisplayId=24 package=com.sec.android.app.launcher
              mAttrs={(0,0)(wrapxwrap) ty=2024 fl=0x1820120}
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
            Window #1 Window{c1 u0 DexAdvancedCursorFx}:
              mDisplayId=24 package=com.dexadvanced.app
              Frames: frame=[0,0][2560,1440]
              Surface: shown=true mDrawState=HAS_DRAWN isOnScreen=true isVisible=true
        """.trimIndent()

        val snap = OverlayVisibilityMonitor.analyzeWindowDump(dumpNoBounds, null, 24, 2560, 1440)
        assertEquals(OverlayVisibilityMonitor.OverlayVisibility.VISIBLE, snap.visibility)
        assertTrue(snap.fullDisplayObstructed)
    }
}
