package com.dexadvanced.firewall

import java.util.Locale

/**
 * Pure parser for AOSP ConnectivityService shell outputs and `dumpsys connectivity trafficcontroller`.
 * Strictly rejects ambiguous, unknown, or error outputs so the module never assumes unsupported
 * Samsung One UI / Android firmware commands succeeded.
 */
object FirewallCommandParser {
    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    private val SHELL_ERROR_MARKERS = listOf(
        "unknown command",
        "no shell command implementation",
        "securityexception",
        "permission denial",
        "permission denied",
        "illegalargumentexception",
        "illegalstateexception",
        "exception occurred",
        "cannot find service",
        "not implemented",
        "error:",
        "failed to",
    )

    // Matches `UserInfo{150:Secure Folder:60020030}` from `cmd package list users` / `pm list users`.
    private val USER_INFO_REGEX = Regex("""UserInfo\{(\d+):([^:}]+):([0-9a-fA-Fx]+)\}""")

    // Matches `package:com.example.app uid:10234` or `package:com.example.app uid:10234,10235`.
    private val PACKAGE_UID_REGEX = Regex("""package:([^\s]+)\s+uid:([0-9,]+)""")

    // Recognizes UID owner map headers across Android 12-17 / Mainline ConnectivityService versions.
    private val UID_OWNER_MAP_HEADER_REGEX = Regex(
        """(?i)(sUidOwnerMap|mUidOwnerMap|uidOwnerMap|sBpfUidOwnerMap|mBpfUidOwnerMap|Uid owner map|UidOwnerMap)\b""",
    )

    // Matches lines like `10234: OEM_DENY_3_MATCH`, `10234 -> 0x400 OEM_DENY_3_MATCH`, `uid=10234 ... OEM_DENY_3`.
    private val UID_MAP_ENTRY_REGEX = Regex("""^(?:uid[=:\s]+)?(\d{1,10})\s*(?:->|:|=|\s)\s*(.+)$""", RegexOption.IGNORE_CASE)

    private val OEM_DENY_3_TOKEN_REGEX = Regex("""\b(OEM_DENY_3_MATCH|OEM_DENY_3|FIREWALL_CHAIN_OEM_DENY_3)\b""")

    private val CHAIN_HEADER_REGEX = Regex(
        """(?i)(sEnableChain|enabled\s+chains|mEnabledChains|enabledChains|current\s+configuration|mCurrentConfiguration|enabled\s+firewall\s+chains)""",
    )

    private val CHAIN3_NUMERIC_LINE_REGEX = Regex(
        """(?i)\b(FIREWALL_CHAIN_OEM_DENY_3|OEM_DENY_3_MATCH|OEM_DENY_3|chain\s*3)\b[^0-9a-z]*(enabled|disabled|true|false|on|off)?""",
    )

    fun isValidPackageName(packageName: String): Boolean =
        packageName.length in 3..255 && PACKAGE_NAME_REGEX.matches(packageName)

    fun detectShellError(output: String): String? {
        val trimmed = output.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        for (marker in SHELL_ERROR_MARKERS) {
            if (lower.contains(marker)) {
                return trimmed.lineSequence().firstOrNull { it.lowercase(Locale.ROOT).contains(marker) }
                    ?.trim()
                    ?.take(200)
                    ?: trimmed.take(200)
            }
        }
        return null
    }

