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

/** Distinct ownership sources for a firewall rule on a single app/UID. */
enum class RuleSource {
    MANUAL,
    TEMPORARY,
    PROFILE,
    AUTOMATION,
    EXTERNAL,
}

/** Duration choices for per-app blocking. */
enum class TempBlockDuration(val minutes: Int?) {
    MIN_15(15),
    MIN_30(30),
    HOUR_1(60),
    HOUR_3(180),
    CUSTOM(null),
    MANUAL(null),
}

/** Allowed Samsung Modes and Routines shortcut types (DEV8+: FIREWALL, PROFILE; DEV10+: opt-in DNS). */
enum class RoutineActionType(val key: String) {
    FIREWALL("firewall"),
    PROFILE("profile"),
    DNS("dns");

    companion object {
        fun fromKey(raw: String?): RoutineActionType? =
            entries.firstOrNull { it.key == raw }
    }
}

/** Explicit lifecycle phase required for every routine event (no blind toggling). */
enum class RoutineEventPhase(val key: String) {
    START("start"),
    STOP("stop");

    companion object {
        fun fromKey(raw: String?): RoutineEventPhase? =
            entries.firstOrNull { it.key == raw }
    }
}

/** Accurate summary of Android ShortcutManager publication & slot limits. */
data class ShortcutSyncStatus(
    val publishedCount: Int = 0,
    val requestedCount: Int = 0,
    val maxPerActivity: Int = 0,
    val otherModuleCount: Int = 0,
    val truncatedCount: Int = 0,
)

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

data class BlockedUidClassification(
    val ownedUids: Set<Int> = emptySet(),
    val unverifiedUids: Set<Int> = emptySet(),
    val foreignUids: Set<Int> = emptySet(),
) {
    val nonOwnedUids: Set<Int>
        get() = if (unverifiedUids.isEmpty()) foreignUids else foreignUids + unverifiedUids
}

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
    val unverifiedBlockedUids: Set<Int> = emptySet(),
    val rawChain3Output: String = "",
    val chain3ExitCode: Int = -1,
    val tcExitCode: Int = -1,
    val detail: String = "",
    val probedAtMs: Long = 0L,
) {
    val nonOwnedBlockedUids: Set<Int>
        get() = if (unverifiedBlockedUids.isEmpty()) foreignBlockedUids else foreignBlockedUids + unverifiedBlockedUids
}

data class TempBlockRule(
    val uid: Int,
    val userId: Int,
    val packageName: String,
    val label: String,
    val durationMinutes: Int,
    val startedAtElapsedMs: Long,
    val expiresAtElapsedMs: Long,
    val expiresAtWallMs: Long,
    val bootId: String,
    val pendingRestore: Boolean = false,
)

data class FirewallProfile(
    val id: String,
    val name: String,
    val blockedPackages: Set<String> = emptySet(),
    val dnsConfig: PrivateDnsConfig? = null,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

data class RoutineIntegrationConfig(
    val enabled: Boolean = false,
    val allowFirewallShortcut: Boolean = true,
    val disabledProfileIds: Set<String> = emptySet(),
    val dnsShortcuts: List<DnsShortcutEntry> = emptyList(),
    val shortcutToken: String = "",
    val lastActionSummary: String = "",
    val lastActionAtMs: Long = 0L,
)

data class PendingRoutineConfirmation(
    val actionType: RoutineActionType,
    val phase: RoutineEventPhase,
    val profileId: String? = null,
    val dnsKey: String? = null,
    val reason: String,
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
    val allUserUids: List<Int> = emptyList(),
    val protectionReason: ProtectionReason = ProtectionReason.NONE,
    val networkState: NetworkAccessState = NetworkAccessState.UNVERIFIED,
    val managedByModule: Boolean = false,
    val foreignRule: Boolean = false,
    val sources: Set<RuleSource> = emptySet(),
    val tempBlockRemainingMs: Long? = null,
    val tempBlockPendingRestore: Boolean = false,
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
    val affectedUids: Set<Int> = emptySet(),
    val sourceAppId: Int = -1,
) {
    val allOwnedUids: Set<Int>
        get() = if (affectedUids.isEmpty()) setOf(uid) else affectedUids + uid

    val effectiveAppId: Int
        get() = if (sourceAppId >= 0) sourceAppId else FirewallSafetyPolicy.appIdOf(uid)
}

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
    val manualBlockedUids: Set<Int> = emptySet(),
    val tempBlocks: Map<Int, TempBlockRule> = emptyMap(),
    val profiles: List<FirewallProfile> = emptyList(),
    val activeProfileId: String? = null,
    val previousProfileId: String? = null,
    val activeProfileAppliedByRoutine: Boolean = false,
    val pausedByRoutine: Boolean = false,
    val firewallRoutineActive: Boolean = false,
    val activeProfileRoutineStack: List<String> = emptyList(),
    val preRoutineProfileId: String? = null,
    val preRoutinePaused: Boolean = false,
    val routinePendingReconcile: Boolean = false,
    val routineConfig: RoutineIntegrationConfig = RoutineIntegrationConfig(),
    val dnsJournal: PrivateDnsJournal = PrivateDnsJournal(),
    val autoDnsConfig: AutoDnsConfig = AutoDnsConfig(),
    val events: List<FirewallAuditEvent> = emptyList(),
    val corrupted: Boolean = false,
) {
    val activeProfile: FirewallProfile?
        get() = activeProfileId?.let { id -> profiles.firstOrNull { it.id == id } }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 6
        const val MAX_EVENTS = 100
        const val MAX_PROFILES = 32
    }
}

enum class FirewallTab {
    APPS,
    PROFILES,
    ROUTINES,
}

data class FirewallUiState(
    val probe: FirewallProbeResult = FirewallProbeResult(),
    val apps: List<FirewallAppEntry> = emptyList(),
    val store: FirewallStoreState = FirewallStoreState(),
    val dnsState: PrivateDnsStateSnapshot = PrivateDnsStateSnapshot(),
    val autoDnsMonitor: AutoDnsMonitorState = AutoDnsMonitorState(),
    val dnsBusy: Boolean = false,
    val searchQuery: String = "",
    val filter: FirewallAppFilter = FirewallAppFilter.ALL,
    val isBusy: Boolean = false,
    val busyPackage: String? = null,
    val bootResetDetected: Boolean = false,
    val pendingRoutineConfirmation: PendingRoutineConfirmation? = null,
    val publishedShortcutCount: Int = 0,
    val shortcutStatus: ShortcutSyncStatus = ShortcutSyncStatus(),
    val shortcutAvailable: Boolean = true,
    val lastMessage: String = "",
    val lastRefreshMs: Long = 0L,
    val nowElapsedMs: Long = 0L,
) {
    val blockedCount: Int
        get() = apps.count { it.networkState == NetworkAccessState.BLOCKED }

    val unverifiedCount: Int
        get() = apps.count { it.networkState == NetworkAccessState.UNVERIFIED }

    val ownedRuleCount: Int
        get() = store.ownedRules.size

    val tempBlockCount: Int
        get() = store.tempBlocks.size

    val pendingTempRestoreCount: Int
        get() = store.tempBlocks.values.count { it.pendingRestore }
}
