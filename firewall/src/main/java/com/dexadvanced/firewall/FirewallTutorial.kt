package com.dexadvanced.firewall

import android.content.Context
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.TutorialStep

/**
 * Multi-step first-install Guided Tour for Internet Firewall.
 * Uses DexAdvanced's shared Core/Host Guided Tour contract (`TutorialGuide` / `TutorialStep`).
 * Never executes commands, toggles rules, or requests permissions during walkthrough.
 */
object FirewallTutorial {
    const val GUIDE_ID = FirewallController.MODULE_ID
    const val GUIDE_VERSION = 1

    const val ANCHOR_HEADING = "firewall:heading"
    const val ANCHOR_SHIZUKU = "firewall:shizuku"
    const val ANCHOR_STATUS = "firewall:status"
    const val ANCHOR_SEARCH = "firewall:search"
    const val ANCHOR_APP_TOGGLE = "firewall:app_toggle"
    const val ANCHOR_APP_STATE = "firewall:app_state"
    const val ANCHOR_FILTERS = "firewall:filters"
    const val ANCHOR_REFRESH = "firewall:refresh"
    const val ANCHOR_RESTORE = "firewall:restore"

    const val STEP_INTRO = "fw_intro"
    const val STEP_SHIZUKU = "fw_shizuku"
    const val STEP_SUPPORT = "fw_support"
    const val STEP_SEARCH = "fw_search"
    const val STEP_BLOCK_SWITCH = "fw_block_switch"
    const val STEP_STATE_BADGE = "fw_state_badge"
    const val STEP_FILTERS = "fw_filters"
    const val STEP_REFRESH = "fw_refresh"
    const val STEP_UNBLOCK = "fw_unblock"
    const val STEP_RESTORE = "fw_restore"

    /**
     * Pure predicate determining whether a step applies to the current device capability state.
     * Hides mutation-specific steps only when the firmware is explicitly probed as unsupported or conflicted.
     */
    fun isStepApplicable(stepId: String, supportState: FirewallSupportState): Boolean {
        val explicitlyUnsupported = supportState == FirewallSupportState.COMMANDS_UNSUPPORTED ||
            supportState == FirewallSupportState.CHAIN_STATE_UNREADABLE ||
            supportState == FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE ||
            supportState == FirewallSupportState.FOREIGN_RULES_CONFLICT
        return when (stepId) {
            STEP_BLOCK_SWITCH, STEP_UNBLOCK -> !explicitlyUnsupported
            else -> true
        }
    }

    fun buildGuide(
        context: Context,
        supportStateProvider: () -> FirewallSupportState = { FirewallController.uiState.value.probe.supportState },
    ): TutorialGuide = TutorialGuide(
        id = GUIDE_ID,
        version = GUIDE_VERSION,
        steps = listOf(
            TutorialStep(
                id = STEP_INTRO,
                title = R.string.fw_tour_intro_title,
                description = R.string.fw_tour_intro_desc,
                anchor = ANCHOR_HEADING,
                applicable = { isStepApplicable(STEP_INTRO, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_SHIZUKU,
                title = R.string.fw_tour_shizuku_title,
                description = R.string.fw_tour_shizuku_desc,
                anchor = ANCHOR_SHIZUKU,
                applicable = { isStepApplicable(STEP_SHIZUKU, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_SUPPORT,
                title = R.string.fw_tour_support_title,
                description = R.string.fw_tour_support_desc,
                anchor = ANCHOR_STATUS,
                applicable = { isStepApplicable(STEP_SUPPORT, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_SEARCH,
                title = R.string.fw_tour_search_title,
                description = R.string.fw_tour_search_desc,
                anchor = ANCHOR_SEARCH,
                applicable = { isStepApplicable(STEP_SEARCH, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_BLOCK_SWITCH,
                title = R.string.fw_tour_block_title,
                description = R.string.fw_tour_block_desc,
                anchor = ANCHOR_APP_TOGGLE,
                applicable = { isStepApplicable(STEP_BLOCK_SWITCH, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_STATE_BADGE,
                title = R.string.fw_tour_state_title,
                description = R.string.fw_tour_state_desc,
                anchor = ANCHOR_APP_STATE,
                applicable = { isStepApplicable(STEP_STATE_BADGE, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_FILTERS,
                title = R.string.fw_tour_filters_title,
                description = R.string.fw_tour_filters_desc,
                anchor = ANCHOR_FILTERS,
                applicable = { isStepApplicable(STEP_FILTERS, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_REFRESH,
                title = R.string.fw_tour_refresh_title,
                description = R.string.fw_tour_refresh_desc,
                anchor = ANCHOR_REFRESH,
                applicable = { isStepApplicable(STEP_REFRESH, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_UNBLOCK,
                title = R.string.fw_tour_unblock_title,
                description = R.string.fw_tour_unblock_desc,
                anchor = ANCHOR_APP_TOGGLE,
                applicable = { isStepApplicable(STEP_UNBLOCK, supportStateProvider()) },
            ),
            TutorialStep(
                id = STEP_RESTORE,
                title = R.string.fw_tour_restore_title,
                description = R.string.fw_tour_restore_desc,
                anchor = ANCHOR_RESTORE,
                applicable = { isStepApplicable(STEP_RESTORE, supportStateProvider()) },
            ),
        ),
    )
}
