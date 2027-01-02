package com.dexadvanced.taskmanager

import android.content.Context
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.TutorialStep

/**
 * Mandatory 9-step first-install Guided Tour for Task Manager (DEV1).
 * Uses DexAdvanced's Host TutorialGuide system with real Compose tutorialAnchor bindings.
 */
object TaskManagerTutorial {
    const val GUIDE_ID = TaskManagerController.MODULE_ID
    const val GUIDE_VERSION = 1

    const val ANCHOR_HEADING = "taskmanager:heading"
    const val ANCHOR_STATUS = "taskmanager:status"
    const val ANCHOR_METRICS = "taskmanager:metrics"
    const val ANCHOR_SEARCH_SORT = "taskmanager:search_sort"
    const val ANCHOR_APP_ROW = "taskmanager:app_row"
    const val ANCHOR_FORCE_STOP = "taskmanager:force_stop"
    const val ANCHOR_BATCH = "taskmanager:batch"
    const val ANCHOR_TAB_PERFORMANCE = "taskmanager:tab_performance"
    const val ANCHOR_TAB_POWER = "taskmanager:tab_power"

    const val STEP_INTRO = "tm_intro"
    const val STEP_SHIZUKU = "tm_shizuku"
    const val STEP_METRICS = "tm_metrics"
    const val STEP_SEARCH_SORT = "tm_search_sort"
    const val STEP_APP_DETAIL = "tm_app_detail"
    const val STEP_FORCE_STOP = "tm_force_stop"
    const val STEP_BATCH_STOP = "tm_batch_stop"
    const val STEP_PERFORMANCE = "tm_performance"
    const val STEP_POWER = "tm_power"

    fun buildGuide(context: Context): TutorialGuide = TutorialGuide(
        id = GUIDE_ID,
        version = GUIDE_VERSION,
        steps = listOf(
            TutorialStep(
                id = STEP_INTRO,
                title = R.string.tm_tour_intro_title,
                description = R.string.tm_tour_intro_desc,
                anchor = ANCHOR_HEADING,
            ),
            TutorialStep(
                id = STEP_SHIZUKU,
                title = R.string.tm_tour_shizuku_title,
                description = R.string.tm_tour_shizuku_desc,
                anchor = ANCHOR_STATUS,
            ),
            TutorialStep(
                id = STEP_METRICS,
                title = R.string.tm_tour_metrics_title,
                description = R.string.tm_tour_metrics_desc,
                anchor = ANCHOR_METRICS,
            ),
            TutorialStep(
                id = STEP_SEARCH_SORT,
                title = R.string.tm_tour_search_sort_title,
                description = R.string.tm_tour_search_sort_desc,
                anchor = ANCHOR_SEARCH_SORT,
            ),
            TutorialStep(
                id = STEP_APP_DETAIL,
                title = R.string.tm_tour_app_detail_title,
                description = R.string.tm_tour_app_detail_desc,
                anchor = ANCHOR_APP_ROW,
            ),
            TutorialStep(
                id = STEP_FORCE_STOP,
                title = R.string.tm_tour_force_stop_title,
                description = R.string.tm_tour_force_stop_desc,
                anchor = ANCHOR_FORCE_STOP,
            ),
            TutorialStep(
                id = STEP_BATCH_STOP,
                title = R.string.tm_tour_batch_stop_title,
                description = R.string.tm_tour_batch_stop_desc,
                anchor = ANCHOR_BATCH,
            ),
            TutorialStep(
                id = STEP_PERFORMANCE,
                title = R.string.tm_tour_performance_title,
                description = R.string.tm_tour_performance_desc,
                anchor = ANCHOR_TAB_PERFORMANCE,
            ),
            TutorialStep(
                id = STEP_POWER,
                title = R.string.tm_tour_power_title,
                description = R.string.tm_tour_power_desc,
                anchor = ANCHOR_TAB_POWER,
            ),
        ),
    )
}
