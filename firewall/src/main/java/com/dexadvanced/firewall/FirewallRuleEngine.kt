package com.dexadvanced.firewall

/**
 * Pure state-transition and verification logic for firewall rule mutations,
 * post-reboot reset detection, and safe recovery planning.
 */
object FirewallRuleEngine {
    data class BlockDecision(
        val allowed: Boolean,
        val needsEnableChain3: Boolean = false,
        val reason: String = "",
    )

    data class VerificationResult(
        val verified: Boolean,
        val state: NetworkAccessState,
        val detail: String,
    )

    data class RestorePlan(
        val rulesToRestore: List<OwnedRule>,
        val skippedUnsafeRules: Map<Int, String> = emptyMap(),
        val disableChain3AfterRestore: Boolean,
        val skipDisableReason: String = "",
    )

    /**
     * Pre-command guard preventing any package-wide `set-package-networking-enabled` mutation
     * (when `--user` is not passed) from modifying or deleting an unowned/unverified `OEM_DENY_3`
     * rule on another user profile that shares the same `appId`, and preventing mutations when
     * the live BPF map is unreadable or the target UID itself is unowned.
     *
     * Returns `null` when safe to execute, or a refusal reason BEFORE any command runs.
     */
    fun checkPackageMutationGuard(
        primaryUid: Int,
        appId: Int,
        wantBlocked: Boolean,
        useUserFlag: Boolean,
        trafficController: TrafficControllerSnapshot,
        ownedRules: Map<Int, OwnedRule>,
    ): String? {
        if (!trafficController.readable) {
            return "trafficcontroller_unreadable"
        }
        val ownedAll = FirewallSafetyPolicy.allOwnedUids(ownedRules)
        if (primaryUid in trafficController.blockedUids && primaryUid !in ownedAll) {
            return if (wantBlocked) "foreign_rule_exists" else "foreign_rule_not_owned"
        }
        if (!useUserFlag && FirewallSafetyPolicy.hasUnownedSameAppIdBlocked(
                primaryUid = primaryUid,
                primaryAppId = appId,
                bpfBlockedUids = trafficController.blockedUids,
                ownedRules = ownedRules,
            )
        ) {
            return "same_appid_unverified_rule_exists"
        }
        return null
    }

    fun planBlockApp(
        app: FirewallAppEntry,
        probe: FirewallProbeResult,
        store: FirewallStoreState,
        wantBlocked: Boolean,
    ): BlockDecision {
        if (store.corrupted) {
            return BlockDecision(false, reason = "journal_corrupted")
        }
        if (probe.supportState != FirewallSupportState.READY) {
            return BlockDecision(false, reason = "support_${probe.supportState.name.lowercase()}")
        }
        if (app.isProtected) {
            return BlockDecision(false, reason = "protected_${app.protectionReason.name.lowercase()}")
        }
        if (!FirewallCommandParser.isValidPackageName(app.packageName)) {
            return BlockDecision(false, reason = "invalid_package_name")
        }
        val useUserFlag = probe.help.supportsUserFlag && app.userId != 0
        val guardFailure = checkPackageMutationGuard(
            primaryUid = app.uid,
            appId = app.appId,
            wantBlocked = wantBlocked,
            useUserFlag = useUserFlag,
            trafficController = probe.trafficController,
            ownedRules = store.ownedRules,
        )
        if (guardFailure != null) {
            return BlockDecision(false, reason = guardFailure)
        }
        if (wantBlocked && probe.chain3Enabled == false) {
            if (!FirewallSafetyPolicy.canActivateChain3(probe, store.ownedRules)) {
                return BlockDecision(false, reason = "preexisting_foreign_rules_block_activation")
            }
            return BlockDecision(allowed = true, needsEnableChain3 = true, reason = "ok_enable_chain3")
        }
        return BlockDecision(allowed = true, needsEnableChain3 = false, reason = "ok")
    }

