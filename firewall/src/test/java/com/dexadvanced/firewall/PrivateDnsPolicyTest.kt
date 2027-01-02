package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateDnsPolicyTest {

    @Test
    fun parsePrivateDnsValues_handlesOffAutoHostnameAndNull() {
        assertEquals("off", PrivateDnsPolicy.parsePrivateDnsMode("off\n"))
        assertEquals("opportunistic", PrivateDnsPolicy.parsePrivateDnsMode("OPPORTUNISTIC"))
        assertEquals("hostname", PrivateDnsPolicy.parsePrivateDnsMode("hostname"))
        assertNull(PrivateDnsPolicy.parsePrivateDnsMode("null"))
        assertNull(PrivateDnsPolicy.parsePrivateDnsMode(""))
        assertNull(PrivateDnsPolicy.parsePrivateDnsMode("invalid_mode"))

        assertEquals("one.one.one.one", PrivateDnsPolicy.parsePrivateDnsSpecifier("ONE.ONE.ONE.ONE\n"))
        assertNull(PrivateDnsPolicy.parsePrivateDnsSpecifier("null"))
        assertNull(PrivateDnsPolicy.parsePrivateDnsSpecifier("https://cloudflare-dns.com/dns-query"))
    }

    @Test
    fun validateHostname_acceptsValidFqdnAndNextDns_rejectsUrlsIpsAndInjection() {
        assertEquals("one.one.one.one", PrivateDnsPolicy.validateHostname("one.one.one.one"))
        assertEquals("dns.adguard-dns.com", PrivateDnsPolicy.validateHostname("  DNS.ADGUARD-DNS.COM "))
        assertEquals("abc123.dns.nextdns.io", PrivateDnsPolicy.validateHostname("abc123.dns.nextdns.io", requireNextDnsSuffix = true))

        // Reject bare NextDNS suffix (must include personal config ID).
        assertNull(PrivateDnsPolicy.validateHostname("dns.nextdns.io", requireNextDnsSuffix = true))
        assertNull(PrivateDnsPolicy.validateHostname("one.one.one.one", requireNextDnsSuffix = true))

        // Reject URLs, IP literals, ports, paths, spaces, shell injection, single-label.
        val invalid = listOf(
            "",
            "   ",
            "localhost",
            "1.1.1.1",
            "8.8.8.8",
            "2606:4700:4700::1111",
            "https://dns.google/dns-query",
            "http://example.com",
            "dns.google:853",
            "dns.google/path",
            "dns.google; rm -rf /",
            "dns.google && id",
            "$(whoami).dns.google",
            "`id`.dns.google",
            "-bad.example.com",
            "bad-.example.com",
            ".example.com",
            "example.com.",
            "a..b.com",
            "123.456",
        )
        for (input in invalid) {
            assertNull("Expected reject for: $input", PrivateDnsPolicy.validateHostname(input))
        }
    }

    @Test
    fun officialPresets_resolveToVerifiedHostnames() {
        assertEquals(
            ResolvedDnsSpec("hostname", "one.one.one.one"),
            PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.CLOUDFLARE)),
        )
        assertEquals(
            ResolvedDnsSpec("hostname", "dns.google"),
            PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.GOOGLE)),
        )
        assertEquals(
            ResolvedDnsSpec("hostname", "dns.adguard-dns.com"),
            PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.ADGUARD)),
        )
        assertEquals(
            ResolvedDnsSpec("hostname", "dns.quad9.net"),
            PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.QUAD9)),
        )
        assertEquals(
            ResolvedDnsSpec("off", null),
            PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.OFF)),
        )
        assertEquals(
            ResolvedDnsSpec("opportunistic", null),
            PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.AUTOMATIC)),
        )
        assertNull(PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.NEXTDNS, "")))
        assertNull(PrivateDnsPolicy.resolveConfig(PrivateDnsConfig(PrivateDnsPreset.CUSTOM, "1.1.1.1")))
    }

    @Test
    fun leaseAcquireAndRelease_handlesOverlappingProfileAndRoutineWithoutClobberingBaseline() {
        val empty = PrivateDnsJournal()
        val p1 = PrivateDnsPolicy.planAcquireLease(
            journal = empty,
            currentMode = "opportunistic",
            currentSpecifier = null,
            ownerKey = PrivateDnsPolicy.profileOwnerKey("work"),
            target = ResolvedDnsSpec("hostname", "dns.adguard-dns.com"),
            nowMs = 1_000L,
        ) as PrivateDnsPolicy.LeaseAction.Apply
        assertEquals("opportunistic", p1.nextJournal.previousMode)
        assertEquals("dns.adguard-dns.com", p1.nextJournal.appliedSpecifier)

        // Overlapping routine applies Cloudflare on top of Work profile's AdGuard lease.
        val r1 = PrivateDnsPolicy.planAcquireLease(
            journal = p1.nextJournal,
            currentMode = "hostname",
            currentSpecifier = "dns.adguard-dns.com",
            ownerKey = PrivateDnsPolicy.routineOwnerKey("cloudflare"),
            target = ResolvedDnsSpec("hostname", "one.one.one.one"),
            nowMs = 2_000L,
        ) as PrivateDnsPolicy.LeaseAction.Apply
        assertEquals("opportunistic", r1.nextJournal.previousMode)
        assertEquals(2, r1.nextJournal.ownerStack.size)

        // Releasing routine falls back to Work profile's AdGuard DNS (NOT original Automatic!).
        val relRoutine = PrivateDnsPolicy.planReleaseLease(
            journal = r1.nextJournal,
            currentMode = "hostname",
            currentSpecifier = "one.one.one.one",
            ownerKey = PrivateDnsPolicy.routineOwnerKey("cloudflare"),
            nowMs = 3_000L,
        ) as PrivateDnsPolicy.LeaseAction.Apply
        assertEquals(ResolvedDnsSpec("hostname", "dns.adguard-dns.com"), relRoutine.target)
        assertEquals(1, relRoutine.nextJournal.ownerStack.size)

        // Releasing Work profile restores original Automatic DNS and clears ownership.
        val relProfile = PrivateDnsPolicy.planReleaseLease(
            journal = relRoutine.nextJournal,
            currentMode = "hostname",
            currentSpecifier = "dns.adguard-dns.com",
            ownerKey = PrivateDnsPolicy.profileOwnerKey("work"),
            nowMs = 4_000L,
        ) as PrivateDnsPolicy.LeaseAction.Apply
        assertEquals(ResolvedDnsSpec("opportunistic", null), relProfile.target)
        assertFalse(relProfile.nextJournal.owned)
        assertTrue(relProfile.nextJournal.ownerStack.isEmpty())
    }

    @Test
    fun externalModification_refusesOverwriteAndClearsOwnership() {
        val journal = PrivateDnsJournal(
            owned = true,
            previousMode = "opportunistic",
            previousSpecifier = null,
            appliedMode = "hostname",
            appliedSpecifier = "one.one.one.one",
            ownerStack = listOf(PrivateDnsLease("profile:game", "hostname", "one.one.one.one")),
        )
        assertTrue(PrivateDnsPolicy.isExternallyModified("hostname", "dns.google", journal))
        assertFalse(PrivateDnsPolicy.isExternallyModified("hostname", "one.one.one.one", journal))

        val release = PrivateDnsPolicy.planReleaseLease(
            journal = journal,
            currentMode = "hostname",
            currentSpecifier = "dns.google",
            ownerKey = "profile:game",
            nowMs = 5_000L,
        )
        assertTrue(release is PrivateDnsPolicy.LeaseAction.ExternalConflict)
        val conflict = release as PrivateDnsPolicy.LeaseAction.ExternalConflict
        assertFalse(conflict.nextJournal.owned)
        assertTrue(conflict.nextJournal.externalConflictDetected)
    }

    @Test
    fun rollbackSafety_neverDowngradesEncryptedDnsToOff() {
        assertFalse(PrivateDnsPolicy.allowsRollback(previousMode = "opportunistic", targetMode = "off"))
        assertFalse(PrivateDnsPolicy.allowsRollback(previousMode = "hostname", targetMode = "off"))
        assertTrue(PrivateDnsPolicy.allowsRollback(previousMode = "hostname", targetMode = "hostname"))
        assertTrue(PrivateDnsPolicy.allowsRollback(previousMode = "opportunistic", targetMode = "opportunistic"))

        val encryptedPrior = PrivateDnsJournal(
            owned = true,
            previousMode = "opportunistic",
            appliedMode = "hostname",
            appliedSpecifier = "broken.invalid",
        )
        val target = PrivateDnsPolicy.safeRollbackTarget(encryptedPrior, "hostname")
        assertNotNull(target)
        assertEquals("opportunistic", target?.mode)

        val offPrior = PrivateDnsJournal(
            owned = true,
            previousMode = "off",
            appliedMode = "hostname",
            appliedSpecifier = "broken.invalid",
        )
        assertEquals("off", PrivateDnsPolicy.safeRollbackTarget(offPrior, "hostname")?.mode)
        assertNull(PrivateDnsPolicy.safeRollbackTarget(PrivateDnsJournal(), "hostname"))
    }

    @Test
    fun verificationAndRedaction_distinguishStatesAndHidePersonalHostnames() {
        assertEquals(
            PrivateDnsVerificationState.VERIFIED_ACTIVE,
            PrivateDnsPolicy.classifyVerification(
                expectedMode = "hostname",
                expectedSpecifier = "one.one.one.one",
                readMode = "hostname",
                readSpecifier = "one.one.one.one",
                activeNetworkPrivateDns = true,
                dumpsysBroken = false,
                probeOk = true,
            ),
        )
        assertEquals(
            PrivateDnsVerificationState.WRITTEN_UNVERIFIED,
            PrivateDnsPolicy.classifyVerification(
                expectedMode = "hostname",
                expectedSpecifier = "one.one.one.one",
                readMode = "hostname",
                readSpecifier = "one.one.one.one",
                activeNetworkPrivateDns = false,
                dumpsysBroken = false,
                probeOk = null,
            ),
        )
        assertEquals(
            PrivateDnsVerificationState.FAILED_CONNECTIVITY,
            PrivateDnsPolicy.classifyVerification(
                expectedMode = "hostname",
                expectedSpecifier = "bad.example.com",
                readMode = "hostname",
                readSpecifier = "bad.example.com",
                activeNetworkPrivateDns = false,
                dumpsysBroken = true,
                probeOk = false,
            ),
        )
        assertEquals(
            PrivateDnsVerificationState.PERMISSION_DENIED,
            PrivateDnsPolicy.classifyVerification(
                expectedMode = "hostname",
                expectedSpecifier = "one.one.one.one",
                readMode = null,
                readSpecifier = null,
                activeNetworkPrivateDns = null,
                dumpsysBroken = null,
                probeOk = null,
                writeOk = false,
                permissionDenied = true,
            ),
        )

        // Ensure personal NextDNS ID and custom hostnames are NEVER exposed in TXT diagnostics.
        assertEquals("cloudflare", PrivateDnsPolicy.redactForDiagnostics("hostname", "one.one.one.one"))
        assertEquals("nextdns_redacted", PrivateDnsPolicy.redactForDiagnostics("hostname", "secret42.dns.nextdns.io"))
        assertEquals("custom_redacted", PrivateDnsPolicy.redactForDiagnostics("hostname", "dot.myprivate.home"))
        assertEquals("off", PrivateDnsPolicy.redactForDiagnostics("off", null))
        assertEquals("auto", PrivateDnsPolicy.redactForDiagnostics("opportunistic", null))
        assertEquals("unknown", PrivateDnsPolicy.redactForDiagnostics(null, null))
        assertEquals(true, PrivateDnsPolicy.parseDumpsysPrivateDnsBroken("LinkProperties { PrivateDnsBroken: true }"))
        assertEquals(false, PrivateDnsPolicy.parseDumpsysPrivateDnsBroken("LinkProperties { Use private DNS: true }"))
    }
}
