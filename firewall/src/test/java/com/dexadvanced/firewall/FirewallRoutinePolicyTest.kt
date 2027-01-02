package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallRoutinePolicyTest {

    private fun enabledStore(): FirewallStoreState = FirewallStoreState(
        profiles = listOf(
            FirewallProfile("prof-work", "Work", setOf("com.game")),
            FirewallProfile("prof-disabled", "Disabled", setOf("com.chat")),
        ),
        routineConfig = RoutineIntegrationConfig(
            enabled = true,
            shortcutToken = "secret-token-123",
            allowEnableResume = true,
            allowPause = true,
            allowRestorePrevious = false,
            allowRestoreAll = true,
            enabledProfileIds = setOf("prof-work"),
        ),
    )

    @Test
    fun validateRequest_authorizesOnlyExplicitlyEnabledActionWithValidToken() {
        val store = enabledStore()
        val okProfile = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.APPLY_PROFILE.key,
            profileId = "prof-work",
            token = "secret-token-123",
            store = store,
        )
        assertEquals(
            FirewallRoutinePolicy.ValidationResult.Authorized(RoutineActionType.APPLY_PROFILE, "prof-work"),
            okProfile,
        )

        val okPause = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.PAUSE.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
        )
        assertEquals(
            FirewallRoutinePolicy.ValidationResult.Authorized(RoutineActionType.PAUSE, null),
            okPause,
        )
    }

    @Test
    fun validateRequest_requiresConfirmationWhenDisabledOrTokenInvalid() {
        val store = enabledStore()

        val badToken = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE, RoutineActionType.PAUSE.key, null, "wrong", store,
        )
        assertTrue(badToken is FirewallRoutinePolicy.ValidationResult.NeedsConfirmation)
        assertEquals("invalid_token", (badToken as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason)

        val missingToken = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE, RoutineActionType.PAUSE.key, null, "", store,
        )
        assertTrue(missingToken is FirewallRoutinePolicy.ValidationResult.NeedsConfirmation)

        val disabledIntegration = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.PAUSE.key,
            null,
            "secret-token-123",
            store.copy(routineConfig = store.routineConfig.copy(enabled = false)),
        )
        assertEquals(
            "integration_disabled",
            (disabledIntegration as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )

        val disabledAction = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.RESTORE_PREVIOUS_PROFILE.key,
            null,
            "secret-token-123",
            store,
        )
        assertEquals(
            "action_disabled",
            (disabledAction as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )

        val disabledProfile = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.APPLY_PROFILE.key,
            "prof-disabled",
            "secret-token-123",
            store,
        )
        assertEquals(
            "profile_not_enabled",
            (disabledProfile as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )
    }

    @Test
    fun validateRequest_rejectsWrongActionUnknownActionAndMissingProfile() {
        val store = enabledStore()

        val wrongAction = FirewallRoutinePolicy.validateRequest(
            "android.intent.action.VIEW", RoutineActionType.PAUSE.key, null, "secret-token-123", store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("wrong_action"), wrongAction)

        val unknown = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE, "exec_shell", null, "secret-token-123", store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("unknown_routine_action"), unknown)

        val missingPid = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE, RoutineActionType.APPLY_PROFILE.key, "", "secret-token-123", store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("missing_profile_id"), missingPid)

        val deletedPid = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE, RoutineActionType.APPLY_PROFILE.key, "gone-id", "secret-token-123", store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("profile_not_found"), deletedPid)
    }

    @Test
    fun duplicateDebounce_andShortcutSlotPreservation() {
        assertTrue(FirewallRoutinePolicy.isDuplicateTrigger("pause:", 10_000L, "pause:", 11_500L))
        assertFalse(FirewallRoutinePolicy.isDuplicateTrigger("pause:", 10_000L, "pause:", 13_000L))
        assertFalse(FirewallRoutinePolicy.isDuplicateTrigger("pause:", 10_000L, "resume:", 10_500L))

        val selected = FirewallRoutinePolicy.selectShortcutSlots(
            desiredIds = listOf("fw_enable", "fw_pause", "fw_restore_all", "fw_enable"),
            maxPerActivity = 4,
            otherModuleShortcutCount = 2,
        )
        assertEquals(listOf("fw_enable", "fw_pause"), selected)

        val full = FirewallRoutinePolicy.selectShortcutSlots(
            desiredIds = listOf("fw_enable"),
            maxPerActivity = 4,
            otherModuleShortcutCount = 4,
        )
        assertTrue(full.isEmpty())

        assertTrue(FirewallRoutinePolicy.isFirewallShortcutId(FirewallRoutinePolicy.profileShortcutId("p1")))
        assertFalse(FirewallRoutinePolicy.isFirewallShortcutId("workspace_open"))
        assertFalse(FirewallRoutinePolicy.isFirewallShortcutId(null))
    }
}
