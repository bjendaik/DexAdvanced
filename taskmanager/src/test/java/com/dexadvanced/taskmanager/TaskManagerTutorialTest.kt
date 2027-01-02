package com.dexadvanced.taskmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskManagerTutorialTest {

    @Test
    fun tutorialDefinesAllNineRequiredStepsAndUniqueIds() {
        val ids = listOf(
            TaskManagerTutorial.STEP_INTRO,
            TaskManagerTutorial.STEP_SHIZUKU,
            TaskManagerTutorial.STEP_METRICS,
            TaskManagerTutorial.STEP_SEARCH_SORT,
            TaskManagerTutorial.STEP_APP_DETAIL,
            TaskManagerTutorial.STEP_FORCE_STOP,
            TaskManagerTutorial.STEP_BATCH_STOP,
            TaskManagerTutorial.STEP_PERFORMANCE,
            TaskManagerTutorial.STEP_POWER,
        )
        assertEquals(9, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals("taskmanager", TaskManagerTutorial.GUIDE_ID)
        assertTrue(TaskManagerTutorial.GUIDE_VERSION >= 2)
    }
}
