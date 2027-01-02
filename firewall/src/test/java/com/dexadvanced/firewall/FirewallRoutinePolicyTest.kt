package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallRoutinePolicyTest {

    private fun enabledStore(
        paused: Boolean = false,
        activeProfileId: String? = null,
        disabledProfileIds: Set<String> = setOf("prof-disabled"),
        allowFirewall: Boolean = true,
    ): FirewallStoreState = FirewallStoreState(
        profiles = listOf(
            FirewallProfile("prof-work", "Work", setOf("com.game")),
            FirewallProfile("prof-sleep", "Sleep", setOf("com.social")),
            FirewallProfile("prof-disabled", "Disabled", setOf("com.chat")),
        ),
        activeProfileId = activeProfileId,
        pausedByRoutine = paused,
        manualBlockedUids = setOf(10200),
        routineConfig = RoutineIntegrationConfig(
            enabled = true,
            allowFirewallShortcut = allowFirewall,
            disabledProfileIds = disabledProfileIds,
            shortcutToken = "secret-token-123",
        ),
    )

    @Test
    fun validateRequest_authorizesFirewallAndProfileWithExplicitPhase() {
        val store = enabledStore()

        val fwStart = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.FIREWALL.key,
            phaseKey = RoutineEventPhase.START.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
        )
        assertEquals(
            FirewallRoutinePolicy.ValidationResult.Authorized(RoutineActionType.FIREWALL, RoutineEventPhase.START, null),
            fwStart,
        )

        val fwStop = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.FIREWALL.key,
            phaseKey = RoutineEventPhase.STOP.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
        )
        assertEquals(
            FirewallRoutinePolicy.ValidationResult.Authorized(RoutineActionType.FIREWALL, RoutineEventPhase.STOP, null),
            fwStop,
        )

        val profStart = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.PROFILE.key,
            phaseKey = RoutineEventPhase.START.key,
            profileId = "prof-work",
            token = "secret-token-123",
            store = store,
        )
        assertEquals(
            FirewallRoutinePolicy.ValidationResult.Authorized(RoutineActionType.PROFILE, RoutineEventPhase.START, "prof-work"),
            profStart,
        )
    }

    @Test
    fun validateRequest_rejectsLegacyActionsMissingPhaseAndUnknownProfile() {
        val store = enabledStore()

        for (legacyKey in listOf("enable_resume", "pause", "restore_previous_profile", "restore_all", "apply_profile")) {
            val res = FirewallRoutinePolicy.validateRequest(
                FirewallRoutinePolicy.ACTION_ROUTINE,
                legacyKey,
                RoutineEventPhase.START.key,
                "prof-work",
                "secret-token-123",
                store,
            )
            assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("legacy_shortcut_removed"), res)
        }

        val missingPhase = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.FIREWALL.key,
            null,
            null,
            "secret-token-123",
            store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("missing_or_invalid_phase"), missingPhase)

        val invalidPhase = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.FIREWALL.key,
            "toggle",
            null,
            "secret-token-123",
            store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("missing_or_invalid_phase"), invalidPhase)

        val wrongAction = FirewallRoutinePolicy.validateRequest(
            "android.intent.action.VIEW",
            RoutineActionType.FIREWALL.key,
            RoutineEventPhase.START.key,
            null,
            "secret-token-123",
            store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("wrong_action"), wrongAction)

        val unknownAction = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            "exec_shell",
            RoutineEventPhase.START.key,
            null,
            "secret-token-123",
            store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("unknown_routine_action"), unknownAction)

        val missingPid = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.PROFILE.key,
            RoutineEventPhase.START.key,
            "",
            "secret-token-123",
            store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("missing_profile_id"), missingPid)

        val deletedPid = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.PROFILE.key,
            RoutineEventPhase.STOP.key,
            "deleted-id",
            "secret-token-123",
            store,
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("profile_not_found"), deletedPid)
    }

    @Test
    fun validateRequest_requiresConfirmationWhenDisabledOrTokenInvalid() {
        val store = enabledStore()

        val badToken = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.FIREWALL.key,
            RoutineEventPhase.START.key,
            null,
            "wrong",
            store,
        )
        assertEquals(
            "invalid_token",
            (badToken as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )

        val integrationOff = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.FIREWALL.key,
            RoutineEventPhase.START.key,
            null,
            "secret-token-123",
            store.copy(routineConfig = store.routineConfig.copy(enabled = false)),
        )
        assertEquals(
            "integration_disabled",
            (integrationOff as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )

        val fwShortcutOff = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.FIREWALL.key,
            RoutineEventPhase.START.key,
            null,
            "secret-token-123",
            enabledStore(allowFirewall = false),
        )
        assertEquals(
            "shortcut_disabled",
            (fwShortcutOff as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )

        val profDisabled = FirewallRoutinePolicy.validateRequest(
            FirewallRoutinePolicy.ACTION_ROUTINE,
            RoutineActionType.PROFILE.key,
            RoutineEventPhase.START.key,
            "prof-disabled",
            "secret-token-123",
            store,
        )
        assertEquals(
            "profile_shortcut_disabled",
            (profDisabled as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )
    }

    @Test
    fun applyRoutineEvent_firewallStartStop_isIdempotentAndPreservesManualRules() {
        val start = FirewallRoutinePolicy.applyRoutineEvent(
            enabledStore(paused = true),
            RoutineActionType.FIREWALL,
            RoutineEventPhase.START,
            null,
        )
        assertTrue(start.changed)
        assertTrue(start.needsReconcile)
        assertTrue(start.nextStore.firewallRoutineActive)
        assertFalse(start.nextStore.pausedByRoutine)
        assertTrue(start.nextStore.preRoutinePaused)
        assertEquals(setOf(10200), start.nextStore.manualBlockedUids)

        // Duplicate START is a no-op.
        val dupStart = FirewallRoutinePolicy.applyRoutineEvent(
            start.nextStore,
            RoutineActionType.FIREWALL,
            RoutineEventPhase.START,
            null,
        )
        assertFalse(dupStart.changed)
        assertFalse(dupStart.needsReconcile)

        val stop = FirewallRoutinePolicy.applyRoutineEvent(
            start.nextStore,
            RoutineActionType.FIREWALL,
            RoutineEventPhase.STOP,
            null,
        )
        assertTrue(stop.changed)
        assertTrue(stop.needsReconcile)
        assertFalse(stop.nextStore.firewallRoutineActive)
        assertTrue(stop.nextStore.pausedByRoutine)
        // Manual rule config & profiles remain preserved.
        assertEquals(setOf(10200), stop.nextStore.manualBlockedUids)
        assertEquals(3, stop.nextStore.profiles.size)

        // Duplicate STOP is a no-op.
        val dupStop = FirewallRoutinePolicy.applyRoutineEvent(
            stop.nextStore,
            RoutineActionType.FIREWALL,
            RoutineEventPhase.STOP,
            null,
        )
        assertFalse(dupStop.changed)
        assertFalse(dupStop.needsReconcile)
    }

    @Test
    fun applyRoutineEvent_overlappingFirewallAndProfileRoutines_restoreSafely() {
        // Start profile Work on top of baseline paused=true, activeProfile=null.
        val workStart = FirewallRoutinePolicy.applyRoutineEvent(
            enabledStore(paused = true, activeProfileId = null),
            RoutineActionType.PROFILE,
            RoutineEventPhase.START,
            "prof-work",
        )
        assertEquals("prof-work", workStart.nextStore.activeProfileId)
        assertEquals(listOf("prof-work"), workStart.nextStore.activeProfileRoutineStack)
        assertNull(workStart.nextStore.preRoutineProfileId)
        assertTrue(workStart.nextStore.preRoutinePaused)
        assertFalse(workStart.nextStore.pausedByRoutine)

        // Overlapping Firewall START acquires lease.
        val fwStart = FirewallRoutinePolicy.applyRoutineEvent(
            workStart.nextStore,
            RoutineActionType.FIREWALL,
            RoutineEventPhase.START,
            null,
        )
        assertTrue(fwStart.nextStore.firewallRoutineActive)

        // Overlapping profile Sleep starts on top of Work.
        val sleepStart = FirewallRoutinePolicy.applyRoutineEvent(
            fwStart.nextStore,
            RoutineActionType.PROFILE,
            RoutineEventPhase.START,
            "prof-sleep",
        )
        assertEquals("prof-sleep", sleepStart.nextStore.activeProfileId)
        assertEquals(listOf("prof-work", "prof-sleep"), sleepStart.nextStore.activeProfileRoutineStack)

        // Firewall STOP while profile stack is active only releases its lease; does NOT pause!
        val fwStopEarly = FirewallRoutinePolicy.applyRoutineEvent(
            sleepStart.nextStore,
            RoutineActionType.FIREWALL,
            RoutineEventPhase.STOP,
            null,
        )
        assertTrue(fwStopEarly.changed)
        assertFalse(fwStopEarly.needsReconcile)
        assertFalse(fwStopEarly.nextStore.firewallRoutineActive)
        assertFalse(fwStopEarly.nextStore.pausedByRoutine)
        assertEquals("prof-sleep", fwStopEarly.nextStore.activeProfileId)

        // Stopping Sleep falls back to Work.
        val sleepStop = FirewallRoutinePolicy.applyRoutineEvent(
            fwStopEarly.nextStore,
            RoutineActionType.PROFILE,
            RoutineEventPhase.STOP,
            "prof-sleep",
        )
        assertEquals("prof-work", sleepStop.nextStore.activeProfileId)
        assertEquals(listOf("prof-work"), sleepStop.nextStore.activeProfileRoutineStack)
        assertFalse(sleepStop.nextStore.pausedByRoutine)

        // Stopping Work restores pre-routine baseline (null profile + paused=true).
        val workStop = FirewallRoutinePolicy.applyRoutineEvent(
            sleepStop.nextStore,
            RoutineActionType.PROFILE,
            RoutineEventPhase.STOP,
            "prof-work",
        )
        assertTrue(workStop.nextStore.activeProfileRoutineStack.isEmpty())
        assertNull(workStop.nextStore.activeProfileId)
        assertTrue(workStop.nextStore.pausedByRoutine)
        assertFalse(workStop.nextStore.activeProfileAppliedByRoutine)
        assertEquals(setOf(10200), workStop.nextStore.manualBlockedUids)
    }

    @Test
    fun applyRoutineEvent_profileStopWhileFirewallRoutineActive_keepsFirewallUnpaused() {
        val fwStart = FirewallRoutinePolicy.applyRoutineEvent(
            enabledStore(paused = true),
            RoutineActionType.FIREWALL,
            RoutineEventPhase.START,
            null,
        )
        val profStart = FirewallRoutinePolicy.applyRoutineEvent(
            fwStart.nextStore,
            RoutineActionType.PROFILE,
            RoutineEventPhase.START,
            "prof-work",
        )
        val profStop = FirewallRoutinePolicy.applyRoutineEvent(
            profStart.nextStore,
            RoutineActionType.PROFILE,
            RoutineEventPhase.STOP,
            "prof-work",
        )
        assertNull(profStop.nextStore.activeProfileId)
        assertFalse(profStop.nextStore.pausedByRoutine)
        assertTrue(profStop.nextStore.firewallRoutineActive)
    }

    @Test
    fun applyRoutineEvent_explicitStopDeactivatesManuallyActiveFirewallAndProfile() {
        // Firewall running manually (not started via routine) -> Disable Firewall pauses safely and keeps rules.
        val fwOff = FirewallRoutinePolicy.applyRoutineEvent(
            enabledStore(paused = false, activeProfileId = null),
            RoutineActionType.FIREWALL,
            RoutineEventPhase.STOP,
            null,
        )
        assertTrue(fwOff.changed)
        assertTrue(fwOff.needsReconcile)
        assertTrue(fwOff.nextStore.pausedByRoutine)
        assertEquals(setOf(10200), fwOff.nextStore.manualBlockedUids)

        // Second Disable Firewall call is an idempotent no-op.
        val fwOffDup = FirewallRoutinePolicy.applyRoutineEvent(
            fwOff.nextStore,
            RoutineActionType.FIREWALL,
            RoutineEventPhase.STOP,
            null,
        )
        assertFalse(fwOffDup.changed)
        assertFalse(fwOffDup.needsReconcile)

        // Profile Work applied manually -> Disable profile Work clears only activeProfileId.
        val profOff = FirewallRoutinePolicy.applyRoutineEvent(
            enabledStore(paused = false, activeProfileId = "prof-work"),
            RoutineActionType.PROFILE,
            RoutineEventPhase.STOP,
            "prof-work",
        )
        assertTrue(profOff.changed)
        assertTrue(profOff.needsReconcile)
        assertNull(profOff.nextStore.activeProfileId)
        assertEquals(setOf(10200), profOff.nextStore.manualBlockedUids)

        // Disable a DIFFERENT inactive profile does not touch active Work profile.
        val otherOff = FirewallRoutinePolicy.applyRoutineEvent(
            enabledStore(paused = false, activeProfileId = "prof-work"),
            RoutineActionType.PROFILE,
            RoutineEventPhase.STOP,
            "prof-sleep",
        )
        assertFalse(otherOff.changed)
        assertEquals("prof-work", otherOff.nextStore.activeProfileId)
    }

    @Test
    fun duplicateDebounce_andShortcutSlotBudgetPreserveOtherModules() {
        // Same action + phase within 2s is debounced.
        assertTrue(FirewallRoutinePolicy.isDuplicateTrigger("firewall:start:", 10_000L, "firewall:start:", 11_500L))
        // Different phase (STOP immediately after START) is NOT debounced.
        assertFalse(FirewallRoutinePolicy.isDuplicateTrigger("firewall:start:", 10_000L, "firewall:stop:", 10_200L))
        // Same action + phase after window is NOT debounced.
        assertFalse(FirewallRoutinePolicy.isDuplicateTrigger("firewall:start:", 10_000L, "firewall:start:", 13_000L))

        val desired = listOf(
            FirewallRoutinePolicy.SHORTCUT_FIREWALL_ON,
            FirewallRoutinePolicy.SHORTCUT_FIREWALL_OFF,
            FirewallRoutinePolicy.profileOnShortcutId("a"),
            FirewallRoutinePolicy.profileOffShortcutId("a"),
        )
        val selected = FirewallRoutinePolicy.selectShortcutSlots(
            desiredIds = desired,
            maxPerActivity = 4,
            otherModuleShortcutCount = 2,
        )
        assertEquals(
            listOf(FirewallRoutinePolicy.SHORTCUT_FIREWALL_ON, FirewallRoutinePolicy.SHORTCUT_FIREWALL_OFF),
            selected,
        )

        val status = FirewallRoutinePolicy.computeSyncStatus(
            desiredCount = desired.size,
            publishedCount = selected.size,
            maxPerActivity = 4,
            otherModuleCount = 2,
        )
        assertEquals(2, status.publishedCount)
        assertEquals(4, status.requestedCount)
        assertEquals(2, status.truncatedCount)
        assertEquals(2, status.otherModuleCount)

        assertTrue(FirewallRoutinePolicy.isFirewallShortcutId(FirewallRoutinePolicy.SHORTCUT_FIREWALL_ON))
        assertTrue(FirewallRoutinePolicy.isFirewallShortcutId(FirewallRoutinePolicy.SHORTCUT_FIREWALL_OFF))
        assertTrue(FirewallRoutinePolicy.isFirewallShortcutId(FirewallRoutinePolicy.profileOnShortcutId("p1")))
        assertTrue(FirewallRoutinePolicy.isFirewallShortcutId(FirewallRoutinePolicy.profileOffShortcutId("p1")))
        assertTrue("fw_firewall" in FirewallRoutinePolicy.LEGACY_SHORTCUT_IDS)
        assertFalse(FirewallRoutinePolicy.isFirewallShortcutId("workspace_open"))
        assertFalse(FirewallRoutinePolicy.isFirewallShortcutId(null))
    }

    @Test
    fun validateRequest_dnsShortcutSupportsExplicitStartStopAndRejectsUnknownOrDisabled() {
        val base = enabledStore()
        val store = base.copy(
            routineConfig = base.routineConfig.copy(
                dnsShortcuts = listOf(
                    DnsShortcutEntry("cloudflare", PrivateDnsConfig(PrivateDnsPreset.CLOUDFLARE), enabled = true),
                    DnsShortcutEntry("adguard", PrivateDnsConfig(PrivateDnsPreset.ADGUARD), enabled = false),
                ),
            ),
        )

        val okStart = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.DNS.key,
            phaseKey = RoutineEventPhase.START.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
            dnsKey = "cloudflare",
        )
        assertEquals(
            FirewallRoutinePolicy.ValidationResult.Authorized(RoutineActionType.DNS, RoutineEventPhase.START, null, "cloudflare"),
            okStart,
        )

        val okStop = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.DNS.key,
            phaseKey = RoutineEventPhase.STOP.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
            dnsKey = "cloudflare",
        )
        assertEquals(
            FirewallRoutinePolicy.ValidationResult.Authorized(RoutineActionType.DNS, RoutineEventPhase.STOP, null, "cloudflare"),
            okStop,
        )

        val disabled = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.DNS.key,
            phaseKey = RoutineEventPhase.START.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
            dnsKey = "adguard",
        )
        assertEquals(
            "dns_shortcut_disabled",
            (disabled as FirewallRoutinePolicy.ValidationResult.NeedsConfirmation).reason,
        )

        val unknown = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.DNS.key,
            phaseKey = RoutineEventPhase.START.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
            dnsKey = "quad9",
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("dns_shortcut_not_found"), unknown)

        val injected = FirewallRoutinePolicy.validateRequest(
            intentAction = FirewallRoutinePolicy.ACTION_ROUTINE,
            routineActionKey = RoutineActionType.DNS.key,
            phaseKey = RoutineEventPhase.START.key,
            profileId = null,
            token = "secret-token-123",
            store = store,
            dnsKey = "cf;id",
        )
        assertEquals(FirewallRoutinePolicy.ValidationResult.Rejected("invalid_dns_key"), injected)

        assertTrue(FirewallRoutinePolicy.isFirewallShortcutId(FirewallRoutinePolicy.dnsOnShortcutId("cloudflare")))
        assertTrue(FirewallRoutinePolicy.isFirewallShortcutId(FirewallRoutinePolicy.dnsOffShortcutId("cloudflare")))
        assertTrue(FirewallRoutinePolicy.isDuplicateTrigger("dns:start::cloudflare", 10_000L, "dns:start::cloudflare", 11_000L))
        assertFalse(FirewallRoutinePolicy.isDuplicateTrigger("dns:start::cloudflare", 10_000L, "dns:stop::cloudflare", 10_500L))
    }
}
