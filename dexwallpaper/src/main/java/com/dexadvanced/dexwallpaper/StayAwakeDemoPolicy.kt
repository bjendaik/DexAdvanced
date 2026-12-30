package com.dexadvanced.dexwallpaper

import android.content.Context

/**
 * Pure policy and persistent recovery journal for Samsung's `stay_awake_demo_enabled`
 * Global setting used by One UI `VideoController$PlayerSession.play()` to skip the
 * 300000ms auto-release timer on DeX video wallpapers.
 */
data class StayAwakeJournal(
    val hasBackup: Boolean = false,
    val originalValue: String = "",
    val owned: Boolean = false,
    val lastKnownValue: String = "",
    val lastWriteResult: String = "idle",
    val recoveryStatus: String = "idle",
) {
    val isPendingRestore: Boolean
        get() = hasBackup && owned
}

sealed interface StayAwakeRestoreAction {
    data object ClearJournalOnly : StayAwakeRestoreAction
    data object DeleteGlobal : StayAwakeRestoreAction
    data class PutGlobal(val value: String) : StayAwakeRestoreAction
}

data class StayAwakeEnablePlan(
    val shouldWrite: Boolean,
    val newlyClaimedOwnership: Boolean,
    val updatedJournal: StayAwakeJournal,
)

data class StayAwakeRestorePlan(
    val action: StayAwakeRestoreAction,
    val updatedJournal: StayAwakeJournal,
    val reason: String,
)

object StayAwakeDemoPolicy {
    const val SETTING_KEY = "stay_awake_demo_enabled"
    const val TARGET_VALUE = "1"
    const val NULL_SENTINEL = "null"
    const val RECOVERY_PREFS_NAME = "dexwallpaper_recovery"

    private val SAFE_VALUE_REGEX = Regex("^[A-Za-z0-9._-]+$")

    fun normalizeSettingValue(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (trimmed.isEmpty() || trimmed.equals(NULL_SENTINEL, ignoreCase = true)) {
            NULL_SENTINEL
        } else {
            trimmed
        }
    }

    fun isSafeGlobalValue(value: String): Boolean =
        value != NULL_SENTINEL && SAFE_VALUE_REGEX.matches(value)

    fun parseReadResult(response: String?): String? {
        if (response.isNullOrBlank()) return null
        if (!response.startsWith("VALUE:")) return null
        return normalizeSettingValue(response.removePrefix("VALUE:"))
    }

    fun manualRestoreHint(originalValue: String): String {
        val norm = normalizeSettingValue(originalValue)
        return if (norm == NULL_SENTINEL) {
            "Reconnect Shizuku or run: settings delete global $SETTING_KEY"
        } else {
            "Reconnect Shizuku or run: settings put global $SETTING_KEY $norm"
        }
    }

    /**
     * Decides whether to write `stay_awake_demo_enabled=1` during a valid apply flow.
     * Never overwrites an existing backup and never claims ownership when original value was already `1`.
     */
    fun planEnable(existing: StayAwakeJournal, currentGlobalRaw: String?): StayAwakeEnablePlan {
        val current = normalizeSettingValue(currentGlobalRaw)
        if (existing.hasBackup) {
            if (!existing.owned) {
                return if (current == TARGET_VALUE) {
                    StayAwakeEnablePlan(
                        shouldWrite = false,
                        newlyClaimedOwnership = false,
                        updatedJournal = existing.copy(
                            lastKnownValue = current,
                            lastWriteResult = "skipped:already_1",
                            recoveryStatus = "not_owned",
                        ),
                    )
                } else {
                    StayAwakeEnablePlan(
                        shouldWrite = false,
                        newlyClaimedOwnership = false,
                        updatedJournal = existing.copy(
                            lastKnownValue = current,
                            lastWriteResult = "skipped:not_owned_external($current)",
                            recoveryStatus = "not_owned",
                        ),
                    )
                }
            }
            return if (current == TARGET_VALUE) {
                StayAwakeEnablePlan(
                    shouldWrite = false,
                    newlyClaimedOwnership = false,
                    updatedJournal = existing.copy(
                        lastKnownValue = current,
                        lastWriteResult = "ok:already_1_owned",
                        recoveryStatus = "active_owned",
                    ),
                )
            } else {
                StayAwakeEnablePlan(
                    shouldWrite = true,
                    newlyClaimedOwnership = false,
                    updatedJournal = existing.copy(
                        lastKnownValue = current,
                        lastWriteResult = "pending_write",
                        recoveryStatus = "pending_restore",
                    ),
                )
            }
        }

        return if (current == TARGET_VALUE) {
            StayAwakeEnablePlan(
                shouldWrite = false,
                newlyClaimedOwnership = false,
                updatedJournal = StayAwakeJournal(
                    hasBackup = true,
                    originalValue = TARGET_VALUE,
                    owned = false,
                    lastKnownValue = TARGET_VALUE,
                    lastWriteResult = "skipped:already_1",
                    recoveryStatus = "not_owned",
                ),
            )
        } else {
            StayAwakeEnablePlan(
                shouldWrite = true,
                newlyClaimedOwnership = true,
                updatedJournal = StayAwakeJournal(
                    hasBackup = true,
                    originalValue = current,
                    owned = true,
                    lastKnownValue = current,
                    lastWriteResult = "pending_write",
                    recoveryStatus = "pending_restore",
                ),
            )
        }
    }

