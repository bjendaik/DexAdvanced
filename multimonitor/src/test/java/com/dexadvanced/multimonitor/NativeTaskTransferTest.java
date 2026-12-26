package com.dexadvanced.multimonitor;

import android.view.Display;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class NativeTaskTransferTest {

    private static MiracastPlatform.Screen screen(int id, int type, int w, int h, int dpi, int state, int flags) {
        return new MiracastPlatform.Screen(id, "uid:" + id, "D" + id, type, id, w, h, dpi, 60f, state, 0, flags);
    }

    @Test public void parsesFreeformTasksFlagsRootDeskAndSkipsHomeRecents() {
        String sample = ""
                + "Display #0 (activities from top to bottom):\n"
                + "  * Task{abc123 #10 type=home mode=fullscreen U=0}\n"
                + "    realActivity=com.sec.android.app.launcher/.Launcher\n"
                + "    mBounds=Rect(0, 0 - 1440, 3120)\n"
                + "Display #113 (activities from top to bottom):\n"
                + "  * Task{def456 #200 type=standard mode=freeform isLeafTask=false}\n"
                + "    isDeskRoot=true hasChildTasks=true\n"
                + "    mBounds=Rect(0, 0 - 1920, 1080)\n"
                + "  * Task{1a2b3c #54323 type=standard mode=freeform rootTaskId=200}\n"
                + "    realActivity=com.android.chrome/com.google.android.apps.chrome.Main\n"
                + "    mBounds=Rect(100, 120 - 1100, 920)\n"
                + "    numActivities=2\n"
                + "  * Task{4d5e6f #202 type=recents mode=fullscreen}\n"
                + "    realActivity=com.sec.android.app.launcher/.Recents\n"
                + "Display #114 (activities from top to bottom):\n"
                + "  * Task{7890ab #54215 type=standard A=org.mozilla.firefox/.App mode=freeform}\n"
                + "    mBounds=Rect(50, 50 - 950, 750)\n";

        List<NativeTaskTransfer.ActiveTask> tasks = NativeTaskTransfer.parseActiveTasks(sample);
        assertEquals(3, tasks.size());
        assertTrue(tasks.get(0).isDeskOrMultiWindowContainer());
        assertEquals(54323, tasks.get(1).taskId());
        assertEquals(113, tasks.get(1).displayId());
        assertEquals(200, tasks.get(1).rootTaskId());
        assertFalse(tasks.get(1).isDeskOrMultiWindowContainer());
        assertEquals(54215, tasks.get(2).taskId());
        assertEquals(114, tasks.get(2).displayId());
    }

    @Test public void predictsNextExternalDisplayDynamicallyWithoutPhoneOrVirtual() {
        var screens = List.of(
                screen(0, MiracastPlatform.TYPE_UNKNOWN, 1440, 3120, 480, Display.STATE_ON, 0),
                screen(113, MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(114, MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(120, MiracastPlatform.TYPE_VIRTUAL, 1920, 1080, 160, Display.STATE_ON, Display.FLAG_PRIVATE)
        );
        assertEquals(114, NativeTaskTransfer.resolvePredictedNextDisplayId(113, screens));
        assertEquals(113, NativeTaskTransfer.resolvePredictedNextDisplayId(114, screens));
        assertEquals(-1, NativeTaskTransfer.resolvePredictedNextDisplayId(0, screens));
    }

    @Test public void computesRestoredFreeformBoundsAcrossMixedDpiAndResolution() {
        String same = NativeTaskTransfer.computeRestoredBounds("Rect(100,120-900,720)", 1920, 1080, 160, 1920, 1080, 160);
        assertEquals("Rect(100,120-900,720)", same);

        // Higher target DPI scales window up while clamping safely inside target display bounds.
        String scaled = NativeTaskTransfer.computeRestoredBounds("Rect(1000,600-1800,1000)", 1920, 1080, 160, 1280, 720, 240);
        assertEquals("Rect(80,120-1280,720)", scaled);
        assertEquals("UNKNOWN", NativeTaskTransfer.computeRestoredBounds("UNKNOWN", 1920, 1080, 160, 1920, 1080, 160));
    }

    @Test public void classifiesAllSevenDev7TransferVerdictsStrictly() {
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET,
                NativeTaskTransfer.classifyTransferVerdict(113, 114, 114, true, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_WRONG_DISPLAY,
                NativeTaskTransfer.classifyTransferVerdict(113, 114, 0, true, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.NOT_MOVED,
                NativeTaskTransfer.classifyTransferVerdict(113, 114, 113, true, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.PERMISSION_DENIED,
                NativeTaskTransfer.classifyTransferVerdict(113, 114, -1, false, "FAIL SecurityException: Permission denial"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.UNSUPPORTED,
                NativeTaskTransfer.classifyTransferVerdict(113, 114, -1, false, "moveTaskToDisplay: METHOD_NOT_FOUND(int,int)"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.FAILED,
                NativeTaskTransfer.classifyTransferVerdict(113, 114, -1, false, "FAIL wmshell error=timeout"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.UNKNOWN,
                NativeTaskTransfer.classifyTransferVerdict(113, 114, -1, false, "OK exit=0"));
    }
}
