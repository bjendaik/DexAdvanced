package com.dexadvanced.firewall

import java.security.MessageDigest

/**
 * Pure validation, shortcut slot accounting, and explicit START/STOP state machine
 * for Samsung Modes and Routines integration (DEV8+).
 *
 * Security & correctness invariants:
 * - Only two shortcut families exist, each published as an explicit ON/OFF pair:
 *   - `FIREWALL`: `fw_firewall_on` (START) and `fw_firewall_off` (STOP).
 *   - `PROFILE`: `fw_profile_on_<id>` (START) and `fw_profile_off_<id>` (STOP).
 * - Legacy DEV4–DEV8 shortcut IDs (`fw_enable`, `fw_pause`, `fw_restore_prev`, `fw_restore_all`,
 *   `fw_firewall`, and single `fw_profile_<id>`) are purged on sync.
 * - Legacy DEV4–DEV7 action keys (`enable_resume`, `pause`, `restore_previous_profile`, `restore_all`,
 *   `apply_profile`) are explicitly rejected so outdated routines never trigger the wrong behavior.
 * - Requires an explicit `START` or `STOP` phase — NEVER blind-toggles.
 * - Handles duplicate START/STOP events and overlapping routines via an explicit active stack.
 * - Preserves manual/temp block configs and other DexAdvanced modules' dynamic shortcuts.
 */
object FirewallRoutinePolicy {
    const val ACTION_ROUTINE = "com.dexadvanced.firewall.ACTION_ROUTINE"
    const val EXTRA_ROUTINE_ACTION = "com.dexadvanced.firewall.extra.ACTION"
    const val EXTRA_ROUTINE_PHASE = "com.dexadvanced.firewall.extra.PHASE"
    const val EXTRA_PROFILE_ID = "com.dexadvanced.firewall.extra.PROFILE_ID"
    const val EXTRA_DNS_KEY = "com.dexadvanced.firewall.extra.DNS_KEY"
    const val EXTRA_TOKEN = "com.dexadvanced.firewall.extra.TOKEN"

    const val SHORTCUT_PREFIX = "fw_"
    const val SHORTCUT_FIREWALL_ON = "fw_firewall_on"
    const val SHORTCUT_FIREWALL_OFF = "fw_firewall_off"
    const val SHORTCUT_PROFILE_PREFIX = "fw_profile_"
    const val SHORTCUT_PROFILE_ON_PREFIX = "fw_profile_on_"
    const val SHORTCUT_PROFILE_OFF_PREFIX = "fw_profile_off_"
    const val SHORTCUT_DNS_ON_PREFIX = "fw_dns_on_"
    const val SHORTCUT_DNS_OFF_PREFIX = "fw_dns_off_"

    /** Retired shortcut IDs from DEV4–DEV8 that must be purged on sync. */
    val LEGACY_SHORTCUT_IDS = setOf(
        "fw_enable",
        "fw_pause",
        "fw_restore_prev",
        "fw_restore_all",
        "fw_firewall",
    )

    /** Retired action keys from DEV4–DEV7 that must be rejected on incoming Intents. */
    val LEGACY_ACTION_KEYS = setOf(
        "enable_resume",
        "pause",
        "restore_previous_profile",
        "restore_all",
        "apply_profile",
    )

    const val DUPLICATE_WINDOW_MS = 2_000L

    fun legacyProfileShortcutId(profileId: String): String =
        "$SHORTCUT_PROFILE_PREFIX$profileId"

    fun profileOnShortcutId(profileId: String): String =
        "$SHORTCUT_PROFILE_ON_PREFIX$profileId"

    fun profileOffShortcutId(profileId: String): String =
        "$SHORTCUT_PROFILE_OFF_PREFIX$profileId"

    fun dnsOnShortcutId(dnsKey: String): String =
        "$SHORTCUT_DNS_ON_PREFIX$dnsKey"

    fun dnsOffShortcutId(dnsKey: String): String =
        "$SHORTCUT_DNS_OFF_PREFIX$dnsKey"

    fun isFirewallShortcutId(shortcutId: String?): Boolean =
        shortcutId != null && shortcutId.startsWith(SHORTCUT_PREFIX)

    sealed class ValidationResult {
        data class Authorized(
            val action: RoutineActionType,
            val phase: RoutineEventPhase,
            val profileId: String? = null,
            val dnsKey: String? = null,
        ) : ValidationResult()

        data class NeedsConfirmation(
            val action: RoutineActionType,
            val phase: RoutineEventPhase,
            val profileId: String? = null,
            val dnsKey: String? = null,
            val reason: String,
        ) : ValidationResult()

        data class Rejected(val reason: String) : ValidationResult()
    }

    data class RoutineTransition(
        val nextStore: FirewallStoreState,
        val changed: Boolean,
        val needsReconcile: Boolean,
        val summary: String,
    )