    fun parseHelpCapabilities(output: String): HelpCapabilities {
        val trimmed = output.trim()
        if (trimmed.isEmpty() || detectShellError(trimmed) != null) {
            return HelpCapabilities(excerpt = trimmed.take(400))
        }
        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val hasGetChain3 = lines.any { it.contains("get-chain3-enabled") }
        val hasSetChain3 = lines.any { it.contains("set-chain3-enabled") }
        val hasGetPkg = lines.any { it.contains("get-package-networking-enabled") }
        val hasSetPkg = lines.any { it.contains("set-package-networking-enabled") }

        val pkgLines = lines.filter {
            it.contains("get-package-networking-enabled") || it.contains("set-package-networking-enabled")
        }
        val supportsUserFlag = pkgLines.any { it.contains("--user") }

        val matched = buildList {
            if (hasGetChain3) add("get-chain3-enabled")
            if (hasSetChain3) add("set-chain3-enabled")
            if (hasGetPkg) add("get-package-networking-enabled")
            if (hasSetPkg) add("set-package-networking-enabled")
        }
        val relevantExcerpt = lines
            .filter {
                it.contains("chain3") ||
                    it.contains("package-networking") ||
                    it.contains("firewall") ||
                    it.contains("oem_deny", ignoreCase = true)
            }
            .take(16)
            .joinToString("\n")
            .take(800)

        return HelpCapabilities(
            hasGetChain3 = hasGetChain3,
            hasSetChain3 = hasSetChain3,
            hasGetPackageNetworking = hasGetPkg,
            hasSetPackageNetworking = hasSetPkg,
            supportsUserFlag = supportsUserFlag,
            matchedCommands = matched,
            excerpt = relevantExcerpt,
        )
    }

    private val CHAIN3_KEYED_REGEX = Regex(
        """(?i)^(?:chain|chain\s*3|oem_deny_3|firewall_chain_oem_deny_3)(?:\s+state|\s+enabled)?\s*[:=]\s*(true|false|enabled|disabled|on|off|1|0)$""",
    )
    private val CHAIN3_SPACE_KEYED_REGEX = Regex(
        """(?i)^(?:chain\s*3|oem_deny_3|firewall_chain_oem_deny_3)(?:\s+state|\s+enabled)?\s+(true|false|enabled|disabled|on|off)$""",
    )
    private val PKG_KEYED_REGEX = Regex(
        """(?i)^([A-Za-z][A-Za-z0-9_.]*)\s*[:=]\s*(true|false|enabled|disabled|allowed|denied|blocked|allow|deny)$""",
    )
    private val PKG_GENERIC_KEYED_REGEX = Regex(
        """(?i)^(?:package\s+networking(?:\s+enabled)?|networking(?:\s+enabled)?)\s*[:=]\s*(true|false|enabled|disabled|allowed|denied|blocked|allow|deny)$""",
    )

    /** Parses output of `cmd connectivity get-chain3-enabled`. Returns null when unreadable, invalid, or conflicting. */
    fun parseChain3Enabled(output: String): Boolean? {
        val trimmed = output.trim()
        if (trimmed.isEmpty() || detectShellError(trimmed) != null) return null
        val lines = trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null

        var resolved: Boolean? = null
        for (line in lines) {
            val lower = line.lowercase(Locale.ROOT)
            val parsed: Boolean = when (lower) {
                "true", "enabled", "on", "1" -> true
                "false", "disabled", "off", "0" -> false
                else -> {
                    val match = CHAIN3_KEYED_REGEX.matchEntire(line)
                        ?: CHAIN3_SPACE_KEYED_REGEX.matchEntire(line)
                        ?: return null
                    when (match.groupValues[1].lowercase(Locale.ROOT)) {
                        "true", "enabled", "on", "1" -> true
                        "false", "disabled", "off", "0" -> false
                        else -> return null
                    }
                }
            }
            if (resolved != null && resolved != parsed) return null
            resolved = parsed
        }
        return resolved
    }

