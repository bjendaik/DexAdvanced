package com.dexadvanced.firewall

/**
 * Supported System Private DNS presets backed by Android Global Settings
 * (`private_dns_mode` and `private_dns_specifier`).
 *
 * Official DoT hostnames verified from provider documentation:
 * - Cloudflare: one.one.one.one
 * - Google DNS: dns.google
 * - AdGuard DNS: dns.adguard-dns.com
 * - Quad9: dns.quad9.net
 * - NextDNS: user-supplied `<id>.dns.nextdns.io` (never defaulted or assumed)
 *
 * Note: System Private DNS applies only to apps using the Android system DNS resolver.
 * It does not force apps using their own DoH/DoT or direct IP connections.
 */
enum class PrivateDnsPreset(
    val key: String,
    val fixedHostname: String? = null,
    val requiresCustomHost: Boolean = false,
    val isEncrypted: Boolean = true,
) {
    OFF("off", fixedHostname = null, requiresCustomHost = false, isEncrypted = false),
    AUTOMATIC("opportunistic", fixedHostname = null, requiresCustomHost = false, isEncrypted = true),
    CLOUDFLARE("cloudflare", fixedHostname = "one.one.one.one", requiresCustomHost = false, isEncrypted = true),
    GOOGLE("google", fixedHostname = "dns.google", requiresCustomHost = false, isEncrypted = true),
    ADGUARD("adguard", fixedHostname = "dns.adguard-dns.com", requiresCustomHost = false, isEncrypted = true),
    QUAD9("quad9", fixedHostname = "dns.quad9.net", requiresCustomHost = false, isEncrypted = true),
    NEXTDNS("nextdns", fixedHostname = null, requiresCustomHost = true, isEncrypted = true),
    CUSTOM("custom", fixedHostname = null, requiresCustomHost = true, isEncrypted = true);

    companion object {
        fun fromKey(raw: String?): PrivateDnsPreset? =
            entries.firstOrNull { it.key == raw?.trim()?.lowercase() }
    }
}

/** Configured Private DNS selection stored in a profile or DNS routine shortcut. */
data class PrivateDnsConfig(
    val preset: PrivateDnsPreset,
    val customHostname: String = "",
)

/** Concrete Android `Settings.Global` pair (`private_dns_mode`, `private_dns_specifier`). */
data class ResolvedDnsSpec(
    val mode: String,
    val specifier: String? = null,
)

/** Honest verification state distinguishing setting write from active connectivity. */
enum class PrivateDnsVerificationState {
    UNKNOWN,
    VERIFIED_ACTIVE,
    WRITTEN_UNVERIFIED,
    FAILED_CONNECTIVITY,
    PERMISSION_DENIED,
}

/** Live readback of device Private DNS configuration & active network verification. */
data class PrivateDnsStateSnapshot(
    val mode: String? = null,
    val specifier: String? = null,
    val activeNetworkPrivateDns: Boolean? = null,
    val activeServerName: String? = null,
    val dumpsysBroken: Boolean? = null,
    val probeOk: Boolean? = null,
    val verificationState: PrivateDnsVerificationState = PrivateDnsVerificationState.UNKNOWN,
    val rawDetail: String = "",
    val lastCheckedAtMs: Long = 0L,
) {
    val effectivePreset: PrivateDnsPreset
        get() = PrivateDnsPolicy.presetFor(mode, specifier)
}

/** Ownership lease representing a profile, routine, or manual Private DNS application. */
data class PrivateDnsLease(
    val ownerKey: String,
    val mode: String,
    val specifier: String? = null,
)

/**
 * Independent Recovery Journal for System Private DNS changes.
 * Kept strictly separate from `ownedRules` (Firewall chain3 rules).
 */
data class PrivateDnsJournal(
    val owned: Boolean = false,
    val previousMode: String? = null,
    val previousSpecifier: String? = null,
    val appliedMode: String? = null,
    val appliedSpecifier: String? = null,
    val ownerStack: List<PrivateDnsLease> = emptyList(),
    val pendingRestore: Boolean = false,
    val externalConflictDetected: Boolean = false,
    val updatedAtMs: Long = 0L,
) {
    val canRestorePrevious: Boolean
        get() = owned && previousMode != null && !externalConflictDetected
}

/** User-opted-in Private DNS dynamic shortcut pair for Samsung Modes & Routines. */
data class DnsShortcutEntry(
    val key: String,
    val config: PrivateDnsConfig,
    val enabled: Boolean = false,
)

