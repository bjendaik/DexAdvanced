package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.*;

public class PhysicalButtonStateObserverTest {

    @Test public void detectsCompositeHidMouseAndExcludesDev2VirtualMouse() {
        String dump = ""
                + "Event Hub State:\n"
                + "  12: SIGMACHIP USB Keyboard Mouse\n"
                + "    Classes: CURSOR | EXTERNAL\n"
                + "    Path: /dev/input/event12\n"
                + "  19: DexAdvanced Drag Reset\n"
                + "    Classes: CURSOR | VIRTUAL\n"
                + "    Path: /dev/input/event19\n"
                + "Input Reader State:\n"
                + "  Device 7: SIGMACHIP USB Keyboard Mouse\n"
                + "    IsVirtualDevice: false\n"
                + "    Sources: KEYBOARD | DPAD | MOUSE | JOYSTICK\n"
                + "    Location: usb-xhci-hcd.1.auto-1/input1\n"
                + "  Device 11: DexAdvanced Drag Reset\n"
                + "    IsVirtualDevice: false\n"
                + "    Sources: MOUSE\n"
                + "    Location: dexadvanced-window-drag-reset\n";

        var mice = PhysicalButtonStateObserver.parseDumpsysInputDevices(dump);
        assertEquals(1, mice.size());
        var m = mice.get(0);
        assertEquals("SIGMACHIP USB Keyboard Mouse", m.name());
        assertEquals(7, m.inputReaderId());
        assertEquals(12, m.eventHubId());
        assertEquals("/dev/input/event12", m.path());
        assertTrue(m.classes().contains("CURSOR"));
        assertTrue(m.sources().contains("KEYBOARD"));
        assertTrue(m.sources().contains("MOUSE"));
    }
}
