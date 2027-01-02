package com.dexadvanced.firewall

/** High-level readiness and failure classification for the per-app firewall engine. */
enum class FirewallSupportState(val controlsEnabled: Boolean) {
    PROBING(false),
    SHIZUKU_DISCONNECTED(false),
    SHIZUKU_PERMISSION_NEEDED(false),
    SHIZUKU_UNSUPPORTED_VERSION(false),
    SHIZUKU_UNSUPPORTED_UID(false),
    SHIZUKU_UNAVAILABLE(false),
    SERVICE_BIND_FAILED(false),
    COMMANDS_UNSUPPORTED(false),
    CHAIN_STATE_UNREADABLE(false),
    TRAFFIC_CONTROLLER_UNREADABLE(false),
    FOREIGN_RULES_CONFLICT(false),
    READY(true),
}

enum class FirewallAppFilter {
    ALL,
    BLOCKED,
    ALLOWED,
}

enum class NetworkAccessState {
    ALLOWED,
    BLOCKED,
    UNVERIFIED,
}

enum class UserProfileBadge {
    PRIMARY,
    WORK_PROFILE,
    SECURE_FOLDER,
    CLONE_OR_SECONDARY,
}

enum class ProtectionReason(val blocksToggle: Boolean) {
    NONE(false),
    SELF(true),
    SHIZUKU(true),
    SYSTEM_UID(true),
    CRITICAL_PACKAGE(true),
    PERSISTENT_APP(true),
    SHARED_UID(true),
    MULTI_USER_AMBIGUOUS(true),
    NO_INTERNET_PERMISSION(true),
    FOREIGN_RULE(true),
}

data class HelpCapabilities(
    val hasGetChain3: Boolean = false,
    val hasSetChain3: Boolean = false,
    val hasGetPackageNetworking: Boolean = false,
    val hasSetPackageNetworking: Boolean = false,
    val supportsUserFlag: Boolean = false,
    val matchedCommands: List<String> = emptyList(),
    val excerpt: String = "",
) {
    val allRequiredCommandsPresent: Boolean
        get() = hasGetChain3 && hasSetChain3 && hasGetPackageNetworking && hasSetPackageNetworking
}

data class TrafficControllerSnapshot(
    val readable: Boolean = false,
    val hasUidOwnerMap: Boolean = false,
    val chain3FlagEnabled: Boolean? = null,
    val blockedUids: Set<Int> = emptySet(),
    val formatLabel: String = "unreadable",
    val totalOwnerEntries: Int = 0,
    val summary: String = "",
)

data class AndroidUserInfo(
    val userId: Int,
    val name: String,
    val flagsHex: String = "",
    val badge: UserProfileBadge = UserProfileBadge.PRIMARY,
)

data class FirewallProbeResult(
    val supportState: FirewallSupportState = FirewallSupportState.PROBING,
    val androidSdk: Int = 0,
    val oneUiPlatform: Int = 0,
    val shellUid: Int = -1,
    val bootId: String = "",
    val help: HelpCapabilities = HelpCapabilities(),
    val hasConnectivityManagerSetUidFirewallRule: Boolean = false,
    val chain3Enabled: Boolean? = null,
    val trafficController: TrafficControllerSnapshot = TrafficControllerSnapshot(),
    val users: List<AndroidUserInfo> = emptyList(),
    val foreignBlockedUids: Set<Int> = emptySet(),
    val rawChain3Output: String = "",
    val chain3ExitCode: Int = -1,
    val tcExitCode: Int = -1,
    val detail: String = "",
    val probedAtMs: Long = 0L,
)

data class FirewallAppEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val userId: Int,
    val appId: Int,
    val userBadge: UserProfileBadge = UserProfileBadge.PRIMARY,
    val userLabel: String = "",
    val isSystemApp: Boolean = false,
    val isPersistent: Boolean = false,
    val holdsInternetPermission: Boolean = true,
    val sharedUidPackages: List<String> = emptyList(),
    val installedUserIds: List<Int> = emptyList(),
    val protectionReason: ProtectionReason = ProtectionReason.NONE,
    val networkState: NetworkAccessState = NetworkAccessState.UNVERIFIED,
    val managedByModule: Boolean = false,
    val foreignRule: Boolean = false,
    val lastVerifiedAtMs: Long = 0L,
    val lastError: String = "",
) {
    val isProtected: Boolean get() = protectionReason.blocksToggle
}

data class OwnedRule(
    val uid: Int,
    val userId: Int,
    val packageName: String,
    val label: String,
    val initialEnabled: Boolean,
    val appliedAtMs: Long,
    val verified: Boolean = true,
)

data class FirewallAuditEvent(
    val timestampMs: Long,
    val action: String,
    val packageName: String = "",
    val uid: Int = -1,
    val result: String,
    val detail: String = "",
)

data class FirewallStoreState(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val bootId: String = "",
    val initialChain3Enabled: Boolean? = null,
    val moduleActivatedChain3: Boolean = false,
    val ownedRules: Map<Int, OwnedRule> = emptyMap(),
    val events: List<FirewallAuditEvent> = emptyList(),
    val corrupted: Boolean = false,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val MAX_EVENTS = 100
    }
}

data class FirewallUiState(
    val probe: FirewallProbeResult = FirewallProbeResult(),
    val apps: List<FirewallAppEntry> = emptyList(),
    val store: FirewallStoreState = FirewallStoreState(),
    val searchQuery: String = "",
    val filter: FirewallAppFilter = FirewallAppFilter.ALL,
    val isBusy: Boolean = false,
    val busyPackage: String? = null,
    val bootResetDetected: Boolean = false,
    val lastMessage: String = "",
    val lastRefreshMs: Long = 0L,
) {
    val blockedCount: Int
        get() = apps.count { it.networkState == NetworkAccessState.BLOCKED }

    val unverifiedCount: Int
        get() = apps.count { it.networkState == NetworkAccessState.UNVERIFIED }

    val ownedRuleCount: Int
        get() = store.ownedRules.size
}
