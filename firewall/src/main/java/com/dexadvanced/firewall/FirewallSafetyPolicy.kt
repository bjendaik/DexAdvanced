package com.dexadvanced.firewall

import java.util.Locale

/**
 * Pure safety policy protecting critical Android/Samsung/DexAdvanced/Shizuku packages,
 * shared UIDs, multi-user profiles, and unknown pre-existing firewall rules.
 */
object FirewallSafetyPolicy {
    const val PER_USER_RANGE = 100_000
    const val FIRST_APPLICATION_UID = 10_000
    const val LAST_APPLICATION_UID = 19_999
    const val SELF_PACKAGE = "com.dexadvanced.app"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private val CRITICAL_EXACT_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.shell",
        "com.android.nfc",
        "com.android.bluetooth",
        "com.android.keychain",
        "com.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.android.externalstorage",
        "com.android.documentsui",
        "com.android.captiveportallogin",
        "com.android.se",
        "com.android.emergency",
        "com.android.inputmethod.latin",
        "com.android.networkstack",
        "com.android.networkstack.tethering",
        "com.android.connectivity.resources",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.networkstack",
        "com.google.android.networkstack.tethering",
        "com.google.android.permissioncontroller",
        "com.google.android.packageinstaller",
        "com.google.android.ext.services",
        "com.google.android.webview",
        "com.google.android.providers.media.module",
        "com.samsung.android.incallui",
        "com.samsung.android.dialer",
        "com.samsung.android.messaging",
        "com.samsung.android.app.telephonyui",
        "com.samsung.android.honeyboard",
        "com.samsung.android.lool",
        "com.samsung.android.desktopsystemui",
        "com.samsung.android.app.smartcapture",
        "com.sec.android.app.launcher",
        "com.sec.android.app.desktoplauncher",
        "com.sec.android.inputmethod",
        "com.sec.android.daemonapp",
        "com.sec.imsservice",
        "com.sec.epdg",
        "com.sec.phone",
    )

    private val CRITICAL_PREFIXES = listOf(
        "com.android.providers.",
        "com.android.networkstack",
        "com.android.connectivity",
        "com.android.wifi",
        "com.android.ims",
        "com.android.internal.",
        "com.google.android.providers.",
        "com.google.android.networkstack",
        "com.samsung.android.knox.",
        "com.samsung.knox.",
        "com.samsung.android.app.dex",
        "com.sec.android.provider.",
        "moe.shizuku.",
    )

    fun userIdOf(uid: Int): Int = if (uid >= 0) uid / PER_USER_RANGE else -1

    fun appIdOf(uid: Int): Int = if (uid >= 0) uid % PER_USER_RANGE else -1

    fun isStandardAppUid(uid: Int): Boolean {
        val appId = appIdOf(uid)
        return appId in FIRST_APPLICATION_UID..LAST_APPLICATION_UID
    }

    fun classifyUserBadge(userId: Int, name: String, flagsHex: String = ""): UserProfileBadge {
        if (userId == 0) return UserProfileBadge.PRIMARY
        val lowerName = name.lowercase(Locale.ROOT)
        val flags = parseFlags(flagsHex)
        val isManagedProfile = (flags and 0x00000020) != 0
        return when {
            userId == 150 || lowerName.contains("secure folder") || lowerName.contains("thư mục bảo mật") || lowerName.contains("knox") ->
                UserProfileBadge.SECURE_FOLDER
            isManagedProfile || lowerName.contains("work") || lowerName.contains("công việc") ->
                UserProfileBadge.WORK_PROFILE
            else -> UserProfileBadge.CLONE_OR_SECONDARY
        }
    }

    private fun parseFlags(raw: String): Int {
        val clean = raw.trim().removePrefix("0x").removePrefix("0X")
        return clean.toLongOrNull(16)?.toInt() ?: 0
    }

    fun isCriticalPackage(packageName: String, selfPackage: String = SELF_PACKAGE): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg == selfPackage.lowercase(Locale.ROOT)) return true
        if (pkg == SHIZUKU_PACKAGE) return true
        if (pkg in CRITICAL_EXACT_PACKAGES) return true
        return CRITICAL_PREFIXES.any { pkg.startsWith(it) }
    }

    fun evaluateProtection(
        packageName: String,
        uid: Int,
        userId: Int,
        isPersistent: Boolean,
        holdsInternetPermission: Boolean,
        sharedUidPackages: List<String>,
        installedUserIds: List<Int>,
        supportsUserFlag: Boolean,
        isForeignRule: Boolean,
        selfPackage: String = SELF_PACKAGE,
    ): ProtectionReason {
        val pkgLower = packageName.trim().lowercase(Locale.ROOT)
        if (pkgLower == selfPackage.lowercase(Locale.ROOT)) return ProtectionReason.SELF
        if (pkgLower == SHIZUKU_PACKAGE || pkgLower.startsWith("moe.shizuku.")) return ProtectionReason.SHIZUKU
        if (!isStandardAppUid(uid)) return ProtectionReason.SYSTEM_UID
        if (isCriticalPackage(packageName, selfPackage)) return ProtectionReason.CRITICAL_PACKAGE
        if (isPersistent) return ProtectionReason.PERSISTENT_APP
        if (sharedUidPackages.size > 1) return ProtectionReason.SHARED_UID
        if (installedUserIds.distinct().size > 1 && !supportsUserFlag) {
            return ProtectionReason.MULTI_USER_AMBIGUOUS
        }
        if (userId != 0 && !supportsUserFlag) {
            return ProtectionReason.MULTI_USER_AMBIGUOUS
        }
        if (isForeignRule) return ProtectionReason.FOREIGN_RULE
        if (!holdsInternetPermission) return ProtectionReason.NO_INTERNET_PERMISSION
        return ProtectionReason.NONE
    }

    /**
     * Identifies UIDs currently blocked in `OEM_DENY_3` that are NOT owned by this module's journal.
     */
    fun findForeignBlockedUids(
        bpfBlockedUids: Set<Int>,
        ownedRules: Map<Int, OwnedRule>,
    ): Set<Int> {
        if (bpfBlockedUids.isEmpty()) return emptySet()
        return bpfBlockedUids.filterTo(LinkedHashSet()) { it !in ownedRules.keys }
    }

    /**
     * Determines overall engine readiness and enforces safety gates before any rule mutation.
     */
    fun classifySupportState(
        shellUid: Int,
        help: HelpCapabilities,
        chain3Enabled: Boolean?,
        trafficController: TrafficControllerSnapshot,
        ownedRules: Map<Int, OwnedRule>,
        corruptedJournal: Boolean,
    ): FirewallSupportState {
        if (shellUid != 2000) return FirewallSupportState.SHIZUKU_UNSUPPORTED_UID
        if (!help.allRequiredCommandsPresent) return FirewallSupportState.COMMANDS_UNSUPPORTED
        if (chain3Enabled == null) return FirewallSupportState.CHAIN_STATE_UNREADABLE
        if (!trafficController.readable) return FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE
        val foreign = findForeignBlockedUids(trafficController.blockedUids, ownedRules)
        if (foreign.isNotEmpty() && !chain3Enabled) {
            // Do not activate chain3 when unknown pre-existing rules are sitting in OEM_DENY_3.
            return FirewallSupportState.FOREIGN_RULES_CONFLICT
        }
        if (corruptedJournal) return FirewallSupportState.CHAIN_STATE_UNREADABLE
        return FirewallSupportState.READY
    }

    /**
     * Returns true ONLY when it is verified safe to turn chain3 from disabled to enabled.
     */
    fun canActivateChain3(
        probe: FirewallProbeResult,
        ownedRules: Map<Int, OwnedRule>,
    ): Boolean {
        if (probe.supportState != FirewallSupportState.READY) return false
        if (!probe.help.allRequiredCommandsPresent) return false
        if (!probe.trafficController.readable) return false
        val foreign = findForeignBlockedUids(probe.trafficController.blockedUids, ownedRules)
        return foreign.isEmpty()
    }
}