/** Pure validation, lease management, external-edit detection, and redaction for System Private DNS. */
object PrivateDnsPolicy {
    const val MODE_OFF = "off"
    const val MODE_AUTOMATIC = "opportunistic"
    const val MODE_HOSTNAME = "hostname"

    const val OWNER_MANUAL = "manual"
    const val OWNER_PROFILE_PREFIX = "profile:"
    const val OWNER_ROUTINE_PREFIX = "routine:"

    const val PROBE_HOST = "example.com"
    const val MAX_DNS_SHORTCUT_ENTRIES = 8

    private val VALID_MODES = setOf(MODE_OFF, MODE_AUTOMATIC, MODE_HOSTNAME)
    private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val LABEL_REGEX = Regex("""^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$""")
    private val ALL_DIGITS_REGEX = Regex("""^\d+$""")
    private val NEXTDNS_HOST_REGEX = Regex("""^[a-z0-9][a-z0-9-]{0,61}\.dns\.nextdns\.io$""")
    private val SHORTCUT_KEY_REGEX = Regex("""^[a-z0-9_-]{1,24}$""")
    private val SHELL_META_REGEX = Regex("""[;\|\&\$\`\s'"\\/<>(){}\[\]*?!#@]""")

    fun profileOwnerKey(profileId: String): String = "$OWNER_PROFILE_PREFIX$profileId"
    fun routineOwnerKey(dnsKey: String): String = "$OWNER_ROUTINE_PREFIX$dnsKey"

    fun isValidMode(mode: String?): Boolean = mode != null && mode in VALID_MODES

    fun isValidShortcutKey(key: String?): Boolean =
        key != null && SHORTCUT_KEY_REGEX.matches(key)

    fun isEncryptedMode(mode: String?): Boolean =
        mode == MODE_AUTOMATIC || mode == MODE_HOSTNAME

