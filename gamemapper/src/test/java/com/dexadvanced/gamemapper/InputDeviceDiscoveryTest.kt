package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputDeviceDiscoveryTest {

    @Test
    fun classifyAndroidDevice_supportsBtUsbWirelessCompositeAndCompact_excludesVirtualAndTouch() {
        val btKeyboard = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 12,
            name = "Keychron K3 Bluetooth",
            vendorId = 0x05AC,
            productId = 0x024F,
            sources = InputDeviceDiscovery.SOURCE_KEYBOARD,
            keyboardType = InputDeviceDiscovery.KEYBOARD_TYPE_ALPHABETIC,
            isExternal = true,
            hasGameplayKeys = true,
        )
        assertEquals(EvdevInputParser.DeviceRole.KEYBOARD, InputDeviceDiscovery.classifyAndroidDevice(btKeyboard))

        // Bluetooth mouse advertising MOUSE | MOUSE_RELATIVE | KEYBOARD (side buttons) must classify as MOUSE, not KB+MOUSE
        val btMouse = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 15,
            name = "MX Master 3S",
            vendorId = 0x046D,
            productId = 0xB034,
            sources = InputDeviceDiscovery.SOURCE_MOUSE or InputDeviceDiscovery.SOURCE_MOUSE_RELATIVE or InputDeviceDiscovery.SOURCE_KEYBOARD,
            keyboardType = InputDeviceDiscovery.KEYBOARD_TYPE_NON_ALPHABETIC,
            isExternal = true,
            hasGameplayKeys = false,
            hasMouseMotion = true,
            hasRelativeMotion = true,
        )
        assertEquals(EvdevInputParser.DeviceRole.MOUSE, InputDeviceDiscovery.classifyAndroidDevice(btMouse))

        // 2.4 GHz composite receiver exposing both keyboard and mouse on one InputDevice
        val combo = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 19,
            name = "Logitech Unifying Receiver",
            vendorId = 0x046D,
            productId = 0xC52B,
            sources = InputDeviceDiscovery.SOURCE_KEYBOARD or InputDeviceDiscovery.SOURCE_MOUSE,
            keyboardType = InputDeviceDiscovery.KEYBOARD_TYPE_ALPHABETIC,
            isExternal = true,
            hasGameplayKeys = true,
            hasMouseMotion = true,
        )
        assertEquals(EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE, InputDeviceDiscovery.classifyAndroidDevice(combo))

        // Compact gaming keypad reporting NON_ALPHABETIC but supporting WASD+Q/E/Space
        val compactKeypad = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 21,
            name = "Razer Tartarus BT Keypad",
            vendorId = 0x1532,
            productId = 0x0244,
            sources = InputDeviceDiscovery.SOURCE_KEYBOARD,
            keyboardType = InputDeviceDiscovery.KEYBOARD_TYPE_NON_ALPHABETIC,
            isExternal = false, // Even if OEM omits isExternal on UHID/BT
            hasGameplayKeys = true,
        )
        assertEquals(EvdevInputParser.DeviceRole.KEYBOARD, InputDeviceDiscovery.classifyAndroidDevice(compactKeypad))

        // Built-in Android Virtual keypad must be excluded
        val virtualKeypad = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = -1,
            name = "Virtual",
            sources = InputDeviceDiscovery.SOURCE_KEYBOARD or InputDeviceDiscovery.SOURCE_DPAD,
            keyboardType = InputDeviceDiscovery.KEYBOARD_TYPE_ALPHABETIC,
            isVirtual = true,
        )
        assertEquals(EvdevInputParser.DeviceRole.NONE, InputDeviceDiscovery.classifyAndroidDevice(virtualKeypad))

        // Touchscreen / S Pen must be excluded
        val touchscreen = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 4,
            name = "sec_touchscreen",
            sources = InputDeviceDiscovery.SOURCE_TOUCHSCREEN,
        )
        assertEquals(EvdevInputParser.DeviceRole.NONE, InputDeviceDiscovery.classifyAndroidDevice(touchscreen))

        val spen = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 5,
            name = "sec_e-pen",
            sources = InputDeviceDiscovery.SOURCE_STYLUS or InputDeviceDiscovery.SOURCE_BLUETOOTH_STYLUS,
        )
        assertEquals(EvdevInputParser.DeviceRole.NONE, InputDeviceDiscovery.classifyAndroidDevice(spen))

        val summary = InputDeviceDiscovery.summarizeAndroidDevices(
            listOf(btKeyboard, btMouse, combo, compactKeypad, virtualKeypad, touchscreen, spen),
        )
        assertEquals(3, summary.keyboardCount)
        assertEquals(2, summary.mouseCount)
        assertEquals(3, summary.externalCount)
        assertEquals(1, summary.virtualSkippedCount)
    }

    @Test
    fun parseProcBusInputDevices_acceptsBluetoothUhidUnderVirtualSysfsHierarchy() {
        val sample = """
            I: Bus=0005 Vendor=046d Product=b35b Version=0001
            N: Name="Logitech MX Keys"
            P: Phys=aa:bb:cc:dd:ee:ff
            S: Sysfs=/devices/virtual/misc/uhid/0005:046D:B35B.0003/input/input12
            H: Handlers=kbd leds event10
            B: EV=120013
            B: KEY=1000000000007 ff9f207ac14057ff febeffdfffefffff fffffffffffffffe
            B: REL=0
            B: ABS=0

            I: Bus=0005 Vendor=046d Product=b034 Version=0001
            N: Name="MX Master 3S BT Mouse"
            S: Sysfs=/devices/virtual/misc/uhid/0005:046D:B034.0004/input/input14
            H: Handlers=mouse1 event11
            B: EV=17
            B: KEY=ffff0000 0 0 0 0
            B: REL=1943
            B: ABS=0
        """.trimIndent()

        val nodes = InputDeviceDiscovery.parseProcBusInputDevices(sample)
        assertEquals(2, nodes.size)
        assertEquals("event10", nodes[0].eventName)
        assertEquals(0x046D, nodes[0].vendorId)
        assertEquals(0xB35B, nodes[0].productId)
        assertTrue(nodes[0].sysfsPath!!.contains("virtual/misc/uhid"))
        assertEquals("event11", nodes[1].eventName)

        val merged = InputDeviceDiscovery.mergeAndClassifyNodes(
            sysfsNodes = emptyList(),
            procNodes = nodes,
            getEventNodes = emptyList(),
            devEventNames = setOf("event10", "event11"),
            androidDevices = emptyList(),
            wordBits = 64,
        )
        assertEquals(1, merged.detectedKeyboards)
        assertEquals(1, merged.detectedMice)
        assertEquals("proc", merged.discoverySource)
        assertEquals(EvdevInputParser.DeviceRole.KEYBOARD, merged.classifiedNodes.first { it.eventName == "event10" }.role)
        assertEquals(EvdevInputParser.DeviceRole.MOUSE, merged.classifiedNodes.first { it.eventName == "event11" }.role)
    }

    @Test
    fun parseGetEventOutput_handlesSymbolicAndHexCodesAndPermissionErrors() {
        val output = """
            could not get driver version for /dev/input/event1, Permission denied
            add device 1: /dev/input/event9
              bus:      0005
              vendor    046d
              product   b35b
              name:     "BT Virtual-Bridge Keyboard"
              events:
                KEY (0001): KEY_W  KEY_A  KEY_S  KEY_D  KEY_SPACE  KEY_ENTER
            add device 2: /dev/input/event12
              name:     "Wireless Gaming Mouse"
              events:
                KEY (0001): 0110  0111  0112
                REL (0002): 0000  0001  0008
        """.trimIndent()

        val parsed = InputDeviceDiscovery.parseGetEventOutput(output, wordBits = 64)
        assertEquals(listOf("event1:permission_denied"), parsed.errors)
        assertEquals(2, parsed.nodes.size)

        val merged = InputDeviceDiscovery.mergeAndClassifyNodes(
            sysfsNodes = emptyList(),
            procNodes = emptyList(),
            getEventNodes = parsed.nodes,
            devEventNames = setOf("event9", "event12"),
            androidDevices = emptyList(),
            wordBits = 64,
        )
        assertEquals(1, merged.detectedKeyboards)
        assertEquals(1, merged.detectedMice)
        assertEquals("getevent", merged.discoverySource)
    }

    @Test
    fun mergeAndClassifyNodes_correlatesMissingSysfsCapsUsingAndroidDevicesWithoutAssumingIdEqualsEventN() {
        val androidKb = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 42, // Deliberately NOT equal to event7
            name = "Keychron K3",
            vendorId = 0x05AC,
            productId = 0x024F,
            sources = InputDeviceDiscovery.SOURCE_KEYBOARD,
            keyboardType = InputDeviceDiscovery.KEYBOARD_TYPE_ALPHABETIC,
            isExternal = true,
            hasGameplayKeys = true,
        )
        val androidMouse = InputDeviceDiscovery.AndroidInputDeviceInfo(
            id = 43, // Deliberately NOT equal to event8
            name = "Logitech G304",
            vendorId = 0x046D,
            productId = 0xC53F,
            sources = InputDeviceDiscovery.SOURCE_MOUSE,
            isExternal = true,
            hasMouseMotion = true,
        )

        val sysfsMissingCaps = listOf(
            InputDeviceDiscovery.LinuxNodeMetadata(
                eventName = "event7",
                name = "Keychron K3",
                vendorId = 0x05AC,
                productId = 0x024F,
                source = "sysfs",
            ),
            InputDeviceDiscovery.LinuxNodeMetadata(
                eventName = "event7b",
                name = "Keychron K3 Consumer Control",
                vendorId = 0x05AC,
                productId = 0x024F,
                source = "sysfs",
            ),
            InputDeviceDiscovery.LinuxNodeMetadata(
                eventName = "event8",
                name = "Logitech G304",
                vendorId = 0x046D,
                productId = 0xC53F,
                source = "sysfs",
            ),
        )

        val merged = InputDeviceDiscovery.mergeAndClassifyNodes(
            sysfsNodes = sysfsMissingCaps,
            procNodes = emptyList(),
            getEventNodes = emptyList(),
            devEventNames = setOf("event7", "event7b", "event8"),
            androidDevices = listOf(
                androidKb to EvdevInputParser.DeviceRole.KEYBOARD,
                androidMouse to EvdevInputParser.DeviceRole.MOUSE,
            ),
        )

        assertTrue(merged.hadMissingCaps)
        assertEquals(1, merged.detectedKeyboards)
        assertEquals(1, merged.detectedMice)
        assertEquals("android_correlate", merged.discoverySource)
        assertFalse(merged.classifiedNodes.any { it.eventName == "event7b" })
    }

    @Test
    fun classifyPipelineState_distinguishesEveryFailureAndWorkingState() {
        assertEquals(
            "events_received",
            InputDeviceDiscovery.classifyPipelineState(1, 1, 5, 1, 1, 2, 2, 10L, false, false, false),
        )
        assertEquals(
            "reader_operational",
            InputDeviceDiscovery.classifyPipelineState(1, 1, 5, 1, 1, 2, 2, 0L, false, false, false),
        )
        assertEquals(
            "event_node_access_denied",
            InputDeviceDiscovery.classifyPipelineState(1, 1, 5, 1, 1, 0, 0, 0L, false, true, false),
        )
        assertEquals(
            "reader_init_failed",
            InputDeviceDiscovery.classifyPipelineState(1, 1, 5, 1, 1, 0, 0, 0L, false, false, true),
        )
        assertEquals(
            "sysfs_caps_denied",
            InputDeviceDiscovery.classifyPipelineState(1, 1, 5, 0, 0, 0, 0, 0L, true, false, false),
        )
        assertEquals(
            "event_node_not_found",
            InputDeviceDiscovery.classifyPipelineState(1, 1, 0, 0, 0, 0, 0, 0L, false, false, false),
        )
        assertEquals(
            "android_found_linux_unclassified",
            InputDeviceDiscovery.classifyPipelineState(1, 1, 5, 0, 0, 0, 0, 0L, false, false, false),
        )
        assertEquals(
            "no_hardware_connected",
            InputDeviceDiscovery.classifyPipelineState(0, 0, 0, 0, 0, 0, 0, 0L, false, false, false),
        )
    }

    @Test
    fun formatCompactDiagnostics_staysWithin12LinesAnd500CharsAndPreservesFailureAfterStop() {
        val longFailure = "event10:FileNotFoundException: Permission denied; " + "x".repeat(600)
        val stoppedSession = SessionRuntimeSnapshot(
            phase = SessionPhase.STOPPED,
            endReason = "user_stopped",
            androidKeyboardsCount = 1,
            androidMiceCount = 1,
            connectedKeyboardsCount = 1,
            connectedMiceCount = 1,
            activeEvdevReadersCount = 0,
            activeMouseReadersCount = 0,
            discoverySource = "proc",
            selectedInputBackend = "none",
            inputPipelineState = "event_node_access_denied",
            inputReaderFailures = "",
            lastMeaningfulInputFailure = longFailure,
            cursorLockRequested = true,
            cursorHideRuntimeStatus = "inactive",
            cursorConfinementRuntimeStatus = "idle",
        )
        val caps = GameMapperCapabilities(
            probed = true,
            shellUid = 2000,
            shellInputReady = true,
            evdevReadable = false,
            androidKeyboardCount = 1,
            androidMouseCount = 1,
            sysfsNodesCount = 14,
            devInputNodesCount = 14,
            procInputNodesCount = 14,
            getEventStatus = "ok(-ilp:14)",
            multiControlServiceAlive = true,
            multiControlDescriptorOk = true,
            forceHideMethodFound = true,
            cursorHideSupported = true,
            cursorRecenterSupported = true,
        )

        val lines = InputDeviceDiscovery.formatCompactDiagnostics(
            moduleVersion = GameMapperConstants.MODULE_VERSION,
            serviceVersion = GameMapperConstants.USER_SERVICE_VERSION,
            session = stoppedSession,
            caps = caps,
            shizukuStatus = "READY",
            overlayGranted = true,
            editorOpen = false,
            mappingPointsCount = 6,
        )

        assertTrue("Expected <= 12 diagnostic lines, got ${lines.size}", lines.size <= 12)
        assertTrue("Every line must be <= 500 chars", lines.all { it.length <= 500 })
        val joined = lines.joinToString("\n")
        assertTrue(joined.contains("ver:0.1.0-dev.5"))
        assertTrue(joined.contains("android_input=kb:1,mouse:1"))
        assertTrue(joined.contains("linux_input=src:proc"))
        assertTrue(joined.contains("activeReaders:0"))
        assertTrue(joined.contains("state:event_node_access_denied"))
        assertTrue(joined.contains("Permission denied"))
        assertTrue(joined.contains("cursor_probe=state:waiting_mouse"))
        assertTrue(joined.contains("cursor_runtime=req:true"))
    }
}
