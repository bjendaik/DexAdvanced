package com.dexadvanced.camera

import android.hardware.usb.UsbConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbUvcClassifierTest {

    @Test
    fun detectsUvcVideoInterfacesAndIgnoresNonVideoUsbDevices() {
        val webcam = signature(
            vendorId = 0x046D,
            productId = 0x082D,
            productName = "HD Pro Webcam C920",
            interfaceClasses = listOf(UsbConstants.USB_CLASS_VIDEO, UsbConstants.USB_CLASS_AUDIO),
        )
        val hub = signature(
            vendorId = 0x0BDA,
            productId = 0x5411,
            productName = "USB 3.0 Hub",
            interfaceClasses = listOf(UsbConstants.USB_CLASS_HUB),
        )
        val mouse = signature(
            vendorId = 0x046D,
            productId = 0xC52B,
            productName = "USB Receiver",
            interfaceClasses = listOf(UsbConstants.USB_CLASS_HID),
        )

        assertTrue(UsbUvcClassifier.isUvcVideoDevice(webcam))
        assertFalse(UsbUvcClassifier.isUvcVideoDevice(hub))
        assertFalse(UsbUvcClassifier.isUvcVideoDevice(mouse))
    }

    @Test
    fun classifiesHdmiCaptureOnlyWithReliableIdentification() {
        val genericWebcam = signature(
            vendorId = 0x046D,
            productId = 0x085E,
            productName = "Logitech BRIO",
            manufacturerName = "Logitech",
        )
        val unknownWebcam = signature(
            vendorId = 0x1234,
            productId = 0x5678,
            productName = "USB Video",
            manufacturerName = "Generic",
        )
        val ms2130Hdmi = signature(
            vendorId = 0x345F,
            productId = 0x2130,
            productName = "USB Video",
            manufacturerName = "MACROSILICON",
        )
        val namedHdmiCard = signature(
            vendorId = 0x1D6B,
            productId = 0x0102,
            productName = "4K HDMI Capture Card",
            manufacturerName = "UGREEN",
        )
        val camLink = signature(
            vendorId = 0x0FD9,
            productId = 0x0066,
            productName = "Cam Link 4K",
            manufacturerName = "Elgato",
        )

        assertEquals(CameraSourceKind.USB_UVC, UsbUvcClassifier.classifyKind(genericWebcam))
        assertEquals(CameraSourceKind.USB_UVC, UsbUvcClassifier.classifyKind(unknownWebcam))
        assertEquals(CameraSourceKind.HDMI_CAPTURE, UsbUvcClassifier.classifyKind(ms2130Hdmi))
        assertEquals(CameraSourceKind.HDMI_CAPTURE, UsbUvcClassifier.classifyKind(namedHdmiCard))
        assertEquals(CameraSourceKind.HDMI_CAPTURE, UsbUvcClassifier.classifyKind(camLink))
    }

    @Test
    fun resolvesReadableDisplayNameWithFallbackAndStableKey() {
        val named = signature(
            vendorId = 0x046D,
            productId = 0x082D,
            productName = "  HD Pro Webcam C920  ",
            serialNumber = "ABC123",
        )
        val unnamed = signature(
            vendorId = 0x345F,
            productId = 0x2130,
            productName = null,
            manufacturerName = null,
            serialNumber = "0000",
        )

        assertEquals("HD Pro Webcam C920", UsbUvcClassifier.resolveDisplayName(named))
        assertEquals("046d:082d:ABC123", UsbUvcClassifier.stableKey(named))
        assertEquals("USB Video (345F:2130)", UsbUvcClassifier.resolveDisplayName(unnamed))
        assertEquals("345f:2130", UsbUvcClassifier.stableKey(unnamed))
    }

    private fun signature(
        vendorId: Int,
        productId: Int,
        productName: String? = null,
        manufacturerName: String? = null,
        serialNumber: String? = null,
        interfaceClasses: List<Int> = listOf(UsbConstants.USB_CLASS_VIDEO),
        interfaceNames: List<String> = emptyList(),
    ) = UsbDeviceSignature(
        deviceId = 1001,
        deviceName = "/dev/bus/usb/001/002",
        vendorId = vendorId,
        productId = productId,
        deviceClass = UsbConstants.USB_CLASS_MISC,
        deviceSubclass = 2,
        deviceProtocol = 1,
        productName = productName,
        manufacturerName = manufacturerName,
        serialNumber = serialNumber,
        interfaceClasses = interfaceClasses,
        interfaceNames = interfaceNames,
    )
}
