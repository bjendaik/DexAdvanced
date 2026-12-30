package com.dexadvanced.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTaskParserTest {

    private val sampleOneUiDump = """
        Display #0 (activities from top to bottom):
          * Task{1111111 #100 type=home mode=fullscreen visible=true}
            mBounds=Rect(0, 0 - 1440, 3120)
            realActivity=com.sec.android.app.launcher/.activities.LauncherActivity
          * Task{2222222 #105 type=standard mode=fullscreen visible=true}
            mBounds=Rect(0, 0 - 1440, 3120)
            realActivity=com.android.chrome/com.google.android.apps.chrome.Main
        Display #4 (activities from top to bottom):
          * Task{82832df #54421 name=Desk type=undefined mode=freeform visible=true visibleRequested=true sz=2}
            * Task{2559424 #54192 type=standard rootTaskId=54421 mode=freeform visible=true}
              mBounds=Rect(0, 0 - 960, 1024)
              realActivity=com.samsung.android.app.notes/.memolist.MemoListActivity
            * Task{3559424 #54195 type=standard rootTaskId=54421 mode=freeform visible=true}
              mBounds=Rect(960, 0 - 1920, 1024)
              realActivity=com.sec.android.app.myfiles/.common.MainActivity
          * Task{9999999 #54499 name=MinimizedDesk type=undefined mode=freeform visible=false sz=1}
            * Task{4559424 #54200 type=standard rootTaskId=54499 mode=freeform visible=false}
              mBounds=Rect(100, 100 - 900, 700)
              realActivity=com.google.android.youtube/.HomeActivity
        Resumed activities in task display areas:
          Display #4: ActivityRecord{abc com.samsung.android.app.notes/.memolist.MemoListActivity}
    """.trimIndent()

    @Test
    fun parsesTasksDesksAndMinimizedTasksAccurately() {
        val tasks = WorkspaceTaskParser.parseActiveTasks(sampleOneUiDump)
        val userTasks = tasks.filter { it.isStandardUserTask }
        assertEquals(3, userTasks.size) // Chrome on d0, Notes & MyFiles on d4 (YouTube is in MinimizedDesk!)

        val notes = userTasks.first { it.packageName == "com.samsung.android.app.notes" }
        assertEquals(4, notes.displayId)
        assertEquals(54421, notes.rootTaskId)
        assertEquals("freeform", notes.windowingMode)
        assertEquals(PixelRect(0, 0, 960, 1024), notes.bounds)
        assertTrue(notes.visible)
        assertFalse(notes.isMinimizedDesk)

        val desks = WorkspaceTaskParser.parseDesks(sampleOneUiDump)
        assertEquals(1, desks.size)
        assertEquals(54421, desks[0].deskId)
        assertEquals(4, desks[0].displayId)
        assertEquals(54421, WorkspaceTaskParser.resolveDeskIdForDisplay(desks, 4))
    }

    @Test
    fun parsesWindowDisplayWorkAreaExcludingTaskbarInsets() {
        val windowDump = """
            Display: mDisplayId=4
              init=1920x1080 160dpi cur=1920x1080 app=1920x1024 rng=1080x1024-1920x1024
              InsetsSource{id=3 type=taskbar frame=[0,1024][1920,1080] visible=true}
            Display: mDisplayId=0
              init=1440x3120 560dpi cur=1440x3120 app=1440x3000
              InsetsSource{id=1 type=statusBars frame=[0,0][1440,96] visible=true}
              InsetsSource{id=2 type=navigationBars frame=[0,3000][1440,3120] visible=true}
        """.trimIndent()

        val areas = WorkspaceTaskParser.parseDisplayWorkAreas(windowDump)
        assertNotNull(areas[4])
        assertEquals(PixelRect(0, 0, 1920, 1024), areas[4]!!.workArea)
        assertEquals("insets_source", areas[4]!!.source)

        assertNotNull(areas[0])
        assertEquals(PixelRect(0, 96, 1440, 3000), areas[0]!!.workArea)
    }

    @Test
    fun classifiesPlacementOutcomesHonestly() {
        val requested = PixelRect(0, 0, 960, 1024)
        val exactTask = WorkspaceTaskParser.ParsedTask(
            taskId = 10, displayId = 4, rootTaskId = 54421,
            packageName = "pkg.a", className = "pkg.a.Main", component = "pkg.a/.Main",
            type = "standard", windowingMode = "freeform",
            bounds = PixelRect(0, 12, 960, 1024), // within 48px tolerance
            visible = true, resizeMode = "", isDeskOrContainer = false, isMinimizedDesk = false,
        )
        assertEquals(
            AppLaunchOutcome.LAUNCHED_AND_PLACED,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, exactTask),
        )

        val clampedTask = exactTask.copy(bounds = PixelRect(0, 0, 1200, 1024))
        assertEquals(
            AppLaunchOutcome.LAUNCHED_BOUNDS_ADJUSTED,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, clampedTask),
        )

        val nonFreeformTask = exactTask.copy(windowingMode = "fullscreen")
        assertEquals(
            AppLaunchOutcome.LAUNCHED_FREEFORM_UNSUPPORTED,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, nonFreeformTask),
        )

        val wrongDisplayTask = exactTask.copy(displayId = 0)
        assertEquals(
            AppLaunchOutcome.LAUNCHED_WRONG_DISPLAY,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, wrongDisplayTask),
        )

        assertEquals(
            AppLaunchOutcome.LAUNCH_FAILED,
            WorkspaceTaskParser.classifyPlacementOutcome(false, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, null),
        )
    }

    @Test
    fun isolatesParentTaskBoundsFromChildTaskFragmentsLikeSamsungSettings() {
        val settingsDump = """
            Display #4 (activities from top to bottom):
              * Task{82832df #54421 name=Desk type=undefined mode=freeform visible=true visibleRequested=true sz=1}
                * Task{abc1234 #54510 type=standard rootTaskId=54421 mode=freeform visible=true A=1000:com.android.settings minWidth=420 minHeight=420}
                  bounds=Rect(0, 0 - 960, 1024)
                  * TaskFragment{frag1 mode=multi-window visible=true}
                    mBounds=Rect(0, 0 - 360, 1024)
                    * ActivityRecord{act1 com.android.settings/.homepage.SettingsHomepageActivity}
                  * TaskFragment{frag2 mode=multi-window visible=true}
                    mBounds=Rect(360, 0 - 960, 1024)
                    * ActivityRecord{act2 com.android.settings/.SubSettings}
        """.trimIndent()

        val tasks = WorkspaceTaskParser.parseActiveTasks(settingsDump)
        // Desk container must NOT be returned by findLeafTaskById
        assertEquals(null, WorkspaceTaskParser.findLeafTaskById(tasks, 54421))

        val settings = WorkspaceTaskParser.findLeafTaskById(tasks, 54510)
        assertNotNull(settings)
        assertEquals("com.android.settings", settings!!.packageName)
        assertEquals("freeform", settings.windowingMode)
        // Must keep parent Task bounds (0,0-960,1024), NOT child TaskFragment bounds (0,0-360,1024)!
        assertEquals(PixelRect(0, 0, 960, 1024), settings.bounds)
        assertEquals(420, settings.minWidth)
        assertTrue(WorkspaceTaskParser.boundsMatches(PixelRect(0, 0, 960, 1024), settings.bounds))
    }

    @Test
    fun findReusableTaskFindsMinimizedLeafTaskForRestoreWithoutDuplication() {
        val tasks = WorkspaceTaskParser.parseActiveTasks(sampleOneUiDump)
        val minimizedYoutube = WorkspaceTaskParser.findReusableTask(tasks, "com.google.android.youtube", 4)
        assertNotNull(minimizedYoutube)
        assertEquals(54200, minimizedYoutube!!.taskId)
        assertTrue(minimizedYoutube.isMinimizedDesk)
        assertTrue(minimizedYoutube.isLeafStandardTask)
        // Capture Current Layout uses isStandardUserTask which still excludes MinimizedDesk
        assertFalse(minimizedYoutube.isStandardUserTask)
    }
}
