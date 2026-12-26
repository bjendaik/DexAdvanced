package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class NativeTaskTransferTest {

    @Test public void validatesLocalBoundsAndRejectsImpossibleIntermediateRect() {
        assertTrue(NativeTaskTransfer.isValidLocalBounds("Rect(100,120-900,720)", 1920, 1080));
        assertFalse(NativeTaskTransfer.isValidLocalBounds("Rect(3926,1088-4882,2112)", 1920, 1080));
        assertFalse(NativeTaskTransfer.isValidLocalBounds("Rect(100,100-50,50)", 1920, 1080));
    }

    @Test public void flagsMinimizedDeskAndRootDeskContainers() {
        String sample = ""
                + "Display #127 (activities from top to bottom):\n"
                + "  * Task{def456 #54421 name=Desk type=undefined mode=freeform isLeafTask=false}\n"
                + "    mBounds=Rect(0, 0 - 1920, 1080)\n"
                + "  * Task{1a2b3c #54192 type=standard mode=freeform rootTaskId=54421}\n"
                + "    realActivity=com.google.android.apps.antigravity/.MainActivity\n"
                + "    mBounds=Rect(100, 120 - 1100, 920)\n";
        List<NativeTaskTransfer.ActiveTask> tasks = NativeTaskTransfer.parseActiveTasks(sample);
        assertEquals(2, tasks.size());
        assertTrue(tasks.get(0).isDeskOrMultiWindowContainer());
        assertFalse(tasks.get(1).isDeskOrMultiWindowContainer());
    }

    @Test public void classifiesMoveTaskToDeskVerdictsStrictlyByTaskDisplayDeskAndMode() {
        var movedOk = new NativeTaskTransfer.ActiveTask(54192, 128, 54425, "app/.Main", "standard", "freeform", "Rect(0,0-800,600)", 1, true, false);
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 127, 128, 54425, "freeform", movedOk, true, "OK"));

        // Wrong desk on right display -> TRANSFER_UNVERIFIED!
        var wrongDesk = new NativeTaskTransfer.ActiveTask(54192, 128, 99999, "app/.Main", "standard", "freeform", "Rect(0,0-800,600)", 1, true, false);
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.TRANSFER_UNVERIFIED,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 127, 128, 54425, "freeform", wrongDesk, true, "OK"));

        // Mode flipped from freeform to fullscreen -> WINDOWING_MODE_CHANGED_UNEXPECTEDLY!
        var flipped = new NativeTaskTransfer.ActiveTask(54192, 128, 54425, "app/.Main", "standard", "fullscreen", "Rect(0,0-1920,1080)", 1, true, false);
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.WINDOWING_MODE_CHANGED_UNEXPECTEDLY,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 127, 128, 54425, "freeform", flipped, true, "OK"));

        // Wrong display (e.g. landed on d0 phone) -> MOVED_TO_WRONG_DISPLAY!
        var wrongDisp = new NativeTaskTransfer.ActiveTask(54192, 0, 1, "app/.Main", "standard", "fullscreen", "Rect(0,0-1080,2340)", 1, true, false);
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_WRONG_DISPLAY,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 128, 127, 54421, "freeform", wrongDisp, true, "OK"));

        // Missing post-operation snapshot -> TRANSFER_UNVERIFIED (never TASK_VANISHED!)
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.TRANSFER_UNVERIFIED,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 127, 128, 54425, "freeform", null, false, "OK"));

        // Snapshot collected and task absent -> TASK_VANISHED
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.TASK_VANISHED,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 127, 128, 54425, "freeform", null, true, "OK"));

        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.PERMISSION_DENIED,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 127, 128, 54425, "freeform", null, false, "SecurityException: denied"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.COMMAND_FAILED,
                NativeTaskTransfer.classifyDeskTransferVerdict(54192, 127, 128, 54425, "freeform", null, false, "Invalid command: foo"));
    }
}
