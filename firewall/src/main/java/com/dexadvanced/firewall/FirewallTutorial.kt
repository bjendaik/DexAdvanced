package com.dexadvanced.firewall

import android.content.Context
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.TutorialStep

/**
 * Multi-step first-install Guided Tour for Internet Firewall (v4).
 * Preserves all 15 existing step IDs from v2/v3 so completed steps are not replayed across OTA updates,
 * and re-binds profile and Modes & Routines steps to their dedicated layout tabs.
 */
object FirewallTutorial {
    const val GUIDE_ID = FirewallController.MODULE_ID
    const val GUIDE_VERSION = 6

    const val ANCHOR_HEADING = "firewall:heading"
    const val ANCHOR_STATUS = "firewall:status"
    const val ANCHOR_DNS_ROW = "firewall:dns_row"
    const val ANCHOR_TAB_APPS = "firewall:tab_apps"
    const val ANCHOR_TAB_PROFILES = "firewall:tab_profiles"
    const val ANCHOR_PROFILE_DNS = "firewall:profile_dns"
    const val ANCHOR_TAB_ROUTINES = "firewall:tab_routines"
    const val ANCHOR_ROUTINES_DNS = "firewall:routines_dns"
    const val ANCHOR_SEARCH = "firewall:search"
    const val ANCHOR_APP_TOGGLE = "firewall:app_toggle"
    const val ANCHOR_TEMP_BLOCK = "firewall:temp_block"
    const val ANCHOR_APP_STATE = "firewall:app_state"
    const val ANCHOR_FILTERS = "firewall:filters"
    const val ANCHOR_REFRESH = "firewall:refresh"
    const val ANCHOR_RESTORE = "firewall:restore"

    // Preserved v2 step IDs.
    const val STEP_INTRO = "fw_intro"
    const val STEP_STATUS = "fw_status"
    const val STEP_SEARCH = "fw_search"
    const val STEP_FILTERS = "fw_filters"
    const val STEP_BLOCK_SWITCH = "fw_block_switch"
    const val STEP_STATE_BADGE = "fw_state_badge"
    const val STEP_REFRESH = "fw_refresh"
    const val STEP_UNBLOCK = "fw_unblock"
    const val STEP_RESTORE = "fw_restore"

    // Preserved DEV4 step IDs.
    const val STEP_TEMP_BLOCK = "fw_temp_block"
    const val STEP_TEMP_DURATION = "fw_temp_duration"
    const val STEP_PROFILE_SWITCH = "fw_profile_switch"
    const val STEP_PROFILE_MANAGE = "fw_profile_manage"
    const val STEP_PROFILE_EDIT_APPS = "fw_profile_edit_apps"
    const val STEP_MODES_ROUTINES = "fw_modes_routines"

    // Preserved DEV10 System Private DNS step IDs.
    const val STEP_DNS_SELECT = "fw_dns_select"
    const val STEP_DNS_RESTORE = "fw_dns_restore"
    const val STEP_DNS_PROFILE_ROUTINE = "fw_dns_profile_routine"

    // New DEV11 Automatic foreground-app Private DNS step IDs.
    const val STEP_AUTO_DNS_TOGGLE = "fw_auto_dns_toggle"
    const val STEP_AUTO_DNS_RULES = "fw_auto_dns_rules"
    const val STEP_AUTO_DNS_SCOPE_RESTORE = "fw_auto_dns_scope_restore"

    /**
     * Pure predicate determining whether a step applies to the current device capability state.
     * Hides mutation-specific steps when firmware is unsupported, and hides Modes & Routines step
     * when ShortcutManager is unavailable.
     */
    fun isStepApplicable(
        stepId: String,
        supportState: FirewallSupportState,
        shortcutAvailable: Boolean = true,
        dnsPermissionDenied: Boolean = false,
        autoDnsUnsupported: Boolean = false,
    ): Boolean {
        val explicitlyUnsupported = supportState == FirewallSupportState.COMMANDS_UNSUPPORTED ||
            supportState == FirewallSupportState.CHAIN_STATE_UNREADABLE ||
            supportState == FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE ||
            supportState == FirewallSupportState.FOREIGN_RULES_CONFLICT
        return when (stepId) {
            STEP_BLOCK_SWITCH, STEP_UNBLOCK, STEP_TEMP_BLOCK, STEP_TEMP_DURATION -> !explicitlyUnsupported
            STEP_MODES_ROUTINES -> shortcutAvailable
            STEP_DNS_SELECT, STEP_DNS_RESTORE, STEP_DNS_PROFILE_ROUTINE -> !dnsPermissionDenied
            STEP_AUTO_DNS_TOGGLE, STEP_AUTO_DNS_RULES, STEP_AUTO_DNS_SCOPE_RESTORE -> !dnsPermissionDenied && !autoDnsUnsupported
            else -> true
        }
    }