    /**
     * Strictly verifies the effective network state of a package/UID after any operation.
     * Both `get-package-networking-enabled` and `dumpsys connectivity trafficcontroller` BPF map
     * must agree whenever `trafficController` is readable. Never claims success on command exit alone.
     */
    fun verifyEffectiveState(
        uid: Int,
        chain3Enabled: Boolean?,
        packageNetworkingEnabled: Boolean?,
        trafficController: TrafficControllerSnapshot,
    ): VerificationResult {
        if (chain3Enabled == null) {
            return VerificationResult(false, NetworkAccessState.UNVERIFIED, "chain3_unreadable")
        }
        if (!trafficController.readable) {
            return VerificationResult(false, NetworkAccessState.UNVERIFIED, "trafficcontroller_unreadable")
        }
        if (packageNetworkingEnabled == null) {
            return VerificationResult(false, NetworkAccessState.UNVERIFIED, "pkg_networking_unreadable")
        }
        val bpfDenied = uid in trafficController.blockedUids
        val pkgDenied = !packageNetworkingEnabled
        if (bpfDenied != pkgDenied) {
            return VerificationResult(
                verified = false,
                state = NetworkAccessState.UNVERIFIED,
                detail = "mismatch:pkgDenied=$pkgDenied,bpfDenied=$bpfDenied",
            )
        }
        val effectivelyBlocked = chain3Enabled && bpfDenied
        return VerificationResult(
            verified = true,
            state = if (effectivelyBlocked) NetworkAccessState.BLOCKED else NetworkAccessState.ALLOWED,
            detail = "chain3=$chain3Enabled,pkgEnabled=$packageNetworkingEnabled,bpfDenied=$bpfDenied",
        )
    }

    /** Computes an app's display state from live probe outputs without mutating anything. */
    fun deriveDisplayState(
        uid: Int,
        chain3Enabled: Boolean?,
        trafficController: TrafficControllerSnapshot,
    ): NetworkAccessState {
        if (chain3Enabled == null || !trafficController.readable) {
            return NetworkAccessState.UNVERIFIED
        }
        return if (chain3Enabled && uid in trafficController.blockedUids) {
            NetworkAccessState.BLOCKED
        } else {
            NetworkAccessState.ALLOWED
        }
    }

    /**
     * Records a verified module-owned rule in the journal.
     * Captures `initialChain3Enabled` only once before the first module activation.
     */
    fun recordRuleApplied(
        store: FirewallStoreState,
        bootId: String,
        initialChain3BeforeAction: Boolean,
        moduleJustActivatedChain3: Boolean,
        app: FirewallAppEntry,
        initialPackageEnabled: Boolean,
        nowMs: Long,
        affectedUids: Set<Int> = setOf(app.uid),
        extraDetail: String = "",
    ): FirewallStoreState {
        val existing = store.ownedRules[app.uid]
        val safeAffected = LinkedHashSet<Int>().apply {
            add(app.uid)
            for (u in affectedUids) {
                if (u >= 0 && FirewallSafetyPolicy.appIdOf(u) == app.appId) add(u)
            }
        }
        val rule = OwnedRule(
            uid = app.uid,
            userId = app.userId,
            packageName = app.packageName,
            label = app.label,
            initialEnabled = existing?.initialEnabled ?: initialPackageEnabled,
            appliedAtMs = nowMs,
            verified = true,
            affectedUids = safeAffected,
            sourceAppId = app.appId,
        )
        val nextInitialChain3 = store.initialChain3Enabled ?: initialChain3BeforeAction
        val nextActivated = store.moduleActivatedChain3 || moduleJustActivatedChain3
        val detail = buildString {
            append("chain3_activated=").append(moduleJustActivatedChain3)
            append(",uids=").append(safeAffected.size)
            if (extraDetail.isNotEmpty()) append(',').append(extraDetail)
        }
        return store.copy(
            bootId = bootId.ifBlank { store.bootId },
            initialChain3Enabled = nextInitialChain3,
            moduleActivatedChain3 = nextActivated,
            ownedRules = store.ownedRules + (app.uid to rule),
        ).withEvent(
            FirewallAuditEvent(
                timestampMs = nowMs,
                action = "BLOCK",
                packageName = app.packageName,
                uid = app.uid,
                result = "VERIFIED",
                detail = detail,
            ),
        )
    }

    /** Keeps an owned rule in the journal when only a subset of its proven UIDs cleared. */
    fun recordRulePartialRemaining(
        store: FirewallStoreState,
        rule: OwnedRule,
        remainingBlockedUids: Set<Int>,
        nowMs: Long,
        detail: String,
    ): FirewallStoreState {
        val updated = rule.copy(affectedUids = remainingBlockedUids, verified = false)
        return store.copy(
            ownedRules = store.ownedRules + (rule.uid to updated),
        ).withEvent(
            FirewallAuditEvent(
                timestampMs = nowMs,
                action = "ALLOW",
                packageName = rule.packageName,
                uid = rule.uid,
                result = "PARTIAL",
                detail = detail,
            ),
        )
    }

