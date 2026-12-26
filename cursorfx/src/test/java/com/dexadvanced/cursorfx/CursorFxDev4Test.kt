package com.dexadvanced.cursorfx

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorFxDev4Test {

    // ---- 1. Coordinate Engine & Bug A Regression Tests ----

    @Test
    fun taskbarInsetOverlayNeverSquishesLogicalCoordinates() {
        // Reproduce DEV.3 Bug A scenario: display is 2560x1440, overlay window was shrunk above a 72px taskbar
        // (overlayHeight = 1368, overlayOriginY = 0). Logical coordinates MUST map 1:1 with scaleY = 1.0!
        val geom = CursorCoordinateMapper.DisplayGeometry(
            displayId = 12,
            logicalWidth = 2560,
            logicalHeight = 1440,
            physicalWidth = 2560,
            physicalHeight = 1440,
            rotation = 0,
            densityDpi = 149,
            refreshRateHz = 60f,
            overlayOriginX = 0,
            overlayOriginY = 0,
            overlayWidth = 2560,
            overlayHeight = 1368,
            navBarInsets = CursorCoordinateMapper.InsetsRect(bottom = 72),
        )
        val transform = CursorCoordinateMapper.prepare(CursorCoordinateMapper.CoordinateSpace.LOGICAL, geom)
        assertEquals(1f, transform.scaleX, 0.0001f)
        assertEquals(1f, transform.scaleY, 0.0001f)

        val mid = transform.map(1280f, 720f, hotspotX = 6f, hotspotY = 6f)
        assertEquals(1280f, mid.localX, 0.001f)
        assertEquals(720f, mid.localY, 0.001f) // In DEV.3 this was wrongly squished to 684.0!
        assertEquals(1274f, mid.drawLeft, 0.001f)
        assertEquals(714f, mid.drawTop, 0.001f)
        assertTrue(mid.inDisplayBounds)
    }

    @Test
    fun ninePointScreenMappingAndTopologyDpScaleAreExact() {
        val geom = CursorCoordinateMapper.DisplayGeometry(
            displayId = 15,
            logicalWidth = 2560,
            logicalHeight = 1440,
            physicalWidth = 2560,
            physicalHeight = 1440,
            rotation = 0,
            densityDpi = 149,
            refreshRateHz = 60f,
        )
        val logicalTransform = CursorCoordinateMapper.prepare(CursorCoordinateMapper.CoordinateSpace.LOGICAL, geom)
        val xs = listOf(0f, 1280f, 2560f)
        val ys = listOf(0f, 720f, 1440f)
        for (x in xs) {
            for (y in ys) {
                val p = logicalTransform.map(x, y, hotspotX = 8f, hotspotY = 4f)
                assertEquals(x, p.localX, 0.01f)
                assertEquals(y, p.localY, 0.01f)
                assertEquals(x - 8f, p.drawLeft, 0.01f)
                assertEquals(y - 4f, p.drawTop, 0.01f)
                assertTrue(p.inDisplayBounds)
            }
        }

        // Dynamic TOPOLOGY_DP scale derived strictly from densityDpi / 160f (zero hardcoded ratios)
        val dpTransform = CursorCoordinateMapper.prepare(CursorCoordinateMapper.CoordinateSpace.TOPOLOGY_DP, geom)
        val expectedDensity = 149f / 160f
        assertEquals(expectedDensity, dpTransform.scaleX, 0.0001f)
        assertEquals(expectedDensity, dpTransform.scaleY, 0.0001f)
        val rawDpRightEdge = 2560f / expectedDensity
        val rawDpBottomEdge = 1440f / expectedDensity
        val br = dpTransform.map(rawDpRightEdge, rawDpBottomEdge)
        assertEquals(2560f, br.localX, 0.05f)
        assertEquals(1440f, br.localY, 0.05f)

        // Coordinates outside display bounds are flagged accurately
        val outside = logicalTransform.map(-50f, 200f)
        assertFalse(outside.inDisplayBounds)
    }

    @Test
    fun unifiedHotspotScalesProportionallyWithoutDoubleSubtraction() {
        // Arrow tip at (4, 3) on 32x32 source scaled to 64x64 and 96x96
        val h64 = CursorCoordinateMapper.UnifiedHotspot.create(32, 32, 4f, 3f, 64, 64)
        assertEquals(8f, h64.scaledHotspotX, 0.001f)
        assertEquals(6f, h64.scaledHotspotY, 0.001f)

        val h96 = CursorCoordinateMapper.UnifiedHotspot.create(32, 32, 4f, 3f, 96, 96)
        assertEquals(12f, h96.scaledHotspotX, 0.001f)
        assertEquals(9f, h96.scaledHotspotY, 0.001f)

        // Crosshair center (16, 16) on 32x32 -> exact (32, 32) on 64x64
        val cross = CursorCoordinateMapper.UnifiedHotspot.create(32, 32, 16f, 16f, 64, 64)
        assertEquals(32f, cross.scaledHotspotX, 0.001f)
        assertEquals(32f, cross.scaledHotspotY, 0.001f)

        // Single subtraction at final render step
        val geom = CursorCoordinateMapper.DisplayGeometry(10, 1920, 1080, 1920, 1080, 0, 160, 60f)
        val mapped = CursorCoordinateMapper.mapToOverlay(500f, 400f, CursorCoordinateMapper.CoordinateSpace.LOGICAL, geom, cross.scaledHotspotX, cross.scaledHotspotY)
        assertEquals(468f, mapped.drawLeft, 0.001f)
        assertEquals(368f, mapped.drawTop, 0.001f)
    }

    // ---- 2. Taskbar Coverage & Auto System Region Native Fallback Policy ----

    @Test
    fun taskbarRegionFallbackUsesTransitionOnlyBinderCallsAndHysteresis() {
        val geom = CursorCoordinateMapper.DisplayGeometry(
            displayId = 12,
            logicalWidth = 2560,
            logicalHeight = 1440,
            physicalWidth = 2560,
            physicalHeight = 1440,
            rotation = 0,
            densityDpi = 149,
            refreshRateHz = 60f,
            navBarInsets = CursorCoordinateMapper.InsetsRect(bottom = 72), // Taskbar y = [1368..1440]
        )
        val policy = TaskbarRegionFallbackPolicy(hysteresisPx = 4f)
        policy.reset(nativeInitiallyHidden = true)

        // 1. Inside desktop area -> overlay active, NO redundant Binder call
        val d1 = policy.evaluate(1000f, 800f, true, geom, autoFallbackEnabled = true, rendererHealthy = true)
        assertEquals(TaskbarRegionFallbackPolicy.RegionState.OVERLAY_ACTIVE, d1.regionState)
        assertTrue(d1.drawOverlayHead)
        assertNull(d1.binderHideChange)

        // 2. Enter taskbar (y=1380 >= 1368) -> suppress overlay head + ONE transition call forceHideCursor(false)
        val d2 = policy.evaluate(1000f, 1380f, true, geom, autoFallbackEnabled = true, rendererHealthy = true)
        assertEquals(TaskbarRegionFallbackPolicy.RegionState.TASKBAR_NATIVE_FALLBACK, d2.regionState)
        assertFalse(d2.drawOverlayHead)
        assertEquals(false, d2.binderHideChange)
        policy.commitBinderHideState(false)

        // 3. Moving around inside taskbar -> ZERO further Binder calls
        val d3 = policy.evaluate(1200f, 1410f, true, geom, autoFallbackEnabled = true, rendererHealthy = true)
        assertFalse(d3.drawOverlayHead)
        assertNull(d3.binderHideChange)

        // 4. Hovering 2px above taskbar top edge (y=1366, inside 4px hysteresis band) -> stays in fallback (no flicker!)
        val d4 = policy.evaluate(1200f, 1366f, true, geom, autoFallbackEnabled = true, rendererHealthy = true)
        assertEquals(TaskbarRegionFallbackPolicy.RegionState.TASKBAR_NATIVE_FALLBACK, d4.regionState)
        assertFalse(d4.drawOverlayHead)
        assertNull(d4.binderHideChange)

        // 5. Move clearly above taskbar (y=1360) with healthy renderer -> ONE transition call forceHideCursor(true)
        val d5 = policy.evaluate(1200f, 1360f, true, geom, autoFallbackEnabled = true, rendererHealthy = true)
        assertEquals(TaskbarRegionFallbackPolicy.RegionState.OVERLAY_ACTIVE, d5.regionState)
        assertTrue(d5.drawOverlayHead)
        assertEquals(true, d5.binderHideChange)
        policy.commitBinderHideState(true)

        // 6. Auto-hide taskbar disappears (navBarInsets.bottom = 0) -> full screen with zero fallback interruption
        val autoHiddenGeom = geom.copy(navBarInsets = CursorCoordinateMapper.InsetsRect(bottom = 0))
        val d6 = policy.evaluate(1200f, 1435f, true, autoHiddenGeom, autoFallbackEnabled = true, rendererHealthy = true)
        assertEquals(TaskbarRegionFallbackPolicy.RegionState.FULL_SCREEN_NO_INSET, d6.regionState)
        assertTrue(d6.drawOverlayHead)
        assertNull(d6.binderHideChange)
    }

    @Test
    fun taskbarPolicyRevealsNativeCursorWhenLeavingDexDisplayOrRendererUnhealthy() {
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
        val policy = TaskbarRegionFallbackPolicy()
        policy.reset(nativeInitiallyHidden = true)

        // Cursor moved off DeX display (e.g. onto phone screen) -> immediately show native cursor!
        val offDisplay = policy.evaluate(-10f, 500f, inDisplayBounds = false, geom, autoFallbackEnabled = true, rendererHealthy = true)
        assertEquals(TaskbarRegionFallbackPolicy.RegionState.OUTSIDE_DISPLAY_FALLBACK, offDisplay.regionState)
        assertFalse(offDisplay.drawOverlayHead)
        assertEquals(false, offDisplay.binderHideChange)
        policy.commitBinderHideState(false)

        // Return to DeX display while renderer is NOT healthy -> refuse to re-hide native cursor!
        val unhealthyReturn = policy.evaluate(500f, 500f, inDisplayBounds = true, geom, autoFallbackEnabled = true, rendererHealthy = false)
        assertFalse(unhealthyReturn.drawOverlayHead)
        assertFalse(unhealthyReturn.desiredNativeHidden)
        assertNull(unhealthyReturn.binderHideChange)
    }

    // ---- 3. Samsung Compatibility Engine & Safe Backend Selection (A / B / C / D) ----

    @Test
    fun compatibilityEngineNeverClaimsSupportedFromReflectionOnlyAndSelectsBackendsSafely() {
        // Case 1: Reflection-only MultiControl signature (not yet runtime-verified) -> PARTIALLY_SUPPORTED, NOT SUPPORTED!
        val probeJson = JSONObject()
            .put("uid", 2000)
            .put("manufacturer", "samsung")
            .put("model", "SM-S928B")
            .put("android", "17")
            .put("sdk", 37)
            .put("oneui", "180000")
            .put("fingerprint", "samsung/e3qxxx/e3q:17/FP1/test")
            .put("inputBinderAlive", true)
            .put("nativeBitmap", "verified_api")
            .put("nativeBitmapRuntimeVerified", false)
            .put("logicalPosMethod", true)
            .put("logicalPosLive", true)
            .put("physicalPosMethod", true)
            .put("physicalPosLive", true)
            .put("pointerTypeMethod", true)
            .put("pointerTypeLive", true)
            .put("listenerMethod", true)
            .put("listenerActive", false)
            .put("listenerCallbacks", 0)
            .put("multiControlService", true)
            .put("multiControlDescriptorOk", true)
            .put("forceHideMethod", true)
            .put("forceHideRuntimeVerified", false)
            .put("multiControlConflict", "idle")
            .put("watchdogSupported", true)

        val profileA = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = true, code = "CAPABILITIES_FULL", detail = probeJson.toString()),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
        )
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED, profileA.forceHideCursor)
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED, profileA.nativeBitmap)
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.SUPPORTED, profileA.logicalCursorPos)
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED, profileA.pointerIconListener)

        val selA = CursorCompatibilityEngine.selectBackend(profileA, "auto")
        assertEquals(CursorCompatibilityEngine.CursorBackend.FULL_CURSOR_OVERLAY, selA.selected)

        // Case 2: Firmware without MultiControl -> automatically selects Backend B (Native Bitmap + Effects)
        // and blocks unsafe manual override to Backend A!
        val noMcJson = JSONObject(probeJson.toString())
            .put("multiControlService", false)
            .put("forceHideMethod", false)
        val profileB = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = true, code = "CAPABILITIES_NATIVE_ONLY", detail = noMcJson.toString()),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
        )
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.UNSUPPORTED, profileB.forceHideCursor)
        val selBAuto = CursorCompatibilityEngine.selectBackend(profileB, "auto")
        assertEquals(CursorCompatibilityEngine.CursorBackend.NATIVE_BITMAP_EFFECTS, selBAuto.selected)

        val selBForcedA = CursorCompatibilityEngine.selectBackend(profileB, CursorCompatibilityEngine.CursorBackend.FULL_CURSOR_OVERLAY.key)
        assertEquals(CursorCompatibilityEngine.CursorBackend.NATIVE_BITMAP_EFFECTS, selBForcedA.selected)
        assertFalse(selBForcedA.manualOverrideApplied)
        assertTrue(selBForcedA.blockedReason.contains("MultiControl", ignoreCase = true))

        // Case 3: Native Bitmap unsupported + MultiControl unsupported, but coords + overlay work -> Backend C (Effects Only)
        val effectsOnlyJson = JSONObject(noMcJson.toString()).put("nativeBitmap", "unsupported")
        val profileC = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = true, code = "CAPABILITIES_NATIVE_ONLY", detail = effectsOnlyJson.toString()),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
        )
        assertEquals(CursorCompatibilityEngine.CursorBackend.EFFECTS_ONLY, CursorCompatibilityEngine.selectBackend(profileC, "auto").selected)

        // Case 4: SecurityException or Shizuku unavailable -> FAILED / UNSUPPORTED -> Backend D (Unsupported)
        val secProfile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = false, code = "SECURITY_EXCEPTION", detail = "Denied"),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
        )
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.FAILED, secProfile.nativeBitmap)
        assertEquals(CursorCompatibilityEngine.CursorBackend.UNSUPPORTED, CursorCompatibilityEngine.selectBackend(secProfile, "auto").selected)

        val noShizukuProfile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = false, code = "SHIZUKU_NOT_READY", detail = "Not ready"),
            shizukuAvailable = false,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
        )
        assertEquals(CursorCompatibilityEngine.CursorBackend.UNSUPPORTED, CursorCompatibilityEngine.selectBackend(noShizukuProfile, "auto").selected)

        // Case 5: Fingerprint cache invalidation after OS/One UI update
        assertTrue(CursorCompatibilityEngine.isCacheValidForFingerprint(profileA, "samsung/e3qxxx/e3q:17/FP1/test"))
        assertFalse(CursorCompatibilityEngine.isCacheValidForFingerprint(profileA, "samsung/e3qxxx/e3q:17/FP2/updated"))
    }

    // ---- 4. DEV.3 -> DEV.4 Backward-Compatible Settings Migration ----

    @Test
    fun dev3SettingsMigrateCleanlyToDev4WithSafeDefaults() {
        val dev3Json = JSONObject()
            .put("enabled", false)
            .put("autoApplyOnDexConnect", true)
            .put("restoreOnDisconnect", true)
            .put("renderingMode", "native")
            .put("renderBackend", "hardware_view")
            .put("coordinateSpace", "logical")
            .put("samplingTargetHz", 60)

        val migrated = CursorFxSettings.fromJson(dev3Json)
        assertEquals(RenderingMode.NATIVE, migrated.renderingMode)
        assertTrue(migrated.autoSystemRegionFallback)
        assertFalse(migrated.calibrationDebugEnabled)
        assertEquals("auto", migrated.manualBackendPreference)

        val roundTrip = CursorFxSettings.fromJson(
            migrated.copy(
                coordinateSpace = CursorCoordinateMapper.CoordinateSpace.TOPOLOGY_DP,
                autoSystemRegionFallback = false,
                calibrationDebugEnabled = true,
                manualBackendPreference = CursorCompatibilityEngine.CursorBackend.NATIVE_BITMAP_EFFECTS.key,
            ).toJson(),
        )
        assertEquals(CursorCoordinateMapper.CoordinateSpace.TOPOLOGY_DP, roundTrip.coordinateSpace)
        assertFalse(roundTrip.autoSystemRegionFallback)
        assertTrue(roundTrip.calibrationDebugEnabled)
        assertEquals(CursorCompatibilityEngine.CursorBackend.NATIVE_BITMAP_EFFECTS.key, roundTrip.manualBackendPreference)
    }
}
