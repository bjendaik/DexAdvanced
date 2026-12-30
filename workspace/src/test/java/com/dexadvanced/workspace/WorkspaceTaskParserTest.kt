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
        val workArea = PixelRect(0, 0, 1920, 1024)
        val exactTask = WorkspaceTaskParser.ParsedTask(
            taskId = 10, displayId = 4, rootTaskId = 54421,
            packageName = "pkg.a", className = "pkg.a.Main", component = "pkg.a/.Main",
            type = "standard", windowingMode = "freeform",
            bounds = PixelRect(0, 12, 960, 1024), // within 56px tolerance
            visible = true, resizeMode = "", isDeskOrContainer = false, isMinimizedDesk = false,
        )
        assertEquals(
            AppLaunchOutcome.LAUNCHED_AND_PLACED,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, exactTask),
        )

        // Anchored at requested origin, expanded wider due to explicit minWidth -> SIZE_CONSTRAINED
        val minClampedTask = exactTask.copy(bounds = PixelRect(0, 0, 1200, 1024), minWidth = 1180)
        assertEquals(
            AppLaunchOutcome.LAUNCHED_SIZE_CONSTRAINED,
            WorkspaceTaskParser.classifyPlacementOutcome(
                started = true,
                targetDisplayId = 4,
                requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = requested,
                verifiedTask = minClampedTask,
                resizeAttempted = true,
                workArea = workArea,
            ),
        )

        // Wrong position & smaller/shifted bounds -> MISPLACED (not size constrained)
        val misplacedTask = exactTask.copy(bounds = PixelRect(320, 160, 1100, 900))
        assertEquals(
            AppLaunchOutcome.LAUNCHED_MISPLACED,
            WorkspaceTaskParser.classifyPlacementOutcome(
                started = true,
                targetDisplayId = 4,
                requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = requested,
                verifiedTask = misplacedTask,
                resizeAttempted = true,
                workArea = workArea,
            ),
        )

        // Non-freeform mode -> MISPLACED
        val nonFreeformTask = exactTask.copy(windowingMode = "fullscreen")
        assertEquals(
            AppLaunchOutcome.LAUNCHED_MISPLACED,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, nonFreeformTask),
        )

        // Wrong display -> WRONG_DISPLAY
        val wrongDisplayTask = exactTask.copy(displayId = 0)
        assertEquals(
            AppLaunchOutcome.LAUNCHED_WRONG_DISPLAY,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, wrongDisplayTask),
        )

        // Started cleanly, task unreadable/unverified -> UNVERIFIED (NEVER LAUNCH_FAILED!)
        assertEquals(
            AppLaunchOutcome.LAUNCHED_UNVERIFIED,
            WorkspaceTaskParser.classifyPlacementOutcome(true, 4, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, requested, null),
        )

        // Really failed to start -> LAUNCH_FAILED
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
    fun resolvesTaskWhenTaskAffinityDiffersFromPackageNameOrTypeOmitted() {
        val affinityMismatchDump = """
            Display #4 (activities from top to bottom):
              * Task{82832df #54421 name=Desk type=undefined mode=freeform visible=true sz=2}
                * Task{aaa1111 #60101 rootTaskId=54421 mode=freeform visible=false A=10245:custom.affinity.browser}
                  mBounds=Rect(0, 0 - 960, 1024)
                  realActivity=com.sec.android.app.sbrowser/.SBrowserMainActivity
                * Task{bbb2222 #60102 rootTaskId=54421 mode=freeform visible=true A=10300:docs_affinity}
                  mBounds=Rect(960, 0 - 1920, 1024)
                  * ActivityRecord{9999 u0 com.example.editor/.MainEditorActivity t60102}
        """.trimIndent()

        val tasks = WorkspaceTaskParser.parseActiveTasks(affinityMismatchDump)
        // Occluded window (visible=false) with custom affinity & omitted type=standard must still be found!
        val browser = WorkspaceTaskParser.selectBestTask(
            tasks = tasks,
            packageName = "com.sec.android.app.sbrowser",
            preferredDisplayId = 4,
        )
        assertNotNull(browser)
        assertEquals(60101, browser!!.taskId)
        assertEquals("com.sec.android.app.sbrowser", browser.packageName)

        // Task whose real package appears only in child ActivityRecord must still resolve without corrupting parent bounds!
        val editor = WorkspaceTaskParser.selectBestTask(
            tasks = tasks,
            packageName = "com.example.editor",
            preferredDisplayId = 4,
        )
        assertNotNull(editor)
        assertEquals(60102, editor!!.taskId)
        assertEquals(PixelRect(960, 0, 1920, 1024), editor.bounds)
    }

    @Test
    fun selectBestTaskPrefersNewActiveTaskOnTargetDisplayOverStalePreferredTaskId() {
        val stalePhoneTask = WorkspaceTaskParser.ParsedTask(
            taskId = 200, displayId = 0, rootTaskId = 200,
            packageName = "com.example.mail", className = "com.example.mail.Splash", component = "com.example.mail/.Splash",
            type = "standard", windowingMode = "fullscreen",
            bounds = PixelRect(0, 0, 1440, 3120),
            visible = false, resizeMode = "", isDeskOrContainer = false, isMinimizedDesk = false,
        )
        val newDexTask = WorkspaceTaskParser.ParsedTask(
            taskId = 54999, displayId = 4, rootTaskId = 54421,
            packageName = "com.example.mail", className = "com.example.mail.Inbox", component = "com.example.mail/.Inbox",
            type = "standard", windowingMode = "freeform",
            bounds = PixelRect(0, 0, 960, 1024),
            visible = true, resizeMode = "", isDeskOrContainer = false, isMinimizedDesk = false,
        )

        val chosen = WorkspaceTaskParser.selectBestTask(
            tasks = listOf(stalePhoneTask, newDexTask),
            packageName = "com.example.mail",
            preferredDisplayId = 4,
            preferredTaskId = 200,
            preLaunchTaskIds = setOf(200),
        )
        assertNotNull(chosen)
        assertEquals(54999, chosen!!.taskId)
        assertEquals(4, chosen.displayId)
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

    @Test
    fun parsesOrganizerDesksAndMDisplayIdWithoutInferringFromSingleLeafTask() {
        val dump = """
            Display: mDisplayId=410
              * Task{aaa1111 #90101 type=standard rootTaskId=90999 mode=freeform visible=true}
                mBounds=Rect(100, 100 - 800, 600)
                realActivity=com.example.alpha/.MainActivity
            RootTaskDesksOrganizer:
              displayId=410 activeDeskId=90999
              Desk #90999 displayId=410 active=true
              MinimizedDesk #90998 displayId=410
        """.trimIndent()

        val result = WorkspaceTaskParser.parseDesksDetailed(dump, targetDisplayId = 410)
        assertEquals(1, result.displayDeskCount)
        assertEquals("desk_organizer", result.source)
        assertFalse(result.ambiguous)
        assertEquals(90999, WorkspaceTaskParser.resolveDeskIdForDisplay(result.desks, 410))

        // Without explicit Desk container or organizer section, a single leaf app's rootTaskId MUST NOT be inferred as Desk!
        val leafOnlyDump = """
            Display #410 (activities from top to bottom):
              * Task{aaa1111 #90101 type=standard rootTaskId=90999 mode=freeform visible=true}
                mBounds=Rect(100, 100 - 800, 600)
                realActivity=com.example.alpha/.MainActivity
        """.trimIndent()
        val noDesk = WorkspaceTaskParser.parseDesksDetailed(leafOnlyDump, targetDisplayId = 410)
        assertEquals(0, noDesk.displayDeskCount)
        assertEquals("none", noDesk.source)
        assertEquals(-1, WorkspaceTaskParser.resolveDeskIdForDisplay(noDesk.desks, 410))
    }

    @Test
    fun parsesDeskVariantsAndExcludesMinimizedDesk() {
        val dump = """
            Display #410 (activities from top to bottom):
              * Task{111 #71001 name=Desk_1 type=undefined mDisplayId=410 mode=freeform visible=true}
              * Task{222 #71002 name=MinimizedDesk type=undefined mDisplayId=410 mode=freeform visible=false}
                isMinimizedDesk=true
        """.trimIndent()
        val res = WorkspaceTaskParser.parseDesksDetailed(dump, targetDisplayId = 410)
        assertEquals(1, res.displayDeskCount)
        assertEquals(71001, res.desks.first().deskId)
        assertEquals("task_hierarchy", res.source)
    }

    @Test
    fun parsesWindowManagerSnapshotSanitizesPrivateTitlesAndDetectsFrameOffset() {
        val winDump = """
            Display: mDisplayId=410
              mCurrentFocus=Window{9a1b2c3 u0 com.example.docs/com.example.docs.EditorActivity - SecretBudget.docx}
              mAppTransitionState=APP_STATE_IDLE
              Window #0 Window{9a1b2c3 u0 com.example.docs/com.example.docs.EditorActivity - SecretBudget.docx}:
                mDisplayId=410
                mTaskId=72001
                Frames: frame=[1270,186][1920,544]
                mHasSurface=true mDrawState=HAS_DRAWN isReadyForDisplay()=true mLastHidden=false
              Window #1 Window{8b2c3d4 u0 com.example.notes/com.example.notes.NotesActivity}:
                mDisplayId=410
                mTaskId=72002
                Frames: frame=[100,148][750,502]
                mHasSurface=true mDrawState=HAS_DRAWN isReadyForDisplay()=true mLastHidden=false
        """.trimIndent()

        val snap = WorkspaceTaskParser.parseWindowSnapshot(winDump)
        assertTrue(snap.readable)
        // Private document title MUST be stripped from focused component!
        assertEquals("com.example.docs/com.example.docs.EditorActivity", snap.focusedByDisplay[410])
        assertFalse(snap.focusedByDisplay[410].orEmpty().contains("SecretBudget"))
        assertEquals(false, snap.transitionActiveByDisplay[410])

        val docsTask = WorkspaceTaskParser.ParsedTask(
            taskId = 72001, displayId = 410, rootTaskId = 72001,
            packageName = "com.example.docs", className = "com.example.docs.EditorActivity",
            component = "com.example.docs/com.example.docs.EditorActivity",
            type = "standard", windowingMode = "freeform",
            bounds = PixelRect(1043, 104, 1693, 502),
            visible = true, resizeMode = "", isDeskOrContainer = false, isMinimizedDesk = false,
        )
        val docsWin = WorkspaceTaskParser.findWindowForTask(snap, docsTask, 410)
        assertNotNull(docsWin)
        assertTrue(docsWin!!.focused)
        val offsetEval = WorkspaceTaskParser.evaluateWindowFrameSync(
            taskBounds = docsTask.bounds,
            windowState = docsWin,
            taskDisplayId = 410,
            snapshotReadable = true,
        )
        assertEquals("frame_offset_mismatch", offsetEval.status)
        assertEquals(227, offsetEval.offsetX)

        // Window with normal 44px caption bar inset at top matches task bounds cleanly!
        val notesTask = docsTask.copy(
            taskId = 72002,
            packageName = "com.example.notes",
            className = "com.example.notes.NotesActivity",
            component = "com.example.notes/com.example.notes.NotesActivity",
            bounds = PixelRect(100, 104, 750, 502),
        )
        val notesWin = WorkspaceTaskParser.findWindowForTask(snap, notesTask, 410)
        assertNotNull(notesWin)
        val captionEval = WorkspaceTaskParser.evaluateWindowFrameSync(
            taskBounds = notesTask.bounds,
            windowState = notesWin,
            taskDisplayId = 410,
            snapshotReadable = true,
        )
        assertEquals("matched", captionEval.status)

        // Unreadable WindowManager snapshot NEVER reports "matched"!
        val unreadableEval = WorkspaceTaskParser.evaluateWindowFrameSync(
            taskBounds = notesTask.bounds,
            windowState = null,
            taskDisplayId = 410,
            snapshotReadable = false,
        )
        assertEquals("unreadable", unreadableEval.status)
    }

    @Test
    fun detectsTransitioningWindowAndSyncWaitInWindowManagerSnapshot() {
        val winDump = """
            Display #410
              Window #0 Window{111 u0 com.example.app/com.example.app.Main}:
                mDisplayId=410
                mTaskId=80001
                mFrame=[0,0][600,400]
                mDrawState=COMMIT_DRAW_PENDING mSyncState=SYNC_STATE_WAITING_FOR_DRAW
        """.trimIndent()
        val snap = WorkspaceTaskParser.parseWindowSnapshot(winDump)
        val task = WorkspaceTaskParser.ParsedTask(
            taskId = 80001, displayId = 410, rootTaskId = 80001,
            packageName = "com.example.app", className = "com.example.app.Main",
            component = "com.example.app/com.example.app.Main",
            type = "standard", windowingMode = "freeform",
            bounds = PixelRect(0, 0, 600, 400),
            visible = true, resizeMode = "", isDeskOrContainer = false, isMinimizedDesk = false,
        )
        val win = WorkspaceTaskParser.findWindowForTask(snap, task, 410)
        val eval = WorkspaceTaskParser.evaluateWindowFrameSync(task.bounds, win, 410, snap.readable)
        assertEquals("transitioning", eval.status)
    }

    @Test
    fun parsesExplicitMinimizedDeskIdScopedToTargetDisplay() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{100 #51001 name=MinimizedDesk type=undefined mode=freeform visible=false}
            Display #410 (activities from top to bottom):
              * Task{200 #57258 name=Desk type=undefined mode=freeform visible=true}
              * Task{300 #57299 name=MinimizedDesk type=undefined mode=freeform visible=false}
        """.trimIndent()
        assertEquals(57299, WorkspaceTaskParser.parseMinimizedDeskIdForDisplay(dump, 410))
        assertEquals(51001, WorkspaceTaskParser.parseMinimizedDeskIdForDisplay(dump, 0))
        assertEquals(-1, WorkspaceTaskParser.parseMinimizedDeskIdForDisplay(dump, 999))
    }
}
