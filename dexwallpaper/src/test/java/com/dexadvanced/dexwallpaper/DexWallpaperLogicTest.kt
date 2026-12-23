package com.dexadvanced.dexwallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexWallpaperLogicTest {
    @Test
    fun stretchFillsViewWithoutTranslation() {
        val t = WallpaperLogic.computeTextureTransform(1920f, 1080f, 1080f, 1920f, WallpaperScaleMode.STRETCH)
        assertEquals(1f, t.scaleX, 0.0001f)
        assertEquals(1f, t.scaleY, 0.0001f)
        assertEquals(0f, t.translateX, 0.0001f)
        assertEquals(0f, t.translateY, 0.0001f)
    }

    @Test
    fun fitLetterboxesPortraitVideoInsideLandscapeView() {
        val t = WallpaperLogic.computeTextureTransform(1600f, 900f, 900f, 1600f, WallpaperScaleMode.FIT)
        assertTrue(t.scaleX < 1f)
        assertEquals(1f, t.scaleY, 0.0001f)
        assertTrue(t.translateX > 0f)
        assertEquals(0f, t.translateY, 0.0001f)
    }

    @Test
    fun fillCropsWiderVideoInsideNarrowerView() {
        val t = WallpaperLogic.computeTextureTransform(1000f, 1000f, 2000f, 1000f, WallpaperScaleMode.FILL)
        assertEquals(2f, t.scaleX, 0.0001f)
        assertEquals(1f, t.scaleY, 0.0001f)
        assertEquals(-500f, t.translateX, 0.0001f)
        assertEquals(0f, t.translateY, 0.0001f)
    }

    @Test
    fun invalidDimensionsReturnIdentityTransform() {
        val t = WallpaperLogic.computeTextureTransform(0f, 1080f, 1920f, 1080f, WallpaperScaleMode.FILL)
        assertEquals(TransformRect(1f, 1f, 0f, 0f), t)
    }

    @Test
    fun secondaryDisplayGuardRejectsDefaultDisplay() {
        assertFalse(WallpaperLogic.shouldPlayOnDisplay(0))
        assertTrue(WallpaperLogic.shouldPlayOnDisplay(2))
        assertTrue(WallpaperLogic.shouldPlayOnDisplay(111))
    }

    @Test
    fun fpsCapAndScaleModeParsingFallbackSafely() {
        assertEquals(WallpaperFpsCap.FPS_24, WallpaperFpsCap.fromFps(24))
        assertEquals(WallpaperFpsCap.FPS_60, WallpaperFpsCap.fromFps(60))
        assertEquals(WallpaperFpsCap.FPS_30, WallpaperFpsCap.fromFps(144))
        assertEquals(WallpaperScaleMode.FIT, WallpaperScaleMode.fromKey("FIT"))
        assertEquals(WallpaperScaleMode.FILL, WallpaperScaleMode.fromKey("unknown"))
    }

    @Test
    fun extractGrantedPermissionsReadsInstallAndRuntimeSections() {
        val dump = """
            install permissions:
              android.permission.INTERNAL_SYSTEM_WINDOW: granted=true
              android.permission.SET_WALLPAPER_COMPONENT: granted=false
              android.permission.SET_WALLPAPER: granted=true
            User 0: ceDataInode=1
              runtime permissions:
                android.permission.READ_MEDIA_VIDEO: granted=true
            User 10: ceDataInode=2
              runtime permissions:
                android.permission.FAKE_OTHER_USER: granted=true
        """.trimIndent()
        val granted = DexWallpaperProbeService.extractGrantedPermissions(dump)
        assertTrue("android.permission.INTERNAL_SYSTEM_WINDOW" in granted)
        assertTrue("android.permission.SET_WALLPAPER" in granted)
        assertTrue("android.permission.READ_MEDIA_VIDEO" in granted)
        assertFalse("android.permission.SET_WALLPAPER_COMPONENT" in granted)
        assertFalse("android.permission.FAKE_OTHER_USER" in granted)
    }

    @Test
    fun filterInterestingLinesLimitsAndMatchesCaseInsensitively() {
        val src = "foo=1\nmDisplayId=2\nbar=3\nDesktopMode enabled\nmLayerStack=2"
        val out = DexWallpaperProbeService.filterInterestingLines(src, listOf("mdisplayid=", "desktop"), maxLines = 10)
        assertEquals("mDisplayId=2\nDesktopMode enabled", out)
    }

    @Test
    fun extractDexWallpaperSectionCapturesOnlyDexBlock() {
        val dump = """
            WallpaperDataManager (SYSTEM | PHONE)
              id=35
            WallpaperDataManager (SYSTEM | DEX)
              id=6
              mWpType=0
            SemWallpaperManagerService end
            after=ignored
        """.trimIndent()
        val out = DexWallpaperProbeService.extractDexWallpaperSection(dump)
        assertTrue(out.contains("id=6"))
        assertTrue(out.contains("mWpType=0"))
        assertFalse(out.contains("id=35"))
        assertFalse(out.contains("after=ignored"))
    }

    @Test
    fun managedVideoPathAcceptsOnlyModulePrefixes() {
        assertTrue(WallpaperLogic.isManagedVideoPath(WallpaperLogic.ACTIVE_VIDEO_PATH))
        assertTrue(WallpaperLogic.isManagedVideoPath(WallpaperLogic.LEGACY_POC_VIDEO_PATH))
        assertFalse(WallpaperLogic.isManagedVideoPath("/data/system/users/0/custom.mp4"))
        assertFalse(WallpaperLogic.isManagedVideoPath(null))
    }

    @Test
    fun parseActiveVideoStateReadsFieldsSafely() {
        val state = WallpaperLogic.parseActiveVideoState(
            "dexType=8|videoPath=/data/local/tmp/dexwallpaper_active.mp4|stagedExists=true|stagedSize=12345|phone=type=7",
        )
        assertEquals(8, state.dexType)
        assertEquals(WallpaperLogic.ACTIVE_VIDEO_PATH, state.videoPath)
        assertTrue(state.stagedExists)
        assertEquals(12345L, state.stagedSize)
        assertTrue(state.isManagedActive)
        assertFalse(WallpaperLogic.parseActiveVideoState("").isManagedActive)
    }

    @Test
    fun shouldAutoApplyRequiresAllPreconditions() {
        assertTrue(
            WallpaperLogic.shouldAutoApply(
                enabled = true,
                autoApply = true,
                hasVideo = true,
                dexDisplayId = 42,
                shizukuReady = true,
                alreadyActiveOnDeX = false,
            ),
        )
        assertFalse(
            WallpaperLogic.shouldAutoApply(
                enabled = true,
                autoApply = true,
                hasVideo = true,
                dexDisplayId = 0,
                shizukuReady = true,
                alreadyActiveOnDeX = false,
            ),
        )
        assertFalse(
            WallpaperLogic.shouldAutoApply(
                enabled = false,
                autoApply = true,
                hasVideo = true,
                dexDisplayId = 42,
                shizukuReady = true,
                alreadyActiveOnDeX = false,
            ),
        )
        assertFalse(
            WallpaperLogic.shouldAutoApply(
                enabled = true,
                autoApply = true,
                hasVideo = true,
                dexDisplayId = 42,
                shizukuReady = true,
                alreadyActiveOnDeX = true,
            ),
        )
    }

    @Test
    fun encodedDimensionsMatchAspectAndAlignTo8() {
        val (w, h) = WallpaperLogic.computeEncodedDimensions(2560, 1440)
        assertEquals(0, w % 8)
        assertEquals(0, h % 8)
        assertEquals(1920, w)
        assertEquals(1080, h)
        val (uw, uh) = WallpaperLogic.computeEncodedDimensions(1920, 1080)
        assertEquals(1920, uw)
        assertEquals(1080, uh)
    }

    @Test
    fun quadScaleHandlesFitStretchAndRotation() {
        val (fitX, fitY) = WallpaperLogic.computeQuadScale(1080, 1920, 0, 1920, 1080, WallpaperScaleMode.FIT)
        assertTrue(fitX < 0.35f && fitX > 0.30f)
        assertEquals(1f, fitY, 0.0001f)

        val (rotX, rotY) = WallpaperLogic.computeQuadScale(1920, 1080, 90, 1920, 1080, WallpaperScaleMode.FIT)
        assertEquals(fitX, rotX, 0.0001f)
        assertEquals(fitY, rotY, 0.0001f)

        val (strX, strY) = WallpaperLogic.computeQuadScale(1080, 1920, 0, 1920, 1080, WallpaperScaleMode.STRETCH)
        assertEquals(1f, strX, 0.0001f)
        assertEquals(1f, strY, 0.0001f)

        val (fillX, fillY) = WallpaperLogic.computeQuadScale(1080, 1920, 0, 1920, 1080, WallpaperScaleMode.FILL)
        assertEquals(1f, fillX, 0.0001f)
        assertTrue(fillY > 3f)
    }

    @Test
    fun slideshowHelpersHandleModeEasingSamplingAndSignature() {
        assertEquals(WallpaperMediaMode.IMAGES, WallpaperMediaMode.fromKey("images"))
        assertEquals(WallpaperMediaMode.VIDEO, WallpaperMediaMode.fromKey("invalid"))
        assertEquals(0f, WallpaperLogic.smoothstep(-1f), 0.0001f)
        assertEquals(0.5f, WallpaperLogic.smoothstep(0.5f), 0.0001f)
        assertEquals(1f, WallpaperLogic.smoothstep(2f), 0.0001f)
        assertEquals(1, WallpaperLogic.computeSampleSize(1920, 1080, 2048))
        assertEquals(4, WallpaperLogic.computeSampleSize(12000, 9000, 2048))
        assertEquals(10, WallpaperLogic.normalizeSlideInterval(99))
        assertEquals(15, WallpaperLogic.normalizeSlideInterval(15))

        val sigA = WallpaperLogic.slideshowCacheSignature(listOf("u1", "u2"), WallpaperScaleMode.FIT, 10, "2560x1440")
        val sigB = WallpaperLogic.slideshowCacheSignature(listOf("u1", "u2"), WallpaperScaleMode.FIT, 10, "2560x1440")
        val sigC = WallpaperLogic.slideshowCacheSignature(listOf("u1", "u2"), WallpaperScaleMode.FILL, 10, "2560x1440")
        assertEquals(sigA, sigB)
        assertFalse(sigA == sigC)
    }

    @Test
    fun freezeDiagnosticsExtractsLayerSummarizesLatencyAndFormatsDiff() {
        val sfList = """
            RequestedLayerState{Wallpaper BBQ wrapper 7_phone|systemlock#100 parentId=7}
            RequestedLayerState{Wallpaper BBQ wrapper 9_desktop|system#24850 parentId=24849}
        """.trimIndent()
        assertEquals(
            "Wallpaper BBQ wrapper 9_desktop|system#24850",
            FreezeDiagnostics.extractWallpaperLayerName(sfList),
        )

        val latency = """
            16666666
            1000000 1005000 1002000
            2000000 9223372036854775807 2001000
            3000000 3005000 3002000
        """.trimIndent()
        val (valid, lastNs) = FreezeDiagnostics.summarizeLatency(latency)
        assertEquals(2, valid)
        assertEquals("3005000", lastNs)

        val base = FreezeSnapshot(
            timestamp = "2026-12-23 20:00:00.000",
            elapsedRealtimeMs = 10_000L,
            uptimeMs = 8_000L,
            dexDisplayId = 46,
            dexType = 8,
            videoPath = WallpaperLogic.ACTIVE_VIDEO_PATH,
            wakefulness = "Awake",
            display0State = "ON",
            dexDisplayState = "ON",
            sfLastPresentNs = "3005000",
            sfValidFrames = 2,
        )
        val report = "${FreezeDiagnostics.META_BEGIN}\n${FreezeDiagnostics.serializeSnapshot(base)}\n${FreezeDiagnostics.META_END}"
        val parsed = FreezeDiagnostics.parseSnapshotFromReport(report)!!
        assertEquals(base, parsed)

        val after = base.copy(
            timestamp = "2026-12-23 20:05:05.000",
            elapsedRealtimeMs = 315_000L,
            uptimeMs = 200_000L,
            wakefulness = "Asleep",
            display0State = "OFF",
            sfLastPresentNs = "3005000",
        )
        val diff = FreezeDiagnostics.formatDiff(parsed, after)
        assertTrue(diff.contains("+305.0s"))
        assertTrue(diff.contains("power.wakefulness: Awake -> Asleep  [CHANGED]"))
        assertTrue(diff.contains("display0.state: ON -> OFF  [CHANGED]"))
        assertTrue(diff.contains("NO new frame timestamp"))
    }

    @Test
    fun probeHelpersExtractPowerDisplayAndFilterLogcat() {
        val powerDump = """
            mWakefulness=Awake
            mInteractive=true
            mLastUserActivityTime=123456 (5000 ms ago)
            Display Power: displayId=46 state=ON
        """.trimIndent()
        assertEquals("Awake", FreezeDiagnostics.extractKeyValue(powerDump, "mWakefulness"))
        assertTrue(DexWallpaperProbeService.extractDexDisplayPowerState(powerDump, 46).contains("displayId=46"))

        val logcat = """
            12-23 20:00:01.000 I/Unrelated(100): hello world
            12-23 20:00:02.000 D/ImageWallpaper(200): video paused on timeout
            12-23 20:00:03.000 W/CCodec(300): buffer error
        """.trimIndent()
        val filtered = DexWallpaperProbeService.filterFreezeLogcat(logcat, maxLines = 10)
        assertFalse(filtered.contains("Unrelated"))
        assertTrue(filtered.contains("ImageWallpaper"))
        assertTrue(filtered.contains("CCodec"))
    }

    @Test
    fun guardHelpersParseOneUiDisplayStateAndEnforceRecoveryLimits() {
        val dump = """
            mDisplayId=0
            mBaseDisplayInfo=DisplayInfo{"Màn hình tích hợp", displayId 0, displayGroupId 0, real 1080 x 2340, state OFF, committedState OFF, type INTERNAL}
            mDisplayId=77
            mBaseDisplayInfo=DisplayInfo{"Q27G40ZE", displayId 77, displayGroupId 2, real 2560 x 1440, state ON, committedState ON, type EXTERNAL}
        """.trimIndent()
        assertEquals("OFF", FreezeDiagnostics.extractDisplayState(dump, 0))
        assertEquals("ON", FreezeDiagnostics.extractDisplayState(dump, 77))
        assertEquals("", FreezeDiagnostics.extractDisplayState(dump, 99))

        assertTrue(FreezeDiagnostics.isStallDetected("100", 0, "none"))
        assertTrue(FreezeDiagnostics.isStallDetected("100", 12, "100"))
        assertFalse(FreezeDiagnostics.isStallDetected("100", 12, "150"))
        assertFalse(FreezeDiagnostics.isStallDetected("", 12, "150"))

        assertFalse(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 1, nowMs = 100_000L, lastRecoveryMs = 0L, consecutiveUnconfirmedRecoveries = 0))
        assertTrue(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 100_000L, lastRecoveryMs = 0L, consecutiveUnconfirmedRecoveries = 0))
        assertFalse(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 130_000L, lastRecoveryMs = 100_000L, consecutiveUnconfirmedRecoveries = 0))
        assertTrue(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 165_000L, lastRecoveryMs = 100_000L, consecutiveUnconfirmedRecoveries = 1))
        assertFalse(FreezeDiagnostics.shouldTriggerRecovery(stallCount = 2, nowMs = 300_000L, lastRecoveryMs = 100_000L, consecutiveUnconfirmedRecoveries = 2))
    }

    @Test
    fun extractLayerStrictlySkipsDesktopLockAndCompactsImageWallpaperDump() {
        val sfList = """
            RequestedLayerState{Wallpaper BBQ wrapper 7_phone|systemlock#24144 parentId=24143}
            RequestedLayerState{Wallpaper BBQ wrapper 10_desktop|lock#33423 parentId=33422}
            RequestedLayerState{Wallpaper BBQ wrapper 9_desktop|system#36387 parentId=36386}
        """.trimIndent()
        assertEquals(
            "Wallpaper BBQ wrapper 9_desktop|system#36387",
            FreezeDiagnostics.extractWallpaperLayerName(sfList),
        )

        val iwDump = """
            SERVICE com.android.systemui/.wallpapers.ImageWallpaper 8ff6cc5 pid=4373 user=0
              Engine com.android.systemui.wallpapers.ImageWallpaper${'$'}IntegratedEngine@41d1b79:
                mDisplay=Display id 77: DisplayInfo{"Q27G40ZE", displayId 77, supportedModes [{id=1155, huge}], state ON, committedState ON}
                mConfiguration={huge config blob}
                Engine=com.android.systemui.wallpaper.engines.video.VideoEngine@abc
        """.trimIndent()
        assertEquals(4373, FreezeDiagnostics.extractServicePid(iwDump))
        val compacted = FreezeDiagnostics.compactImageWallpaperDump(iwDump)
        assertFalse(compacted.contains("supportedModes"))
        assertFalse(compacted.contains("huge config blob"))
        assertTrue(compacted.contains("state ON, committedState ON"))
        assertTrue(compacted.contains("VideoEngine@abc"))
    }

    @Test
    fun sysuiLogcatSilencedTagsSuppressesKnownSpam() {
        val tags = DexWallpaperGuardService.SYSUI_LOGCAT_SILENCED_TAGS
        assertTrue(tags.contains("CCodecConfig"))
        assertTrue(tags.contains("RecentTasksController"))
        assertFalse(tags.contains("WallpaperManagerService"))
        assertFalse(tags.contains("ImageWallpaper"))
        assertFalse(tags.contains("MediaPlayer"))
    }
}
