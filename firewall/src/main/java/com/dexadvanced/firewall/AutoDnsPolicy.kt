package com.dexadvanced.firewall

/**
 * Per-app rule for automatic system-wide Private DNS switching (DEV11).
 * Identity is strictly `(userId, packageName)` — never the mutable display label.
 */
data class AutoDnsRule(
    val packageName: String,
    val userId: Int = 0,
    val label: String,
    val dnsConfig: PrivateDnsConfig,
) {
    val id: String
        get() = "$userId:$packageName"
}

/** Persisted configuration for automatic Private DNS switching based on the foreground app. */
data class AutoDnsConfig(
    val enabled: Boolean = false,
    val defaultDnsConfig: PrivateDnsConfig? = null,
    val rules: List<AutoDnsRule> = emptyList(),
) {
    companion object {
        const val MAX_RULES = 64
    }
}

/** Live in-memory telemetry from the Shizuku UID 2000 `fw_dns_auto` daemon (no app history logged). */
data class AutoDnsMonitorState(
    val running: Boolean = false,
    val listenerRegistered: Boolean = false,
    val backend: String = BACKEND_IDLE,
    val screenInteractive: Boolean = true,
    val keyguardLocked: Boolean = false,
    val activeRuleId: String? = null,
    val appliedMode: String? = null,
    val appliedSpecifier: String? = null,
    val pausedByExternalChange: Boolean = false,
    val pendingRestore: Boolean = false,
    val switchCount: Int = 0,
    val lastError: String = "",
    val updatedAtMs: Long = 0L,
) {
    companion object {
        const val BACKEND_IDLE = "idle"
        const val BACKEND_ATM_TASK_STACK = "atm_task_stack"
        const val BACKEND_UNSUPPORTED = "unsupported"
        const val BACKEND_SHIZUKU_MISSING = "shizuku_missing"
    }
}

/** Instantaneous snapshot of the currently focused task/display reported by ActivityTaskManager. */
data class FocusedAppSnapshot(
    val packageName: String?,
    val userId: Int = 0,
    val displayId: Int = 0,
    val topFocusedDisplayId: Int = 0,
    val windowingMode: Int = 1,
    val screenInteractive: Boolean = true,
    val keyguardLocked: Boolean = false,
    val isHomeOrLauncher: Boolean = false,
    val isTransientOverlay: Boolean = false,
    val isAmbiguous: Boolean = false,
)

/**
 * Pure decision engine, overlay filtering, background DNS precedence, debounce rules,
 * external-modification protection, and privacy-safe diagnostic formatting for Auto-DNS (DEV11).
 *
 * Important scope note:
 * Switching system Private DNS changes DNS globally while an app is focused. Background apps
 * are NOT isolated to separate resolvers.
 */
object AutoDnsPolicy {
    const val DEBOUNCE_MS = 450L
    const val OWNER_AUTO_APP = "auto_app"

    /** Packages that represent transient system chrome/IME overlays and should NOT reset DNS. */
    private val TRANSIENT_OVERLAY_PACKAGES = setOf(
        "com.android.systemui",
        "com.samsung.android.honeyboard",
        "com.google.android.inputmethod.latin",
        "com.touchtype.swiftkey",
        "com.samsung.android.app.smartcapture",
        "com.samsung.android.app.clipboardedge",
        "com.samsung.android.app.cocktailbarservice",
        "com.samsung.android.app.taskedge",
        "com.samsung.android.game.gametools",
        "com.google.android.gms",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.samsung.android.permissioncontroller",
    )

    fun ruleId(userId: Int, packageName: String): String = "$userId:$packageName"

