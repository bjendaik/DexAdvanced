package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDnsPolicyTest {

    private val tgRule = AutoDnsRule("org.telegram.messenger", 0, "Telegram", PrivateDnsConfig(PrivateDnsPreset.QUAD9))
    private val chromeRule = AutoDnsRule("com.android.chrome", 0, "Chrome", PrivateDnsConfig(PrivateDnsPreset.ADGUARD))
    private val zaloSameDnsRule = AutoDnsRule("com.zing.zalo", 0, "Zalo", PrivateDnsConfig(PrivateDnsPreset.ADGUARD))
    private val sfTgRule = AutoDnsRule("org.telegram.messenger", 150, "Telegram (SF)", PrivateDnsConfig(PrivateDnsPreset.CLOUDFLARE))

    private val cfg = AutoDnsConfig(
        enabled = true,
        defaultDnsConfig = PrivateDnsConfig(PrivateDnsPreset.AUTOMATIC),
        rules = listOf(tgRule, chromeRule, zaloSameDnsRule, sfTgRule),
    )

    private val bgAuto = ResolvedDnsSpec("opportunistic", null)

    @Test
    fun decide_switchesDirectlyBetweenAppAAndAppB_andSkipsSameDns() {
        // Open Telegram -> apply Quad9 directly.
        val openTg = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("org.telegram.messenger", userId = 0),
            backgroundSpec = bgAuto,
            currentMode = "opportunistic",
            currentSpecifier = null,
            lastAppliedMode = null,
            lastAppliedSpecifier = null,
            activeRuleId = null,
            pausedByExternalChange = false,
        )
        assertEquals(
            AutoDnsPolicy.Decision.ApplyRule(tgRule, ResolvedDnsSpec("hostname", "dns.quad9.net")),
            openTg,
        )

        // Switch directly Telegram -> Chrome -> apply AdGuard directly (no intermediate restore!).
        val switchChrome = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.android.chrome", userId = 0),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.quad9.net",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.quad9.net",
            activeRuleId = tgRule.id,
            pausedByExternalChange = false,
        )
        assertEquals(
            AutoDnsPolicy.Decision.ApplyRule(chromeRule, ResolvedDnsSpec("hostname", "dns.adguard-dns.com")),
            switchChrome,
        )

        // Switch Chrome -> Zalo (both AdGuard) -> NoOp(same_dns), zero redundant writes.
        val switchZalo = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.zing.zalo", userId = 0),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.adguard-dns.com",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.adguard-dns.com",
            activeRuleId = chromeRule.id,
            pausedByExternalChange = false,
        )
        assertEquals(AutoDnsPolicy.Decision.NoOp("same_dns"), switchZalo)
    }

    @Test
    fun decide_distinguishesUserIdAndHandlesUnruledHomeOverlayLockAndDex() {
        // Secure Folder Telegram (user 150) matches user-150 rule, NOT user-0 rule.
        val sfMatch = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("org.telegram.messenger", userId = 150),
            backgroundSpec = bgAuto,
            currentMode = "opportunistic",
            currentSpecifier = null,
            lastAppliedMode = null,
            lastAppliedSpecifier = null,
            activeRuleId = null,
            pausedByExternalChange = false,
        )
        assertEquals(
            AutoDnsPolicy.Decision.ApplyRule(sfTgRule, ResolvedDnsSpec("hostname", "one.one.one.one")),
            sfMatch,
        )

        // App without rule -> restores background DNS.
        val unruled = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.example.reader", userId = 0),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.quad9.net",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.quad9.net",
            activeRuleId = tgRule.id,
            pausedByExternalChange = false,
        )
        assertEquals(AutoDnsPolicy.Decision.RestoreBackground(bgAuto, "app_without_rule"), unruled)

        // Home screen -> restores background DNS.
        val home = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.sec.android.app.launcher", userId = 0, isHomeOrLauncher = true),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.quad9.net",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.quad9.net",
            activeRuleId = tgRule.id,
            pausedByExternalChange = false,
            homePackages = setOf("com.sec.android.app.launcher"),
        )
        assertEquals(AutoDnsPolicy.Decision.RestoreBackground(bgAuto, "home_screen"), home)

        // Keyboard / notification shade overlay -> NoOp(transient_overlay).
        val ime = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.samsung.android.honeyboard", userId = 0),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.quad9.net",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.quad9.net",
            activeRuleId = tgRule.id,
            pausedByExternalChange = false,
        )
        assertEquals(AutoDnsPolicy.Decision.NoOp("transient_overlay"), ime)

        // Screen off & lockscreen restore background immediately and bypass debounce.
        val screenOffSnap = FocusedAppSnapshot(null, screenInteractive = false, keyguardLocked = false)
        assertFalse(AutoDnsPolicy.shouldSkipForDebounce(screenOffSnap, elapsedSinceLastWriteMs = 50L))
        assertTrue(AutoDnsPolicy.shouldSkipForDebounce(FocusedAppSnapshot("com.android.chrome"), elapsedSinceLastWriteMs = 100L))
        assertFalse(AutoDnsPolicy.shouldSkipForDebounce(FocusedAppSnapshot("com.android.chrome"), elapsedSinceLastWriteMs = 600L))
        val screenOffDecision = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = screenOffSnap,
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.quad9.net",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.quad9.net",
            activeRuleId = tgRule.id,
            pausedByExternalChange = false,
        )
        assertEquals(AutoDnsPolicy.Decision.RestoreBackground(bgAuto, "screen_off"), screenOffDecision)

        // Mismatched displayId vs topFocusedDisplayId (split-screen / DeX transition) -> hold safely.
        val dexMismatch = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.android.chrome", userId = 0, displayId = 0, topFocusedDisplayId = 2),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.quad9.net",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.quad9.net",
            activeRuleId = tgRule.id,
            pausedByExternalChange = false,
        )
        assertEquals(AutoDnsPolicy.Decision.NoOp("ambiguous_hold"), dexMismatch)
    }

    @Test
    fun decide_externalChangePausesImmediatelyWithoutOverwriting() {
        val conflict = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.android.chrome", userId = 0),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.google",
            lastAppliedMode = "hostname",
            lastAppliedSpecifier = "dns.quad9.net",
            activeRuleId = tgRule.id,
            pausedByExternalChange = false,
        )
        assertEquals(AutoDnsPolicy.Decision.PauseExternalConflict("external_modified"), conflict)

        val paused = AutoDnsPolicy.decide(
            config = cfg,
            snapshot = FocusedAppSnapshot("com.android.chrome", userId = 0),
            backgroundSpec = bgAuto,
            currentMode = "hostname",
            currentSpecifier = "dns.google",
            lastAppliedMode = null,
            lastAppliedSpecifier = null,
            activeRuleId = null,
            pausedByExternalChange = true,
        )
        assertEquals(AutoDnsPolicy.Decision.NoOp("paused_external"), paused)
    }

    @Test
    fun resolveBackgroundDns_prefersActiveProfileOrRoutineLeaseBeforeStaticDefault() {
        val journal = PrivateDnsJournal(
            owned = true,
            previousMode = "opportunistic",
            ownerStack = listOf(PrivateDnsLease("profile:work", "hostname", "dns.adguard-dns.com")),
        )
        val autoCfg = AutoDnsConfig(
            enabled = true,
            defaultDnsConfig = PrivateDnsConfig(PrivateDnsPreset.CLOUDFLARE),
        )
        assertEquals(
            ResolvedDnsSpec("hostname", "dns.adguard-dns.com"),
            AutoDnsPolicy.resolveBackgroundDns(autoCfg, journal),
        )

        assertEquals(
            ResolvedDnsSpec("hostname", "one.one.one.one"),
            AutoDnsPolicy.resolveBackgroundDns(autoCfg, PrivateDnsJournal()),
        )
    }

    @Test
    fun diagnosticsRedaction_neverLeaksPackageNamesOrPersonalHostnames() {
        val secretCfg = AutoDnsConfig(
            enabled = true,
            defaultDnsConfig = PrivateDnsConfig(PrivateDnsPreset.NEXTDNS, "mysecret99.dns.nextdns.io"),
            rules = listOf(tgRule, chromeRule),
        )
        val monitor = AutoDnsMonitorState(
            running = true,
            listenerRegistered = true,
            backend = AutoDnsMonitorState.BACKEND_ATM_TASK_STACK,
            switchCount = 4,
        )
        val summary = AutoDnsPolicy.redactForDiagnostics(secretCfg, monitor)
        assertFalse(summary.contains("mysecret99"))
        assertFalse(summary.contains("telegram"))
        assertFalse(summary.contains("chrome"))
        assertTrue(summary.contains("nextdns_redacted"))
        assertTrue(summary.contains("rules=2"))
        assertTrue(summary.contains("on:"))
    }
}
