package com.dexadvanced.camera

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import java.util.Locale

data class UsbDeviceSignature(
    val deviceId: Int,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val productName: String?,
    val manufacturerName: String?,
    val serialNumber: String?,
    val interfaceClasses: List<Int>,
    val interfaceNames: List<String>,
)

/**
 * Classifies USB Host devices into UVC video sources and distinguishes HDMI Capture cards
 * strictly when reliable device descriptors or known capture chipset identifiers are present.
 */
object UsbUvcClassifier {

    private val knownHdmiCaptureVidPids = setOf(
        // MacroSilicon MS2106 / MS2109 / MS2130 / MS2131 / MS9132 HDMI-to-USB bridges
        0x534D to 0x0021,
        0x534D to 0x2109,
        0x345F to 0x2130,
        0x345F to 0x2131,
        0x345F to 0x9132,
        // Elgato Cam Link / Game Capture UVC
        0x0FD9 to 0x0066,
        0x0FD9 to 0x0067,
        0x0FD9 to 0x007B,
        0x0FD9 to 0x008A,
        // AVerMedia UVC capture
        0x07CA to 0x0511,
        0x07CA to 0x0513,
        0x07CA to 0x0551,
        // Genki ShadowCast
        0x2D87 to 0x2013,
        // eMPIA / EZCap HDMI grabbers
        0x1B80 to 0xE410,
    )

    private val knownHdmiCaptureVendors = setOf(
        0x2935, // Magewell
    )

    private val hdmiKeywords = listOf(
        "hdmi",
        "capture",
        "cam link",
        "camlink",
        "shadowcast",
        "video grabber",
        "grabber",
        "magewell",
        "elgato",
        "avermedia",
        "blackmagic",
        "atomos",
        "macrosilicon",
        "ms2109",
        "ms2130",
        "ms2131",
        "ezcap",
    )

    fun fromUsbDevice(device: UsbDevice): UsbDeviceSignature {
        val classes = ArrayList<Int>(device.interfaceCount)
        val names = ArrayList<String>(device.interfaceCount)
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            classes.add(iface.interfaceClass)
            iface.name?.trim()?.takeIf { it.isNotEmpty() }?.let { names.add(it) }
        }
        val serial = runCatching { device.serialNumber }.getOrNull()
        return UsbDeviceSignature(
            deviceId = device.deviceId,
            deviceName = device.deviceName,
            vendorId = device.vendorId,
            productId = device.productId,
            deviceClass = device.deviceClass,
            deviceSubclass = device.deviceSubclass,
            deviceProtocol = device.deviceProtocol,
            productName = device.productName,
            manufacturerName = device.manufacturerName,
            serialNumber = serial,
            interfaceClasses = classes,
            interfaceNames = names,
        )
    }

    fun isUvcVideoDevice(sig: UsbDeviceSignature): Boolean {
        if (sig.interfaceClasses.any { it == UsbConstants.USB_CLASS_VIDEO }) return true
        return sig.deviceClass == UsbConstants.USB_CLASS_VIDEO
    }

    fun resolveDisplayName(sig: UsbDeviceSignature): String {
        val product = sig.productName?.trim()?.takeIf { it.isNotEmpty() }
        if (product != null) return product
        val manufacturer = sig.manufacturerName?.trim()?.takeIf { it.isNotEmpty() }
        if (manufacturer != null) return manufacturer
        return "USB Video (%04X:%04X)".format(Locale.US, sig.vendorId, sig.productId)
    }

    fun isReliableHdmiCapture(sig: UsbDeviceSignature): Boolean {
        if ((sig.vendorId to sig.productId) in knownHdmiCaptureVidPids) return true
        if (sig.vendorId in knownHdmiCaptureVendors) return true
        val metadataText = buildList {
            sig.productName?.let { add(it) }
            sig.manufacturerName?.let { add(it) }
            addAll(sig.interfaceNames)
        }.joinToString(" ").lowercase(Locale.US)
        if (metadataText.isBlank()) return false
        return hdmiKeywords.any { keyword -> metadataText.contains(keyword) }
    }

    fun classifyKind(sig: UsbDeviceSignature): CameraSourceKind =
        if (isReliableHdmiCapture(sig)) CameraSourceKind.HDMI_CAPTURE else CameraSourceKind.USB_UVC

    fun modelKey(sig: UsbDeviceSignature): String = modelKey(sig.vendorId, sig.productId)

    internal fun modelKey(vendorId: Int, productId: Int): String =
        "%04x:%04x".format(Locale.US, vendorId, productId)

    fun serial(sig: UsbDeviceSignature): String? =
        sig.serialNumber?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("0000", ignoreCase = true) && !it.equals("000000000000", ignoreCase = true)
        }

    fun stableKey(sig: UsbDeviceSignature): String =
        serial(sig)?.let { "${modelKey(sig)}:$it" } ?: modelKey(sig)
}