    fun validateRequest(
        intentAction: String?,
        routineActionKey: String?,
        phaseKey: String?,
        profileId: String?,
        token: String?,
        store: FirewallStoreState,
        dnsKey: String? = null,
    ): ValidationResult {
        if (intentAction != ACTION_ROUTINE) return ValidationResult.Rejected("wrong_action")
        val normalizedAction = routineActionKey?.trim().orEmpty()
        if (normalizedAction in LEGACY_ACTION_KEYS) {
            return ValidationResult.Rejected("legacy_shortcut_removed")
        }
        val actionType = RoutineActionType.fromKey(normalizedAction)
            ?: return ValidationResult.Rejected("unknown_routine_action")
        val phase = RoutineEventPhase.fromKey(phaseKey?.trim())
            ?: return ValidationResult.Rejected("missing_or_invalid_phase")

        val config = store.routineConfig
        if (!config.enabled) {
            return ValidationResult.NeedsConfirmation(actionType, phase, profileId, dnsKey, "integration_disabled")
        }
        val expectedToken = config.shortcutToken
        if (expectedToken.isBlank() || token.isNullOrBlank() || !constantTimeEquals(expectedToken, token)) {
            return ValidationResult.NeedsConfirmation(actionType, phase, profileId, dnsKey, "invalid_token")
        }

        return when (actionType) {
            RoutineActionType.FIREWALL -> {
                if (!config.allowFirewallShortcut) {
                    ValidationResult.NeedsConfirmation(actionType, phase, null, null, "shortcut_disabled")
                } else {
                    ValidationResult.Authorized(actionType, phase)
                }
            }

            RoutineActionType.PROFILE -> {
                val pid = profileId?.trim().orEmpty()
                if (pid.isEmpty()) return ValidationResult.Rejected("missing_profile_id")
                val profileExists = store.profiles.any { it.id == pid }
                if (!profileExists) return ValidationResult.Rejected("profile_not_found")
                if (pid in config.disabledProfileIds) {
                    ValidationResult.NeedsConfirmation(actionType, phase, pid, null, "profile_shortcut_disabled")
                } else {
                    ValidationResult.Authorized(actionType, phase, pid)
                }
            }

            RoutineActionType.DNS -> {
                val key = dnsKey?.trim()?.lowercase().orEmpty()
                if (!PrivateDnsPolicy.isValidShortcutKey(key)) {
                    return ValidationResult.Rejected("invalid_dns_key")
                }
                val entry = config.dnsShortcuts.firstOrNull { it.key == key }
                    ?: return ValidationResult.Rejected("dns_shortcut_not_found")
                if (PrivateDnsPolicy.resolveConfig(entry.config) == null) {
                    return ValidationResult.Rejected("invalid_dns_config")
                }
                if (!entry.enabled) {
                    ValidationResult.NeedsConfirmation(actionType, phase, null, key, "dns_shortcut_disabled")
                } else {
                    ValidationResult.Authorized(actionType, phase, null, key)
                }
            }
        }
    }

