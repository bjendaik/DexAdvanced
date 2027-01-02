package com.dexadvanced.firewall

import java.security.MessageDigest

/**
 * Pure validation & shortcut ID management for Samsung Modes and Routines integration.
 *
 * Security invariants:
 * - Never accepts arbitrary package names, UIDs, or shell commands from external Intents.
 * - Requires a valid per-install token matching `RoutineIntegrationConfig.shortcutToken`.
 * - Rejects actions or profiles that the user has not explicitly enabled.
 * - Constant-time token comparison prevents trivial probing.
 * - Prefixes all shortcut IDs with `fw_` so other DexAdvanced modules' shortcuts are untouched.
 */
object FirewallRoutinePolicy {
    const val ACTION_ROUTINE = "com.dexadvanced.firewall.ACTION_ROUTINE"
    const val EXTRA_ROUTINE_ACTION = "com.dexadvanced.firewall.extra.ACTION"
    const val EXTRA_PROFILE_ID = "com.dexadvanced.firewall.extra.PROFILE_ID"
    const val EXTRA_TOKEN = "com.dexadvanced.firewall.extra.TOKEN"

    const val SHORTCUT_PREFIX = "fw_"
    const val SHORTCUT_ENABLE = "fw_enable"
    const val SHORTCUT_PAUSE = "fw_pause"
    const val SHORTCUT_RESTORE_PREV = "fw_restore_prev"
    const val SHORTCUT_RESTORE_ALL = "fw_restore_all"
    const val SHORTCUT_PROFILE_PREFIX = "fw_profile_"

    const val DUPLICATE_WINDOW_MS = 2_000L

    fun profileShortcutId(profileId: String): String =
        "$SHORTCUT_PROFILE_PREFIX$profileId"

    fun isFirewallShortcutId(shortcutId: String?): Boolean =
        shortcutId != null && shortcutId.startsWith(SHORTCUT_PREFIX)

    sealed class ValidationResult {
        data class Authorized(val action: RoutineActionType, val profileId: String? = null) : ValidationResult()
        data class NeedsConfirmation(
            val action: RoutineActionType,
            val profileId: String? = null,
            val reason: String,
        ) : ValidationResult()
        data class Rejected(val reason: String) : ValidationResult()
    }

    fun validateRequest(
        intentAction: String?,
        routineActionKey: String?,
        profileId: String?,
        token: String?,
        store: FirewallStoreState,
    ): ValidationResult {
        if (intentAction != ACTION_ROUTINE) return ValidationResult.Rejected("wrong_action")
        val actionType = RoutineActionType.fromKey(routineActionKey)
            ?: return ValidationResult.Rejected("unknown_routine_action")

        val config = store.routineConfig
        if (!config.enabled) {
            return ValidationResult.NeedsConfirmation(actionType, profileId, "integration_disabled")
        }
        val expectedToken = config.shortcutToken
        if (expectedToken.isBlank() || token.isNullOrBlank() || !constantTimeEquals(expectedToken, token)) {
            return ValidationResult.NeedsConfirmation(actionType, profileId, "invalid_token")
        }

        return when (actionType) {
            RoutineActionType.ENABLE_RESUME -> {
                if (!config.allowEnableResume) {
                    ValidationResult.NeedsConfirmation(actionType, null, "action_disabled")
                } else {
                    ValidationResult.Authorized(actionType)
                }
            }
            RoutineActionType.PAUSE -> {
                if (!config.allowPause) {
                    ValidationResult.NeedsConfirmation(actionType, null, "action_disabled")
                } else {
                    ValidationResult.Authorized(actionType)
                }
            }
            RoutineActionType.RESTORE_PREVIOUS_PROFILE -> {
                if (!config.allowRestorePrevious) {
                    ValidationResult.NeedsConfirmation(actionType, null, "action_disabled")
                } else {
                    ValidationResult.Authorized(actionType)
                }
            }
            RoutineActionType.RESTORE_ALL -> {
                if (!config.allowRestoreAll) {
                    ValidationResult.NeedsConfirmation(actionType, null, "action_disabled")
                } else {
                    ValidationResult.Authorized(actionType)
                }
            }
            RoutineActionType.APPLY_PROFILE -> {
                val pid = profileId?.trim().orEmpty()
                if (pid.isEmpty()) return ValidationResult.Rejected("missing_profile_id")
                val profileExists = store.profiles.any { it.id == pid }
                if (!profileExists) return ValidationResult.Rejected("profile_not_found")
                if (pid !in config.enabledProfileIds) {
                    ValidationResult.NeedsConfirmation(actionType, pid, "profile_not_enabled")
                } else {
                    ValidationResult.Authorized(actionType, pid)
                }
            }
        }
    }

    /** Detects rapid duplicate invocations of the exact same routine action. */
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
}
