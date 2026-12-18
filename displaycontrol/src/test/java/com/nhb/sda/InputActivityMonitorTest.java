package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class InputActivityMonitorTest {
    @Test public void parsesPowerManagerLastUserActivityTimestamps() {
        String dump = "POWER MANAGER (dumpsys power)\n"
                + "  mWakefulness=Awake\n"
                + "  mLastUserActivityTime(excludingAttention)=538707407\n"
                + "  mLastUserActivityTimeRealtime=656548643\n"
                + "  mLastUserActivityTime=522482769\n";
        assertEquals(656548643L, InputActivityMonitor.parsePowerLastUserActivityMs(dump));
        assertEquals(-1L, InputActivityMonitor.parsePowerLastUserActivityMs("no data"));
    }

    @Test public void parsesPointerCursorAndTouchSignatureIgnoringAgingQueueCounters() {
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

    @Test public void selectsOnlyHidNodesAndSkipsSensorsInGeteventOutput() {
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
                + "    ABS (0003): 0035  : value 0\n";
        assertEquals(java.util.List.of("/dev/input/event4", "/dev/input/event2"),
                InputActivityMonitor.parseHidEvdevNodes(dump));
    }

    @Test public void filtersRelevantEvdevAndMotionThresholds() {
        assertTrue(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event4: 0002 0000 00000003"));
        assertTrue(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event2: 0001 0110 00000001"));
        assertFalse(InputActivityMonitor.isRelevantEvdevLine("/dev/input/event2: 0000 0000 00000000"));

        assertTrue(InputActivityMonitor.isHighMotionOrGame(true, 0.0, 0.0));
        assertTrue(InputActivityMonitor.isHighMotionOrGame(false, 60.0, 0.0));
        assertFalse(InputActivityMonitor.isHighMotionOrGame(false, 2.0, 0.0));
    }

    @Test public void parsesSurfaceFlingerRenderRateAndFlipsFromS24UltraExcerpt() {
        String sfDump = "Pacesetter Display 4630946315032985731\n"
                + "  renderRate=120.00 Hz\n"
                + "Follower Display 4633127787861907461\n"
                + "  renderRate=240.00 Hz\n"
                + "  mPageFlipCount=91234\n";
        var sf = new SurfaceFlingerController();
        assertEquals(120f, sf.renderRateForDisplay(sfDump, "4630946315032985731"), 0.01f);
        assertEquals(240f, sf.renderRateForDisplay(sfDump, "4633127787861907461"), 0.01f);
        assertEquals(91234L, InputActivityMonitor.parseSurfaceFlingerFlips(sfDump));
    }
}
