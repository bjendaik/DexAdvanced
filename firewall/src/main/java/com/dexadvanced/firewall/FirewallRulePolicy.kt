package com.dexadvanced.firewall

/**
 * Pure policy engine unifying manual blocks, temporary blocks, Firewall profiles,
 * and Samsung Modes & Routines pause/resume state.
 *
 * Guarantees:
 * - An app stays blocked as long as ANY valid module block source remains active.
 * - Expiring a temporary block NEVER unblocks an app still covered by a manual block or active profile.
 * - Profile switching computes the minimal diff (never flushes all rules indiscriminately).
 * - Foreign/external rules are never touched or overwritten.
 */
object FirewallRulePolicy {

    const val MIN_CUSTOM_MINUTES = 1
    const val MAX_CUSTOM_MINUTES = 7 * 24 * 60 // 7 days

    data class ProfileDiff(
        val toBlock: Set<Int>,
        val toUnblock: Set<Int>,
        val retained: Set<Int>,
    )

    data class ExpiryEvaluation(
        val activeRules: Map<Int, TempBlockRule>,
        val expiredRules: List<TempBlockRule>,
        val rebootClearedRules: List<TempBlockRule>,
    )

    fun isValidCustomDuration(minutes: Int): Boolean =
        minutes in MIN_CUSTOM_MINUTES..MAX_CUSTOM_MINUTES

    /**
     * Resolves all active ownership sources for a specific app/UID.
     */
    fun sourcesForUid(
        uid: Int,
        packageName: String,
        store: FirewallStoreState,
        isForeignRule: Boolean,
    ): Set<RuleSource> = buildSet {
        if (isForeignRule) add(RuleSource.EXTERNAL)
        if (uid in store.manualBlockedUids) add(RuleSource.MANUAL)
        if (uid in store.tempBlocks.keys) add(RuleSource.TEMPORARY)
        val activeProfile = store.activeProfile
        if (activeProfile != null && packageName in activeProfile.blockedPackages) {
            add(if (store.activeProfileAppliedByRoutine) RuleSource.AUTOMATION else RuleSource.PROFILE)
        }
    }

    /**
     * Computes the exact set of UIDs that should currently be blocked by this module.
     * When `pausedByRoutine` is true, returns empty set while preserving saved rule definitions.
     */
    fun computeDesiredBlockedUids(
        store: FirewallStoreState,
        installedAppsByPackage: Map<String, FirewallAppEntry>,
        excludeExpiredTemp: Set<Int> = emptySet(),
    ): Set<Int> {
        if (store.pausedByRoutine) return emptySet()
        val desired = LinkedHashSet<Int>()
        for (uid in store.manualBlockedUids) {
            desired.add(uid)
        }
        for ((uid, temp) in store.tempBlocks) {
            if (uid !in excludeExpiredTemp && !temp.pendingRestore) {
                desired.add(uid)
            }
        }
        val profile = store.activeProfile
        if (profile != null) {
            for (pkg in profile.blockedPackages) {
                val app = installedAppsByPackage[pkg] ?: continue
                if (!app.isProtected && !app.foreignRule) {
                    desired.add(app.uid)
                }
            }
        }
        return desired
    }

    /** Returns true if removing [removingSource] leaves the UID with zero remaining active module block sources. */
    fun canUnblockAfterRemovingSource(
        uid: Int,
        packageName: String,
        store: FirewallStoreState,
        removingSource: RuleSource,
    ): Boolean {
        val remainingManual = if (removingSource == RuleSource.MANUAL) false else uid in store.manualBlockedUids
        val remainingTemp = if (removingSource == RuleSource.TEMPORARY) {
            false
        } else {
            val t = store.tempBlocks[uid]
            t != null && !t.pendingRestore
        }
        val remainingProfile = if (removingSource == RuleSource.PROFILE || removingSource == RuleSource.AUTOMATION) {
            false
        } else {
            val profile = store.activeProfile
            profile != null && packageName in profile.blockedPackages
        }
        return !remainingManual && !remainingTemp && !remainingProfile
    }

