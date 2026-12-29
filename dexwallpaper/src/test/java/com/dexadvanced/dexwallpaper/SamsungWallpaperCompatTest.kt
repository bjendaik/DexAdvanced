package com.dexadvanced.dexwallpaper

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungWallpaperCompatTest {

    @Suppress("unused")
    private class FakeWmOneUi8 {
        var lastSetWhich: Int = -1
        var lastSetPath: String? = null
        var clearedWhich: Int = -1
        var dexTypeReturn: Int = 8
        var phoneTypeReturn: Int = 0
        var videoPathReturn: String? = WallpaperLogic.ACTIVE_VIDEO_PATH

        fun semGetWallpaperType(which: Int): Int =
            if (which == SamsungWallpaperCompat.WHICH_DEX_SYSTEM) dexTypeReturn else phoneTypeReturn

        fun getVideoFilePath(which: Int): String? =
            if (which == SamsungWallpaperCompat.WHICH_DEX_SYSTEM) videoPathReturn else null

        fun semGetWallpaperComponent(which: Int, userId: Int): String? =
            if (which == SamsungWallpaperCompat.WHICH_PHONE_SYSTEM) "ComponentInfo{phone}" else "ComponentInfo{ImageWallpaper}"

        fun setVideoWallpaper(
            videoFilePath: String?,
            themePackage: String?,
            videoFileName: String?,
            callingPackage: String?,
            userId: Int,
            which: Int,
            allowBackup: Boolean,
            extras: Bundle?,
        ) {
            lastSetPath = videoFilePath
            lastSetWhich = which
        }

        fun clearWallpaper(callingPackage: String?, which: Int, userId: Int) {
            clearedWhich = which
        }

        fun isDesktopMode(): Boolean = true
        fun getDisplayId(which: Int): Int = 42
        fun hasVideoWallpaper(): Boolean = true
    }

    @Suppress("unused")
    private class FakeWmOneUi9TwoArg {
        fun semGetWallpaperType(which: Int, userId: Int): Int =
            if (which == 9 && userId == 0) 8 else 0
    }

    @Suppress("unused")
    private class FakeWmBothOverloads {
        var oneArgCalled = false
        var twoArgCalled = false

        fun semGetWallpaperType(which: Int): Int {
            oneArgCalled = true
            return 8
        }

        fun semGetWallpaperType(which: Int, userId: Int): Int {
            twoArgCalled = true
            return 0
        }
    }

    @Suppress("unused")
    private class FakeWmThrowingAndUnsupported {
        fun semGetWallpaperType(which: Int): Int {
            throw SecurityException("denied for test")
        }

        // Wrong 8-arg signature (swapped types) — must NOT be invoked!
        fun setVideoWallpaper(
            a: String?,
            b: String?,
            c: String?,
            d: Int,
            e: Int,
            f: String?,
            g: Boolean,
            h: Bundle?,
        ) {
            error("Unverified 8-arg overload must never be invoked")
        }
    }

    private class FakeWmEmpty

    @Test
    fun semGetWallpaperTypeSupportsOneArgTwoArgAndPrefersOneArg() {
        val wm1 = FakeWmOneUi8()
        val r1 = SamsungWallpaperCompat.semGetWallpaperType(wm1, 9)
        assertTrue(r1.isOk)
        assertEquals(8, r1.value)
        assertTrue(r1.signature.contains("semGetWallpaperType(int)"))

        val wm2 = FakeWmOneUi9TwoArg()
        val r2 = SamsungWallpaperCompat.semGetWallpaperType(wm2, 9, 0)
        assertTrue(r2.isOk)
        assertEquals(8, r2.value)
        assertTrue(r2.signature.contains("semGetWallpaperType(int,int)"))

        val wmBoth = FakeWmBothOverloads()
        val rBoth = SamsungWallpaperCompat.semGetWallpaperType(wmBoth, 9, 0)
        assertTrue(rBoth.isOk)
        assertEquals(8, rBoth.value)
        assertTrue(wmBoth.oneArgCalled)
        assertFalse(wmBoth.twoArgCalled)
    }

    @Test
    fun semGetWallpaperTypeDistinguishesMissingExceptionAndGenuineMinusOne() {
        val empty = FakeWmEmpty()
        val missing = SamsungWallpaperCompat.semGetWallpaperType(empty, 9)
        assertTrue(missing.isApiMissing)
        assertNull(missing.value)

        val throwing = FakeWmThrowingAndUnsupported()
        val err = SamsungWallpaperCompat.semGetWallpaperType(throwing, 9)
        assertTrue(err.isCallError)
        assertTrue(err.error.contains("SecurityException"))

        val genuineMinusOne = FakeWmOneUi8().apply { dexTypeReturn = -1 }
        val okMinusOne = SamsungWallpaperCompat.semGetWallpaperType(genuineMinusOne, 9)
        assertTrue(okMinusOne.isOk)
        assertEquals(-1, okMinusOne.value)
    }

    @Test
    fun setVideoWallpaperValidatesExactTypesAndEnforcesDexOnlyTarget() {
        val wm = FakeWmOneUi8()
        val ok = SamsungWallpaperCompat.setVideoWallpaper(
            wm = wm,
            videoFilePath = WallpaperLogic.ACTIVE_VIDEO_PATH,
            themePackage = "com.android.shell",
            videoFileName = "dexwallpaper_active.mp4",
            callingPackage = "com.android.shell",
            userId = 0,
            which = SamsungWallpaperCompat.WHICH_DEX_SYSTEM,
            allowBackup = false,
            extras = null,
        )
        assertTrue(ok.isOk)
        assertEquals(9, wm.lastSetWhich)
        assertEquals(WallpaperLogic.ACTIVE_VIDEO_PATH, wm.lastSetPath)

        // Never allow mutating phone wallpaper (which=5)
        val refused = SamsungWallpaperCompat.setVideoWallpaper(
            wm = wm,
            videoFilePath = WallpaperLogic.ACTIVE_VIDEO_PATH,
            themePackage = "com.android.shell",
            videoFileName = "dexwallpaper_active.mp4",
            which = SamsungWallpaperCompat.WHICH_PHONE_SYSTEM,
            extras = null,
        )
        assertTrue(refused.isCallError)
        assertEquals(9, wm.lastSetWhich)

        val refusedClear = SamsungWallpaperCompat.clearDexWallpaper(wm, which = SamsungWallpaperCompat.WHICH_PHONE_SYSTEM)
        assertTrue(refusedClear.isCallError)
        assertEquals(-1, wm.clearedWhich)

        // Must reject unverified 8-arg signature with wrong parameter types
        val badWm = FakeWmThrowingAndUnsupported()
        assertFalse(SamsungWallpaperCompat.hasSupportedSetVideoWallpaper(badWm))
        val unsupported = SamsungWallpaperCompat.setVideoWallpaper(
            wm = badWm,
            videoFilePath = WallpaperLogic.ACTIVE_VIDEO_PATH,
            themePackage = "com.android.shell",
            videoFileName = "dexwallpaper_active.mp4",
            extras = null,
        )
        assertTrue(unsupported.isApiMissing)
        assertTrue(unsupported.error.contains("Unsupported setVideoWallpaper"))
    }

    @Test
    fun isVideoAppliedForDexAndClearFallbackProtectExistingWallpapers() {
        val pathOk = ApiCallResult(ApiCallStatus.OK, WallpaperLogic.ACTIVE_VIDEO_PATH, "getVideoFilePath(int)")
        val pathEmpty = ApiCallResult<String?>(ApiCallStatus.OK, "", "getVideoFilePath(int)")
        val type8 = ApiCallResult(ApiCallStatus.OK, 8, "semGetWallpaperType(int)")
        val typeMinus1 = ApiCallResult(ApiCallStatus.OK, -1, "semGetWallpaperType(int)")
        val type0 = ApiCallResult(ApiCallStatus.OK, 0, "semGetWallpaperType(int)")

        assertTrue(SamsungWallpaperCompat.isVideoAppliedForDex(type8, pathOk, WallpaperLogic.ACTIVE_VIDEO_PATH))
        assertTrue(SamsungWallpaperCompat.isVideoAppliedForDex(typeMinus1, pathOk, WallpaperLogic.ACTIVE_VIDEO_PATH))
        assertFalse(SamsungWallpaperCompat.isVideoAppliedForDex(type0, pathOk, WallpaperLogic.ACTIVE_VIDEO_PATH))
        assertFalse(SamsungWallpaperCompat.isVideoAppliedForDex(typeMinus1, pathEmpty, WallpaperLogic.ACTIVE_VIDEO_PATH))

        // Static user wallpaper (type=0) must NOT trigger clear fallback
        val staticState = ActiveVideoState(dexType = 0, dexTypeStatus = "ok", videoPath = null, videoPathStatus = "ok")
        assertFalse(SamsungWallpaperCompat.shouldAttemptClearFallback(staticState, "ImageWallpaper", clearSupported = true, phoneUnchanged = true))

        // Unknown/incompatible firmware state must NOT trigger clear fallback (avoids Tab S7+ black flash)
        val unknownState = ActiveVideoState(dexType = -1, dexTypeStatus = "api_missing", videoPath = null, videoPathStatus = "api_missing")
        assertFalse(SamsungWallpaperCompat.shouldAttemptClearFallback(unknownState, null, clearSupported = true, phoneUnchanged = true))

        // Managed active video or active 3rd-party live component CAN safely use clear fallback if phone is unchanged
        val managedState = ActiveVideoState(
            dexType = -1,
            dexTypeStatus = "ok",
            videoPath = WallpaperLogic.ACTIVE_VIDEO_PATH,
            videoPathStatus = "ok",
            stagedExists = true,
        )
        assertTrue(SamsungWallpaperCompat.shouldAttemptClearFallback(managedState, "ImageWallpaper", clearSupported = true, phoneUnchanged = true))
        assertFalse(SamsungWallpaperCompat.shouldAttemptClearFallback(managedState, "ImageWallpaper", clearSupported = true, phoneUnchanged = false))

        val liveState = ActiveVideoState(dexType = 7, dexTypeStatus = "ok", videoPath = null, videoPathStatus = "ok")
        assertTrue(SamsungWallpaperCompat.shouldAttemptClearFallback(liveState, "com.other/.LiveService", clearSupported = true, phoneUnchanged = true))
    }

    @Test
    fun ownershipDistinguishesManagedMinusOneNotManagedAndUnknownApi() {
        // S22 Ultra / One UI 8 case: dexType=-1 with valid managed DeX video path and staged file
        val minusOneManaged = WallpaperLogic.parseActiveVideoState(
            "dexType=-1|dexTypeStatus=ok|videoPath=/data/local/tmp/dexwallpaper_active.mp4|videoPathStatus=ok|stagedExists=true|stagedSize=99999",
        )
        assertEquals(WallpaperOwnership.MANAGED_ACTIVE, minusOneManaged.ownership)
        assertTrue(minusOneManaged.isManagedActive)
        assertFalse(minusOneManaged.isNotManaged)
        assertFalse(minusOneManaged.isOwnershipUnknown)

        // Same dexType=-1 and path, but staged file no longer exists -> NOT_MANAGED
        val minusOneUnstaged = minusOneManaged.copy(stagedExists = false)
        assertEquals(WallpaperOwnership.NOT_MANAGED, minusOneUnstaged.ownership)
        assertFalse(minusOneUnstaged.isManagedActive)

        // Non-DexAdvanced video path -> NOT_MANAGED
        val otherVideo = WallpaperLogic.parseActiveVideoState(
            "dexType=8|dexTypeStatus=ok|videoPath=/data/system/users/0/other.mp4|videoPathStatus=ok|stagedExists=true",
        )
        assertEquals(WallpaperOwnership.NOT_MANAGED, otherVideo.ownership)
        assertTrue(otherVideo.isNotManaged)

        // User switched to static image (type=0) even if stale path remains -> NOT_MANAGED
        val switchedToStatic = WallpaperLogic.parseActiveVideoState(
            "dexType=0|dexTypeStatus=ok|videoPath=/data/local/tmp/dexwallpaper_active.mp4|videoPathStatus=ok|stagedExists=true",
        )
        assertEquals(WallpaperOwnership.NOT_MANAGED, switchedToStatic.ownership)
        assertTrue(switchedToStatic.isNotManaged)

        // Both APIs missing/incompatible -> UNKNOWN_API_INCOMPATIBLE
        val apiIncompatible = WallpaperLogic.parseActiveVideoState(
            "dexType=-1|dexTypeStatus=api_missing|videoPath=|videoPathStatus=api_missing|stagedExists=true",
        )
        assertEquals(WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE, apiIncompatible.ownership)
        assertTrue(apiIncompatible.isOwnershipUnknown)
        assertFalse(apiIncompatible.isManagedActive)
    }

    @Test
    fun playbackEvaluationHandlesAdvancingStalledAndInvalidLatencySafely() {
        val sample1 = FreezeDiagnostics.parseLatency(
            """
            16666666
            1000000 1005000 1002000
            2000000 2005000 2002000
            """.trimIndent(),
        )
        assertTrue(sample1.validFormat)
        assertEquals(2, sample1.validFrames)
        assertEquals("2005000", sample1.lastPresentNs)

        // First observation establishes baseline (not stalled)
        assertEquals(PlaybackCheckStatus.BASELINE_RECORDED, FreezeDiagnostics.evaluatePlayback("", sample1))

        // Advancing frame timestamp -> PLAYING
        val sample2 = FreezeDiagnostics.parseLatency(
            """
            16666666
            3000000 3005000 3002000
            """.trimIndent(),
        )
        assertEquals(PlaybackCheckStatus.PLAYING, FreezeDiagnostics.evaluatePlayback("2005000", sample2))

        // Same timestamp -> genuinely STALLED
        assertEquals(PlaybackCheckStatus.STALLED, FreezeDiagnostics.evaluatePlayback("3005000", sample2))

        // Valid SF table with 0 valid frames AFTER a valid baseline -> STALLED
        val zeroRowsAfterBaseline = FreezeDiagnostics.parseLatency(
            """
            16666666
            0 0 0
            0 0 0
            """.trimIndent(),
        )
        assertTrue(zeroRowsAfterBaseline.validFormat)
        assertEquals(PlaybackCheckStatus.STALLED, FreezeDiagnostics.evaluatePlayback("3005000", zeroRowsAfterBaseline))

        // Same 0 valid frames WITHOUT prior baseline -> INVALID_OR_UNAVAILABLE (never false stall!)
        assertEquals(PlaybackCheckStatus.INVALID_OR_UNAVAILABLE, FreezeDiagnostics.evaluatePlayback("", zeroRowsAfterBaseline))
        assertFalse(FreezeDiagnostics.isStallDetected("", 0, "none"))

        // Missing layer / error / corrupt output -> INVALID_OR_UNAVAILABLE (never false stall!)
        val emptySample = FreezeDiagnostics.parseLatency("")
        val errorSample = FreezeDiagnostics.parseLatency("Can't find service: SurfaceFlinger")
        val corruptSample = FreezeDiagnostics.parseLatency("not_a_number\nabc def ghi")
        val headerOnlySample = FreezeDiagnostics.parseLatency("16666666")
        assertFalse(emptySample.validFormat)
        assertFalse(errorSample.validFormat)
        assertFalse(corruptSample.validFormat)
        assertFalse(headerOnlySample.validFormat)
        assertEquals(PlaybackCheckStatus.INVALID_OR_UNAVAILABLE, FreezeDiagnostics.evaluatePlayback("3005000", emptySample))
        assertEquals(PlaybackCheckStatus.INVALID_OR_UNAVAILABLE, FreezeDiagnostics.evaluatePlayback("3005000", errorSample))
        assertEquals(PlaybackCheckStatus.INVALID_OR_UNAVAILABLE, FreezeDiagnostics.evaluatePlayback("3005000", corruptSample))
        assertEquals(PlaybackCheckStatus.INVALID_OR_UNAVAILABLE, FreezeDiagnostics.evaluatePlayback("3005000", headerOnlySample))
    }

    @Test
    fun visibilityOcclusionAndDexScreenPowerChecksPreventFalseRecovery() {
        val visibleDump = """
            Window #12 Window{abc u0 com.android.systemui.wallpapers.ImageWallpaper}:
              mDisplayId=77 mSession=Session{123}
              ty=WALLPAPER mIsWallpaper=true
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true isVisible=true
        """.trimIndent()
        assertEquals(WallpaperVisibility.VISIBLE, FreezeDiagnostics.extractWallpaperVisibility(visibleDump, 77))
        assertEquals(WallpaperVisibility.UNKNOWN, FreezeDiagnostics.extractWallpaperVisibility(visibleDump, 99))

        val occludedDump = """
            Window #12 Window{abc u0 com.android.systemui.wallpapers.ImageWallpaper}:
              mDisplayId=77 mSession=Session{123}
              ty=WALLPAPER mIsWallpaper=true
              mViewVisibility=0x8 mHasSurface=true isOnScreen=false isVisible=false
        """.trimIndent()
        assertEquals(WallpaperVisibility.HIDDEN_OR_OCCLUDED, FreezeDiagnostics.extractWallpaperVisibility(occludedDump, 77))

        assertTrue(FreezeDiagnostics.isDexScreenActive("ON", "Asleep"))
        assertFalse(FreezeDiagnostics.isDexScreenActive("OFF", "Awake"))
        assertFalse(FreezeDiagnostics.isDexScreenActive("DOZE", "Awake"))
        assertTrue(FreezeDiagnostics.isDexScreenActive("", "Awake"))
        assertFalse(FreezeDiagnostics.isDexScreenActive("", "Asleep"))
        assertFalse(FreezeDiagnostics.isDexScreenActive("", ""))
    }

    @Test
    fun watchdogCooldownRecoveryLimitsStopGuardAndHostResumePolicy() {
        // Cooldown and consecutive unconfirmed recovery caps
        assertFalse(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 1, nowMs = 100_000L, lastRecoveryMs = 0L, consecutiveUnconfirmedRecoveries = 0))
        assertTrue(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 100_000L, lastRecoveryMs = 0L, consecutiveUnconfirmedRecoveries = 0))
        assertFalse(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 159_999L, lastRecoveryMs = 100_000L, consecutiveUnconfirmedRecoveries = 0))
        assertTrue(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 160_000L, lastRecoveryMs = 100_000L, consecutiveUnconfirmedRecoveries = 1))
        assertFalse(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 300_000L, lastRecoveryMs = 100_000L, consecutiveUnconfirmedRecoveries = 2))

        // Start & stop guard session cleanly when disabling module (pure JVM, no Binder stub)
        val guardSession = GuardSessionState()
        assertEquals("SKIPPED:WATCHDOG_DISABLED", guardSession.tryStart(77, watchdogEnabled = false))
        assertEquals("ERROR:NO_DEX_DISPLAY", guardSession.tryStart(0, watchdogEnabled = true))
        val started = guardSession.tryStart(77, watchdogEnabled = true)
        assertTrue(started.startsWith("OK:STARTED"))
        assertTrue(GuardStatusSnapshot.parse(guardSession.formatStatus())!!.running)
        val stopResp = guardSession.markStopped()
        assertTrue(stopResp.startsWith("OK:STOPPED"))
        val parsed = GuardStatusSnapshot.parse(guardSession.formatStatus())!!
        assertFalse(parsed.running)
        assertEquals("stopped", parsed.note)
        assertEquals(77, parsed.displayId)

        // Host resume recovery triggers ONLY on One UI < 9 when watchdog reports stalled/failed, never while playing or on One UI 9+
        val oneUi8Policy = OneUiPlaybackPolicy.resolve(170_000)
        val oneUi9Policy = OneUiPlaybackPolicy.resolve(180_000)
        val unknownPolicy = OneUiPlaybackPolicy.resolve(0)
        assertFalse(DexWallpaperController.shouldRecoverOnHostResume(GuardStatusSnapshot(running = true, playback = "PLAYING", note = "playing:frames=60"), oneUi8Policy))
        assertTrue(DexWallpaperController.shouldRecoverOnHostResume(GuardStatusSnapshot(running = true, playback = "STALLED", note = "stall#2:frames=0"), oneUi8Policy))
        assertTrue(DexWallpaperController.shouldRecoverOnHostResume(GuardStatusSnapshot(running = true, playback = "STALLED", note = "paused:max_unconfirmed(2)"), oneUi8Policy))
        assertFalse(DexWallpaperController.shouldRecoverOnHostResume(GuardStatusSnapshot(running = true, playback = "STALLED", note = "stall#2:frames=0"), oneUi9Policy))
        assertFalse(DexWallpaperController.shouldRecoverOnHostResume(GuardStatusSnapshot(running = true, playback = "STALLED", note = "stall#2:frames=0"), unknownPolicy))
    }
}