    fun parseSettingsValue(raw: String?): String? {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned.equals("null", ignoreCase = true)) return null
        return cleaned
    }

    fun parsePrivateDnsMode(raw: String?): String? {
        val value = parseSettingsValue(raw)?.lowercase() ?: return null
        return value.takeIf { it in VALID_MODES }
    }

    fun parsePrivateDnsSpecifier(raw: String?): String? {
        val value = parseSettingsValue(raw)?.lowercase() ?: return null
        return value.takeIf { validateHostname(it, requireNextDnsSuffix = false) != null }
    }

    /**
     * Validates an RFC 1035/1123 FQDN hostname suitable for Android Private DNS (DoT).
     * Rejects URLs (DoH/http/https), IPv4/IPv6 literals, whitespace, ports, paths, and shell metacharacters.
     * When [requireNextDnsSuffix] is true, requires a personal `<id>.dns.nextdns.io` host (no bare suffix).
     */
    fun validateHostname(raw: String?, requireNextDnsSuffix: Boolean = false): String? {
        val trimmed = raw?.trim()?.lowercase().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 253) return null
        if (trimmed.contains("://") || trimmed.contains(':') || SHELL_META_REGEX.containsMatchIn(trimmed)) {
            return null
        }
        if (trimmed.startsWith('.') || trimmed.endsWith('.') || trimmed.contains("..")) {
            return null
        }
        if (IPV4_REGEX.matches(trimmed)) return null

        val labels = trimmed.split('.')
        if (labels.size < 2) return null
        if (labels.any { it.length > 63 || !LABEL_REGEX.matches(it) }) return null
        if (ALL_DIGITS_REGEX.matches(labels.last())) return null

        if (requireNextDnsSuffix && !NEXTDNS_HOST_REGEX.matches(trimmed)) {
            return null
        }
        return trimmed
    }

    fun resolveConfig(config: PrivateDnsConfig): ResolvedDnsSpec? = when (config.preset) {
        PrivateDnsPreset.OFF -> ResolvedDnsSpec(mode = MODE_OFF, specifier = null)
        PrivateDnsPreset.AUTOMATIC -> ResolvedDnsSpec(mode = MODE_AUTOMATIC, specifier = null)
        PrivateDnsPreset.CLOUDFLARE,
        PrivateDnsPreset.GOOGLE,
        PrivateDnsPreset.ADGUARD,
        PrivateDnsPreset.QUAD9,
        -> ResolvedDnsSpec(mode = MODE_HOSTNAME, specifier = config.preset.fixedHostname)
        PrivateDnsPreset.NEXTDNS -> {
            val host = validateHostname(config.customHostname, requireNextDnsSuffix = true) ?: return null
            ResolvedDnsSpec(mode = MODE_HOSTNAME, specifier = host)
        }
        PrivateDnsPreset.CUSTOM -> {
            val host = validateHostname(config.customHostname, requireNextDnsSuffix = false) ?: return null
            ResolvedDnsSpec(mode = MODE_HOSTNAME, specifier = host)
        }
    }

    fun presetFor(mode: String?, specifier: String?): PrivateDnsPreset = when (mode?.lowercase()) {
        MODE_OFF -> PrivateDnsPreset.OFF
        MODE_AUTOMATIC, null -> PrivateDnsPreset.AUTOMATIC
        MODE_HOSTNAME -> {
            val host = specifier?.trim()?.lowercase().orEmpty()
            when {
                host == PrivateDnsPreset.CLOUDFLARE.fixedHostname -> PrivateDnsPreset.CLOUDFLARE
                host == PrivateDnsPreset.GOOGLE.fixedHostname -> PrivateDnsPreset.GOOGLE
                host == PrivateDnsPreset.ADGUARD.fixedHostname -> PrivateDnsPreset.ADGUARD
                host == PrivateDnsPreset.QUAD9.fixedHostname -> PrivateDnsPreset.QUAD9
                NEXTDNS_HOST_REGEX.matches(host) -> PrivateDnsPreset.NEXTDNS
                host.isNotEmpty() -> PrivateDnsPreset.CUSTOM
                else -> PrivateDnsPreset.AUTOMATIC
            }
        }
        else -> PrivateDnsPreset.AUTOMATIC
    }

    fun specsMatch(
        modeA: String?,
        specA: String?,
        modeB: String?,
        specB: String?,
    ): Boolean {
        val mA = modeA?.trim()?.lowercase()
        val mB = modeB?.trim()?.lowercase()
        if (mA != mB) return false
        if (mA != MODE_HOSTNAME) return true
        val hA = specA?.trim()?.lowercase().orEmpty()
        val hB = specB?.trim()?.lowercase().orEmpty()
        return hA == hB
    }

    /**
     * Detects whether the user or system changed Private DNS outside DexAdvanced
     * after the module wrote [PrivateDnsJournal.appliedMode]/[PrivateDnsJournal.appliedSpecifier].
     */
    fun isExternallyModified(
        currentMode: String?,
        currentSpecifier: String?,
        journal: PrivateDnsJournal,
    ): Boolean {
        if (!journal.owned || journal.appliedMode == null) return false
        if (currentMode == null) return false // Unreadable state is handled separately, not assumed external.
        return !specsMatch(currentMode, currentSpecifier, journal.appliedMode, journal.appliedSpecifier)
    }

    /**
     * Returns the safe rollback target when a newly applied Private DNS breaks connectivity.
     * Never silently downgrades an encrypted prior state (`opportunistic`/`hostname`) to unencrypted (`off`).
     */
    fun safeRollbackTarget(journal: PrivateDnsJournal, currentAppliedMode: String?): ResolvedDnsSpec? {
        val prevMode = journal.previousMode ?: return null
        if (!isValidMode(prevMode)) return null
        if (isEncryptedMode(prevMode)) {
            if (prevMode == MODE_HOSTNAME) {
                val safeHost = validateHostname(journal.previousSpecifier, requireNextDnsSuffix = false) ?: return null
                return ResolvedDnsSpec(MODE_HOSTNAME, safeHost)
            }
            return ResolvedDnsSpec(MODE_AUTOMATIC, null)
        }
        // Only restore `off` when the user was literally on `off` right before a failed hostname write.
        return if (prevMode == MODE_OFF && currentAppliedMode == MODE_HOSTNAME) {
            ResolvedDnsSpec(MODE_OFF, journal.previousSpecifier)
        } else {
            null
        }
    }

    /**
     * Ensures rollback after a write error never turns an encrypted config into `off`.
     */
    fun allowsRollback(previousMode: String?, targetMode: String?): Boolean {
        if (previousMode == null || targetMode == null) return false
        if (isEncryptedMode(previousMode) && !isEncryptedMode(targetMode)) return false
        return isValidMode(targetMode)
    }

    sealed class LeaseAction {
        data class Apply(
            val target: ResolvedDnsSpec,
            val nextJournal: PrivateDnsJournal,
        ) : LeaseAction()

        data class NoOp(
            val nextJournal: PrivateDnsJournal,
            val reason: String,
        ) : LeaseAction()

        data class ExternalConflict(
            val nextJournal: PrivateDnsJournal,
            val reason: String,
        ) : LeaseAction()
    }

    /**
     * Acquires or updates a Private DNS lease for [ownerKey] (`manual`, `profile:<id>`, or `routine:<key>`).
     * Captures the device's previous Private DNS only when transitioning from unowned -> owned,
     * or resets the baseline if an external modification already invalidated the prior journal.
     */
    fun planAcquireLease(
        journal: PrivateDnsJournal,
        currentMode: String?,
        currentSpecifier: String?,
        ownerKey: String,
        target: ResolvedDnsSpec,
        nowMs: Long,
    ): LeaseAction {
        val externalChange = isExternallyModified(currentMode, currentSpecifier, journal)
        val baseOwned = journal.owned && !externalChange
        val prevMode = if (baseOwned) journal.previousMode else (currentMode ?: MODE_AUTOMATIC)
        val prevSpec = if (baseOwned) journal.previousSpecifier else currentSpecifier
        val baseStack = if (baseOwned) journal.ownerStack.filterNot { it.ownerKey == ownerKey } else emptyList()
        val nextStack = baseStack + PrivateDnsLease(ownerKey, target.mode, target.specifier)

        val nextJournal = PrivateDnsJournal(
            owned = true,
            previousMode = prevMode,
            previousSpecifier = prevSpec,
            appliedMode = target.mode,
            appliedSpecifier = target.specifier,
            ownerStack = nextStack,
            pendingRestore = false,
            externalConflictDetected = false,
            updatedAtMs = nowMs,
        )
        return LeaseAction.Apply(target, nextJournal)
    }

    /**
     * Releases [ownerKey]'s lease.
     * - If the user/system altered DNS externally, refuses to overwrite and clears ownership cleanly.
     * - If another lease remains on the stack, switches back to the next highest-priority lease.
     * - If no leases remain, restores `previousMode`/`previousSpecifier` (respecting `allowsRollback`).
     */
    fun planReleaseLease(
        journal: PrivateDnsJournal,
        currentMode: String?,
        currentSpecifier: String?,
        ownerKey: String,
        nowMs: Long,
    ): LeaseAction {
        if (!journal.owned) {
            return LeaseAction.NoOp(journal, "not_owned")
        }
        val externalChange = isExternallyModified(currentMode, currentSpecifier, journal)
        if (externalChange) {
            val cleared = PrivateDnsJournal(
                owned = false,
                previousMode = null,
                previousSpecifier = null,
                appliedMode = null,
                appliedSpecifier = null,
                ownerStack = emptyList(),
                pendingRestore = false,
                externalConflictDetected = true,
                updatedAtMs = nowMs,
            )
            return LeaseAction.ExternalConflict(cleared, "external_modified")
        }

        val hadLease = journal.ownerStack.any { it.ownerKey == ownerKey }
        if (!hadLease && ownerKey != OWNER_MANUAL) {
            return LeaseAction.NoOp(journal, "lease_not_held")
        }

        val remaining = if (ownerKey == OWNER_MANUAL) {
            emptyList()
        } else {
            journal.ownerStack.filterNot { it.ownerKey == ownerKey }
        }

        if (remaining.isNotEmpty()) {
            val nextTop = remaining.last()
            val target = ResolvedDnsSpec(nextTop.mode, nextTop.specifier)
            val nextJournal = journal.copy(
                appliedMode = target.mode,
                appliedSpecifier = target.specifier,
                ownerStack = remaining,
                pendingRestore = false,
                externalConflictDetected = false,
                updatedAtMs = nowMs,
            )
            return if (specsMatch(currentMode, currentSpecifier, target.mode, target.specifier)) {
                LeaseAction.NoOp(nextJournal, "kept_by_other_lease")
            } else {
                LeaseAction.Apply(target, nextJournal)
            }
        }

        val prevMode = journal.previousMode ?: return LeaseAction.NoOp(
            PrivateDnsJournal(updatedAtMs = nowMs),
            "no_previous_baseline",
        )
        val target = ResolvedDnsSpec(
            mode = prevMode,
            specifier = if (prevMode == MODE_HOSTNAME) journal.previousSpecifier else journal.previousSpecifier,
        )
        if (!allowsRollback(journal.previousMode, target.mode)) {
            return LeaseAction.NoOp(journal.copy(pendingRestore = false, updatedAtMs = nowMs), "rollback_blocked")
        }
        val nextJournal = PrivateDnsJournal(
            owned = false,
            previousMode = null,
            previousSpecifier = null,
            appliedMode = null,
            appliedSpecifier = null,
            ownerStack = emptyList(),
            pendingRestore = false,
            externalConflictDetected = false,
            updatedAtMs = nowMs,
        )
        return if (specsMatch(currentMode, currentSpecifier, target.mode, target.specifier)) {
            LeaseAction.NoOp(nextJournal, "already_at_previous")
        } else {
            LeaseAction.Apply(target, nextJournal)
        }
    }

    /**
     * Parses `dumpsys connectivity` excerpt for active-network Private DNS broken indicator.
     */
    fun parseDumpsysPrivateDnsBroken(output: String?): Boolean? {
        if (output.isNullOrBlank()) return null
        if (output.contains("PrivateDnsBroken", ignoreCase = true) &&
            Regex("""PrivateDnsBroken\s*[:=]\s*true""", RegexOption.IGNORE_CASE).containsMatchIn(output)
        ) {
            return true
        }
        if (Regex("""PRIVATE_DNS_BROKEN""").containsMatchIn(output)) return true
        return false
    }

    /** Classifies verification strictly so the UI never claims active DNS merely because a write returned 0. */
    fun classifyVerification(
        expectedMode: String?,
        expectedSpecifier: String?,
        readMode: String?,
        readSpecifier: String?,
        activeNetworkPrivateDns: Boolean?,
        dumpsysBroken: Boolean?,
        probeOk: Boolean?,
        writeOk: Boolean = true,
        permissionDenied: Boolean = false,
    ): PrivateDnsVerificationState {
        if (permissionDenied) return PrivateDnsVerificationState.PERMISSION_DENIED
        if (!writeOk || readMode == null) return PrivateDnsVerificationState.UNKNOWN
        if (expectedMode != null && !specsMatch(expectedMode, expectedSpecifier, readMode, readSpecifier)) {
            return PrivateDnsVerificationState.UNKNOWN
        }
        return when (readMode) {
            MODE_OFF -> if (probeOk == false) {
                PrivateDnsVerificationState.FAILED_CONNECTIVITY
            } else {
                PrivateDnsVerificationState.VERIFIED_ACTIVE
            }
            MODE_AUTOMATIC -> when {
                dumpsysBroken == true || probeOk == false -> PrivateDnsVerificationState.FAILED_CONNECTIVITY
                activeNetworkPrivateDns == true || probeOk == true -> PrivateDnsVerificationState.VERIFIED_ACTIVE
                else -> PrivateDnsVerificationState.WRITTEN_UNVERIFIED
            }
            MODE_HOSTNAME -> when {
                dumpsysBroken == true || probeOk == false -> PrivateDnsVerificationState.FAILED_CONNECTIVITY
                activeNetworkPrivateDns == true && probeOk == true -> PrivateDnsVerificationState.VERIFIED_ACTIVE
                activeNetworkPrivateDns == false -> PrivateDnsVerificationState.WRITTEN_UNVERIFIED
                probeOk == true -> PrivateDnsVerificationState.WRITTEN_UNVERIFIED
                else -> PrivateDnsVerificationState.WRITTEN_UNVERIFIED
            }
            else -> PrivateDnsVerificationState.UNKNOWN
        }
    }

    /**
     * Privacy-safe label for Bug Report TXT diagnostics.
     * NEVER exposes personal NextDNS configuration IDs or custom hostnames.
     */
    fun redactForDiagnostics(mode: String?, specifier: String?): String = when (presetFor(mode, specifier)) {
        PrivateDnsPreset.OFF -> "off"
        PrivateDnsPreset.AUTOMATIC -> if (mode == null) "unknown" else "auto"
        PrivateDnsPreset.CLOUDFLARE -> "cloudflare"
        PrivateDnsPreset.GOOGLE -> "google"
        PrivateDnsPreset.ADGUARD -> "adguard"
        PrivateDnsPreset.QUAD9 -> "quad9"
        PrivateDnsPreset.NEXTDNS -> "nextdns_redacted"
        PrivateDnsPreset.CUSTOM -> "custom_redacted"
    }

    /** Default shortcut catalog offered in the Routines tab (all disabled until opted in by user). */
    fun defaultRoutinePresetKeys(): List<PrivateDnsPreset> = listOf(
        PrivateDnsPreset.CLOUDFLARE,
        PrivateDnsPreset.GOOGLE,
        PrivateDnsPreset.ADGUARD,
        PrivateDnsPreset.QUAD9,
        PrivateDnsPreset.AUTOMATIC,
        PrivateDnsPreset.OFF,
    )
}
