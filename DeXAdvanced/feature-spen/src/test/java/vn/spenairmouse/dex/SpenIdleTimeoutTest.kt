package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Test

class SpenIdleTimeoutTest {
    @Test fun lightStandbyAlternatesMotionWindowsAfterThreeSeconds() {
        assertEquals(PenIdleStep(PenPowerMode.ACTIVE, true, 1L), SpenIdleTimeout.nextStep(0L, 2_999L))
        assertEquals(PenIdleStep(PenPowerMode.LIGHT_STANDBY, false, 600L), SpenIdleTimeout.nextStep(0L, 3_000L))
        assertEquals(PenIdleStep(PenPowerMode.LIGHT_STANDBY, true, 600L), SpenIdleTimeout.nextStep(0L, 3_600L))
        assertEquals(PenIdleStep(PenPowerMode.LIGHT_STANDBY, false, 600L), SpenIdleTimeout.nextStep(0L, 4_200L))
    }

    @Test fun deepStandbyUsesSameInactivityClockAsLightStandby() {
        assertEquals(PenIdleStep(PenPowerMode.LIGHT_STANDBY, true, 1L), SpenIdleTimeout.nextStep(0L, 14_999L))
        assertEquals(PenIdleStep(PenPowerMode.DEEP_STANDBY, false, null), SpenIdleTimeout.nextStep(0L, 15_000L))
    }

    @Test fun activityDuringAListeningWindowRestartsBothDeadlines() {
        val lastActivity = 4_000L
        assertEquals(PenIdleStep(PenPowerMode.ACTIVE, true, 3_000L), SpenIdleTimeout.nextStep(lastActivity, 4_000L))
        assertEquals(PenPowerMode.LIGHT_STANDBY, SpenIdleTimeout.nextStep(lastActivity, 7_000L).mode)
        assertEquals(PenPowerMode.LIGHT_STANDBY, SpenIdleTimeout.nextStep(lastActivity, 15_000L).mode)
        assertEquals(PenPowerMode.DEEP_STANDBY, SpenIdleTimeout.nextStep(lastActivity, 19_000L).mode)
    }
}