    /** Parses output of `cmd connectivity get-package-networking-enabled`. Returns null when unreadable, mismatched, invalid, or conflicting. */
    fun parsePackageNetworkingEnabled(output: String, packageName: String = ""): Boolean? {
        val trimmed = output.trim()
        if (trimmed.isEmpty() || detectShellError(trimmed) != null) return null
        val lines = trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null

        var resolved: Boolean? = null
        for (line in lines) {
            val lower = line.lowercase(Locale.ROOT)
            val parsed: Boolean = when (lower) {
                "true", "enabled", "allowed", "allow" -> true
                "false", "disabled", "denied", "blocked", "deny" -> false
                else -> {
                    val genericMatch = PKG_GENERIC_KEYED_REGEX.matchEntire(line)
                    val token = if (genericMatch != null) {
                        genericMatch.groupValues[1]
                    } else {
                        val pkgMatch = PKG_KEYED_REGEX.matchEntire(line) ?: return null
                        val actualPkg = pkgMatch.groupValues[1]
                        if (packageName.isNotEmpty()) {
                            if (actualPkg != packageName) return null
                        } else if (!isValidPackageName(actualPkg)) {
                            return null
                        }
                        pkgMatch.groupValues[2]
                    }
                    when (token.lowercase(Locale.ROOT)) {
                        "true", "enabled", "allowed", "allow" -> true
                        "false", "disabled", "denied", "blocked", "deny" -> false
                        else -> return null
                    }
                }
            }
            if (resolved != null && resolved != parsed) return null
            resolved = parsed
        }
        return resolved
    }

    /**
     * Parses `dumpsys connectivity trafficcontroller` to verify the live BPF UID owner map and
     * detect ALL UIDs with `OEM_DENY_3_MATCH` (including foreign/pre-existing rules).
     */
    fun parseTrafficController(output: String): TrafficControllerSnapshot {
        val trimmed = output.trim()
        if (trimmed.isEmpty() || detectShellError(trimmed) != null) {
            return TrafficControllerSnapshot(
                readable = false,
                formatLabel = "empty_or_error",
                summary = trimmed.take(240),
            )
        }

        val lines = trimmed.lines()
        val blockedUids = LinkedHashSet<Int>()
        var hasUidOwnerMap = false
        var inOwnerMapSection = false
        var totalOwnerEntries = 0
        var chain3Flag: Boolean? = null
        val detectedHeaders = mutableListOf<String>()
        var formatLabel = "unknown_format"

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (CHAIN_HEADER_REGEX.containsMatchIn(line)) {
                if (detectedHeaders.size < 8) detectedHeaders.add(line.take(120))
                val lower = line.lowercase(Locale.ROOT)
                if (lower.contains("oem_deny_3") || lower.contains("chain3")) {
                    chain3Flag = !lower.contains("disabled") && !lower.contains("false")
                }
            } else if (chain3Flag == null && (line.contains("OEM_DENY_3", ignoreCase = true) || line.contains("FIREWALL_CHAIN_OEM_DENY_3", ignoreCase = true))) {
                val m = CHAIN3_NUMERIC_LINE_REGEX.find(line)
                if (m != null && !inOwnerMapSection) {
                    val stateToken = m.groupValues.getOrNull(2)?.lowercase(Locale.ROOT).orEmpty()
                    if (stateToken == "enabled" || stateToken == "true" || stateToken == "on") chain3Flag = true
                    else if (stateToken == "disabled" || stateToken == "false" || stateToken == "off") chain3Flag = false
                }
            }

            if (UID_OWNER_MAP_HEADER_REGEX.containsMatchIn(line)) {
                hasUidOwnerMap = true
                inOwnerMapSection = true
                formatLabel = when {
                    line.contains("sUidOwnerMap", ignoreCase = true) -> "sUidOwnerMap"
                    line.contains("mUidOwnerMap", ignoreCase = true) -> "mUidOwnerMap"
                    line.contains("BpfUidOwnerMap", ignoreCase = true) -> "BpfUidOwnerMap"
                    else -> "UidOwnerMap"
                }
                if (detectedHeaders.size < 8) detectedHeaders.add(line.take(120))
                continue
            }

            if (inOwnerMapSection) {
                // Stop owner-map section when hitting a different map/dumpsys section header.
                if (isNextSectionHeader(line)) {
                    inOwnerMapSection = false
                    continue
                }
                if (line.equals("<empty>", ignoreCase = true) ||
                    line.equals("(empty)", ignoreCase = true) ||
                    line.equals("none", ignoreCase = true) ||
                    line.equals("empty", ignoreCase = true)
                ) {
                    continue
                }
                val entryMatch = UID_MAP_ENTRY_REGEX.matchEntire(line)
                if (entryMatch != null) {
                    val uid = entryMatch.groupValues[1].toIntOrNull()
                    val rhs = entryMatch.groupValues[2]
                    if (uid != null && uid >= 0) {
                        totalOwnerEntries++
                        if (OEM_DENY_3_TOKEN_REGEX.containsMatchIn(rhs)) {
                            blockedUids.add(uid)
                        }
                    }
                } else if (OEM_DENY_3_TOKEN_REGEX.containsMatchIn(line)) {
                    // Fallback: extract explicit `uid=12345` or leading number if formatted unusually.
                    val uidMatch = Regex("""\buid[=:\s]+(\d{1,10})\b""", RegexOption.IGNORE_CASE).find(line)
                    uidMatch?.groupValues?.get(1)?.toIntOrNull()?.let { uid ->
                        totalOwnerEntries++
                        blockedUids.add(uid)
                    }
                }
            }
        }