    /** Removes a rule from ownership journal once verified restored to initial state. */
    fun recordRuleRemoved(
        store: FirewallStoreState,
        uid: Int,
        packageName: String,
        nowMs: Long,
        action: String = "ALLOW",
        detail: String = "verified",
    ): FirewallStoreState {
        val nextRules = store.ownedRules - uid
        return store.copy(
            ownedRules = nextRules,
        ).withEvent(
            FirewallAuditEvent(
                timestampMs = nowMs,
                action = action,
                packageName = packageName,
                uid = uid,
                result = "VERIFIED",
                detail = detail,
            ),
        )
    }

    /**
     * Plans a safe full restore of ONLY module-owned rules.
     * Never modifies foreign or unverified rules: skips any rule whose package-wide restore
     * (without `--user`) would clear an unowned `OEM_DENY_3` rule sharing the same `appId`.
     * Disables `chain3` ONLY if this module turned it on, its initial value was `false`,
     * no owned rules remain or were skipped, and no foreign/unverified rules exist.
     */
    fun planRestoreAll(
        store: FirewallStoreState,
        bpfBlockedUids: Set<Int>,
        supportsUserFlag: Boolean = false,
    ): RestorePlan {
        val safeRules = mutableListOf<OwnedRule>()
        val skippedUnsafe = LinkedHashMap<Int, String>()
        for (rule in store.ownedRules.values.sortedBy { it.packageName }) {
            val needsCommand = rule.allOwnedUids.intersect(bpfBlockedUids).isNotEmpty() || !rule.initialEnabled
            val useUserFlag = supportsUserFlag && rule.userId != 0
            if (needsCommand && !useUserFlag &&
                FirewallSafetyPolicy.hasUnownedSameAppIdBlocked(
                    primaryUid = rule.uid,
                    primaryAppId = rule.effectiveAppId,
                    bpfBlockedUids = bpfBlockedUids,
                    ownedRules = store.ownedRules,
                )
            ) {
                skippedUnsafe[rule.uid] = "same_appid_unverified_rule_exists"
            } else {
                safeRules.add(rule)
            }
        }
        val nonOwned = FirewallSafetyPolicy.findForeignBlockedUids(bpfBlockedUids, store.ownedRules)
        return when {
            !store.moduleActivatedChain3 -> RestorePlan(
                rulesToRestore = safeRules,
                skippedUnsafeRules = skippedUnsafe,
                disableChain3AfterRestore = false,
                skipDisableReason = "module_did_not_activate_chain3",
            )
            store.initialChain3Enabled != false -> RestorePlan(
                rulesToRestore = safeRules,
                skippedUnsafeRules = skippedUnsafe,
                disableChain3AfterRestore = false,
                skipDisableReason = "initial_chain3_was_not_false",
            )
            skippedUnsafe.isNotEmpty() -> RestorePlan(
                rulesToRestore = safeRules,
                skippedUnsafeRules = skippedUnsafe,
                disableChain3AfterRestore = false,
                skipDisableReason = "unsafe_same_appid_rules_skipped:${skippedUnsafe.size}",
            )
            nonOwned.isNotEmpty() -> RestorePlan(
                rulesToRestore = safeRules,
                skippedUnsafeRules = skippedUnsafe,
                disableChain3AfterRestore = false,
                skipDisableReason = "non_owned_rules_present:${nonOwned.size}",
            )
            else -> RestorePlan(
                rulesToRestore = safeRules,
                skippedUnsafeRules = skippedUnsafe,
                disableChain3AfterRestore = true,
            )
        }
    }

    /**
     * Detects when Android cleared chain3 rules across a reboot while the journal still holds rules
     * from a previous boot. Does NOT auto-reblock on boot.
     */
    fun isPostRebootReset(
        store: FirewallStoreState,
        currentBootId: String,
        chain3Enabled: Boolean?,
        bpfBlockedUids: Set<Int>,
    ): Boolean {
        if (store.ownedRules.isEmpty()) return false
        val bootChanged = store.bootId.isNotBlank() &&
            currentBootId.isNotBlank() &&
            store.bootId != currentBootId
        if (!bootChanged) return false
        val allOwned = FirewallSafetyPolicy.allOwnedUids(store.ownedRules)
        val anyOwnedStillBlocked = allOwned.any { it in bpfBlockedUids }
        return chain3Enabled == false || !anyOwnedStillBlocked
    }

    fun FirewallStoreState.withEvent(event: FirewallAuditEvent): FirewallStoreState {
        val updated = (listOf(event) + events).take(FirewallStoreState.MAX_EVENTS)
        return copy(events = updated)
    }
}
