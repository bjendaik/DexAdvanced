package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallTutorialTest {

    private val v2StepIds = listOf(
        FirewallTutorial.STEP_INTRO,
        FirewallTutorial.STEP_STATUS,
        FirewallTutorial.STEP_SEARCH,
        FirewallTutorial.STEP_FILTERS,
        FirewallTutorial.STEP_BLOCK_SWITCH,
        FirewallTutorial.STEP_STATE_BADGE,
        FirewallTutorial.STEP_REFRESH,
        FirewallTutorial.STEP_UNBLOCK,
        FirewallTutorial.STEP_RESTORE,
    )

    private val v4StepIds = v2StepIds + listOf(
        FirewallTutorial.STEP_TEMP_BLOCK,
        FirewallTutorial.STEP_TEMP_DURATION,
        FirewallTutorial.STEP_PROFILE_SWITCH,
        FirewallTutorial.STEP_PROFILE_MANAGE,
        FirewallTutorial.STEP_PROFILE_EDIT_APPS,
        FirewallTutorial.STEP_MODES_ROUTINES,
    )

    private val v5StepIds = v4StepIds + listOf(
        FirewallTutorial.STEP_DNS_SELECT,
        FirewallTutorial.STEP_DNS_RESTORE,
        FirewallTutorial.STEP_DNS_PROFILE_ROUTINE,
    )

    private val allStepIds = v5StepIds + listOf(
        FirewallTutorial.STEP_AUTO_DNS_TOGGLE,
        FirewallTutorial.STEP_AUTO_DNS_RULES,
        FirewallTutorial.STEP_AUTO_DNS_SCOPE_RESTORE,
    )

    @Test
    fun guide_hasExpectedIdentityFifteenAnchorsAndTwentyOneUniqueSteps() {
        val anchors = setOf(
            FirewallTutorial.ANCHOR_HEADING,
            FirewallTutorial.ANCHOR_STATUS,
            FirewallTutorial.ANCHOR_DNS_ROW,
            FirewallTutorial.ANCHOR_TAB_APPS,
            FirewallTutorial.ANCHOR_TAB_PROFILES,
            FirewallTutorial.ANCHOR_PROFILE_DNS,
            FirewallTutorial.ANCHOR_TAB_ROUTINES,
            FirewallTutorial.ANCHOR_ROUTINES_DNS,
            FirewallTutorial.ANCHOR_SEARCH,
            FirewallTutorial.ANCHOR_APP_TOGGLE,
            FirewallTutorial.ANCHOR_TEMP_BLOCK,
            FirewallTutorial.ANCHOR_APP_STATE,
            FirewallTutorial.ANCHOR_FILTERS,
            FirewallTutorial.ANCHOR_REFRESH,
            FirewallTutorial.ANCHOR_RESTORE,
        )
        assertEquals(15, anchors.size)
        assertEquals("firewall", FirewallTutorial.GUIDE_ID)
        assertEquals(6, FirewallTutorial.GUIDE_VERSION)
        assertEquals(15, v4StepIds.distinct().size)
        assertEquals(18, v5StepIds.distinct().size)
        assertEquals(21, allStepIds.distinct().size)
        // Ensure all 9 v2 IDs remain exact so completed steps do not replay across OTA.
        assertEquals(
            setOf(
                "fw_intro", "fw_status", "fw_search", "fw_filters",
                "fw_block_switch", "fw_state_badge", "fw_refresh", "fw_unblock", "fw_restore",
            ),
            v2StepIds.toSet(),
        )
    }

    @Test
    fun isStepApplicable_skipsMutationUnavailableShortcutsDeniedDnsAndUnsupportedAutoDnsCleanly() {
        assertEquals(21, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY, shortcutAvailable = true, dnsPermissionDenied = false, autoDnsUnsupported = false) })
        assertEquals(20, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY, shortcutAvailable = false, dnsPermissionDenied = false, autoDnsUnsupported = false) })
        assertEquals(18, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY, shortcutAvailable = true, dnsPermissionDenied = false, autoDnsUnsupported = true) })
        assertEquals(15, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY, shortcutAvailable = true, dnsPermissionDenied = true, autoDnsUnsupported = false) })
        assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_MODES_ROUTINES, FirewallSupportState.READY, shortcutAvailable = false))
        assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_DNS_SELECT, FirewallSupportState.READY, dnsPermissionDenied = true))
        assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_AUTO_DNS_TOGGLE, FirewallSupportState.READY, autoDnsUnsupported = true))
        assertTrue(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_PROFILE_SWITCH, FirewallSupportState.READY, shortcutAvailable = false))

        assertEquals(21, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.SHIZUKU_DISCONNECTED, shortcutAvailable = true) })

        for (unsupported in listOf(
            FirewallSupportState.COMMANDS_UNSUPPORTED,
            FirewallSupportState.CHAIN_STATE_UNREADABLE,
            FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE,
            FirewallSupportState.FOREIGN_RULES_CONFLICT,
        )) {
            assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_BLOCK_SWITCH, unsupported))
            assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_UNBLOCK, unsupported))
            assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_TEMP_BLOCK, unsupported))
            assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_TEMP_DURATION, unsupported))
            assertEquals(17, allStepIds.count { FirewallTutorial.isStepApplicable(it, unsupported, shortcutAvailable = true) })
            assertEquals(16, allStepIds.count { FirewallTutorial.isStepApplicable(it, unsupported, shortcutAvailable = false) })
        }
    }
}