    /**
     * Decides whether to restore the backed-up global value.
     * Refuses to overwrite if the setting is not owned or was externally changed away from `1`.
     */
    fun planRestore(existing: StayAwakeJournal, currentGlobalRaw: String?): StayAwakeRestorePlan {
        val current = normalizeSettingValue(currentGlobalRaw)
        if (!existing.hasBackup) {
            return StayAwakeRestorePlan(
                action = StayAwakeRestoreAction.ClearJournalOnly,
                updatedJournal = StayAwakeJournal(
                    lastKnownValue = current,
                    lastWriteResult = "noop:no_backup",
                    recoveryStatus = "idle",
                ),
                reason = "no_backup",
            )
        }
        if (!existing.owned) {
            return StayAwakeRestorePlan(
                action = StayAwakeRestoreAction.ClearJournalOnly,
                updatedJournal = StayAwakeJournal(
                    hasBackup = false,
                    originalValue = existing.originalValue,
                    owned = false,
                    lastKnownValue = current,
                    lastWriteResult = "noop:not_owned",
                    recoveryStatus = "idle",
                ),
                reason = "not_owned",
            )
        }
        if (current != TARGET_VALUE) {
            return StayAwakeRestorePlan(
                action = StayAwakeRestoreAction.ClearJournalOnly,
                updatedJournal = StayAwakeJournal(
                    hasBackup = false,
                    originalValue = existing.originalValue,
                    owned = false,
                    lastKnownValue = current,
                    lastWriteResult = "skipped:external_change($current)",
                    recoveryStatus = "skipped_external_change",
                ),
                reason = "external_change",
            )
        }
        val orig = normalizeSettingValue(existing.originalValue)
        return if (orig == NULL_SENTINEL) {
            StayAwakeRestorePlan(
                action = StayAwakeRestoreAction.DeleteGlobal,
                updatedJournal = existing.copy(lastKnownValue = current, recoveryStatus = "pending_restore"),
                reason = "restore_delete",
            )
        } else {
            StayAwakeRestorePlan(
                action = StayAwakeRestoreAction.PutGlobal(orig),
                updatedJournal = existing.copy(lastKnownValue = current, recoveryStatus = "pending_restore"),
                reason = "restore_put",
            )
        }
    }

    fun expectedValueAfterRestore(action: StayAwakeRestoreAction): String = when (action) {
        StayAwakeRestoreAction.DeleteGlobal -> NULL_SENTINEL
        is StayAwakeRestoreAction.PutGlobal -> normalizeSettingValue(action.value)
        StayAwakeRestoreAction.ClearJournalOnly -> ""
    }

    fun isRestoreVerified(action: StayAwakeRestoreAction, readBackRaw: String?): Boolean {
        if (action == StayAwakeRestoreAction.ClearJournalOnly) return true
        return normalizeSettingValue(readBackRaw) == expectedValueAfterRestore(action)
    }

    /**
     * Extracts PIDs matching `<hostPackage>:dwp_guard` (and optionally `<hostPackage>:dwp_guard_v2`
     * when cleaning up a One UI 9+ device upgrading from 0.2.4-dev.1) from `ps -A -o PID,NAME` output.
     */
    fun parseWatchdogPids(
        psOutput: String,
        hostPackage: String,
        selfPid: Int = -1,
        includeGuardV2: Boolean = false,
    ): List<Int> {
        val legacyName = "${hostPackage.trim()}:dwp_guard"
        val v2Name = "${hostPackage.trim()}:dwp_guard_v2"
        if (hostPackage.isBlank()) return emptyList()
        return psOutput.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val parts = line.split(Regex("\\s+"))
                if (parts.size < 2) return@mapNotNull null
                val pid = parts[0].toIntOrNull() ?: return@mapNotNull null
                val name = parts[1]
                if (pid == selfPid || pid <= 0) return@mapNotNull null
                if (name == legacyName || (includeGuardV2 && name == v2Name)) pid else null
            }
            .distinct()
            .toList()
    }
}

/** Module-scoped synchronous recovery journal stored separately from WallpaperPrefs. */
object StayAwakeJournalStore {
    private const val KEY_HAS_BACKUP = "has_backup"
    private const val KEY_ORIGINAL_VALUE = "original_value"
    private const val KEY_OWNED = "owned"
    private const val KEY_LAST_KNOWN = "last_known_value"
    private const val KEY_LAST_WRITE_RESULT = "last_write_result"
    private const val KEY_RECOVERY_STATUS = "recovery_status"

    fun load(context: Context): StayAwakeJournal {
        val p = context.getSharedPreferences(StayAwakeDemoPolicy.RECOVERY_PREFS_NAME, Context.MODE_PRIVATE)
        return StayAwakeJournal(
            hasBackup = p.getBoolean(KEY_HAS_BACKUP, false),
            originalValue = p.getString(KEY_ORIGINAL_VALUE, "").orEmpty(),
            owned = p.getBoolean(KEY_OWNED, false),
            lastKnownValue = p.getString(KEY_LAST_KNOWN, "").orEmpty(),
            lastWriteResult = p.getString(KEY_LAST_WRITE_RESULT, "idle").orEmpty(),
            recoveryStatus = p.getString(KEY_RECOVERY_STATUS, "idle").orEmpty(),
        )
    }

    /** Synchronously commits journal state so backups survive immediate crash or reboot. */
    fun save(context: Context, journal: StayAwakeJournal): Boolean {
        return context.getSharedPreferences(StayAwakeDemoPolicy.RECOVERY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAS_BACKUP, journal.hasBackup)
            .putString(KEY_ORIGINAL_VALUE, journal.originalValue)
            .putBoolean(KEY_OWNED, journal.owned)
            .putString(KEY_LAST_KNOWN, journal.lastKnownValue)
            .putString(KEY_LAST_WRITE_RESULT, journal.lastWriteResult)
            .putString(KEY_RECOVERY_STATUS, journal.recoveryStatus)
            .commit()
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(StayAwakeDemoPolicy.RECOVERY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        runCatching { context.deleteSharedPreferences(StayAwakeDemoPolicy.RECOVERY_PREFS_NAME) }
    }
}
