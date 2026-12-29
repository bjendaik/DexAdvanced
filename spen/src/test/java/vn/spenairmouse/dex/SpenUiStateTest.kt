package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpenUiStateTest {
    @Test fun sessionSwitchReflectsTrueRunningStartingAndFailureStates() {
        // Stopped -> OFF
        val stopped = SpenUiStateResolver.resolveSessionSwitch(
            hardwareAvailable = true,
            sdkPackaged = true,
            running = false,
            starting = false,
        )
        assertTrue(stopped.enabled)
        assertFalse(stopped.checked)
        assertFalse(stopped.starting)

        // Actively starting -> ON (starting)
        val starting = SpenUiStateResolver.resolveSessionSwitch(
            hardwareAvailable = true,
            sdkPackaged = true,
            running = false,
            starting = true,
        )
        assertTrue(starting.enabled)
        assertTrue(starting.checked)
        assertTrue(starting.starting)

        // Running -> ON (not starting)
        val running = SpenUiStateResolver.resolveSessionSwitch(
            hardwareAvailable = true,
            sdkPackaged = true,
            running = true,
            starting = false,
        )
        assertTrue(running.enabled)
        assertTrue(running.checked)
        assertFalse(running.starting)

        // Missing hardware or missing SDK -> disabled & OFF even if stale flag set
        val noSdk = SpenUiStateResolver.resolveSessionSwitch(
            hardwareAvailable = true,
            sdkPackaged = false,
            running = true,
            starting = true,
        )
        assertFalse(noSdk.enabled)
        assertFalse(noSdk.checked)

        val noHardware = SpenUiStateResolver.resolveSessionSwitch(
            hardwareAvailable = false,
            sdkPackaged = true,
            running = true,
            starting = true,
        )
        assertFalse(noHardware.enabled)
        assertFalse(noHardware.checked)
    }

    @Test fun batteryDisplayHidesWhenDisconnectedStoppedOrInvalid() {
        assertEquals(75, SpenUiStateResolver.resolveBatteryPercent(true, true, 75))
        assertEquals(0, SpenUiStateResolver.resolveBatteryPercent(true, true, 0))
        assertEquals(100, SpenUiStateResolver.resolveBatteryPercent(true, true, 100))

        assertNull(SpenUiStateResolver.resolveBatteryPercent(false, true, 75))
        assertNull(SpenUiStateResolver.resolveBatteryPercent(true, false, 75))
        assertNull(SpenUiStateResolver.resolveBatteryPercent(true, true, null))
        assertNull(SpenUiStateResolver.resolveBatteryPercent(true, true, -1))
        assertNull(SpenUiStateResolver.resolveBatteryPercent(true, true, 105))
    }

    @Test fun pointerModeResolvesPointerVsScrollStrictlyFromLiveSession() {
        assertEquals(SpenPointerMode.POINTER, SpenUiStateResolver.resolvePointerMode(false, false))
        assertEquals(SpenPointerMode.POINTER, SpenUiStateResolver.resolvePointerMode(false, true))
        assertEquals(SpenPointerMode.POINTER, SpenUiStateResolver.resolvePointerMode(true, false))
        assertEquals(SpenPointerMode.SCROLL, SpenUiStateResolver.resolvePointerMode(true, true))
    }

    @Test fun connectionToneReflectsLiveState() {
        assertEquals(
            SpenConnectionTone.ACTIVE,
            SpenUiStateResolver.resolveConnectionTone(true, true, true, true, false, true, PenPowerMode.ACTIVE),
        )
        assertEquals(
            SpenConnectionTone.BUSY,
            SpenUiStateResolver.resolveConnectionTone(true, true, true, true, false, true, PenPowerMode.LIGHT_STANDBY),
        )
        assertEquals(
            SpenConnectionTone.BUSY,
            SpenUiStateResolver.resolveConnectionTone(true, true, true, false, true, false, PenPowerMode.ACTIVE),
        )
        assertEquals(
            SpenConnectionTone.IDLE,
            SpenUiStateResolver.resolveConnectionTone(true, true, false, true, false, true, PenPowerMode.ACTIVE),
        )
        assertEquals(
            SpenConnectionTone.IDLE,
            SpenUiStateResolver.resolveConnectionTone(true, true, true, false, false, false, PenPowerMode.ACTIVE),
        )
    }
}
