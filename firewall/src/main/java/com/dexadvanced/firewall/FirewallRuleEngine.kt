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
        val disableChain3AfterRestore: Boolean,
        val skipDisableReason: String = "",
    )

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
        val foreignUids = FirewallSafetyPolicy.findForeignBlockedUids(
            probe.trafficController.blockedUids,
            store.ownedRules,
        )
        if (wantBlocked && app.uid in foreignUids) {
            return BlockDecision(false, reason = "foreign_rule_exists")
        }
        if (!wantBlocked && app.uid in foreignUids) {
            // Never overwrite or clear a rule we do not own.
            return BlockDecision(false, reason = "foreign_rule_not_owned")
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
    ): FirewallStoreState {
        val existing = store.ownedRules[app.uid]
        val rule = OwnedRule(
            uid = app.uid,
            userId = app.userId,
            packageName = app.packageName,
            label = app.label,
            initialEnabled = existing?.initialEnabled ?: initialPackageEnabled,
            appliedAtMs = nowMs,
            verified = true,
        )
        val nextInitialChain3 = store.initialChain3Enabled ?: initialChain3BeforeAction
        val nextActivated = store.moduleActivatedChain3 || moduleJustActivatedChain3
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
                detail = "chain3_activated=$moduleJustActivatedChain3",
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
     * Never modifies foreign rules, and disables `chain3` ONLY if this module turned it on,
     * its initial value was `false`, no owned rules remain, and no foreign rules exist.
     */
    fun planRestoreAll(
        store: FirewallStoreState,
        bpfBlockedUids: Set<Int>,
    ): RestorePlan {
        val rules = store.ownedRules.values.sortedBy { it.packageName }
        val foreign = FirewallSafetyPolicy.findForeignBlockedUids(bpfBlockedUids, store.ownedRules)
        return when {
            !store.moduleActivatedChain3 -> RestorePlan(
                rulesToRestore = rules,
                disableChain3AfterRestore = false,
                skipDisableReason = "module_did_not_activate_chain3",
            )
            store.initialChain3Enabled != false -> RestorePlan(
                rulesToRestore = rules,
                disableChain3AfterRestore = false,
                skipDisableReason = "initial_chain3_was_not_false",
            )
            foreign.isNotEmpty() -> RestorePlan(
                rulesToRestore = rules,
                disableChain3AfterRestore = false,
                skipDisableReason = "foreign_rules_present:${foreign.size}",
            )
            else -> RestorePlan(
                rulesToRestore = rules,
                disableChain3AfterRestore = true,
            )
        }
    }

    /**
     * Detects when Android cleared chain3 rules across a reboot while the journal still holds rules
     * from a previous boot. DEV1 intentionally does NOT auto-reblock on boot.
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
        val anyOwnedStillBlocked = store.ownedRules.keys.any { it in bpfBlockedUids }
        return chain3Enabled == false || !anyOwnedStillBlocked
    }

    fun FirewallStoreState.withEvent(event: FirewallAuditEvent): FirewallStoreState {
        val updated = (listOf(event) + events).take(FirewallStoreState.MAX_EVENTS)
        return copy(events = updated)
    }
}
