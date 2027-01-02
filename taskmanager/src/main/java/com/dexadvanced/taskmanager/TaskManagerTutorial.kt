package com.dexadvanced.taskmanager

import android.content.Context
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.TutorialStep

/**
 * Multi-step first-install Guided Tour for Task Manager (DEV4, guide v3).
 * Preserves ALL 14 existing DEV1/DEV3 step IDs so already-completed steps are not replayed across OTA updates,
 * and adds 8 DEV4 steps with real anchors and applicability predicates.
 */
object TaskManagerTutorial {
    const val GUIDE_ID = TaskManagerController.MODULE_ID
    const val GUIDE_VERSION = 3

    const val ANCHOR_HEADING = "taskmanager:heading"
    const val ANCHOR_STATUS = "taskmanager:status"
    const val ANCHOR_METRICS = "taskmanager:metrics"
    const val ANCHOR_SEARCH_SORT = "taskmanager:search_sort"
    const val ANCHOR_APP_FILTER = "taskmanager:app_filter"
    const val ANCHOR_APP_NETWORK = "taskmanager:app_network"
    const val ANCHOR_APP_ROW = "taskmanager:app_row"
    const val ANCHOR_FORCE_STOP = "taskmanager:force_stop"
    const val ANCHOR_BATCH = "taskmanager:batch"
    const val ANCHOR_PAUSE_RESUME = "taskmanager:pause_resume"
    const val ANCHOR_OVERLAY_TOGGLE = "taskmanager:overlay_toggle"
    const val ANCHOR_OVERLAY_CUSTOMIZE = "taskmanager:overlay_customize"
    const val ANCHOR_TAB_PERFORMANCE = "taskmanager:tab_performance"
    const val ANCHOR_TAB_POWER = "taskmanager:tab_power"
    const val ANCHOR_HISTORY_WINDOW = "taskmanager:history_window"
    const val ANCHOR_ALERTS = "taskmanager:alerts"
    const val ANCHOR_TEMP_UPTIME = "taskmanager:temp_uptime"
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

    // Preserved DEV3 step IDs.
    const val STEP_PERF_ZRAM = "tm_perf_zram"
    const val STEP_PERF_GPU = "tm_perf_gpu"
    const val STEP_PERF_STORAGE = "tm_perf_storage"
    const val STEP_PERF_NETWORK = "tm_perf_network"
    const val STEP_POWER_APPS = "tm_power_apps"

    // New DEV4 step IDs.
    const val STEP_APP_FILTER = "tm_app_filter"
    const val STEP_APP_NETWORK = "tm_app_network"
    const val STEP_TEMP_UPTIME = "tm_temp_uptime"
    const val STEP_OVERLAY_TOGGLE = "tm_overlay_toggle"
    const val STEP_OVERLAY_CUSTOMIZE = "tm_overlay_customize"
    const val STEP_HISTORY_WINDOW = "tm_history_window"
    const val STEP_ALERTS = "tm_alerts"
    const val STEP_PAUSE_RESUME = "tm_pause_resume"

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
        appNetSupportedProvider: () -> Boolean = {
            val s = TaskManagerController.uiState.value
            !s.capabilities.probed || s.appNetworkAvailable || s.capabilities.appNetstatsReadable
        },
    ): TutorialGuide = TutorialGuide(
        id = GUIDE_ID,
        version = GUIDE_VERSION,
        steps = listOf(
            TutorialStep(STEP_INTRO, R.string.tm_tour_intro_title, R.string.tm_tour_intro_desc, ANCHOR_HEADING),
            TutorialStep(STEP_SHIZUKU, R.string.tm_tour_shizuku_title, R.string.tm_tour_shizuku_desc, ANCHOR_STATUS),
            TutorialStep(STEP_METRICS, R.string.tm_tour_metrics_title, R.string.tm_tour_metrics_desc, ANCHOR_METRICS),
            TutorialStep(STEP_PAUSE_RESUME, R.string.tm_tour_pause_title, R.string.tm_tour_pause_desc, ANCHOR_PAUSE_RESUME),
            TutorialStep(STEP_OVERLAY_TOGGLE, R.string.tm_tour_overlay_title, R.string.tm_tour_overlay_desc, ANCHOR_OVERLAY_TOGGLE),
            TutorialStep(STEP_OVERLAY_CUSTOMIZE, R.string.tm_tour_overlay_custom_title, R.string.tm_tour_overlay_custom_desc, ANCHOR_OVERLAY_CUSTOMIZE),
            TutorialStep(STEP_APP_FILTER, R.string.tm_tour_app_filter_title, R.string.tm_tour_app_filter_desc, ANCHOR_APP_FILTER),
            TutorialStep(STEP_SEARCH_SORT, R.string.tm_tour_search_sort_title, R.string.tm_tour_search_sort_desc, ANCHOR_SEARCH_SORT),
            TutorialStep(
                STEP_APP_NETWORK,
                R.string.tm_tour_app_network_title,
                R.string.tm_tour_app_network_desc,
                ANCHOR_APP_NETWORK,
                applicable = { appNetSupportedProvider() },
            ),
            TutorialStep(STEP_APP_DETAIL, R.string.tm_tour_app_detail_title, R.string.tm_tour_app_detail_desc, ANCHOR_APP_ROW),
            TutorialStep(STEP_FORCE_STOP, R.string.tm_tour_force_stop_title, R.string.tm_tour_force_stop_desc, ANCHOR_FORCE_STOP),
            TutorialStep(STEP_BATCH_STOP, R.string.tm_tour_batch_stop_title, R.string.tm_tour_batch_stop_desc, ANCHOR_BATCH),
            TutorialStep(STEP_PERFORMANCE, R.string.tm_tour_performance_title, R.string.tm_tour_performance_desc, ANCHOR_TAB_PERFORMANCE),
            TutorialStep(STEP_HISTORY_WINDOW, R.string.tm_tour_history_title, R.string.tm_tour_history_desc, ANCHOR_HISTORY_WINDOW),
            TutorialStep(STEP_ALERTS, R.string.tm_tour_alerts_title, R.string.tm_tour_alerts_desc, ANCHOR_ALERTS),
            TutorialStep(STEP_TEMP_UPTIME, R.string.tm_tour_temp_uptime_title, R.string.tm_tour_temp_uptime_desc, ANCHOR_TEMP_UPTIME),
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
