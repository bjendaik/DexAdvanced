package com.dexadvanced.taskmanager

import android.content.Context
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.TutorialStep

/**
 * Multi-step first-install Guided Tour for Task Manager (DEV3, guide v2).
 * Preserves all 9 original DEV1 step IDs so already-completed steps are not replayed across OTA updates,
 * and adds ZRAM/GPU/Storage/Network and Per-app Power steps with real anchors and applicability predicates.
 */
object TaskManagerTutorial {
    const val GUIDE_ID = TaskManagerController.MODULE_ID
    const val GUIDE_VERSION = 2

    const val ANCHOR_HEADING = "taskmanager:heading"
    const val ANCHOR_STATUS = "taskmanager:status"
    const val ANCHOR_METRICS = "taskmanager:metrics"
    const val ANCHOR_SEARCH_SORT = "taskmanager:search_sort"
    const val ANCHOR_APP_ROW = "taskmanager:app_row"
    const val ANCHOR_FORCE_STOP = "taskmanager:force_stop"
    const val ANCHOR_BATCH = "taskmanager:batch"
    const val ANCHOR_TAB_PERFORMANCE = "taskmanager:tab_performance"
    const val ANCHOR_TAB_POWER = "taskmanager:tab_power"
    const val ANCHOR_PERF_CPU = "taskmanager:perf_cpu"
    const val ANCHOR_PERF_ZRAM = "taskmanager:perf_zram"
    const val ANCHOR_PERF_GPU = "taskmanager:perf_gpu"
    const val ANCHOR_PERF_STORAGE = "taskmanager:perf_storage"
    const val ANCHOR_PERF_NETWORK = "taskmanager:perf_network"
    const val ANCHOR_POWER_APPS = "taskmanager:power_apps"

    // Preserved DEV1 step IDs.
    const val STEP_INTRO = "tm_intro"
    const val STEP_SHIZUKU = "tm_shizuku"
    const val STEP_METRICS = "tm_metrics"
    const val STEP_SEARCH_SORT = "tm_search_sort"
    const val STEP_APP_DETAIL = "tm_app_detail"
    const val STEP_FORCE_STOP = "tm_force_stop"
    const val STEP_BATCH_STOP = "tm_batch_stop"
    const val STEP_PERFORMANCE = "tm_performance"
    const val STEP_POWER = "tm_power"

    // New DEV3 step IDs.
    const val STEP_PERF_ZRAM = "tm_perf_zram"
    const val STEP_PERF_GPU = "tm_perf_gpu"
    const val STEP_PERF_STORAGE = "tm_perf_storage"
    const val STEP_PERF_NETWORK = "tm_perf_network"
    const val STEP_POWER_APPS = "tm_power_apps"

    fun buildGuide(
        context: Context,
        gpuSupportedProvider: () -> Boolean = {
            val s = TaskManagerController.uiState.value
            !s.capabilities.probed || s.gpu.available || s.capabilities.gpuReadable
        },
        zramSupportedProvider: () -> Boolean = {
            val s = TaskManagerController.uiState.value
            !s.capabilities.probed || s.zram.available || s.capabilities.zramReadable
        },
    ): TutorialGuide = TutorialGuide(
        id = GUIDE_ID,
        version = GUIDE_VERSION,
        steps = listOf(
            TutorialStep(STEP_INTRO, R.string.tm_tour_intro_title, R.string.tm_tour_intro_desc, ANCHOR_HEADING),
            TutorialStep(STEP_SHIZUKU, R.string.tm_tour_shizuku_title, R.string.tm_tour_shizuku_desc, ANCHOR_STATUS),
            TutorialStep(STEP_METRICS, R.string.tm_tour_metrics_title, R.string.tm_tour_metrics_desc, ANCHOR_METRICS),
            TutorialStep(STEP_SEARCH_SORT, R.string.tm_tour_search_sort_title, R.string.tm_tour_search_sort_desc, ANCHOR_SEARCH_SORT),
            TutorialStep(STEP_APP_DETAIL, R.string.tm_tour_app_detail_title, R.string.tm_tour_app_detail_desc, ANCHOR_APP_ROW),
            TutorialStep(STEP_FORCE_STOP, R.string.tm_tour_force_stop_title, R.string.tm_tour_force_stop_desc, ANCHOR_FORCE_STOP),
            TutorialStep(STEP_BATCH_STOP, R.string.tm_tour_batch_stop_title, R.string.tm_tour_batch_stop_desc, ANCHOR_BATCH),
            TutorialStep(STEP_PERFORMANCE, R.string.tm_tour_performance_title, R.string.tm_tour_performance_desc, ANCHOR_TAB_PERFORMANCE),
            TutorialStep(
                STEP_PERF_ZRAM,
                R.string.tm_tour_zram_title,
                R.string.tm_tour_zram_desc,
                ANCHOR_PERF_ZRAM,
                applicable = { zramSupportedProvider() },
            ),
            TutorialStep(
                STEP_PERF_GPU,
                R.string.tm_tour_gpu_title,
                R.string.tm_tour_gpu_desc,
                ANCHOR_PERF_GPU,
                applicable = { gpuSupportedProvider() },
            ),
            TutorialStep(STEP_PERF_STORAGE, R.string.tm_tour_storage_title, R.string.tm_tour_storage_desc, ANCHOR_PERF_STORAGE),
            TutorialStep(STEP_PERF_NETWORK, R.string.tm_tour_network_title, R.string.tm_tour_network_desc, ANCHOR_PERF_NETWORK),
            TutorialStep(STEP_POWER, R.string.tm_tour_power_title, R.string.tm_tour_power_desc, ANCHOR_TAB_POWER),
            TutorialStep(STEP_POWER_APPS, R.string.tm_tour_power_apps_title, R.string.tm_tour_power_apps_desc, ANCHOR_POWER_APPS),
        ),
    )
}
