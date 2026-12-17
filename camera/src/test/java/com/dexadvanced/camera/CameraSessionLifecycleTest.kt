package com.dexadvanced.camera

import org.junit.Assert.*
import org.junit.Test

class CameraSessionLifecycleTest {
    @Test fun isolationDoesNotClearQuarantineUntilCleanupActuallyFinishes() {
        val sessions = CameraSessionLifecycle<String>()
        sessions.open("usb", "old")
        assertEquals("old", sessions.retire())
        assertFalse(sessions.isCurrent("old"))
        assertTrue(sessions.blocked("usb"))
        sessions.open("builtin", "new")
        assertFalse(sessions.finish("usb", "wrong"))
        assertTrue(sessions.blocked("usb"))
        assertTrue(sessions.finish("usb", "old"))
        assertFalse(sessions.blocked("usb"))
        assertTrue(sessions.isCurrent("new"))
        assertFalse(sessions.finish("usb", "old"))
    }

    @Test fun retirementIsIdempotentAndOldCallbacksNeverOwnNewSession() {
        val sessions = CameraSessionLifecycle<Int>()
        sessions.open("usb", 1)
        assertEquals(1, sessions.retire())
        assertNull(sessions.retire())
        assertTrue(sessions.finish("usb", 1))
        sessions.open("usb", 2)
        assertFalse(sessions.isCurrent(1))
        assertTrue(sessions.isCurrent(2))
    }

    @Test fun reconnectMatchesChangedAddressAndRejectsIndistinguishableDevices() {
        val target = UsbReconnectTarget("1234:5678", null, setOf(7))
        assertEquals(9, target.candidate(listOf(usb(7), usb(9)))?.usbDeviceId)
        assertNull(target.candidate(listOf(usb(9), usb(10))))
        assertNull(target.candidate(listOf(usb(7))))
        val serial = UsbReconnectTarget("1234:5678", "unit1", emptySet())
        assertEquals(10, serial.candidate(listOf(usb(9, "unit2"), usb(10, "unit1")))?.usbDeviceId)
        assertNull(serial.candidate(listOf(usb(9, "unit2"))))
    }

    private fun usb(id: Int, serial: String? = null) = CameraSourceDescriptor(
        sourceId = "uvc:$id", camera2Id = null, kind = CameraSourceKind.USB_UVC,
        indexWithinKind = 1, sensorOrientation = 0, isFrontFacing = false,
        supportedResolutions = listOf(CameraResolution(640, 480)),
        backend = CameraBackend.USB_UVC, usbDeviceId = id,
        usbModelKey = "1234:5678", usbSerial = serial,
    )
}