    /**
     * Pure deterministic state transition for explicit START/STOP routine events.
     * Supports duplicate events (idempotent no-op) and overlapping Firewall + Profile routines.
     * Never modifies profiles, manual block definitions, temp blocks, or foreign rules.
     */
    fun applyRoutineEvent(
        store: FirewallStoreState,
        action: RoutineActionType,
        phase: RoutineEventPhase,
        profileId: String?,
    ): RoutineTransition {
        return when (action) {
            RoutineActionType.FIREWALL -> when (phase) {
                RoutineEventPhase.START -> {
                    if (store.firewallRoutineActive && !store.pausedByRoutine) {
                        RoutineTransition(store, changed = false, needsReconcile = false, summary = "firewall_start:already_active")
                    } else {
                        val captureBaseline = !store.firewallRoutineActive && store.activeProfileRoutineStack.isEmpty()
                        val next = store.copy(
                            firewallRoutineActive = true,
                            pausedByRoutine = false,
                            preRoutinePaused = if (captureBaseline) store.pausedByRoutine else store.preRoutinePaused,
                            preRoutineProfileId = if (captureBaseline) store.activeProfileId else store.preRoutineProfileId,
                        )
                        RoutineTransition(next, changed = true, needsReconcile = true, summary = "firewall_start:OK")
                    }
                }

                RoutineEventPhase.STOP -> {
                    if (!store.firewallRoutineActive && store.pausedByRoutine) {
                        RoutineTransition(store, changed = false, needsReconcile = false, summary = "firewall_stop:already_paused")
                    } else if (store.activeProfileRoutineStack.isNotEmpty()) {
                        // An overlapping profile routine still holds Firewall active; release only our lease.
                        if (!store.firewallRoutineActive) {
                            RoutineTransition(store, changed = false, needsReconcile = false, summary = "firewall_stop:kept_by_profile_routine")
                        } else {
                            val next = store.copy(firewallRoutineActive = false)
                            RoutineTransition(next, changed = true, needsReconcile = false, summary = "firewall_stop:kept_by_profile_routine")
                        }
                    } else {
                        val next = store.copy(
                            firewallRoutineActive = false,
                            pausedByRoutine = true,
                        )
                        RoutineTransition(next, changed = true, needsReconcile = true, summary = "firewall_stop:paused")
                    }
                }
            }

            RoutineActionType.PROFILE -> {
                val pid = profileId?.trim().orEmpty()
                if (pid.isEmpty() || store.profiles.none { it.id == pid }) {
                    return RoutineTransition(store, changed = false, needsReconcile = false, summary = "profile:not_found")
                }
                when (phase) {
                    RoutineEventPhase.START -> {
                        if (store.activeProfileRoutineStack.lastOrNull() == pid &&
                            store.activeProfileId == pid &&
                            !store.pausedByRoutine
                        ) {
                            RoutineTransition(store, changed = false, needsReconcile = false, summary = "profile_start:already_active")
                        } else {
                            val captureBaseline = store.activeProfileRoutineStack.isEmpty() && !store.firewallRoutineActive
                            val captureProfile = store.activeProfileRoutineStack.isEmpty()
                            val nextStack = store.activeProfileRoutineStack.filterNot { it == pid } + pid
                            val next = store.copy(
                                activeProfileRoutineStack = nextStack,
                                preRoutineProfileId = if (captureProfile) store.activeProfileId else store.preRoutineProfileId,
                                preRoutinePaused = if (captureBaseline) store.pausedByRoutine else store.preRoutinePaused,
                                previousProfileId = if (store.activeProfileId != pid) store.activeProfileId else store.previousProfileId,
                                activeProfileId = pid,
                                activeProfileAppliedByRoutine = true,
                                pausedByRoutine = false,
                            )
                            RoutineTransition(next, changed = true, needsReconcile = true, summary = "profile_start:$pid")
                        }
                    }

                    RoutineEventPhase.STOP -> {
                        if (pid !in store.activeProfileRoutineStack) {
                            if (store.activeProfileId == pid) {
                                // Explicitly deactivate a manually-applied profile without affecting other rules.
                                val next = store.copy(
                                    activeProfileId = null,
                                    activeProfileAppliedByRoutine = false,
                                )
                                RoutineTransition(next, changed = true, needsReconcile = true, summary = "profile_stop:deactivated_manual")
                            } else {
                                RoutineTransition(store, changed = false, needsReconcile = false, summary = "profile_stop:not_active")
                            }
                        } else {
                            val remainingStack = store.activeProfileRoutineStack.filterNot { it == pid }
                            if (remainingStack.isNotEmpty()) {
                                val nextTop = remainingStack.last()
                                val next = store.copy(
                                    activeProfileRoutineStack = remainingStack,
                                    activeProfileId = nextTop,
                                    activeProfileAppliedByRoutine = true,
                                    pausedByRoutine = false,
                                )
                                RoutineTransition(next, changed = true, needsReconcile = true, summary = "profile_stop:fallback_$nextTop")
                            } else {
                                val restoredProfile = store.preRoutineProfileId?.takeIf { prevId ->
                                    store.profiles.any { it.id == prevId }
                                }
                                val restoredPaused = if (store.firewallRoutineActive) false else store.preRoutinePaused
                                val next = store.copy(
                                    activeProfileRoutineStack = emptyList(),
                                    activeProfileId = restoredProfile,
                                    activeProfileAppliedByRoutine = false,
                                    pausedByRoutine = restoredPaused,
                                    preRoutineProfileId = null,
                                )
                                RoutineTransition(next, changed = true, needsReconcile = true, summary = "profile_stop:restored")
                            }
                        }
                    }
                }
            }

            RoutineActionType.DNS -> RoutineTransition(
                nextStore = store,
                changed = false,
                needsReconcile = false,
                summary = "dns_handled_independently",
            )
        }
    }

    /** Detects rapid duplicate invocations of the exact same action + phase + profileId. */
    fun isDuplicateTrigger(
        lastKey: String,
        lastAtMs: Long,
        newKey: String,
        nowMs: Long,
    ): Boolean = lastKey.isNotEmpty() && lastKey == newKey && (nowMs - lastAtMs) in 0L..DUPLICATE_WINDOW_MS

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** Computes which shortcut IDs fit within the remaining budget after preserving other modules' shortcuts. */
    fun selectShortcutSlots(
        desiredIds: List<String>,
        maxPerActivity: Int,
        otherModuleShortcutCount: Int,
    ): List<String> {
        val available = (maxPerActivity - otherModuleShortcutCount).coerceAtLeast(0)
        return desiredIds.distinct().take(available)
    }

    fun computeSyncStatus(
        desiredCount: Int,
        publishedCount: Int,
        maxPerActivity: Int,
        otherModuleCount: Int,
    ): ShortcutSyncStatus = ShortcutSyncStatus(
        publishedCount = publishedCount,
        requestedCount = desiredCount,
        maxPerActivity = maxPerActivity,
        otherModuleCount = otherModuleCount,
        truncatedCount = (desiredCount - publishedCount).coerceAtLeast(0),
    )
}
