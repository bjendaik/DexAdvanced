package com.dexadvanced.cursorfx

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorFxHotfix011Test {

    private fun verifiedProfile(fingerprint: String = "samsung/s928b/17") =
        CursorCompatibilityEngine.DeviceCapabilityProfile(
            manufacturer = "samsung",
            model = "SM-S928B",
            androidVersion = "17",
            sdkInt = 37,
            buildFingerprint = fingerprint,
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
            nativeBitmap = CursorCompatibilityEngine.CapabilityStatus.SUPPORTED,
            logicalCursorPos = CursorCompatibilityEngine.CapabilityStatus.SUPPORTED,
            contextualPointerType = CursorCompatibilityEngine.CapabilityStatus.SUPPORTED,
            forceHideCursor = CursorCompatibilityEngine.CapabilityStatus.SUPPORTED,
            overlayWindow = CursorCompatibilityEngine.CapabilityStatus.SUPPORTED,
            watchdog = CursorCompatibilityEngine.CapabilityStatus.SUPPORTED,
            transientFailure = false,
            failureCode = "",
        )

    @Test
    fun transientProbeFailuresNeverReportUnsupportedFirmware() {
        val transientReplies = listOf(
            CursorFxPolicy.ServiceReply(ok = false, code = "BINDER_DEAD", detail = "dead object"),
            CursorFxPolicy.ServiceReply(ok = false, code = "IPC_ERROR", detail = "transaction failed"),
            CursorFxPolicy.ServiceReply(ok = false, code = "bind_timeout", detail = "timed out"),
            CursorFxPolicy.ServiceReply(ok = true, code = "OK", detail = "not-valid-json"),
        )
        for (reply in transientReplies) {
            val profile = CursorCompatibilityEngine.buildProfileFromProbe(
                probeReply = reply,
                shizukuAvailable = true,
                dexDisplayAvailable = true,
                overlayPermissionGranted = true,
                fallbackFingerprint = "samsung/s928b/17",
            )
            assertEquals("Failed probe must be FAILED for ${reply.code}", CursorCompatibilityEngine.CapabilityStatus.FAILED, profile.nativeBitmap)
            assertTrue("Failed probe must be transient for ${reply.code}", profile.transientFailure)
            val selection = CursorCompatibilityEngine.selectBackend(profile, "auto")
            assertEquals(CursorCompatibilityEngine.CursorBackend.UNSUPPORTED, selection.selected)
            assertTrue("Selection must flag transient failure for ${reply.code}", selection.isTransientFailure)
            assertFalse(
                "Transient failure must never claim firmware is unsupported: ${selection.reason}",
                selection.reason.contains("unsupported on this firmware", ignoreCase = true),
            )
        }
    }

    @Test
    fun inputBinderNotAliveMarksTransientFailedNotUnsupported() {
        val json = JSONObject()
            .put("inputBinderAlive", false)
            .put("nativeBitmap", "unsupported")
        val profile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = true, code = "OK", detail = json.toString()),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
            fallbackFingerprint = "samsung/s928b/17",
        )
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.FAILED, profile.nativeBitmap)
        assertTrue(profile.transientFailure)
        assertEquals("INPUT_BINDER_NOT_ALIVE", profile.failureCode)
        val selection = CursorCompatibilityEngine.selectBackend(profile, "auto")
        assertTrue(selection.isTransientFailure)
        assertFalse(selection.reason.contains("unsupported on this firmware", ignoreCase = true))
    }

    @Test
    fun shizukuNotReadyMarksTransientFailure() {
        val profile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = false, code = "SHIZUKU_DOWN", detail = ""),
            shizukuAvailable = false,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
            fallbackFingerprint = "samsung/s928b/17",
        )
        assertTrue(profile.transientFailure)
        assertEquals("SHIZUKU_NOT_READY", profile.failureCode)
        val selection = CursorCompatibilityEngine.selectBackend(profile, "auto")
        assertTrue(selection.isTransientFailure)
    }

    @Test
    fun genuinelyUnsupportedFirmwareStillReportsUnsupported() {
        val json = JSONObject()
            .put("inputBinderAlive", true)
            .put("nativeBitmap", "unsupported")
            .put("nativeBitmapRuntimeVerified", false)
            .put("logicalPosMethod", false)
            .put("physicalPosMethod", false)
            .put("pointerTypeMethod", false)
        val profile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = true, code = "OK", detail = json.toString()),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
            fallbackFingerprint = "other/device/17",
        )
        assertEquals(CursorCompatibilityEngine.CapabilityStatus.UNSUPPORTED, profile.nativeBitmap)
        assertFalse(profile.transientFailure)
        val selection = CursorCompatibilityEngine.selectBackend(profile, "auto")
        assertEquals(CursorCompatibilityEngine.CursorBackend.UNSUPPORTED, selection.selected)
        assertFalse(selection.isTransientFailure)
        assertTrue(selection.reason.contains("Native Bitmap PointerIcon API is unsupported on this firmware."))
    }

    @Test
    fun transientProbeNeverOverwritesVerifiedCachedProfileForSameFingerprint() {
        val existing = verifiedProfile("samsung/s928b/17")
        val transientCandidate = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = CursorFxPolicy.ServiceReply(ok = false, code = "BINDER_DEAD", detail = "dead"),
            shizukuAvailable = true,
            dexDisplayAvailable = true,
            overlayPermissionGranted = true,
            fallbackFingerprint = "samsung/s928b/17",
        )
        assertFalse(CursorCompatibilityEngine.shouldOverwriteCachedProfile(existing, transientCandidate))

        val newFirmwareCandidate = verifiedProfile("samsung/s928b/17-ota2")
        assertTrue(CursorCompatibilityEngine.shouldOverwriteCachedProfile(existing, newFirmwareCandidate))

        val validUpdateCandidate = verifiedProfile("samsung/s928b/17").copy(probedAtMs = 9999L)
        assertTrue(CursorCompatibilityEngine.shouldOverwriteCachedProfile(existing, validUpdateCandidate))
    }

    @Test
    fun isSampleSystemHiddenSeparatesIntentionalHideFromDeadInputManagerOrBinder() {
        assertFalse(isCursorSampleSystemHidden(null))

        val unknownSourceNull = CursorFxClient.CursorFrameSample(
            x = 0f, y = 0f, validPos = false, pointerType = CursorRoleRegistry.TYPE_NULL,
            pointerSource = "unknown", forceHideActive = false, sampleTimeNs = 1L, binderRttNs = 1L,
        )
        assertFalse(isCursorSampleSystemHidden(unknownSourceNull))

        val listenerTypeNull = unknownSourceNull.copy(pointerSource = "listener")
        assertTrue(isCursorSampleSystemHidden(listenerTypeNull))

        val pollTransparent = unknownSourceNull.copy(
            pointerType = CursorRoleRegistry.SEM_TYPE_TRANSPARENT,
            pointerSource = "poll",
            validPos = true,
            x = 500f,
            y = 400f,
        )
        assertTrue(isCursorSampleSystemHidden(pollTransparent))

        val visibleArrow = pollTransparent.copy(pointerType = CursorRoleRegistry.TYPE_ARROW)
        assertFalse(isCursorSampleSystemHidden(visibleArrow))
    }

    @Test
    fun sessionRecoveryPolicyRetriesBoundedlyAndRespectsManualDisable() {
        val policy = CursorFrameScheduler.SessionRecoveryPolicy()
        assertEquals(
            1_500L,
            policy.consumeNextBackoffDelayMs(true, false, false, 2, true, true, "transient_api_BINDER_DEAD"),
        )
        assertEquals(
            4_000L,
            policy.consumeNextBackoffDelayMs(true, false, false, 2, true, true, "transient_api_BINDER_DEAD"),
        )
        assertEquals(
            10_000L,
            policy.consumeNextBackoffDelayMs(true, false, false, 2, true, true, "transient_api_BINDER_DEAD"),
        )
        assertNull(policy.consumeNextBackoffDelayMs(true, false, false, 2, true, true, "transient_api_BINDER_DEAD"))

        policy.reset()
        assertNull(policy.consumeNextBackoffDelayMs(false, false, false, 2, true, true, "transient_api_BINDER_DEAD"))
        assertNull(policy.consumeNextBackoffDelayMs(true, true, false, 2, true, true, "transient_api_BINDER_DEAD"))
    }
}
