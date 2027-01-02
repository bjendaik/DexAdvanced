package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallTutorialTest {

    @Test
    fun guide_hasExpectedIdentityAndTenUniqueSteps() {
        val anchors = setOf(
            FirewallTutorial.ANCHOR_HEADING,
            FirewallTutorial.ANCHOR_SHIZUKU,
            FirewallTutorial.ANCHOR_STATUS,
            FirewallTutorial.ANCHOR_SEARCH,
            FirewallTutorial.ANCHOR_APP_TOGGLE,
            FirewallTutorial.ANCHOR_APP_STATE,
            FirewallTutorial.ANCHOR_FILTERS,
            FirewallTutorial.ANCHOR_REFRESH,
            FirewallTutorial.ANCHOR_RESTORE,
        )
        assertEquals(9, anchors.size)
        assertEquals("firewall", FirewallTutorial.GUIDE_ID)
        assertTrue(FirewallTutorial.GUIDE_VERSION >= 1)

        val stepIds = listOf(
            FirewallTutorial.STEP_INTRO,
            FirewallTutorial.STEP_SHIZUKU,
            FirewallTutorial.STEP_SUPPORT,
            FirewallTutorial.STEP_SEARCH,
            FirewallTutorial.STEP_BLOCK_SWITCH,
            FirewallTutorial.STEP_STATE_BADGE,
            FirewallTutorial.STEP_FILTERS,
            FirewallTutorial.STEP_REFRESH,
            FirewallTutorial.STEP_UNBLOCK,
            FirewallTutorial.STEP_RESTORE,
        )
        assertEquals(10, stepIds.distinct().size)
    }

    @Test
    fun isStepApplicable_skipsMutationStepsWhenFirmwareUnsupportedOrConflicted() {
        val allSteps = listOf(
            FirewallTutorial.STEP_INTRO,
            FirewallTutorial.STEP_SHIZUKU,
            FirewallTutorial.STEP_SUPPORT,
            FirewallTutorial.STEP_SEARCH,
            FirewallTutorial.STEP_BLOCK_SWITCH,
            FirewallTutorial.STEP_STATE_BADGE,
            FirewallTutorial.STEP_FILTERS,
            FirewallTutorial.STEP_REFRESH,
            FirewallTutorial.STEP_UNBLOCK,
            FirewallTutorial.STEP_RESTORE,
        )

        // When READY or awaiting Shizuku, all 10 steps remain available to teach the workflow.
        assertEquals(10, allSteps.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.READY) })
        assertEquals(10, allSteps.count { FirewallTutorial.isStepApplicable(it, FirewallSupportState.SHIZUKU_DISCONNECTED) })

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
            assertEquals(8, remaining)
        }
    }
}
