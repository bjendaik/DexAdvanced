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
    fun samsungNineStepsRespectCapAndNativeBufferFormula() {
        assertEquals(9, SamsungPointerSizeSync.MAX_RAW_STEP)
        // Steps 1..9 must not clamp 7..9 down to 6.
        for (step in 1..9) {
            assertEquals(step, SamsungPointerSizeSync.clampRawStep(step))
            assertEquals(32 + (step - 1) * 16, SamsungPointerSizeSync.nativeBufferSizePxForRawStep(step))
        }
        assertEquals(32, SamsungPointerSizeSync.nativeBufferSizePxForRawStep(1))
        assertEquals(48, SamsungPointerSizeSync.nativeBufferSizePxForRawStep(2))
        assertEquals(160, SamsungPointerSizeSync.nativeBufferSizePxForRawStep(9))
        assertEquals(9, SamsungPointerSizeSync.clampRawStep(12))

        // Full Overlay stays at 90% and preserves its existing 128px cap across steps 5..9.
        assertEquals(43, SamsungPointerSizeSync.effectiveSizePxForRawStep(1))
        assertEquals(65, SamsungPointerSizeSync.effectiveSizePxForRawStep(2))
        assertEquals(86, SamsungPointerSizeSync.effectiveSizePxForRawStep(3))
        assertEquals(108, SamsungPointerSizeSync.effectiveSizePxForRawStep(4))
        assertEquals(128, SamsungPointerSizeSync.effectiveSizePxForRawStep(5))
        assertEquals(128, SamsungPointerSizeSync.effectiveSizePxForRawStep(6))
        assertEquals(128, SamsungPointerSizeSync.effectiveSizePxForRawStep(7))
        assertEquals(128, SamsungPointerSizeSync.effectiveSizePxForRawStep(8))
        assertEquals(128, SamsungPointerSizeSync.effectiveSizePxForRawStep(9))

        // Aspect ratio + hotspot stay proportional when compensating raw target sizes.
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
    fun alphaBoundsDetectsVisibleAndPreservesSemiTransparentEdges() {
        val w = 10
        val h = 10
        val px = IntArray(w * h)
        // Core opaque region: (3, 2)..(7, 8)
        for (y in 2..7) {
            for (x in 3..6) {
                px[y * w + x] = (0xFF shl 24) or 0x0039FF14
            }
        }
        // Semi-transparent anti-aliased edge pixel at (2, 2) with alpha = 8
        px[2 * w + 2] = (8 shl 24) or 0x00FFFFFF

        val vis = CursorBitmapFactory.computeAlphaBoundsFromPixels(px, w, h, alphaThreshold = 16)
        assertNotNull(vis)
        assertEquals(CursorBitmapFactory.AlphaBounds(3, 2, 7, 8), vis)

        val full = CursorBitmapFactory.computeAlphaBoundsFromPixels(px, w, h, alphaThreshold = 1)
        assertNotNull(full)
        assertEquals(CursorBitmapFactory.AlphaBounds(2, 2, 7, 8), full)

        // All-transparent image returns null safely.
        assertNull(CursorBitmapFactory.computeAlphaBoundsFromPixels(IntArray(w * h), w, h))

        // All-faint cursor (alpha < threshold) falls back to alpha > 0 instead of returning null.
        val faint = IntArray(w * h)
        faint[4 * w + 5] = (6 shl 24) or 0x00FFFFFF
        assertEquals(
            CursorBitmapFactory.AlphaBounds(5, 4, 6, 5),
            CursorBitmapFactory.computeAlphaBoundsFromPixels(faint, w, h, alphaThreshold = 16),
        )
    }

    @Test
    fun transparentPaddingKeepsStep1UnchangedAndMatchesFullOverlayAtStep9() {
        val srcVis = CursorBitmapFactory.AlphaBounds(10, 8, 90, 108) // 80 x 100
        val srcFull = CursorBitmapFactory.AlphaBounds(8, 6, 92, 110) // 84 x 104 (semi-transparent border)
        val tgtVisStep1 = CursorBitmapFactory.AlphaBounds(3, 3, 33, 39) // inside 43x43
        val step1 = CursorBitmapFactory.computePaddedNativeLayout(
            sourceWidth = 128,
            sourceHeight = 128,
            sourceVisibleBounds = srcVis,
            sourceFullBounds = srcFull,
            sourceHotspotX = 12f,
            sourceHotspotY = 10f,
            targetCanvasWidth = 43,
            targetCanvasHeight = 43,
            targetVisibleBounds = tgtVisStep1,
            samsungRawStep = 1,
        )
        assertFalse("Step 1 must not add extra transparent padding", step1.appliedPadding)
        assertEquals(43, step1.canvasWidth)
        assertEquals(43, step1.canvasHeight)

        // Step 9: Full Overlay is capped at 128x128 with visible arrow 80x100 anchored at (8, 8).
        val tgtVisStep9 = CursorBitmapFactory.AlphaBounds(8, 8, 88, 108)
        val step9 = CursorBitmapFactory.computePaddedNativeLayout(
            sourceWidth = 128,
            sourceHeight = 128,
            sourceVisibleBounds = srcVis,
            sourceFullBounds = srcFull,
            sourceHotspotX = 12f,
            sourceHotspotY = 10f,
            targetCanvasWidth = 128,
            targetCanvasHeight = 128,
            targetVisibleBounds = tgtVisStep9,
            samsungRawStep = 9,
        )
        assertTrue(step9.appliedPadding)
        assertEquals(160, step9.canvasWidth)
        assertEquals(160, step9.canvasHeight)
        // Drawn visible bounds match Full Overlay 80x100 exactly (scale == 1.0f!).
        assertEquals(1.0f, step9.scale, 0.01f)
        // Full alpha bounds (including semi-transparent border) remain strictly inside [0, 160].
        assertTrue(step9.drawLeft + srcFull.left * step9.scale >= 0f)
        assertTrue(step9.drawTop + srcFull.top * step9.scale >= 0f)
        assertTrue(step9.drawLeft + srcFull.right * step9.scale <= 160f)
        assertTrue(step9.drawTop + srcFull.bottom * step9.scale <= 160f)
        // Arrow stays anchored near top-left (not blindly centered at 40,30) with exact hotspot.
        assertEquals(step9.drawLeft + 12f * step9.scale, step9.hotspotX, 0.01f)
        assertEquals(step9.drawTop + 10f * step9.scale, step9.hotspotY, 0.01f)
        assertTrue("Arrow tip must remain anchored near top-left", step9.hotspotX < 30f && step9.hotspotY < 30f)

        // Step 2 (buffer 48px vs Full Overlay 65px): preserves Full Overlay visible fill ratio cleanly.
        val tgtVisStep2 = CursorBitmapFactory.AlphaBounds(4, 4, 54, 58)
        val step2 = CursorBitmapFactory.computePaddedNativeLayout(
            sourceWidth = 128,
            sourceHeight = 128,
            sourceVisibleBounds = srcVis,
            sourceFullBounds = srcFull,
            sourceHotspotX = 12f,
            sourceHotspotY = 10f,
            targetCanvasWidth = 65,
            targetCanvasHeight = 65,
            targetVisibleBounds = tgtVisStep2,
            samsungRawStep = 2,
        )
        assertTrue(step2.appliedPadding)
        assertEquals(48, step2.canvasWidth)
        assertEquals(48, step2.canvasHeight)
        assertTrue(step2.drawLeft + srcFull.left * step2.scale >= 0f)
        assertTrue(step2.drawTop + srcFull.bottom * step2.scale <= 48f)
        assertEquals(step2.drawLeft + 12f * step2.scale, step2.hotspotX, 0.01f)
        assertEquals(step2.drawTop + 10f * step2.scale, step2.hotspotY, 0.01f)
    }

    @Test
    fun transparentPaddingPreservesNonSquareAspectRatioAndHotspot() {
        val srcVis = CursorBitmapFactory.AlphaBounds(4, 2, 124, 62) // 120 x 60 (2:1 wide cursor)
        val srcFull = srcVis
        val tgtVis = CursorBitmapFactory.AlphaBounds(4, 2, 124, 62) // inside 128x64 Full Overlay
        val layout = CursorBitmapFactory.computePaddedNativeLayout(
            sourceWidth = 128,
            sourceHeight = 64,
            sourceVisibleBounds = srcVis,
            sourceFullBounds = srcFull,
            sourceHotspotX = 64f,
            sourceHotspotY = 32f,
            targetCanvasWidth = 128,
            targetCanvasHeight = 64,
            targetVisibleBounds = tgtVis,
            samsungRawStep = 9,
        )
        assertEquals(160, layout.canvasWidth)
        assertEquals(160, layout.canvasHeight)
        assertEquals(2.0f, layout.drawWidth / layout.drawHeight, 0.01f)
        assertEquals(layout.drawLeft + 64f * layout.scale, layout.hotspotX, 0.01f)
        assertEquals(layout.drawTop + 32f * layout.scale, layout.hotspotY, 0.01f)
    }

    @Test
    fun twoWaySyncGuardAcceptsRawStepsUpToNine() {
        val guard = SamsungPointerSizeSync.TwoWaySyncGuard()
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 4, currentAppStep = 3, nowMs = 1_000L))
        assertTrue(guard.shouldAcceptExternalChange(observedStep = 9, currentAppStep = 6, nowMs = 1_000L))
        assertFalse(guard.shouldAcceptExternalChange(observedStep = 9, currentAppStep = 9, nowMs = 1_000L))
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
