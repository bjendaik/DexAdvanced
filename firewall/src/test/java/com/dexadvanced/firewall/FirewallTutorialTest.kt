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

    private val allStepIds = v2StepIds + listOf(
        FirewallTutorial.STEP_TEMP_BLOCK,
        FirewallTutorial.STEP_TEMP_DURATION,
        FirewallTutorial.STEP_PROFILE_SWITCH,
        FirewallTutorial.STEP_PROFILE_MANAGE,
        FirewallTutorial.STEP_PROFILE_EDIT_APPS,
        FirewallTutorial.STEP_MODES_ROUTINES,
    )

    @Test
    fun guide_hasExpectedIdentityTwelveAnchorsAndFifteenUniqueSteps() {
        val anchors = setOf(
            FirewallTutorial.ANCHOR_HEADING,
            FirewallTutorial.ANCHOR_STATUS,
            FirewallTutorial.ANCHOR_TAB_APPS,
            FirewallTutorial.ANCHOR_TAB_PROFILES,
            FirewallTutorial.ANCHOR_TAB_ROUTINES,
            FirewallTutorial.ANCHOR_SEARCH,
            FirewallTutorial.ANCHOR_APP_TOGGLE,
            FirewallTutorial.ANCHOR_TEMP_BLOCK,
            FirewallTutorial.ANCHOR_APP_STATE,
            FirewallTutorial.ANCHOR_FILTERS,
            FirewallTutorial.ANCHOR_REFRESH,
            FirewallTutorial.ANCHOR_RESTORE,
        )
        assertEquals(12, anchors.size)
        assertEquals("firewall", FirewallTutorial.GUIDE_ID)
        assertEquals(4, FirewallTutorial.GUIDE_VERSION)
        assertEquals(15, allStepIds.distinct().size)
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
    fun isStepApplicable_skipsMutationAndUnavailableShortcutsCleanly() {
        assertEquals(15, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY, shortcutAvailable = true) })
        assertEquals(14, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY, shortcutAvailable = false) })
        assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_MODES_ROUTINES, FirewallSupportState.READY, shortcutAvailable = false))
        assertTrue(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_PROFILE_SWITCH, FirewallSupportState.READY, shortcutAvailable = false))

        assertEquals(15, allStepIds.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.SHIZUKU_DISCONNECTED, shortcutAvailable = true) })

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
            assertEquals(11, allStepIds.count { FirewallTutorial.isStepApplicable(it, unsupported, shortcutAvailable = true) })
            assertEquals(10, allStepIds.count { FirewallTutorial.isStepApplicable(it, unsupported, shortcutAvailable = false) })
        }
    }
}
