package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallCommandParserTest {

    @Test
    fun parseHelpCapabilities_fullAospSupportWithUserFlag() {
        val output = """
            Connectivity service commands:
              help
                Print this help text.
              get-chain3-enabled
                Get whether firewall chain 3 is enabled.
              set-chain3-enabled <true|false>
                Set whether firewall chain 3 is enabled.
              get-package-networking-enabled [--user <USER_ID>] <package>
                Get whether networking is enabled for a package.
              set-package-networking-enabled [--user <USER_ID>] <true|false> <package>
                Set whether networking is enabled for a package.
        """.trimIndent()

        val caps = FirewallCommandParser.parseHelpCapabilities(output)
        assertTrue(caps.allRequiredCommandsPresent)
        assertTrue(caps.supportsUserFlag)
        assertEquals(4, caps.matchedCommands.size)
    }

    @Test
    fun parseHelpCapabilities_missingCommandsOnOlderOrOemFirmware() {
        val output = """
            Connectivity service commands:
              airplane-mode [enable|disable]
              get-chain3-enabled
        """.trimIndent()

        val caps = FirewallCommandParser.parseHelpCapabilities(output)
        assertTrue(caps.hasGetChain3)
        assertFalse(caps.hasSetChain3)
        assertFalse(caps.hasGetPackageNetworking)
        assertFalse(caps.hasSetPackageNetworking)
        assertFalse(caps.allRequiredCommandsPresent)
        assertFalse(caps.supportsUserFlag)
    }

    @Test
    fun parseChain3Enabled_handlesStandardVariantsAndRejectsErrors() {
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("enabled"))
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("true\n"))
        assertEquals(false, FirewallCommandParser.parseChain3Enabled("disabled"))
        assertEquals(false, FirewallCommandParser.parseChain3Enabled("false"))
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("chain:enabled"))
        assertEquals(false, FirewallCommandParser.parseChain3Enabled("chain:disabled"))
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("chain: enabled\n"))
        assertEquals(false, FirewallCommandParser.parseChain3Enabled("chain: disabled\n"))
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("chain:true"))
        assertEquals(false, FirewallCommandParser.parseChain3Enabled("chain:false"))
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("chain3: enabled"))
        assertEquals(false, FirewallCommandParser.parseChain3Enabled("OEM_DENY_3 enabled: false"))
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("chain3 enabled"))
        assertEquals(false, FirewallCommandParser.parseChain3Enabled("FIREWALL_CHAIN_OEM_DENY_3=off"))

        // Duplicate agreeing lines are accepted.
        assertEquals(true, FirewallCommandParser.parseChain3Enabled("chain:enabled\nchain:enabled"))

        // Empty, errors, permission denials, trailing garbage, and conflicting lines MUST return null.
        assertNull(FirewallCommandParser.parseChain3Enabled(""))
        assertNull(FirewallCommandParser.parseChain3Enabled("Unknown command: get-chain3-enabled"))
        assertNull(FirewallCommandParser.parseChain3Enabled("SecurityException: Permission denied"))
        assertNull(FirewallCommandParser.parseChain3Enabled("Permission Denial: can't read chain3"))
        assertNull(FirewallCommandParser.parseChain3Enabled("unexpected output"))
        assertNull(FirewallCommandParser.parseChain3Enabled("chain:enabled\nchain:disabled"))
        assertNull(FirewallCommandParser.parseChain3Enabled("true\nfalse"))
        assertNull(FirewallCommandParser.parseChain3Enabled("chain:enabled extra garbage"))
        assertNull(FirewallCommandParser.parseChain3Enabled("chain:unknown"))
    }

    @Test
    fun parsePackageNetworkingEnabled_handlesStandardVariantsAndRejectsErrors() {
        assertEquals(true, FirewallCommandParser.parsePackageNetworkingEnabled("true", "com.example.app"))
        assertEquals(false, FirewallCommandParser.parsePackageNetworkingEnabled("false", "com.example.app"))
        assertEquals(true, FirewallCommandParser.parsePackageNetworkingEnabled("enabled", "com.example.app"))
        assertEquals(false, FirewallCommandParser.parsePackageNetworkingEnabled("disabled", "com.example.app"))
        assertEquals(true, FirewallCommandParser.parsePackageNetworkingEnabled("allow", "com.example.app"))
        assertEquals(false, FirewallCommandParser.parsePackageNetworkingEnabled("deny", "com.example.app"))
        assertEquals(true, FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app:allow", "com.example.app"))
        assertEquals(false, FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app:deny", "com.example.app"))
        assertEquals(true, FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app: allow\n", "com.example.app"))
        assertEquals(false, FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app: deny\n", "com.example.app"))
        assertEquals(
            false,
            FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app: false", "com.example.app"),
        )
        assertEquals(
            true,
            FirewallCommandParser.parsePackageNetworkingEnabled("Package networking enabled: true", "com.example.app"),
        )
        assertEquals(
            false,
            FirewallCommandParser.parsePackageNetworkingEnabled("Package networking: deny", "com.example.app"),
        )

        // Package name mismatch MUST return null.
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("com.other.app:allow", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("com.other.app:deny", "com.example.app"))

        // Conflicting, empty, permission-denied, unknown, or trailing-garbage outputs MUST return null.
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("Unknown command", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("SecurityException: Permission denied", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("Permission Denial: requires NETWORK_SETTINGS", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("Error: package not found", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app:allow\ncom.example.app:deny", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("allow\ndeny", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app:default", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("com.example.app:allow error", "com.example.app"))
        assertNull(FirewallCommandParser.parsePackageNetworkingEnabled("notpkg:allow", ""))
    }

    @Test
    fun parseTrafficController_extractsOemDeny3UidsAndIgnoresOtherChains() {
        val dump = """
            TrafficController
              BPF module status: OK
              sEnableChain:
                DOZABLE_MATCH
              sUidOwnerMap:
                10123: DOZABLE_MATCH
                10234 -> 0x400 OEM_DENY_3_MATCH
                10250: DOZABLE_MATCH OEM_DENY_3_MATCH
                15010300: OEM_DENY_3_MATCH
                10400: STANDBY_MATCH
              mCookieTagMap:
                123456: uid=10999 tag=0x0
        """.trimIndent()

        val snap = FirewallCommandParser.parseTrafficController(dump)
        assertTrue(snap.readable)
        assertTrue(snap.hasUidOwnerMap)
        assertEquals("sUidOwnerMap", snap.formatLabel)
        assertEquals(5, snap.totalOwnerEntries)
        assertEquals(setOf(10234, 10250, 15010300), snap.blockedUids)
    }

    @Test
    fun parseTrafficController_handlesEmptyOwnerMapSafely() {
        val dump = """
            mUidOwnerMap:
              (empty)
            IfaceStatsMap:
              0: wlan0
        """.trimIndent()

        val snap = FirewallCommandParser.parseTrafficController(dump)
        assertTrue(snap.readable)
        assertTrue(snap.hasUidOwnerMap)
        assertEquals(0, snap.totalOwnerEntries)
        assertTrue(snap.blockedUids.isEmpty())
    }

    @Test
    fun parseTrafficController_marksUnreadableWhenHeaderMissingOrDenied() {
        val denied = FirewallCommandParser.parseTrafficController("Permission Denial: can't dump connectivity")
        assertFalse(denied.readable)
        assertFalse(denied.hasUidOwnerMap)

        val unknown = FirewallCommandParser.parseTrafficController("Some Samsung custom summary without owner map")
        assertFalse(unknown.readable)
        assertFalse(unknown.hasUidOwnerMap)
    }

    @Test
    fun parseUsers_classifiesPrimaryWorkAndSecureFolder() {
        val usersDump = """
            Users:
              UserInfo{0:Owner:4c13} running
              UserInfo{10:Work profile:1030} running
              UserInfo{150:Secure Folder:60020030} running
              UserInfo{95:Dual Messenger:40000010}
        """.trimIndent()

        val users = FirewallCommandParser.parseUsers(usersDump)
        assertEquals(4, users.size)
        assertEquals(UserProfileBadge.PRIMARY, users[0].badge)
        assertEquals(UserProfileBadge.WORK_PROFILE, users[1].badge)
        assertEquals(UserProfileBadge.CLONE_OR_SECONDARY, users[2].badge)
        assertEquals(UserProfileBadge.SECURE_FOLDER, users[3].badge)
    }

    @Test
    fun parsePackagesWithUids_parsesMultiUserUidMap() {
        val output = """
            package:com.example.browser uid:10200
            package:com.example.shared uid:10301,10302
            invalid line
        """.trimIndent()

        val map = FirewallCommandParser.parsePackagesWithUids(output)
        assertEquals(setOf(10200), map["com.example.browser"])
        assertEquals(setOf(10301, 10302), map["com.example.shared"])
    }

    @Test
    fun detectShellError_andPackageNameValidation() {
        assertNotNull(FirewallCommandParser.detectShellError("Unknown command: set-chain3-enabled"))
        assertNull(FirewallCommandParser.detectShellError("enabled"))
        assertTrue(FirewallCommandParser.isValidPackageName("com.example.app"))
        assertFalse(FirewallCommandParser.isValidPackageName("com.example.app; rm -rf /"))
        assertFalse(FirewallCommandParser.isValidPackageName("bad"))
    }
}
