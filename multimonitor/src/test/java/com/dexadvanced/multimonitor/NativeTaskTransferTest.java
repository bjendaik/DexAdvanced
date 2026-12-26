package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class NativeTaskTransferTest {

    @Test public void parsesFreeformTasksFlagsRootDeskAndSkipsHomeRecents() {
        String sample = ""
                + "Display #0 (activities from top to bottom):\n"
                + "  * Task{abc123 #10 type=home mode=fullscreen U=0}\n"
                + "    realActivity=com.sec.android.app.launcher/.Launcher\n"
                + "    mBounds=Rect(0, 0 - 1440, 3120)\n"
                + "Display #2 (activities from top to bottom):\n"
                + "  * Task{def456 #200 type=standard mode=freeform isLeafTask=false}\n"
                + "    isDeskRoot=true hasChildTasks=true\n"
                + "    mBounds=Rect(0, 0 - 1920, 1080)\n"
                + "  * Task{ghi789 #201 type=standard mode=freeform rootTaskId=200}\n"
                + "    realActivity=com.android.chrome/com.google.android.apps.chrome.Main\n"
                + "    mBounds=Rect(100, 120 - 1100, 920)\n"
                + "    numActivities=2\n"
                + "  * Task{jkl012 #202 type=recents mode=fullscreen}\n"
                + "    realActivity=com.sec.android.app.launcher/.Recents\n"
                + "Display #3 (activities from top to bottom):\n"
                + "  * Task{mno345 #301 type=standard A=org.mozilla.firefox/.App mode=freeform}\n"
                + "    mBounds=Rect(50, 50 - 950, 750)\n";

        List<NativeTaskTransfer.ActiveTask> tasks = NativeTaskTransfer.parseActiveTasks(sample);
        assertEquals(3, tasks.size());

        var desk = tasks.get(0);
        assertEquals(200, desk.taskId());
        assertEquals(2, desk.displayId());
        assertTrue(desk.isDeskOrMultiWindowContainer());

        var chrome = tasks.get(1);
        assertEquals(201, chrome.taskId());
        assertEquals(2, chrome.displayId());
        assertEquals(200, chrome.rootTaskId());
        assertEquals("freeform", chrome.windowingMode());
        assertEquals("Rect(100,120-1100,920)", chrome.bounds());
        assertEquals(2, chrome.numActivities());
        assertFalse(chrome.isDeskOrMultiWindowContainer());
        assertTrue(chrome.component().contains("com.android.chrome"));

        var fx = tasks.get(2);
        assertEquals(301, fx.taskId());
        assertEquals(3, fx.displayId());
        assertEquals("Rect(50,50-950,750)", fx.bounds());
        assertFalse(fx.isDeskOrMultiWindowContainer());
    }

    @Test public void handlesEmptyOrGarbageDumpsysGracefully() {
        assertTrue(NativeTaskTransfer.parseActiveTasks(null).isEmpty());
        assertTrue(NativeTaskTransfer.parseActiveTasks("").isEmpty());
        assertTrue(NativeTaskTransfer.parseActiveTasks("no tasks here\njust noise").isEmpty());
    }
}