    /** Computes minimal diff between currently owned blocked UIDs and desired UIDs after a profile/state change. */
    fun computeDiff(
        currentBlockedOwnedUids: Set<Int>,
        desiredBlockedUids: Set<Int>,
        foreignBlockedUids: Set<Int>,
    ): ProfileDiff {
        val safeDesired = desiredBlockedUids.filterTo(LinkedHashSet()) { it !in foreignBlockedUids }
        val safeCurrent = currentBlockedOwnedUids.filterTo(LinkedHashSet()) { it !in foreignBlockedUids }
        val toBlock = safeDesired - safeCurrent
        val toUnblock = safeCurrent - safeDesired
        val retained = safeCurrent.intersect(safeDesired)
        return ProfileDiff(toBlock = toBlock, toUnblock = toUnblock, retained = retained)
    }

    /**
     * Evaluates temporary block expiration robustly against wall-clock changes and device reboots.
     * - Same boot (`rule.bootId == currentBootId`): uses monotonic `elapsedRealtimeMs` (immune to clock jumps).
     * - Different boot: Android cleared chain3 on reboot; separates rules into `rebootClearedRules` so we never
     *   auto-reblock on boot.
     */
    fun evaluateTempBlocks(
        tempBlocks: Map<Int, TempBlockRule>,
        currentBootId: String,
        currentElapsedMs: Long,
        currentWallMs: Long,
    ): ExpiryEvaluation {
        val active = LinkedHashMap<Int, TempBlockRule>()
        val expired = mutableListOf<TempBlockRule>()
        val rebootCleared = mutableListOf<TempBlockRule>()

        for ((uid, rule) in tempBlocks) {
            val bootChanged = rule.bootId.isNotBlank() &&
                currentBootId.isNotBlank() &&
                rule.bootId != currentBootId
            if (bootChanged) {
                rebootCleared.add(rule)
                continue
            }
            val isExpired = if (rule.bootId.isNotBlank() && currentElapsedMs > 0L && rule.expiresAtElapsedMs > 0L) {
                currentElapsedMs >= rule.expiresAtElapsedMs
            } else {
                currentWallMs >= rule.expiresAtWallMs
            }
            if (isExpired) {
                expired.add(rule)
            } else {
                active[uid] = rule
            }
        }
        return ExpiryEvaluation(activeRules = active, expiredRules = expired, rebootClearedRules = rebootCleared)
    }

    /** Remaining milliseconds using monotonic clock when on the same boot, clamped >= 0. */
    fun remainingMs(
        rule: TempBlockRule,
        currentBootId: String,
        currentElapsedMs: Long,
        currentWallMs: Long,
    ): Long {
        val sameBoot = rule.bootId.isNotBlank() &&
            currentBootId.isNotBlank() &&
            rule.bootId == currentBootId
        val raw = if (sameBoot && currentElapsedMs > 0L && rule.expiresAtElapsedMs > 0L) {
            rule.expiresAtElapsedMs - currentElapsedMs
        } else {
            rule.expiresAtWallMs - currentWallMs
        }
        return raw.coerceAtLeast(0L)
    }

    /** Formats remaining duration cleanly for compact app row display. */
    fun formatRemainingCompact(remainingMs: Long, isVietnamese: Boolean): String {
        val totalSeconds = (remainingMs / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (isVietnamese) {
            when {
                hours > 0L && minutes > 0L -> "${hours}g ${minutes}p"
                hours > 0L -> "${hours}g"
                minutes > 0L -> "${minutes}p"
                else -> "${seconds}s"
            }
        } else {
            when {
                hours > 0L && minutes > 0L -> "${hours}h ${minutes}m"
                hours > 0L -> "${hours}h"
                minutes > 0L -> "${minutes}m"
                else -> "${seconds}s"
            }
        }
    }

    /** Formats a new temp block rule using both monotonic and wall timestamps. */
    fun createTempBlockRule(
        app: FirewallAppEntry,
        durationMinutes: Int,
        bootId: String,
        nowElapsedMs: Long,
        nowWallMs: Long,
    ): TempBlockRule {
        val clamped = durationMinutes.coerceIn(MIN_CUSTOM_MINUTES, MAX_CUSTOM_MINUTES)
        val durationMs = clamped * 60_000L
        return TempBlockRule(
            uid = app.uid,
            userId = app.userId,
            packageName = app.packageName,
            label = app.label,
            durationMinutes = clamped,
            startedAtElapsedMs = nowElapsedMs,
            expiresAtElapsedMs = nowElapsedMs + durationMs,
            expiresAtWallMs = nowWallMs + durationMs,
            bootId = bootId,
            pendingRestore = false,
        )
    }

    /** Sanitizes profile name cleanly without rejecting Unicode/Vietnamese names. */
    fun sanitizeProfileName(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").take(48)
}
