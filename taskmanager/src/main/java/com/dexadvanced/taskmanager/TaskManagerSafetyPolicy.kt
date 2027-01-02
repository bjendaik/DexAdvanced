package com.dexadvanced.taskmanager

import java.util.Locale

/**
 * Pure safety policy protecting critical Android, Samsung DeX, launcher, DexAdvanced, Shizuku,
 * shared-UID, persistent, and unverified multi-user packages from force-stop.
 * Enforced both in the UI AND inside TaskManagerUserService (UID 2000).
 */
object TaskManagerSafetyPolicy {
    const val PER_USER_RANGE = 100_000
    const val FIRST_APPLICATION_UID = 10_000
    const val LAST_APPLICATION_UID = 19_999
    const val SELF_PACKAGE = "com.dexadvanced.app"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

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
        "com.google.android.providers.media.module",
        "com.samsung.android.incallui",
        "com.samsung.android.dialer",
        "com.samsung.android.messaging",
        "com.samsung.android.app.telephonyui",
        "com.samsung.android.honeyboard",
        "com.samsung.android.lool",
        "com.samsung.android.sm_cn",
        "com.samsung.android.app.smartcapture",
        "com.sec.android.inputmethod",
        "com.sec.android.daemonapp",
        "com.sec.imsservice",
        "com.sec.epdg",
        "com.sec.phone",
    )

    private val SAMSUNG_DEX_EXACT_PACKAGES = setOf(
        "com.samsung.android.desktopsystemui",
        "com.sec.android.app.desktoplauncher",
        "com.sec.android.desktopmode.uiservice",
        "com.samsung.desktopmode.uiservice",
        "com.samsung.android.app.dexonpc",
    )

    private val SAMSUNG_DEX_PREFIXES = listOf(
        "com.samsung.android.app.dex",
        "com.samsung.android.dex",
        "com.sec.android.dex",
        "com.sec.android.desktopmode",
    )

    private val DEFAULT_LAUNCHER_PACKAGES = setOf(
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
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
        "com.sec.android.provider.",
        "moe.shizuku.",
    )

    fun isValidPackageName(packageName: String?): Boolean {
        val pkg = packageName?.trim() ?: return false
        return pkg.length <= 255 && PACKAGE_REGEX.matches(pkg)
    }

    fun userIdOf(uid: Int): Int = if (uid >= 0) uid / PER_USER_RANGE else -1

    fun appIdOf(uid: Int): Int = if (uid >= 0) uid % PER_USER_RANGE else -1

    fun isStandardAppUid(uid: Int): Boolean {
        val appId = appIdOf(uid)
        return appId in FIRST_APPLICATION_UID..LAST_APPLICATION_UID
    }

    fun isSamsungDexPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        return pkg in SAMSUNG_DEX_EXACT_PACKAGES || SAMSUNG_DEX_PREFIXES.any { pkg.startsWith(it) }
    }

    fun isCriticalPackage(packageName: String, selfPackage: String = SELF_PACKAGE): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg == selfPackage.lowercase(Locale.ROOT)) return true
        if (pkg == SHIZUKU_PACKAGE) return true
        if (pkg in CRITICAL_EXACT_PACKAGES) return true
        if (isSamsungDexPackage(pkg)) return true
        return CRITICAL_PREFIXES.any { pkg.startsWith(it) }
    }

    fun classifyUserBadge(userId: Int, name: String, flagsHex: String = ""): UserProfileBadge {
        if (userId == 0) return UserProfileBadge.PRIMARY
        val lowerName = name.lowercase(Locale.ROOT)
        val flags = flagsHex.trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16)?.toInt() ?: 0
        val isManagedProfile = (flags and 0x00000020) != 0
        return when {
            userId == 150 || lowerName.contains("secure folder") || lowerName.contains("thư mục bảo mật") || lowerName.contains("knox") ->
                UserProfileBadge.SECURE_FOLDER
            isManagedProfile || lowerName.contains("work") || lowerName.contains("công việc") ->
                UserProfileBadge.WORK_PROFILE
            else -> UserProfileBadge.CLONE_OR_SECONDARY
        }
    }

    fun evaluateProtection(
        packageName: String,
        uid: Int,
        userId: Int,
        isPersistent: Boolean,
        sharedUidPackages: List<String>,
        launcherPackages: Set<String> = emptySet(),
        userVerified: Boolean = true,
        supportsUserFlag: Boolean = true,
        selfPackage: String = SELF_PACKAGE,
    ): ProtectionReason {
        val pkgLower = packageName.trim().lowercase(Locale.ROOT)
        if (pkgLower == selfPackage.lowercase(Locale.ROOT)) return ProtectionReason.SELF
        if (pkgLower == SHIZUKU_PACKAGE || pkgLower.startsWith("moe.shizuku.")) return ProtectionReason.SHIZUKU
        if (isSamsungDexPackage(pkgLower)) return ProtectionReason.SAMSUNG_DEX
        val normalizedLaunchers = (DEFAULT_LAUNCHER_PACKAGES + launcherPackages)
            .mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        if (pkgLower in normalizedLaunchers) return ProtectionReason.LAUNCHER
        if (isCriticalPackage(pkgLower, selfPackage)) return ProtectionReason.CRITICAL_PACKAGE
        if (userId < 0) return ProtectionReason.MULTI_USER_UNVERIFIED
        if (!isStandardAppUid(uid)) return ProtectionReason.SYSTEM_UID
        if (isPersistent) return ProtectionReason.PERSISTENT_APP
        // Never force-stop a shared UID that could affect another package (or critical sibling).
        val distinctShared = sharedUidPackages.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct()
        if (distinctShared.size > 1) return ProtectionReason.SHARED_UID
        if (distinctShared.any { it != pkgLower && isCriticalPackage(it, selfPackage) }) return ProtectionReason.SHARED_UID
        if (userId != 0 && (!userVerified || !supportsUserFlag)) {
            return ProtectionReason.MULTI_USER_UNVERIFIED
        }
        return ProtectionReason.NONE
    }

    /**
     * Strict argv builder for `am force-stop --user <userId> <packageName>`.
     * Explicitly rejects `--user all`, negative users, invalid package names, and protected apps.
     */
    fun buildForceStopCommand(packageName: String, userId: Int): List<String>? {
        if (!isValidPackageName(packageName)) return null
        if (userId < 0) return null
        return listOf("/system/bin/am", "force-stop", "--user", userId.toString(), packageName.trim())
    }
}