        val summary = buildString {
            append("format=").append(formatLabel)
            append(", hasUidOwnerMap=").append(hasUidOwnerMap)
            append(", entries=").append(totalOwnerEntries)
            append(", oemDeny3Uids=").append(blockedUids.size)
            append(", chain3Header=").append(chain3Flag?.toString() ?: "unspecified")
            if (detectedHeaders.isNotEmpty()) {
                append("\n").append(detectedHeaders.joinToString("\n"))
            }
        }.take(900)

        return TrafficControllerSnapshot(
            readable = hasUidOwnerMap,
            hasUidOwnerMap = hasUidOwnerMap,
            chain3FlagEnabled = chain3Flag,
            blockedUids = blockedUids,
            formatLabel = formatLabel,
            totalOwnerEntries = totalOwnerEntries,
            summary = summary,
        )
    }

    private fun isNextSectionHeader(line: String): Boolean {
        if (UID_MAP_ENTRY_REGEX.matchEntire(line) != null) return false
        if (line.startsWith("(") && line.endsWith(")")) return false
        if (line.startsWith("<") && line.endsWith(">")) return false
        if (line.startsWith("bpf", ignoreCase = true) && line.endsWith(":")) return true
        return Regex("""^[sm][A-Z][A-Za-z0-9_]*\s*:""").containsMatchIn(line) ||
            Regex("""^[A-Z][A-Za-z0-9_ ]{2,40}:\s*$""").containsMatchIn(line) ||
            line.startsWith("No BPF", ignoreCase = true) ||
            line.startsWith("Iface", ignoreCase = true) ||
            line.startsWith("Stats", ignoreCase = true) ||
            line.startsWith("Cookie", ignoreCase = true) ||
            line.startsWith("DataSaver", ignoreCase = true) ||
            line.startsWith("Ingress", ignoreCase = true)
    }

    fun parseUsers(output: String): List<AndroidUserInfo> {
        if (output.isBlank() || detectShellError(output) != null) return emptyList()
        return USER_INFO_REGEX.findAll(output).mapNotNull { m ->
            val userId = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val name = m.groupValues[2].trim()
            val flags = m.groupValues[3].trim()
            AndroidUserInfo(
                userId = userId,
                name = name,
                flagsHex = flags,
                badge = FirewallSafetyPolicy.classifyUserBadge(userId, name, flags),
            )
        }.sortedBy { it.userId }.toList()
    }

    fun parsePackagesWithUids(output: String): Map<String, Set<Int>> {
        if (output.isBlank() || detectShellError(output) != null) return emptyMap()
        val result = LinkedHashMap<String, MutableSet<Int>>()
        for (line in output.lineSequence()) {
            val m = PACKAGE_UID_REGEX.find(line.trim()) ?: continue
            val pkg = m.groupValues[1].trim()
            if (!isValidPackageName(pkg)) continue
            val uids = m.groupValues[2].split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it >= 0 }
            if (uids.isNotEmpty()) {
                result.getOrPut(pkg) { LinkedHashSet() }.addAll(uids)
            }
        }
        return result
    }
}
