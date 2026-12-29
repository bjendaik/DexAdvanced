package com.dexadvanced.cursorfx

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorFxDev3Test {

    // ---- 1. Contextual Cursor Role Registry (Android 1000..1022 + Samsung OEM 10100..10127) ----

    @Test
    fun roleRegistryMapsAllAndroidStandardTypesCorrectly() {
        val expected = mapOf(
            1000 to CursorRole.NORMAL,
            1001 to CursorRole.CONTEXT_MENU,
            1002 to CursorRole.LINK,
            1003 to CursorRole.HELP,
            1004 to CursorRole.BUSY,
            1006 to CursorRole.CELL,
            1007 to CursorRole.PRECISION,
            1008 to CursorRole.TEXT,
            1009 to CursorRole.VERTICAL_TEXT,
            1010 to CursorRole.ALIAS,
            1011 to CursorRole.COPY,
            1012 to CursorRole.UNAVAILABLE,
            1013 to CursorRole.MOVE,
            1014 to CursorRole.RESIZE_EW,
            1015 to CursorRole.RESIZE_NS,
            1016 to CursorRole.RESIZE_NESW,
            1017 to CursorRole.RESIZE_NWSE,
            1018 to CursorRole.ZOOM_IN,
            1019 to CursorRole.ZOOM_OUT,
            1020 to CursorRole.GRAB,
            1021 to CursorRole.GRABBING,
            1022 to CursorRole.HANDWRITING,
        )
        for ((typeId, role) in expected) {
            val res = CursorRoleRegistry.resolve(typeId)
            assertTrue("Expected Mapped for $typeId", res is CursorRoleRegistry.RoleResolution.Mapped)
            assertEquals("Wrong role for $typeId", role, (res as CursorRoleRegistry.RoleResolution.Mapped).role)
        }
    }

    @Test
    fun roleRegistryHandlesSpecialHiddenAndSamsungOemTypesSafely() {
        // Hidden types respected by default
        assertTrue(CursorRoleRegistry.resolve(0) is CursorRoleRegistry.RoleResolution.Hidden)
        assertTrue(CursorRoleRegistry.resolve(10119) is CursorRoleRegistry.RoleResolution.Hidden)

        // TYPE_NOT_SPECIFIED (1) falls back cleanly to NORMAL
        val notSpec = CursorRoleRegistry.resolve(1) as CursorRoleRegistry.RoleResolution.Mapped
        assertEquals(CursorRole.NORMAL, notSpec.role)

        // TYPE_CUSTOM (-1) flagged explicitly as custom app icon
        val custom = CursorRoleRegistry.resolve(-1) as CursorRoleRegistry.RoleResolution.Mapped
        assertTrue(custom.isCustomAppIcon)

        // Samsung Move (10105) shares MOVE role with Android All Scroll (1013)
        val semMove = CursorRoleRegistry.resolve(10105) as CursorRoleRegistry.RoleResolution.Mapped
        assertEquals(CursorRole.MOVE, semMove.role)
        assertTrue(semMove.isOem)
        assertFalse(semMove.isUnverifiedOemFallback)

        // Samsung Knox Desktop Default (10121) -> NORMAL
        val knoxDef = CursorRoleRegistry.resolve(10121) as CursorRoleRegistry.RoleResolution.Mapped
        assertEquals(CursorRole.NORMAL, knoxDef.role)

        // Unverified Samsung OEM resize IDs (e.g. 10106, 10122) do NOT guess fixed direction
        val unverified = CursorRoleRegistry.resolve(10122) as CursorRoleRegistry.RoleResolution.Mapped
        assertEquals(CursorRole.NORMAL, unverified.role)
        assertTrue(unverified.isUnverifiedOemFallback)

        // Manual OEM override takes priority cleanly
        val overridden = CursorRoleRegistry.resolve(10122, oemOverrides = mapOf(10122 to CursorRole.RESIZE_EW))
            as CursorRoleRegistry.RoleResolution.Mapped
        assertEquals(CursorRole.RESIZE_EW, overridden.role)
        assertEquals("manual_override", overridden.source)
    }

    // ---- 2. Coordinate Mapping (2560x1440 DeX, corners, origin offset, physical rotation) ----

    @Test
    fun coordinateMapperMapsLogicalCornersAndHotspotAccurately() {
        val dexGeom = CursorCoordinateMapper.DisplayGeometry(
            displayId = 12,
            logicalWidth = 2560,
            logicalHeight = 1440,
            physicalWidth = 2560,
            physicalHeight = 1440,
            rotation = 0,
            densityDpi = 213,
            refreshRateHz = 60f,
        )
        val tl = CursorCoordinateMapper.mapToOverlay(0f, 0f, CursorCoordinateMapper.CoordinateSpace.LOGICAL, dexGeom, hotspotX = 6f, hotspotY = 6f)
        assertEquals(0f, tl.localX, 0.001f)
        assertEquals(0f, tl.localY, 0.001f)
        assertEquals(-6f, tl.drawLeft, 0.001f)
        assertEquals(-6f, tl.drawTop, 0.001f)

        val br = CursorCoordinateMapper.mapToOverlay(2560f, 1440f, CursorCoordinateMapper.CoordinateSpace.LOGICAL, dexGeom, hotspotX = 12f, hotspotY = 10f)
        assertEquals(2560f, br.localX, 0.001f)
        assertEquals(1440f, br.localY, 0.001f)
        assertEquals(2548f, br.drawLeft, 0.001f)
        assertEquals(1430f, br.drawTop, 0.001f)

        // Non-zero overlay origin offset subtracts window origin accurately
        val shiftedGeom = dexGeom.copy(overlayOriginX = 40, overlayOriginY = 20, overlayWidth = 2520, overlayHeight = 1420)
        val mid = CursorCoordinateMapper.mapToOverlay(1000f, 500f, CursorCoordinateMapper.CoordinateSpace.LOGICAL, shiftedGeom, hotspotX = 5f, hotspotY = 5f)
        assertEquals(960f, mid.localX, 0.001f)
        assertEquals(480f, mid.localY, 0.001f)
        assertEquals(955f, mid.drawLeft, 0.001f)
        assertEquals(475f, mid.drawTop, 0.001f)
    }

    @Test
    fun coordinateMapperHandlesPhysicalDisplayRotation() {
        val rot90 = CursorCoordinateMapper.DisplayGeometry(
            displayId = 14,
            logicalWidth = 1440,
            logicalHeight = 2560,
            physicalWidth = 2560,
            physicalHeight = 1440,
            rotation = 1, // ROTATION_90
            densityDpi = 213,
            refreshRateHz = 60f,
        )
        // Physical (0, 0) under ROTATION_90 -> logical (0, 2560)
        val p = CursorCoordinateMapper.mapToOverlay(0f, 0f, CursorCoordinateMapper.CoordinateSpace.PHYSICAL, rot90)
        assertEquals(0f, p.localX, 0.1f)
        assertEquals(2560f, p.localY, 0.1f)
    }

    // ---- 3. Performance Metrics & Adaptive Sampling Policy ----

    @Test
    fun perfMetricsComputesPercentilesAndAdaptiveBackoff() {
        val m = CursorPerfMetrics(windowSize = 32)
        var tNs = 1_000_000_000L
        for (i in 1..20) {
            // Binder RTTs from 0.1ms to 2.0ms
            m.recordSample(binderRttNanos = i * 100_000L, nowNs = tNs)
            m.recordRenderFrame(sampleAgeNanos = i * 200_000L, droppedFrame = (i == 20), effectSkipped = (i == 20), particleCount = 12, nowNs = tNs)
            tNs += 16_000_000L
        }
        val snap = m.snapshot()
        assertTrue("Expected binder p50 around 1.0ms, got ${snap.binderRttP50Ms}", snap.binderRttP50Ms in 0.8f..1.2f)
        assertTrue("Expected binder p95 >= p50", snap.binderRttP95Ms >= snap.binderRttP50Ms)
        assertTrue("Expected sample age p95 >= p50", snap.sampleAgeP95Ms >= snap.sampleAgeP50Ms)
        assertEquals(1L, snap.droppedFrames)
        assertEquals(1L, snap.effectFramesSkipped)
        assertEquals(12, snap.particleCount)

        // Active 120Hz with fast Binder (0.4ms) -> ~8.33ms period
        val fastPeriod = CursorPerfMetrics.computeAdaptiveSamplePeriodNs(120, 120f, binderP95Ms = 0.4f, idleMs = 0L)
        assertTrue(fastPeriod in 8_000_000L..9_000_000L)

        // Congested Binder (8ms p95) -> backs off safely to >= 20ms so Binder is never saturated
        val backedOff = CursorPerfMetrics.computeAdaptiveSamplePeriodNs(120, 120f, binderP95Ms = 8.0f, idleMs = 0L)
        assertTrue("Expected backoff >= 20ms, got $backedOff", backedOff >= 20_000_000L)

        // Warm idle (>1.2s) -> ~33ms (30Hz, NOT DEV.2's 120ms wakeup spike)
        val warmIdle = CursorPerfMetrics.computeAdaptiveSamplePeriodNs(60, 60f, binderP95Ms = 0.5f, idleMs = 2_000L)
        assertEquals(33_333_333L, warmIdle)
    }

    // ---- 4. Lifecycle Defaults & Backward-Compatible DEV.2 -> DEV.3 Persistence ----

    @Test
    fun fullOverlayModeIsNeverEnabledByDefaultAndDev2StoreMigratesCleanly() {
        val defaultSettings = CursorFxSettings()
        assertEquals(RenderingMode.NATIVE, defaultSettings.renderingMode)
        assertEquals(RenderBackend.HARDWARE_VIEW, defaultSettings.renderBackend)
        assertEquals(CursorCoordinateMapper.CoordinateSpace.LOGICAL, defaultSettings.coordinateSpace)

        // Simulate a DEV.2 JSON settings object without DEV.3 fields
        val legacyDev2Json = JSONObject()
            .put("enabled", true)
            .put("autoApplyOnDexConnect", true)
            .put("restoreOnDisconnect", true)
            .put("defaultProfileId", "prof_a")
            .put("activeProfileId", "prof_a")
        val migrated = CursorFxSettings.fromJson(legacyDev2Json)
        assertEquals(RenderingMode.NATIVE, migrated.renderingMode)
        assertEquals(true, migrated.autoApplyOnDexConnect)

        // Round-trip profile with OEM overrides and per-slot scaling
        val profile = CursorProfile(
            id = "prof_dev3",
            name = "DeX Pro",
            oemRoleOverrides = mapOf(10122 to CursorRole.RESIZE_EW, 10123 to CursorRole.RESIZE_NS),
            schemeSlots = mapOf(
                CursorRole.TEXT to SchemeSlotEntry(
                    role = CursorRole.TEXT,
                    assetFile = "text_1234.cur",
                    format = "cur",
                    sizeScale = 1.25f,
                    animateInOverlay = false,
                ),
            ),
            effect = MotionEffectConfig(enabled = true, type = MotionEffectType.RAINBOW, quality = EffectQualityMode.LOW_OVERHEAD),
        )
        val restored = CursorProfile.fromJson(profile.toJson())!!
        assertEquals(CursorRole.RESIZE_EW, restored.oemRoleOverrides[10122])
        assertEquals(CursorRole.RESIZE_NS, restored.oemRoleOverrides[10123])
        assertEquals(1.25f, restored.schemeSlots[CursorRole.TEXT]!!.sizeScale, 0.001f)
        assertFalse(restored.schemeSlots[CursorRole.TEXT]!!.animateInOverlay)
        assertEquals(EffectQualityMode.LOW_OVERHEAD, restored.effect.quality)
    }
}