    fun buildGuide(
        context: Context,
        supportStateProvider: () -> FirewallSupportState = { FirewallController.uiState.value.probe.supportState },
        shortcutAvailableProvider: () -> Boolean = { FirewallShortcuts.isAvailable(context) },
        dnsPermissionDeniedProvider: () -> Boolean = {
            FirewallController.uiState.value.dnsState.verificationState == PrivateDnsVerificationState.PERMISSION_DENIED
        },
        autoDnsUnsupportedProvider: () -> Boolean = {
            FirewallController.uiState.value.autoDnsMonitor.backend == AutoDnsMonitorState.BACKEND_UNSUPPORTED
        },
    ): TutorialGuide = TutorialGuide(
        id = GUIDE_ID,
        version = GUIDE_VERSION,
        steps = listOf(
            TutorialStep(
                id = STEP_INTRO,
                title = R.string.fw_tour_intro_title,
                description = R.string.fw_tour_intro_desc,
                anchor = ANCHOR_HEADING,
                applicable = { isStepApplicable(STEP_INTRO, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_STATUS,
                title = R.string.fw_tour_status_title,
                description = R.string.fw_tour_status_desc,
                anchor = ANCHOR_STATUS,
                applicable = { isStepApplicable(STEP_STATUS, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_DNS_SELECT,
                title = R.string.fw_tour_dns_select_title,
                description = R.string.fw_tour_dns_select_desc,
                anchor = ANCHOR_DNS_ROW,
                applicable = { isStepApplicable(STEP_DNS_SELECT, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_DNS_RESTORE,
                title = R.string.fw_tour_dns_restore_title,
                description = R.string.fw_tour_dns_restore_desc,
                anchor = ANCHOR_DNS_ROW,
                applicable = { isStepApplicable(STEP_DNS_RESTORE, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_AUTO_DNS_TOGGLE,
                title = R.string.fw_tour_auto_dns_toggle_title,
                description = R.string.fw_tour_auto_dns_toggle_desc,
                anchor = ANCHOR_DNS_ROW,
                applicable = { isStepApplicable(STEP_AUTO_DNS_TOGGLE, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_AUTO_DNS_RULES,
                title = R.string.fw_tour_auto_dns_rules_title,
                description = R.string.fw_tour_auto_dns_rules_desc,
                anchor = ANCHOR_DNS_ROW,
                applicable = { isStepApplicable(STEP_AUTO_DNS_RULES, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_AUTO_DNS_SCOPE_RESTORE,
                title = R.string.fw_tour_auto_dns_scope_title,
                description = R.string.fw_tour_auto_dns_scope_desc,
                anchor = ANCHOR_DNS_ROW,
                applicable = { isStepApplicable(STEP_AUTO_DNS_SCOPE_RESTORE, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_PROFILE_SWITCH,
                title = R.string.fw_tour_profile_switch_title,
                description = R.string.fw_tour_profile_switch_desc,
                anchor = ANCHOR_TAB_PROFILES,
                applicable = { isStepApplicable(STEP_PROFILE_SWITCH, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_PROFILE_MANAGE,
                title = R.string.fw_tour_profile_manage_title,
                description = R.string.fw_tour_profile_manage_desc,
                anchor = ANCHOR_TAB_PROFILES,
                applicable = { isStepApplicable(STEP_PROFILE_MANAGE, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_PROFILE_EDIT_APPS,
                title = R.string.fw_tour_profile_edit_title,
                description = R.string.fw_tour_profile_edit_desc,
                anchor = ANCHOR_TAB_PROFILES,
                applicable = { isStepApplicable(STEP_PROFILE_EDIT_APPS, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_MODES_ROUTINES,
                title = R.string.fw_tour_routines_title,
                description = R.string.fw_tour_routines_desc,
                anchor = ANCHOR_TAB_ROUTINES,
                applicable = { isStepApplicable(STEP_MODES_ROUTINES, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_DNS_PROFILE_ROUTINE,
                title = R.string.fw_tour_dns_profile_routine_title,
                description = R.string.fw_tour_dns_profile_routine_desc,
                anchor = ANCHOR_TAB_PROFILES,
                applicable = { isStepApplicable(STEP_DNS_PROFILE_ROUTINE, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_SEARCH,
                title = R.string.fw_tour_search_title,
                description = R.string.fw_tour_search_desc,
                anchor = ANCHOR_SEARCH,
                applicable = { isStepApplicable(STEP_SEARCH, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_FILTERS,
                title = R.string.fw_tour_filters_title,
                description = R.string.fw_tour_filters_desc,
                anchor = ANCHOR_FILTERS,
                applicable = { isStepApplicable(STEP_FILTERS, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_BLOCK_SWITCH,
                title = R.string.fw_tour_block_title,
                description = R.string.fw_tour_block_desc,
                anchor = ANCHOR_APP_TOGGLE,
                applicable = { isStepApplicable(STEP_BLOCK_SWITCH, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_TEMP_BLOCK,
                title = R.string.fw_tour_temp_block_title,
                description = R.string.fw_tour_temp_block_desc,
                anchor = ANCHOR_TEMP_BLOCK,
                applicable = { isStepApplicable(STEP_TEMP_BLOCK, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_TEMP_DURATION,
                title = R.string.fw_tour_temp_duration_title,
                description = R.string.fw_tour_temp_duration_desc,
                anchor = ANCHOR_TEMP_BLOCK,
                applicable = { isStepApplicable(STEP_TEMP_DURATION, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_STATE_BADGE,
                title = R.string.fw_tour_state_title,
                description = R.string.fw_tour_state_desc,
                anchor = ANCHOR_APP_STATE,
                applicable = { isStepApplicable(STEP_STATE_BADGE, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_REFRESH,
                title = R.string.fw_tour_refresh_title,
                description = R.string.fw_tour_refresh_desc,
                anchor = ANCHOR_REFRESH,
                applicable = { isStepApplicable(STEP_REFRESH, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_UNBLOCK,
                title = R.string.fw_tour_unblock_title,
                description = R.string.fw_tour_unblock_desc,
                anchor = ANCHOR_TAB_APPS,
                applicable = { isStepApplicable(STEP_UNBLOCK, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
            TutorialStep(
                id = STEP_RESTORE,
                title = R.string.fw_tour_restore_title,
                description = R.string.fw_tour_restore_desc,
                anchor = ANCHOR_RESTORE,
                applicable = { isStepApplicable(STEP_RESTORE, supportStateProvider(), shortcutAvailableProvider(), dnsPermissionDeniedProvider(), autoDnsUnsupportedProvider()) },
            ),
        ),
    )
}