    fun isTransientOverlay(
        packageName: String?,
        imePackages: Set<String> = emptySet(),
    ): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        return pkg in TRANSIENT_OVERLAY_PACKAGES || pkg in imePackages
    }

    /**
     * Exact `(userId, packageName)` matching so Work Profile / Secure Folder apps
     * never accidentally trigger another user's DNS rule.
     */
    fun findMatchingRule(
        rules: List<AutoDnsRule>,
        packageName: String?,
        userId: Int,
    ): AutoDnsRule? {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || userId < 0) return null
        return rules.firstOrNull { it.userId == userId && it.packageName == pkg }
    }

    /**
     * Resolves the authoritative background DNS that should be active whenever no app rule applies.
     *
     * Precedence (highest -> lowest):
     * 1. Latest active non-`auto_app` lease in `dnsJournal.ownerStack` (profile / routine / manual).
     * 2. User-configured `autoConfig.defaultDnsConfig`.
     * 3. Previous device DNS captured before automation started (if valid and safe).
     * 4. `AUTOMATIC` (`opportunistic`) — never invents `off`!
     */
    fun resolveBackgroundDns(
        autoConfig: AutoDnsConfig,
        dnsJournal: PrivateDnsJournal,
        fallbackCurrentMode: String? = null,
        fallbackCurrentSpecifier: String? = null,
    ): ResolvedDnsSpec {
        // 1. Highest active profile / routine / manual lease wins over static default.
        val activeLease = dnsJournal.ownerStack.lastOrNull { it.ownerKey != OWNER_AUTO_APP }
        if (activeLease != null && PrivateDnsPolicy.isValidMode(activeLease.mode)) {
            if (activeLease.mode != PrivateDnsPolicy.MODE_HOSTNAME ||
                PrivateDnsPolicy.validateHostname(activeLease.specifier) != null
            ) {
                return ResolvedDnsSpec(activeLease.mode, activeLease.specifier)
            }
        }

        // 2. Explicit Auto-DNS default DNS configured by user.
        autoConfig.defaultDnsConfig?.let { cfg ->
            PrivateDnsPolicy.resolveConfig(cfg)?.let { return it }
        }

        // 3. Journal baseline captured before switching.
        val prevMode = dnsJournal.previousMode
        if (prevMode != null && PrivateDnsPolicy.isValidMode(prevMode)) {
            if (prevMode != PrivateDnsPolicy.MODE_HOSTNAME ||
                PrivateDnsPolicy.validateHostname(dnsJournal.previousSpecifier) != null
            ) {
                return ResolvedDnsSpec(prevMode, dnsJournal.previousSpecifier)
            }
        }

        // 4. Current readable state or safe encrypted Automatic mode.
        if (fallbackCurrentMode != null && PrivateDnsPolicy.isValidMode(fallbackCurrentMode)) {
            if (fallbackCurrentMode != PrivateDnsPolicy.MODE_HOSTNAME ||
                PrivateDnsPolicy.validateHostname(fallbackCurrentSpecifier) != null
            ) {
                return ResolvedDnsSpec(fallbackCurrentMode, fallbackCurrentSpecifier)
            }
        }
        return ResolvedDnsSpec(PrivateDnsPolicy.MODE_AUTOMATIC, null)
    }

    sealed class Decision {
        data class NoOp(val reason: String) : Decision()
        data class ApplyRule(val rule: AutoDnsRule, val target: ResolvedDnsSpec) : Decision()
        data class RestoreBackground(val target: ResolvedDnsSpec, val reason: String) : Decision()
        data class PauseExternalConflict(val reason: String) : Decision()
    }

    /**
     * Pure state transition deciding what Private DNS action to perform for [snapshot].
     *
     * Handles:
     * - Screen off / keyguard lock -> immediate restore to background DNS.
     * - Transient overlays / IME keyboards / ambiguous split-screen focus -> keep steady without thrashing.
     * - Direct App A -> App B switch -> apply B directly (no intermediate restore).
     * - Same DNS optimization -> NoOp (zero redundant settings writes).
     * - External DNS modification -> pause automation immediately and refuse to overwrite!
     */
    fun decide(
        config: AutoDnsConfig,
        snapshot: FocusedAppSnapshot,
        backgroundSpec: ResolvedDnsSpec,
        currentMode: String?,
        currentSpecifier: String?,
        lastAppliedMode: String?,
        lastAppliedSpecifier: String?,
        activeRuleId: String?,
        pausedByExternalChange: Boolean,
        homePackages: Set<String> = emptySet(),
        imePackages: Set<String> = emptySet(),
    ): Decision {
        if (!config.enabled) return Decision.NoOp("disabled")
        if (pausedByExternalChange) return Decision.NoOp("paused_external")

        // Detect external modification before making any write decision.
        if (lastAppliedMode != null && currentMode != null &&
            !PrivateDnsPolicy.specsMatch(currentMode, currentSpecifier, lastAppliedMode, lastAppliedSpecifier)
        ) {
            return Decision.PauseExternalConflict("external_modified")
        }

        // Screen off or locked always restores background DNS cleanly.
        if (!snapshot.screenInteractive || snapshot.keyguardLocked) {
            if (activeRuleId == null && PrivateDnsPolicy.specsMatch(currentMode, currentSpecifier, backgroundSpec.mode, backgroundSpec.specifier)) {
                return Decision.NoOp("already_background_locked")
            }
            return Decision.RestoreBackground(
                backgroundSpec,
                if (!snapshot.screenInteractive) "screen_off" else "keyguard_locked",
            )
        }

        // Ignore transient overlays (notification shade, IME, permission dialog) while app remains behind.
        if (snapshot.isTransientOverlay || isTransientOverlay(snapshot.packageName, imePackages)) {
            return Decision.NoOp("transient_overlay")
        }

        // Ambiguous focus (e.g., transitioning split-screen / DeX displays mismatch): hold or restore safely.
        val pkg = snapshot.packageName?.trim().orEmpty()
        if (snapshot.isAmbiguous || pkg.isEmpty() || snapshot.displayId != snapshot.topFocusedDisplayId) {
            return if (activeRuleId != null &&
                !PrivateDnsPolicy.specsMatch(currentMode, currentSpecifier, backgroundSpec.mode, backgroundSpec.specifier)
            ) {
                Decision.NoOp("ambiguous_hold")
            } else {
                Decision.NoOp("ambiguous_idle")
            }
        }

        // Home screen / launcher restores background DNS.
        if (snapshot.isHomeOrLauncher || pkg.lowercase() in homePackages) {
            return if (activeRuleId == null &&
                PrivateDnsPolicy.specsMatch(currentMode, currentSpecifier, backgroundSpec.mode, backgroundSpec.specifier)
            ) {
                Decision.NoOp("already_background_home")
            } else {
                Decision.RestoreBackground(backgroundSpec, "home_screen")
            }
        }

        // Look up exact (userId, packageName) rule.
        val rule = findMatchingRule(config.rules, pkg, snapshot.userId)
        if (rule == null) {
            return if (activeRuleId == null &&
                PrivateDnsPolicy.specsMatch(currentMode, currentSpecifier, backgroundSpec.mode, backgroundSpec.specifier)
            ) {
                Decision.NoOp("no_rule_already_background")
            } else {
                Decision.RestoreBackground(backgroundSpec, "app_without_rule")
            }
        }

        val target = PrivateDnsPolicy.resolveConfig(rule.dnsConfig)
            ?: return Decision.NoOp("invalid_rule_dns")

        // Same DNS optimization: avoid redundant `settings put` writes.
        if (PrivateDnsPolicy.specsMatch(currentMode, currentSpecifier, target.mode, target.specifier)) {
            return Decision.NoOp("same_dns")
        }

        // Direct A -> B transition (no intermediate restore to default!).
        return Decision.ApplyRule(rule, target)
    }

    /** Returns true only when [elapsedSinceLastEventMs] meets debounce, or bypasses on screen off/lock. */
    fun shouldSkipForDebounce(
        snapshot: FocusedAppSnapshot,
        elapsedSinceLastWriteMs: Long,
        debounceMs: Long = DEBOUNCE_MS,
    ): Boolean {
        if (!snapshot.screenInteractive || snapshot.keyguardLocked) return false
        return elapsedSinceLastWriteMs in 0L until debounceMs
    }

    /** Validates and deduplicates rules by `(userId, packageName)`. */
    fun upsertRule(rules: List<AutoDnsRule>, rule: AutoDnsRule): List<AutoDnsRule> {
        if (!FirewallCommandParser.isValidPackageName(rule.packageName)) return rules
        if (rule.userId < 0) return rules
        if (PrivateDnsPolicy.resolveConfig(rule.dnsConfig) == null) return rules
        val filtered = rules.filterNot { it.id == rule.id }
        return (filtered + rule).take(AutoDnsConfig.MAX_RULES)
    }

    fun removeRule(rules: List<AutoDnsRule>, ruleId: String): List<AutoDnsRule> =
        rules.filterNot { it.id == ruleId }

    /**
     * Privacy-safe summary for Bug Report TXT diagnostics.
     * NEVER includes opened package names, app usage history, or personal NextDNS/custom hostnames.
     */
    fun redactForDiagnostics(config: AutoDnsConfig, monitor: AutoDnsMonitorState): String {
        val state = when {
            !config.enabled -> "off"
            monitor.pausedByExternalChange -> "paused_ext"
            monitor.pendingRestore -> "pend_restore"
            monitor.running && monitor.listenerRegistered -> "on"
            monitor.backend == AutoDnsMonitorState.BACKEND_UNSUPPORTED -> "unsupported"
            else -> "idle"
        }
        val err = monitor.lastError.replace('\n', ' ').replace(';', ',').take(48).ifBlank { "none" }
        val defDns = config.defaultDnsConfig?.let {
            val spec = PrivateDnsPolicy.resolveConfig(it)
            PrivateDnsPolicy.redactForDiagnostics(spec?.mode, spec?.specifier)
        } ?: "keep"
        return "$state:rules=${config.rules.size}:def=$defDns:bk=${monitor.backend}:lst=${monitor.listenerRegistered}:scr=${monitor.screenInteractive}:sw=${monitor.switchCount}:err=$err"
    }
}
