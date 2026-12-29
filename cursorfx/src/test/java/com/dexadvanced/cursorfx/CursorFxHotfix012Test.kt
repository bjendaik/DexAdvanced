package com.dexadvanced.cursorfx

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorFxHotfix012Test {

    @Test
    fun nativeFallbackSizeCompensatesSamsungDoubleScalingAcrossAllSteps() {
        // Full Overlay targets stay fixed at 90% of Samsung base (43 / 65 / 86 px).
        assertEquals(43, SamsungPointerSizeSync.effectiveSizePxForStep(1))
        assertEquals(65, SamsungPointerSizeSync.effectiveSizePxForStep(2))
        assertEquals(86, SamsungPointerSizeSync.effectiveSizePxForStep(3))

        // Native PointerIcon inputs divide out Samsung's (step + 1) / 2 multiplier.
        for (step in 1..3) {
            val fullOverlayTarget = SamsungPointerSizeSync.effectiveSizePxForStep(step)
            val nativeInput = SamsungPointerSizeSync.nativeInputSizePxForStep(step)
            val renderedBySamsung = nativeInput * SamsungPointerSizeSync.scaleForStep(step)
            assertEquals(
                "Rendered native fallback must match Full Overlay within 1px at step=$step",
                fullOverlayTarget.toFloat(),
                renderedBySamsung,
                1.0f,
            )
            assertEquals(43, nativeInput)
        }
    }

    @Test
    fun nonSquareNativeFallbackPreservesAspectRatioAndHotspot() {
        val step = 3 // Samsung 2.0x
        val srcW = 86
        val srcH = 64
        val srcHx = 12f
        val srcHy = 8f
        val nativeW = SamsungPointerSizeSync.nativeInputSizeForStep(srcW, step)
        val nativeH = SamsungPointerSizeSync.nativeInputSizeForStep(srcH, step)
        val nativeHx = srcHx * (nativeW.toFloat() / srcW)
        val nativeHy = srcHy * (nativeH.toFloat() / srcH)
        assertEquals(43, nativeW)
        assertEquals(32, nativeH)
        assertEquals(6f, nativeHx, 0.01f)
        assertEquals(4f, nativeHy, 0.01f)
    }

    @Test
    fun syncedSizeFollowsSamsungAndKeepsNativeInputSharpAt43Px() {
        assertEquals(43, SamsungPointerSizeSync.effectiveSizePxForRawStep(1))  // 100% -> 90% (43px)
        assertEquals(65, SamsungPointerSizeSync.effectiveSizePxForRawStep(2))  // 150% -> 135% (65px)
        assertEquals(86, SamsungPointerSizeSync.effectiveSizePxForRawStep(3))  // 200% -> 180% (86px)
        assertEquals(108, SamsungPointerSizeSync.effectiveSizePxForRawStep(4)) // 250% -> 225% (108px)
        assertEquals(130, SamsungPointerSizeSync.effectiveSizePxForRawStep(5)) // 300% -> 270% (130px)
        assertEquals(151, SamsungPointerSizeSync.effectiveSizePxForRawStep(6)) // 350% -> 315% (151px)

        // Native input stays crisp at 43px across ALL Samsung steps (never shrunk to blurry 22px/29px!).
        for (rawStep in 1..6) {
            val targetPx = SamsungPointerSizeSync.effectiveSizePxForRawStep(rawStep)
            val inputPx = SamsungPointerSizeSync.nativeInputSizePxForRawStep(rawStep)
            val renderedBySamsung = inputPx * SamsungPointerSizeSync.scaleForRawStep(rawStep)
            assertEquals("Native input must stay crisp at 43px for rawStep=$rawStep", 43, inputPx)
            assertEquals(
                "Rendered native fallback must match synced Full Overlay within 2px at rawStep=$rawStep",
                targetPx.toFloat(),
                renderedBySamsung,
                2.0f,
            )
        }

        // Aspect ratio + hotspot stay proportional when targeting 43x32 directly from source at 200% (step 3).
        val fullW = 86
        val fullH = 64
        val nw = SamsungPointerSizeSync.nativeInputSizeForTargetAndRawStep(fullW, 3)
        val nh = SamsungPointerSizeSync.nativeInputSizeForTargetAndRawStep(fullH, 3)
        assertEquals(43, nw)
        assertEquals(32, nh)
        assertEquals(6f, 12f * (nw.toFloat() / fullW), 0.01f)
        assertEquals(4f, 8f * (nh.toFloat() / fullH), 0.01f)
    }

    @Test
    fun twoWaySyncGuardAcceptsRawStepsAboveThree() {
        val guard = SamsungPointerSizeSync.TwoWaySyncGuard()
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 4, currentAppStep = 3, nowMs = 1_000L))
        assertFalse(guard.shouldAcceptExternalChange(observedStep = 4, currentAppStep = 4, nowMs = 1_000L))
    }

    @Test
    fun overlaySizePresetsAndPersistenceAreIndependent() {
        assertEquals(OverlaySizePreset.NORMAL, OverlaySizePreset.fromKey(null))
        assertEquals(OverlaySizePreset.NORMAL, OverlaySizePreset.fromKey("unknown"))
        assertEquals(OverlaySizePreset.LARGE, OverlaySizePreset.fromKey("large"))
        assertEquals(43, OverlaySizePreset.NORMAL.targetSizePx()) // 48 * 1.0 * 0.9 = 43.2 -> 43
        assertEquals(86, OverlaySizePreset.LARGE.targetSizePx())  // 48 * 2.0 * 0.9 = 86.4 -> 86
        assertEquals(1.0f, OverlaySizePreset.NORMAL.presetScale, 0.0001f)
        assertEquals(2.0f, OverlaySizePreset.LARGE.presetScale, 0.0001f)

        // Default persisted settings select NORMAL.
        val defaultSettings = CursorFxSettings.fromJson(JSONObject())
        assertEquals(OverlaySizePreset.NORMAL, defaultSettings.overlaySizePreset)

        // Round-trip persistence preserves LARGE.
        val savedJson = defaultSettings.copy(overlaySizePreset = OverlaySizePreset.LARGE).toJson()
        val restored = CursorFxSettings.fromJson(savedJson)
        assertEquals(OverlaySizePreset.LARGE, restored.overlaySizePreset)
        assertEquals(86, restored.overlaySizePreset.targetSizePx())
    }

    @Test
    fun samsungTwoStepLimitEnforcesOnlyWhenActiveAndSuppressesEcho() {
        assertEquals(2, SamsungPointerSizeSync.MAX_SAMSUNG_STEP_WHILE_ACTIVE)
        // Steps 1..2 remain untouched.
        for (step in 1..2) {
            assertNull(SamsungPointerSizeSync.clampTargetIfExceedsUiMax(step))
            assertFalse(SamsungPointerSizeSync.shouldEnforceUiMax(cursorFxEnabled = true, manualStopInEffect = false, systemStep = step))
        }
        // Steps 3..9 clamp back to step 2 when CursorFX is active.
        for (step in 3..9) {
            assertEquals(2, SamsungPointerSizeSync.clampTargetIfExceedsUiMax(step))
            assertTrue(SamsungPointerSizeSync.shouldEnforceUiMax(cursorFxEnabled = true, manualStopInEffect = false, systemStep = step))
            // Disabled or manually stopped CursorFX must NEVER enforce the limit.
            assertFalse(SamsungPointerSizeSync.shouldEnforceUiMax(cursorFxEnabled = false, manualStopInEffect = false, systemStep = step))
            assertFalse(SamsungPointerSizeSync.shouldEnforceUiMax(cursorFxEnabled = true, manualStopInEffect = true, systemStep = step))
        }
        assertFalse(SamsungPointerSizeSync.shouldEnforceUiMax(cursorFxEnabled = true, manualStopInEffect = false, systemStep = null))

        // Settings shell stdout parser.
        assertEquals(2, SamsungPointerSizeSync.parseSettingsGetOutput("2\n"))
        assertEquals(9, SamsungPointerSizeSync.parseSettingsGetOutput("  9  "))
        assertNull(SamsungPointerSizeSync.parseSettingsGetOutput("null"))
        assertNull(SamsungPointerSizeSync.parseSettingsGetOutput(""))
        assertNull(SamsungPointerSizeSync.parseSettingsGetOutput("error"))

        // Echo suppression: writing step 2 suppresses the immediate ContentObserver callback for step 2.
        val guard = SamsungPointerSizeSync.TwoWaySyncGuard(echoWindowMs = 2_000L)
        guard.recordLocalWrite(2, nowMs = 2_000L)
        assertFalse(guard.shouldAcceptExternalChange(observedStep = 2, currentAppStep = 9, nowMs = 2_300L))
        // Genuine external change to step 9 after write is accepted (triggers clamp back to 2).
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 9, currentAppStep = 2, nowMs = 2_400L))
        // Genuine external change to step 1 after echo window expires is accepted.
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 1, currentAppStep = 2, nowMs = 4_500L))
    }

    @Test
    fun twoWaySizeSyncMapsSamsungAndPresetsAndGuardsWrites() {
        // Samsung -> CursorFX preset mapping.
        assertEquals(OverlaySizePreset.NORMAL, SamsungPointerSizeSync.presetForSamsungStep(1))
        assertEquals(OverlaySizePreset.LARGE, SamsungPointerSizeSync.presetForSamsungStep(2))
        for (step in 3..9) {
            assertEquals(OverlaySizePreset.LARGE, SamsungPointerSizeSync.presetForSamsungStep(step))
        }

        // CursorFX preset -> Samsung step mapping.
        assertEquals(1, SamsungPointerSizeSync.samsungStepForPreset(OverlaySizePreset.NORMAL))
        assertEquals(2, SamsungPointerSizeSync.samsungStepForPreset(OverlaySizePreset.LARGE))

        // Write guard skips redundant Shell calls when already synced or when OFF/manual-stop.
        assertFalse(SamsungPointerSizeSync.shouldWriteSamsungStep(cursorFxEnabled = true, manualStopInEffect = false, currentActualStep = 1, desiredStep = 1))
        assertFalse(SamsungPointerSizeSync.shouldWriteSamsungStep(cursorFxEnabled = true, manualStopInEffect = false, currentActualStep = 2, desiredStep = 2))
        assertTrue(SamsungPointerSizeSync.shouldWriteSamsungStep(cursorFxEnabled = true, manualStopInEffect = false, currentActualStep = 1, desiredStep = 2))
        assertTrue(SamsungPointerSizeSync.shouldWriteSamsungStep(cursorFxEnabled = true, manualStopInEffect = false, currentActualStep = 2, desiredStep = 1))
        assertFalse(SamsungPointerSizeSync.shouldWriteSamsungStep(cursorFxEnabled = false, manualStopInEffect = false, currentActualStep = 9, desiredStep = 2))
        assertFalse(SamsungPointerSizeSync.shouldWriteSamsungStep(cursorFxEnabled = true, manualStopInEffect = true, currentActualStep = 1, desiredStep = 2))

        // Echo suppression: local write of step 1 suppresses echo 1, but still accepts real user change to 2 or 9.
        val guard = SamsungPointerSizeSync.TwoWaySyncGuard(echoWindowMs = 2_000L)
        guard.recordLocalWrite(1, nowMs = 5_000L)
        assertFalse(guard.shouldAcceptExternalChange(observedStep = 1, currentAppStep = 2, nowMs = 5_300L))
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 2, currentAppStep = 1, nowMs = 5_400L))
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 9, currentAppStep = 1, nowMs = 5_500L))
    }

    @Test
    fun passThroughHeadroomCapKeepsCombinedOpacityBelowSystemLimit() {
        val baseSafe = HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(0.8f)
        val capped = minOf(baseSafe, 0.75f)
        assertEquals(0.75f, capped, 0.0001f)
        // Combined with another 19% translucent overlay, total opacity stays below 0.80f.
        val combined = 1f - (1f - capped) * (1f - 0.19f)
        assertTrue("Combined opacity $combined must stay below 0.80f", combined < 0.80f)
        // Respects stricter firmware limit below 0.75f as well.
        val strictSafe = minOf(HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(0.5f), 0.75f)
        assertEquals(0.49f, strictSafe, 0.0001f)
    }

    @Test
    fun sessionRecoveryResetRestoresFullBudgetAfterHealthyStart() {
        val policy = CursorFrameScheduler.SessionRecoveryPolicy()
        assertNotNull(policy.consumeNextBackoffDelayMs(true, false, false, 2, true, true, "BINDER_DEAD"))
        assertNotNull(policy.consumeNextBackoffDelayMs(true, false, false, 2, true, true, "BINDER_DEAD"))
        // Simulate healthy session start calling recoveryPolicy.reset()
        policy.reset()
        assertEquals(0, policy.consecutiveFailures())
        assertEquals(
            1_500L,
            policy.consumeNextBackoffDelayMs(true, false, false, 2, true, true, "IPC_ERROR"),
        )
        // Manual disable still blocks all retries immediately.
        assertNull(policy.consumeNextBackoffDelayMs(true, true, false, 2, true, true, "IPC_ERROR"))
        assertNull(policy.consumeNextBackoffDelayMs(false, false, false, 2, true, true, "IPC_ERROR"))
    }

    @Test
    fun videoAutoHideAndTransientProbeProtectionRemainIntact() {
        val hiddenSample = CursorFxClient.CursorFrameSample(
            x = 100f,
            y = 100f,
            validPos = true,
            pointerType = CursorRoleRegistry.SEM_TYPE_TRANSPARENT,
            pointerSource = "poll",
            forceHideActive = true,
            sampleTimeNs = 10L,
            binderRttNs = 1L,
        )
        assertTrue(isCursorSampleSystemHidden(hiddenSample))
        assertFalse(isCursorSampleSystemHidden(hiddenSample.copy(pointerSource = "unknown")))
        assertFalse(isCursorSampleSystemHidden(null))

        val deadProbe = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = false, code = "BINDER_DEAD", detail = "dead"),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
            fallbackFingerprint = "samsung/s928b/17",
        )
        assertTrue(deadProbe.transientFailure)
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.FAILED, deadProbe.nativeBitmap)

        val unsupportedJson = JSONObject()
            .put("inputBinderAlive", true)
            .put("nativeBitmap", "unsupported")
            .put("nativeBitmapRuntimeVerified", false)
            .put("logicalPosMethod", false)
            .put("physicalPosMethod", false)
            .put("pointerTypeMethod", false)
        val unsupported = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = true, code = "OK", detail = unsupportedJson.toString()),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
            fallbackFingerprint = "other/device/17",
        )
        assertFalse(unsupported.transientFailure)
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.UNSUPPORTED, unsupported.nativeBitmap)
    }
}
