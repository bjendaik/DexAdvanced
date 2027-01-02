package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallTutorialTest {

    @Test
    fun guide_hasExpectedIdentityAndNineUniqueSteps() {
        val anchors = setOf(
            FirewallTutorial.ANCHOR_HEADING,
            FirewallTutorial.ANCHOR_STATUS,
            FirewallTutorial.ANCHOR_SEARCH,
            FirewallTutorial.ANCHOR_APP_TOGGLE,
            FirewallTutorial.ANCHOR_APP_STATE,
            FirewallTutorial.ANCHOR_FILTERS,
            FirewallTutorial.ANCHOR_REFRESH,
            FirewallTutorial.ANCHOR_RESTORE,
        )
        assertEquals(8, anchors.size)
        assertEquals("firewall", FirewallTutorial.GUIDE_ID)
        assertEquals(2, FirewallTutorial.GUIDE_VERSION)

        val stepIds = listOf(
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
        assertEquals(9, stepIds.distinct().size)
    }

    @Test
    fun isStepApplicable_skipsMutationStepsWhenFirmwareUnsupportedOrConflicted() {
        val allSteps = listOf(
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

        // When READY or awaiting Shizuku, all 9 steps remain available to teach the workflow.
        assertEquals(9, allSteps.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY) })
        assertEquals(9, allSteps.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.SHIZUKU_DISCONNECTED) })

        // When firmware is explicitly unsupported or conflicted, block/unblock steps are skipped cleanly.
        for (unsupported in listOf(
            FirewallSupportState.COMMANDS_UNSUPPORTED,
            FirewallSupportState.CHAIN_STATE_UNREADABLE,
            FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE,
            FirewallSupportState.FOREIGN_RULES_CONFLICT,
        )) {
            assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_BLOCK_SWITCH, unsupported))
            assertFalse(FirewallTutorial.isStepApplicable(FirewallTutorial.STEP_UNBLOCK, unsupported))
            val remaining = allSteps.count { FirewallTutorial.isStepApplicable(it, unsupported) }
            assertEquals(7, remaining)
        }
    }
}
