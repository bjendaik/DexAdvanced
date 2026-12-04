package vn.spenairmouse.dex

import android.view.Display
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerDisplayPowerTest {
    @Test fun activeDesktopAcceptsInputWhileHandsetIsNonInteractive() {
        assertTrue(acceptsMouseInput(Display.STATE_ON, isHandset = false,
            deviceInteractive = false, deviceLocked = false))
    }

    @Test fun sleepingHandsetDoesNotAcceptPointerInput() {
        assertFalse(acceptsMouseInput(Display.STATE_OFF, isHandset = true,
            deviceInteractive = true, deviceLocked = false))
        assertFalse(acceptsMouseInput(Display.STATE_DOZE, isHandset = true,
            deviceInteractive = true, deviceLocked = false))
        assertFalse(acceptsMouseInput(Display.STATE_ON, isHandset = true,
            deviceInteractive = false, deviceLocked = false))
    }

    @Test fun sleepingDisconnectedOrLockedDesktopDoesNotAcceptInput() {
        assertFalse(acceptsMouseInput(Display.STATE_OFF, isHandset = false,
            deviceInteractive = false, deviceLocked = false))
        assertFalse(acceptsMouseInput(Display.STATE_UNKNOWN, isHandset = false,
            deviceInteractive = false, deviceLocked = false))
        assertFalse(acceptsMouseInput(Display.STATE_ON, isHandset = false,
            deviceInteractive = true, deviceLocked = true))
    }

}
