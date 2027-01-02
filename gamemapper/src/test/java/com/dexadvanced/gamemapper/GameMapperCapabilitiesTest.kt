package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameMapperCapabilitiesTest {

    @Test
    fun cursorLockCapabilityState_distinguishesTemporaryAndPermanentConditionsHonestly() {
        // 1. Shizuku not ready -> WAITING_SHIZUKU (never UNSUPPORTED)
        val noShizuku = GameMapperCapabilities(probed = false)
        assertEquals(CursorLockCapabilityState.WAITING_SHIZUKU, noShizuku.cursorLockCapabilityState)
        assertFalse(noShizuku.cursorLockSupported)
        assertFalse(noShizuku.cursorLockConfigurable)

        // 2. Transient Binder/probe glitch -> TRANSIENT_ERROR (never permanently UNSUPPORTED)
        val transientErr = GameMapperCapabilities(
            probed = false,
            cursorProbeTransientError = true,
            cursorProbeError = "dead_object",
        )
        assertEquals(CursorLockCapabilityState.TRANSIENT_ERROR, transientErr.cursorLockCapabilityState)

        // 3. Supported Samsung MultiControl firmware without physical mouse connected yet -> WAITING_MOUSE (configurable!)
        val waitingMouse = GameMapperCapabilities(
            probed = true,
            shellUid = 2000,
            shellInputReady = true,
            evdevReadable = false,
            mouseNodesCount = 0,
            readableMouseNodesCount = 0,
            multiControlServiceAlive = true,
            multiControlDescriptorOk = true,
            forceHideMethodFound = true,
            cursorHideSupported = true,
            cursorRecenterSupported = true,
        )
        assertEquals(CursorLockCapabilityState.WAITING_MOUSE, waitingMouse.cursorLockCapabilityState)
        assertFalse(waitingMouse.cursorLockSupported)
        assertTrue(waitingMouse.cursorLockConfigurable)

        // 4. Full cursor hide + confinement ready
        val fullReady = waitingMouse.copy(
            evdevReadable = true,
            mouseNodesCount = 1,
            readableMouseNodesCount = 1,
        )
        assertEquals(CursorLockCapabilityState.READY_FULL, fullReady.cursorLockCapabilityState)
        assertTrue(fullReady.cursorLockSupported)
        assertTrue(fullReady.cursorLockConfigurable)

        // 5. Hide-only (confinement/recenter unavailable)
        val hideOnly = fullReady.copy(cursorRecenterSupported = false)
        assertEquals(CursorLockCapabilityState.READY_HIDE_ONLY, hideOnly.cursorLockCapabilityState)
        assertTrue(hideOnly.cursorLockSupported)

        // 6. Active Samsung Multi Control conflict -> CONFLICT_ACTIVE
        val conflict = fullReady.copy(multiControlConflict = "ACTIVE:pc_connected")
        assertEquals(CursorLockCapabilityState.CONFLICT_ACTIVE, conflict.cursorLockCapabilityState)
        assertFalse(conflict.cursorLockSupported)

        // 7. Genuine unsupported firmware (clean UID 2000 probe, no forceHideCursor) -> UNSUPPORTED
        val unsupported = fullReady.copy(
            multiControlServiceAlive = false,
            forceHideMethodFound = false,
            cursorHideSupported = false,
        )
        assertEquals(CursorLockCapabilityState.UNSUPPORTED, unsupported.cursorLockCapabilityState)
        assertFalse(unsupported.cursorLockSupported)
        assertFalse(unsupported.cursorLockConfigurable)
    }

    @Test
    fun sessionRuntimeSnapshot_jsonRoundTripPreservesDiagnosticsAndPausedInputPhase() {
        val original = SessionRuntimeSnapshot(
            phase = SessionPhase.PAUSED_INPUT,
            profileId = "prof-1",
            packageName = "com.example.game",
            targetDisplayId = 2,
            focusReason = "top_visible_on_display",
            controlCount = 6,
            activeTouchCount = 0,
            connectedKeyboardsCount = 1,
            connectedMiceCount = 1,
            activeEvdevReadersCount = 0,
            inputReaderFailures = "event4:FileNotFoundException",
            receivedKeyDownCount = 42L,
            receivedKeyUpCount = 41L,
            receivedMouseEventCount = 310L,
            synDroppedCount = 2L,
            matchedMappingEventCount = 80L,
            injectionAttemptCount = 120L,
            injectionAcceptedCount = 118L,
            injectionFailedCount = 2L,
            injectionErrorCount = 2L,
            lastInjectionError = "SecurityException",
            cursorLockRequested = true,
            cursorLockActive = false,
            cursorHideRuntimeStatus = "active",
            cursorConfinementRuntimeStatus = "limited_hide_only",
            lastCursorError = "none",
            cursorReleasedByUser = false,
            mappingEnabledByUser = true,
            endReason = "none",
        )
        assertTrue(original.phase.isRunning)
        val restored = SessionRuntimeSnapshot.fromJson(original.toJson().toString())
        assertNotNull(restored)
        assertEquals(original, restored)
    }
}
