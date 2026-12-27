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
    fun independentCursorSizeStaysFixedAndCompensatesSamsungSteps1To6() {
        val target = SamsungPointerSizeSync.independentTargetSizePx()
        assertEquals(43, target)

        // Independent native fallback input shrinks to cancel Samsung's (rawStep + 1) / 2 multiplier.
        assertEquals(43, SamsungPointerSizeSync.nativeInputSizePxForRawStep(1)) // 1.0x -> 43.0px
        assertEquals(29, SamsungPointerSizeSync.nativeInputSizePxForRawStep(2)) // 1.5x -> 43.5px
        assertEquals(22, SamsungPointerSizeSync.nativeInputSizePxForRawStep(3)) // 2.0x -> 44.0px
        assertEquals(17, SamsungPointerSizeSync.nativeInputSizePxForRawStep(4)) // 2.5x -> 42.5px
        assertEquals(14, SamsungPointerSizeSync.nativeInputSizePxForRawStep(5)) // 3.0x -> 42.0px
        assertEquals(12, SamsungPointerSizeSync.nativeInputSizePxForRawStep(6)) // 3.5x -> 42.0px

        for (rawStep in 1..6) {
            val inputPx = SamsungPointerSizeSync.nativeInputSizePxForRawStep(rawStep)
            val renderedBySamsung = inputPx * SamsungPointerSizeSync.scaleForRawStep(rawStep)
            assertEquals(
                "Rendered size must stay ~43px independent of Samsung rawStep=$rawStep",
                target.toFloat(),
                renderedBySamsung,
                1.5f,
            )
        }

        // Aspect ratio + hotspot stay proportional for independent 43x32 target at 200% (step 3).
        val nw = SamsungPointerSizeSync.nativeInputSizeForTargetAndRawStep(43, 3)
        val nh = SamsungPointerSizeSync.nativeInputSizeForTargetAndRawStep(32, 3)
        assertEquals(22, nw)
        assertEquals(16, nh)
        assertEquals(6f * (nw / 43f), 3.07f, 0.05f)
        assertEquals(4f * (nh / 32f), 2.0f, 0.01f)
    }

    @Test
    fun twoWaySyncGuardAcceptsRawStepsAboveThree() {
        val guard = SamsungPointerSizeSync.TwoWaySyncGuard()
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 4, currentAppStep = 3, nowMs = 1_000L))
        assertFalse(guard.shouldAcceptExternalChange(observedStep = 4, currentAppStep = 4, nowMs = 1_000L))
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
