package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class NativeTaskTransferTest {

    @Test public void validatesLocalBoundsAndRejectsImpossibleIntermediateRect() {
        assertTrue(NativeTaskTransfer.isValidLocalBounds("Rect(100,120-900,720)", 1920, 1080));
        // DEV7 observed invalid intermediate rect outside 1920x1080!
        assertFalse(NativeTaskTransfer.isValidLocalBounds("Rect(3850,1098-4806,2122)", 1920, 1080));
        assertFalse(NativeTaskTransfer.isValidLocalBounds("Rect(100,100-50,50)", 1920, 1080));
        assertEquals("UNKNOWN", NativeTaskTransfer.computeRestoredBounds("Rect(3850,1098-4806,2122)", 1920, 1080, 160, 1920, 1080, 160));
    }

    @Test public void flagsMinimizedDeskAndRootDeskContainers() {
        String sample = ""
                + "Display #125 (activities from top to bottom):\n"
                + "  * Task{def456 #200 type=standard mode=freeform MinimizedDesk isLeafTask=false}\n"
                + "    mBounds=Rect(0, 0 - 1920, 1080)\n"
                + "  * Task{1a2b3c #54323 type=standard mode=freeform rootTaskId=200}\n"
                + "    realActivity=com.dexadvanced.lab/.MainActivity\n"
                + "    mBounds=Rect(100, 120 - 1100, 920)\n";
        List<NativeTaskTransfer.ActiveTask> tasks = NativeTaskTransfer.parseActiveTasks(sample);
        assertEquals(2, tasks.size());
        assertTrue(tasks.get(0).isDeskOrMultiWindowContainer());
        assertFalse(tasks.get(1).isDeskOrMultiWindowContainer());
    }

    @Test public void classifiesDev8VerdictsStrictlyIncludingWrongDisplayAndModeFlip() {
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET,
                NativeTaskTransfer.classifyTransferVerdict(125, 126, "freeform", 126, "freeform", true, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_WRONG_DISPLAY,
                NativeTaskTransfer.classifyTransferVerdict(126, 125, "freeform", 0, "fullscreen", true, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.WINDOWING_MODE_CHANGED_UNEXPECTEDLY,
                NativeTaskTransfer.classifyTransferVerdict(125, 126, "freeform", 126, "fullscreen", true, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.TASK_NOT_MOVED,
                NativeTaskTransfer.classifyTransferVerdict(125, 126, "freeform", 125, "freeform", true, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.TASK_VANISHED,
                NativeTaskTransfer.classifyTransferVerdict(125, 126, "freeform", -1, "unknown", false, "OK exit=0"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.EXACT_TARGET_TRANSFER_UNSUPPORTED,
                NativeTaskTransfer.classifyTransferVerdict(125, 126, "freeform", -1, "unknown", false, "EXACT_TARGET_TRANSFER_UNSUPPORTED"));
        assertEquals(EdgeSnapRecoveryStateMachine.TransferVerdict.PERMISSION_DENIED,
                NativeTaskTransfer.classifyTransferVerdict(125, 126, "freeform", -1, "unknown", false, "FAIL SecurityException: denied"));
    }
}
