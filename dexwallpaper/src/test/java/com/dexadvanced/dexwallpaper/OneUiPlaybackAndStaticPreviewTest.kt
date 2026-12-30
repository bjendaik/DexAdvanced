package com.dexadvanced.dexwallpaper

import androidx.compose.ui.layout.ContentScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OneUiPlaybackAndStaticPreviewTest {

    private fun safeApiProfile(): WallpaperApiProfile = WallpaperApiProfile(
        semGetWallpaperTypeSig = "1arg(int)",
        setVideoWallpaperSig = "verified-8arg",
        setVideoWallpaperSupported = true,
        setVideoWallpaperDetail = "setVideoWallpaper(...)",
        clearWallpaperSig = "3arg(String,int,int)",
        clearWallpaperSupported = true,
        getVideoFilePathSig = "1arg(int)",
        semGetWallpaperComponentSig = "2arg(int,int)",
        getDisplayIdSig = "1arg(int)",
        isDesktopModeSig = "0arg",
    )

    @Test
    fun oneUi9AndHigherDisablesPeriodicResetAndWatchdog() {
        for (platform in listOf(180_000, 180_100, 190_000)) {
            val policy = OneUiPlaybackPolicy.resolve(platform, safeApiProfile())
            assertEquals(OneUiPlaybackMode.ONE_UI_9_CONTINUOUS, policy.mode)
            assertFalse("One UI $platform must not run periodic reset", policy.periodicResetEnabled)
            assertEquals(0L, policy.periodicResetIntervalMs)
            assertFalse("One UI $platform must not run watchdog", policy.watchdogEnabled)
            assertFalse("One UI $platform must not spawn guard daemon", policy.shouldRunGuardDaemon)
        }

        // GuardSessionState must also independently refuse to start on One UI 9+
        var now = 10_000L
        val guard = GuardSessionState(elapsedMsProvider = { now })
        val resp = guard.tryStart(dexDisplayId = 77, platformVersion = 180_000, apiProfile = safeApiProfile())
        assertEquals("SKIPPED:ONE_UI_9_CONTINUOUS", resp)
        assertFalse(guard.running.get())
        assertFalse(guard.periodicSchedule.isActive)
        assertEquals(-1L, guard.remainingResetSec())
    }

    @Test
    fun preOneUi9Enables270sPeriodicResetAndFallbackWatchdogWhenApiSafe() {
        for (platform in listOf(170_000, 160_000, 150_100, 150_000, 140_100, 140_000)) {
            val policy = OneUiPlaybackPolicy.resolve(platform, safeApiProfile())
            assertEquals(OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT, policy.mode)
            assertTrue("Platform $platform should enable periodic reset", policy.periodicResetEnabled)
            assertEquals(270_000L, policy.periodicResetIntervalMs)
            assertTrue("Platform $platform should enable fallback watchdog", policy.watchdogEnabled)
            assertTrue(policy.apiSafeForReinit)
            assertTrue(policy.shouldRunGuardDaemon)
        }

        // Diagnostic override can disable periodic reset while keeping static preview testable
        val diagNoReset = OneUiPlaybackPolicy.resolve(170_000, safeApiProfile(), periodicResetOverride = false)
        assertEquals(OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT, diagNoReset.mode)
        assertFalse(diagNoReset.periodicResetEnabled)
        assertEquals(0L, diagNoReset.periodicResetIntervalMs)
        assertTrue(diagNoReset.watchdogEnabled)
    }

    @Test
    fun preOneUi9RefusesAutoResetWhenSamsungApisAreUnsafe() {
        val noSetVideo = safeApiProfile().copy(setVideoWallpaperSupported = false)
        val p1 = OneUiPlaybackPolicy.resolve(170_000, noSetVideo)
        assertFalse(p1.periodicResetEnabled)
        assertFalse(p1.watchdogEnabled)
        assertFalse(p1.apiSafeForReinit)
        assertTrue(p1.reason.contains("unsafe_api"))

        val noClear = safeApiProfile().copy(clearWallpaperSupported = false)
        val p2 = OneUiPlaybackPolicy.resolve(170_000, noClear)
        assertFalse(p2.periodicResetEnabled)
        assertFalse(p2.watchdogEnabled)
        assertFalse(p2.apiSafeForReinit)
        assertTrue(p2.reason.contains("unsafe_api"))

        val guard = GuardSessionState()
        val resp = guard.tryStart(dexDisplayId = 13, platformVersion = 170_000, apiProfile = noClear)
        assertTrue(resp.startsWith("SKIPPED:unsafe_api"))
        assertFalse(guard.running.get())
        assertFalse(guard.periodicSchedule.isActive)
    }

    @Test
    fun unknownOneUiPlatformNeverAutoResetsOrRunsWatchdog() {
        for (platform in listOf(0, -1, -999)) {
            val policy = OneUiPlaybackPolicy.resolve(platform, safeApiProfile())
            assertEquals(OneUiPlaybackMode.UNKNOWN_PLATFORM_SAFE, policy.mode)
            assertFalse(policy.periodicResetEnabled)
            assertFalse(policy.watchdogEnabled)
            assertFalse(policy.shouldRunGuardDaemon)
            assertEquals("unknown_oneui_platform", policy.reason)

            val guard = GuardSessionState()
            val resp = guard.tryStart(dexDisplayId = 13, platformVersion = platform, apiProfile = safeApiProfile())
            assertEquals("SKIPPED:UNKNOWN_ONEUI_PLATFORM", resp)
            assertFalse(guard.running.get())
            assertFalse(guard.periodicSchedule.isActive)
        }
    }

    @Test
    fun monotonicPeriodicResetScheduleStartsCountsDownResetsAndCancelsCleanly() {
        val schedule = PeriodicResetSchedule(intervalMs = 270_000L)
        assertFalse(schedule.isActive)
        assertEquals(-1L, schedule.remainingMs(0L))
        assertEquals(-1L, schedule.remainingSec(0L))
        assertFalse(schedule.isDue(500_000L))

        schedule.start(nowElapsedMs = 1_000_000L)
        assertTrue(schedule.isActive)
        assertEquals(270_000L, schedule.remainingMs(1_000_000L))
        assertEquals(270L, schedule.remainingSec(1_000_000L))
        assertFalse(schedule.isDue(1_269_999L))
        assertEquals(15_000L, schedule.computeNextSleepMs(1_000_000L, defaultSleepMs = 15_000L))
        assertEquals(5_000L, schedule.computeNextSleepMs(1_265_000L, defaultSleepMs = 15_000L))

        // At exact 270s mark -> due
        assertTrue(schedule.isDue(1_270_000L))
        assertEquals(0L, schedule.remainingMs(1_270_000L))

        // Reset cycle after successful periodic reset OR watchdog recovery
        schedule.resetCycle(nowElapsedMs = 1_272_000L)
        assertFalse(schedule.isDue(1_272_000L))
        assertEquals(270L, schedule.remainingSec(1_272_000L))
        assertTrue(schedule.isDue(1_542_000L))

        // Cancel on disable / DeX disconnect / media change / uninstall / lost ownership
        schedule.cancel()
        assertFalse(schedule.isActive)
        assertFalse(schedule.isDue(2_000_000L))
        assertEquals(-1L, schedule.remainingSec(2_000_000L))
    }

    @Test
    fun guardSessionPreventsDuplicateTimersAndRoundTripsStatusSnapshot() {
        var nowElapsed = 500_000L
        val guard = GuardSessionState(elapsedMsProvider = { nowElapsed })

        val start1 = guard.tryStart(dexDisplayId = 13, platformVersion = 170_000, apiProfile = safeApiProfile())
        assertTrue(start1.startsWith("OK:STARTED"))
        assertTrue(guard.running.get())
        assertTrue(guard.periodicSchedule.isActive)
        assertEquals(270L, guard.remainingResetSec())

        // Advance 100 seconds; calling tryStart again must NOT spawn a second timer or overwrite countdown
        nowElapsed += 100_000L
        val start2 = guard.tryStart(dexDisplayId = 13, platformVersion = 170_000, apiProfile = safeApiProfile())
        assertTrue(start2.startsWith("OK:ALREADY_RUNNING"))
        assertEquals(170L, guard.remainingResetSec())

        guard.periodicResetCount.set(2)
        guard.periodicResetSuccess.set(2)
        guard.lastResetReason = "periodic_270s#2"
        guard.lastResetResult = "OK:CLEAR_REAPPLY:confirmed(+812ms)"
        guard.lastLayerName = "Wallpaper BBQ wrapper 9_system#74012"
        guard.lastLogcatEvidence = "bqTimeout=5,bqDetach=1,autoRelease=1,released=1,last=player_released"

        val parsed = GuardStatusSnapshot.parse(guard.formatStatus())
        assertNotNull(parsed)
        parsed!!
        assertTrue(parsed.running)
        assertEquals(13, parsed.displayId)
        assertEquals(170_000, parsed.platformVersion)
        assertEquals(OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT.wire, parsed.policyMode)
        assertTrue(parsed.resetEnabled)
        assertEquals(170L, parsed.resetRemainingSec)
        assertEquals(2, parsed.periodicResets)
        assertEquals(2, parsed.periodicResetSuccess)
        assertEquals("periodic_270s#2", parsed.lastResetReason)
        assertEquals("Wallpaper BBQ wrapper 9_system#74012", parsed.layer)
        assertTrue(parsed.logcatEvidence.contains("autoRelease=1"))

        // Stop cancels timer cleanly
        val stop = guard.markStopped()
        assertTrue(stop.startsWith("OK:STOPPED"))
        assertFalse(guard.running.get())
        assertFalse(guard.periodicSchedule.isActive)
        assertEquals(-1L, guard.remainingResetSec())
    }

    @Test
    fun staticVideoAndImagePreviewPoliciesUseZeroMediaPlayersAndPreserveScaleModes() {
        assertEquals("static_thumbnail", StaticPreviewCache.PREVIEW_MODE)
        assertEquals(0, StaticPreviewCache.ACTIVE_PREVIEW_MEDIA_PLAYERS)

        assertEquals(ContentScale.Fit, StaticPreviewCache.scaleModeToContentScale(WallpaperScaleMode.FIT))
        assertEquals(ContentScale.Crop, StaticPreviewCache.scaleModeToContentScale(WallpaperScaleMode.FILL))
        assertEquals(ContentScale.FillBounds, StaticPreviewCache.scaleModeToContentScale(WallpaperScaleMode.STRETCH))

        val shortCandidates = StaticPreviewCache.thumbnailTimeCandidatesUs(durationMs = 2_000L)
        assertEquals(listOf(500_000L, 0L, -1L), shortCandidates)
        val longCandidates = StaticPreviewCache.thumbnailTimeCandidatesUs(durationMs = 20_000L)
        assertEquals(listOf(1_000_000L, 0L, -1L), longCandidates)

        // Static image preview index clamping (no auto-cycling timer)
        assertEquals(-1, StaticImagePreviewPolicy.resolveDisplayIndex(0, 0))
        assertEquals(0, StaticImagePreviewPolicy.resolveDisplayIndex(3, -1))
        assertEquals(1, StaticImagePreviewPolicy.resolveDisplayIndex(3, 1))
        assertEquals(2, StaticImagePreviewPolicy.resolveDisplayIndex(3, 99))

        val meta = VideoMediaMetadata(
            codec = "video/avc",
            width = 4096,
            height = 2304,
            fps = "60",
            bitrateBps = 12_000_000L,
            rotation = 0,
            durationMs = 15_000L,
        )
        val metaSummary = meta.toCompactSummary()
        assertTrue(metaSummary.contains("codec=video/avc"))
        assertTrue(metaSummary.contains("res=4096x2304"))
        assertTrue(metaSummary.contains("fps=60"))
        assertTrue(metaSummary.contains("bitrate=12000kbps"))
    }

    @Test
    fun postRecoveryFrameVerificationRequiresRealFrameAdvancement() {
        val sampleA = FreezeDiagnostics.parseLatency(
            """
            16666666
            1000000000 1005000000 1002000000
            2000000000 2005000000 2002000000
            """.trimIndent(),
        )
        val sampleBAdvancing = FreezeDiagnostics.parseLatency(
            """
            16666666
            2000000000 2005000000 2002000000
            2800000000 2805000000 2802000000
            """.trimIndent(),
        )
        val sampleZero = FreezeDiagnostics.parseLatency(
            """
            16666666
            0 0 0
            """.trimIndent(),
        )
        val sampleInvalid = FreezeDiagnostics.parseLatency("")

        // Advancing frames -> confirmed
        val ok = FreezeDiagnostics.verifyPostRecoveryFrames("Wallpaper BBQ wrapper 9_system#74012", sampleA, sampleBAdvancing)
        assertTrue(ok.confirmed)
        assertEquals("frames_advancing", ok.reason)
        assertEquals(800L, ok.advanceMs)

        // Same timestamp (stagnant) -> NOT confirmed (API OK alone is never proof!)
        val stagnant = FreezeDiagnostics.verifyPostRecoveryFrames("Wallpaper BBQ wrapper 9_system#74012", sampleA, sampleA)
        assertFalse(stagnant.confirmed)
        assertEquals("frames_stalled", stagnant.reason)

        // Missing layer -> NOT confirmed
        val missingLayer = FreezeDiagnostics.verifyPostRecoveryFrames("", sampleA, sampleBAdvancing)
        assertFalse(missingLayer.confirmed)
        assertEquals("layer_missing", missingLayer.reason)

        // Invalid SF output -> NOT confirmed
        val invalidSf = FreezeDiagnostics.verifyPostRecoveryFrames("Wallpaper BBQ wrapper 9_system#74012", sampleA, sampleInvalid)
        assertFalse(invalidSf.confirmed)
        assertEquals("sf_invalid_after", invalidSf.reason)

        // Zero frames -> NOT confirmed
        val zeroFrames = FreezeDiagnostics.verifyPostRecoveryFrames("Wallpaper BBQ wrapper 9_system#74012", sampleA, sampleZero)
        assertFalse(zeroFrames.confirmed)
        assertEquals("no_valid_frames", zeroFrames.reason)

        // Only second sample has frames (first warming up) -> awaiting second frame, not yet confirmed
        val warmup = FreezeDiagnostics.verifyPostRecoveryFrames("Wallpaper BBQ wrapper 9_system#74012", sampleZero, sampleBAdvancing)
        assertFalse(warmup.confirmed)
        assertEquals("awaiting_second_frame", warmup.reason)
    }

    @Test
    fun layerSelectionPicksNewestLayerIdAndSummarizesBufferQueueAutoReleaseLogcat() {
        val multiLayerSfList = """
            RequestedLayerState{Wallpaper BBQ wrapper 9_system#72389 parentId=72388}
            RequestedLayerState{Wallpaper BBQ wrapper 9_system#72406 parentId=72405}
            RequestedLayerState{Wallpaper BBQ wrapper 7_phone|systemlock#100 parentId=7}
        """.trimIndent()
        assertEquals(
            "Wallpaper BBQ wrapper 9_system#72406",
            FreezeDiagnostics.extractWallpaperLayerName(multiLayerSfList),
        )

        val logcat = """
            12-29 08:55:01.777 E BufferQueueProducer: [Wallpaper#2143] dequeueBuffer: waitForFreeSlotThenRelock: timeout. dequeuedCount: 19, acquiredCount: 4
            12-29 08:55:01.790 E BufferQueueProducer: [Wallpaper#2143] dequeueBuffer: waitForFreeSlotThenRelock: timeout. dequeuedCount: 19, acquiredCount: 4
            12-29 08:55:43.080 I ImageWallpaper_9[VideoController.Session#162]: mAutoReleaseHandler: auto release timer expired. #162, PLAYER_READY
            12-29 08:55:43.128 W BufferQueueProducer: [Wallpaper#2143] detachBuffer: slot 63 is not owned by the producer (state = FREE)
            12-29 08:55:43.173 D ImageWallpaper_9[VideoController.Session#162]: setPlayerState: state changed. PLAYER_READY -> RELEASED
        """.trimIndent()
        val summary = FreezeDiagnostics.summarizeBufferQueueAndAutoRelease(logcat)
        assertEquals("bqTimeout=2,bqDetach=1,autoRelease=1,released=1,last=player_released", summary)
        assertEquals("none", FreezeDiagnostics.summarizeBufferQueueAndAutoRelease("unrelated log line"))
    }

    @Test
    fun oneUi9LegacyCleanupIncludesGuardV2WhileDefaultExcludesIt() {
        val psOut = """
            PID NAME
            1234 com.dexadvanced.app
            9012 com.dexadvanced.app:dwp_guard
            9015 com.dexadvanced.app:dwp_guard_v2
        """.trimIndent()
        assertEquals(
            listOf(9012),
            StayAwakeDemoPolicy.parseWatchdogPids(psOut, "com.dexadvanced.app", includeGuardV2 = false),
        )
        assertEquals(
            listOf(9012, 9015),
            StayAwakeDemoPolicy.parseWatchdogPids(psOut, "com.dexadvanced.app", includeGuardV2 = true),
        )
    }

    @Test
    fun holdToPreviewSupportsLeftMouseAndTouchAndStopsOnReleaseExitOrFocusLoss() {
        // Samsung DeX left mouse button starts hold; right/middle button (primary=false) must NOT start
        assertTrue(HoldPreviewPolicy.isValidHoldStart(isMouse = true, isPrimaryButtonPressed = true, isEnabled = true, hasMedia = true))
        assertFalse(HoldPreviewPolicy.isValidHoldStart(isMouse = true, isPrimaryButtonPressed = false, isEnabled = true, hasMedia = true))
        assertFalse(HoldPreviewPolicy.isValidHoldStart(isMouse = true, isPrimaryButtonPressed = true, isEnabled = false, hasMedia = true))
        assertFalse(HoldPreviewPolicy.isValidHoldStart(isMouse = true, isPrimaryButtonPressed = true, isEnabled = true, hasMedia = false))

        // Touchscreen hold starts when enabled and media exists
        assertTrue(HoldPreviewPolicy.isValidHoldStart(isMouse = false, isPrimaryButtonPressed = false, isEnabled = true, hasMedia = true))
        assertFalse(HoldPreviewPolicy.isValidHoldStart(isMouse = false, isPrimaryButtonPressed = false, isEnabled = false, hasMedia = true))

        // Bounds checks
        assertTrue(HoldPreviewPolicy.isInsideBounds(0f, 0f, 400f, 225f))
        assertTrue(HoldPreviewPolicy.isInsideBounds(200f, 100f, 400f, 225f))
        assertFalse(HoldPreviewPolicy.isInsideBounds(-1f, 100f, 400f, 225f))
        assertFalse(HoldPreviewPolicy.isInsideBounds(401f, 100f, 400f, 225f))
        assertFalse(HoldPreviewPolicy.isInsideBounds(200f, -1f, 400f, 225f))
        assertFalse(HoldPreviewPolicy.isInsideBounds(200f, 226f, 400f, 225f))

        // Active continuation & immediate stop triggers
        assertTrue(HoldPreviewPolicy.shouldContinueHold(isMouse = true, isPressed = true, isPrimaryButtonPressed = true, isInsideBounds = true, isExitOrCancel = false, isWindowFocused = true, isLifecycleResumed = true))
        assertTrue(HoldPreviewPolicy.shouldContinueHold(isMouse = false, isPressed = true, isPrimaryButtonPressed = false, isInsideBounds = true, isExitOrCancel = false, isWindowFocused = true, isLifecycleResumed = true))
        // Mouse left button released
        assertFalse(HoldPreviewPolicy.shouldContinueHold(isMouse = true, isPressed = true, isPrimaryButtonPressed = false, isInsideBounds = true, isExitOrCancel = false))
        // Touch finger lifted
        assertFalse(HoldPreviewPolicy.shouldContinueHold(isMouse = false, isPressed = false, isPrimaryButtonPressed = false, isInsideBounds = true, isExitOrCancel = false))
        // Pointer left preview bounds
        assertFalse(HoldPreviewPolicy.shouldContinueHold(isMouse = true, isPressed = true, isPrimaryButtonPressed = true, isInsideBounds = false, isExitOrCancel = false))
        // Exit / cancel event
        assertFalse(HoldPreviewPolicy.shouldContinueHold(isMouse = true, isPressed = true, isPrimaryButtonPressed = true, isInsideBounds = true, isExitOrCancel = true))
        // App lost focus (e.g. switched DeX window)
        assertFalse(HoldPreviewPolicy.shouldContinueHold(isMouse = true, isPressed = true, isPrimaryButtonPressed = true, isInsideBounds = true, isExitOrCancel = false, isWindowFocused = false))
        // App minimized / paused
        assertFalse(HoldPreviewPolicy.shouldContinueHold(isMouse = false, isPressed = true, isPrimaryButtonPressed = false, isInsideBounds = true, isExitOrCancel = false, isLifecycleResumed = false))
    }

    @Test
    fun holdToPreviewSlideshowKeepsSingleImageStaticAndCyclesMultipleImages() {
        assertFalse(HoldPreviewPolicy.shouldRunSlideshowWhileHolding(isHolding = false, imageCount = 3))
        assertFalse(HoldPreviewPolicy.shouldRunSlideshowWhileHolding(isHolding = true, imageCount = 0))
        assertFalse(HoldPreviewPolicy.shouldRunSlideshowWhileHolding(isHolding = true, imageCount = 1))
        assertTrue(HoldPreviewPolicy.shouldRunSlideshowWhileHolding(isHolding = true, imageCount = 2))
        assertTrue(HoldPreviewPolicy.shouldRunSlideshowWhileHolding(isHolding = true, imageCount = 5))

        assertEquals(0, HoldPreviewPolicy.nextSlideshowIndex(0, 1))
        assertEquals(1, HoldPreviewPolicy.nextSlideshowIndex(0, 3))
        assertEquals(2, HoldPreviewPolicy.nextSlideshowIndex(1, 3))
        assertEquals(0, HoldPreviewPolicy.nextSlideshowIndex(2, 3))
    }

    @Test
    fun previewSessionGuardPreventsStalePreparedStartAndZeroesActiveCountOnRelease() {
        val guard = PreviewSessionGuard()
        assertEquals(0, guard.activeCount)

        val token1 = guard.beginSession()
        assertEquals(1, guard.activeCount)
        assertTrue(guard.isCurrentActive(token1))

        // User releases before onPrepared fires -> token1 must no longer be active and count returns to 0
        guard.endSession()
        assertEquals(0, guard.activeCount)
        assertFalse(guard.isCurrentActive(token1))

        // Idempotent repeated release never goes negative
        guard.endSession()
        assertEquals(0, guard.activeCount)

        // New hold starts clean session with distinct token
        val token2 = guard.beginSession()
        assertEquals(1, guard.activeCount)
        assertFalse(guard.isCurrentActive(token1))
        assertTrue(guard.isCurrentActive(token2))

        guard.endSession()
        assertEquals(0, guard.activeCount)
        assertEquals(0, StaticPreviewCache.livePreviewMediaPlayers)
    }
}
