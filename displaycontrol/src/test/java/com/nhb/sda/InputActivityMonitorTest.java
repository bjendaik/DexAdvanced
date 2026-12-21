package com.nhb.sda;

import java.io.BufferedReader;
import java.io.StringReader;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class InputActivityMonitorTest {
    @Test public void parsesPointerCursorAndEventMarkersIgnoringAgingQueueCounters() {
        String a = "Input Dispatcher State:\n  PointerController:\n    Position: (512.0, 340.5)\n"
                + "  RecentQueue: length=2\n    MotionEvent, age=14045ms\n";
        String aLater = "Input Dispatcher State:\n  PointerController:\n    Position: (512.0, 340.5)\n"
                + "  RecentQueue: length=2\n    MotionEvent, age=17200ms\n";
        String b = "Input Dispatcher State:\n  PointerController:\n    Position: (528.0, 340.5)\n"
                + "  RecentQueue: length=2\n    MotionEvent, age=120ms\n";
        String sigA = InputActivityMonitor.parseInputCursorSignature(a);
        String sigALater = InputActivityMonitor.parseInputCursorSignature(aLater);
        String sigB = InputActivityMonitor.parseInputCursorSignature(b);
        assertFalse(sigA.isEmpty());
        assertEquals("Idle RecentQueue aging must not trigger fake activity", sigA, sigALater);
        assertNotEquals(sigA, sigB);
    }

    @Test public void detectsExternalMonitorPointerChoreographerPast16Kb() throws Exception {
        StringBuilder bigDump = new StringBuilder();
        bigDump.append("Event Hub State:\n");
        for (int i = 0; i < 600; i++) {
            bigDump.append("  Device ").append(i).append(": keylayout descriptor padding line 0123456789abcdef\n");
        }
        assertTrue(bigDump.length() > 32768);
        String tailA = "PointerChoreographer:\n"
                + "  MousePointerControllers:\n"
                + "    displayId=0:\n"
                + "      Presentation: POINTER\n"
                + "      Position: (100.0, 200.0)\n"
                + "    displayId=2:\n"
                + "      Presentation: POINTER\n"
                + "      Position: (960.0, 540.0)\n"
                + "  RecentQueue: length=2\n"
                + "    MotionEvent(deviceId=9, source=MOUSE, displayId=2, action=HOVER_MOVE, x=960.0, y=540.0), age=100ms\n";
        String tailB = "PointerChoreographer:\n"
                + "  MousePointerControllers:\n"
                + "    displayId=0:\n"
                + "      Presentation: POINTER\n"
                + "      Position: (100.0, 200.0)\n"
                + "    displayId=2:\n"
                + "      Presentation: POINTER\n"
                + "      Position: (1012.5, 540.0)\n"
                + "  RecentQueue: length=2\n"
                + "    MotionEvent(deviceId=9, source=MOUSE, displayId=2, action=HOVER_MOVE, x=1012.5, y=540.0), age=5ms\n";
        StringBuilder filteredA = new StringBuilder();
        int[] rawA = {0};
        InputActivityMonitor.filterInputDumpStream(new BufferedReader(new StringReader(bigDump + tailA)), filteredA, rawA);
        StringBuilder filteredB = new StringBuilder();
        int[] rawB = {0};
        InputActivityMonitor.filterInputDumpStream(new BufferedReader(new StringReader(bigDump + tailB)), filteredB, rawB);
        assertTrue(rawA[0] > 32768);
        String sigA = InputActivityMonitor.parseInputCursorSignature(filteredA.toString());
        String sigB = InputActivityMonitor.parseInputCursorSignature(filteredB.toString());
        assertFalse("Filtered dump past 16KB must retain external DeX pointer position", sigA.isEmpty());
        assertNotEquals("Moving mouse on external display must change signature", sigA, sigB);
    }

    @Test public void detectsKeyboardOrTouchEventTimeAndActivePressOnly() {
        String key1 = "  RecentQueue:\n    KeyEvent, eventTime=100500, seq=42, age=50ms\n";
        String key1Later = "  RecentQueue:\n    KeyEvent, eventTime=100500, seq=42, age=3500ms\n";
        String key2 = "  RecentQueue:\n    KeyEvent, eventTime=104200, seq=43, age=20ms\n";
        assertEquals(InputActivityMonitor.parseInputCursorSignature(key1),
                InputActivityMonitor.parseInputCursorSignature(key1Later));
        assertNotEquals(InputActivityMonitor.parseInputCursorSignature(key1),
                InputActivityMonitor.parseInputCursorSignature(key2));

        assertTrue(InputActivityMonitor.isTouchOrButtonActive("  TouchState: down=true, pointers=1\n"));
        assertTrue(InputActivityMonitor.isTouchOrButtonActive("  ButtonState: 0x00000001\n"));
        // mInTouchMode stays true permanently after touch and must NOT trigger activity.
        assertFalse(InputActivityMonitor.isTouchOrButtonActive("  mInTouchMode=true\n  TouchState: down=false, pointers=0\n"));
    }

    @Test public void selectsOnlyMouseKeyboardTouchAndSkipsSensorsAndSwitches() {
        String dump = "add device 1: /dev/input/event5\n"
                + "  name: \"accelerometer_sensor\"\n"
                + "  events:\n"
                + "    ABS (0003): 0000  : value 0\n"
                + "                0001  : value 0\n"
                + "add device 2: /dev/input/event4\n"
                + "  name: \"Logitech USB Receiver Mouse\"\n"
                + "  events:\n"
                + "    KEY (0001): 0110  0111\n"
                + "    REL (0002): 0000  0001\n"
                + "add device 3: /dev/input/event2\n"
                + "  name: \"sec_touchscreen\"\n"
                + "  events:\n"
                + "    ABS (0003): 0035  : value 0\n"
                + "add device 4: /dev/input/event6\n"
                + "  name: \"grip_sensor_key\"\n"
                + "  events:\n"
                + "    KEY (0001): 0200\n"
                + "add device 5: /dev/input/event7\n"
                + "  name: \"Bluetooth Keyboard\"\n"
                + "  events:\n"
                + "    KEY (0001): 001e  0030\n";
        assertEquals(List.of("/dev/input/event4", "/dev/input/event2", "/dev/input/event7"),
                InputActivityMonitor.parseHidEvdevNodes(dump));
    }

    @Test public void filtersRelevantEvdevEventTypesOnly() {
        assertTrue(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event4: 0002 0000 00000003"));
        assertTrue(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event2: 0001 0110 00000001"));
        assertTrue(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event2: 0003 0035 000001a0"));
        assertFalse(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event2: 0000 0000 00000000"));
        assertFalse(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event2: 0004 0004 00070004"));
        assertFalse(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event2: 0005 0000 00000001"));
    }
}
