package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class SystemRefreshPolicyTest {
    @Test public void normalizesUnsetAndFloatRefreshRates() {
        assertEquals(SystemRefreshPolicy.UNSET, SystemRefreshPolicy.normalizeSettingOutput(null));
        assertEquals(SystemRefreshPolicy.UNSET, SystemRefreshPolicy.normalizeSettingOutput("null\n"));
        assertEquals(SystemRefreshPolicy.UNSET, SystemRefreshPolicy.normalizeSettingOutput(""));
        assertEquals("2", SystemRefreshPolicy.normalizeSettingOutput(" 2 \n"));

        assertTrue(SystemRefreshPolicy.sameRate("120", 120f));
        assertTrue(SystemRefreshPolicy.sameRate("120.0", 120f));
        assertFalse(SystemRefreshPolicy.sameRate("60.0", 120f));
        assertFalse(SystemRefreshPolicy.sameRate(SystemRefreshPolicy.UNSET, 120f));
    }

    @Test public void detectsExternalUserOverrideWithoutFalsePositiveOnAdaptiveDrift() {
        var active = new SystemRefreshPolicy.Backup(
                SystemRefreshPolicy.UNSET, "120.0", "2", 120, "1");

        // Unchanged System settings -> safe for watchdog to re-assert SurfaceControl specs on Home/app switch
        assertFalse(SystemRefreshPolicy.changedExternally("120.0", "120", "1", active));

        // Foreign app or user lowered min_refresh_rate or switched to Standard 60 Hz -> must yield
        assertTrue(SystemRefreshPolicy.changedExternally("60.0", "120.0", "1", active));
        assertTrue(SystemRefreshPolicy.changedExternally("120.0", "60.0", "1", active));
        assertTrue(SystemRefreshPolicy.changedExternally("120.0", "120.0", "0", active));
    }

    @Test public void detectsSecureNamespaceOnOneUi9AndPreservesLegacyDefault() {
        String detected = SystemRefreshPolicy.detectSamsungModeNamespace((ns, key) -> {
            assertEquals(SystemRefreshPolicy.SAMSUNG_MODE, key);
            if (SystemRefreshPolicy.NS_SECURE.equals(ns)) return "0";
            return "null";
        });
        assertEquals(SystemRefreshPolicy.NS_SECURE, detected);

        String missing = SystemRefreshPolicy.detectSamsungModeNamespace((ns, key) -> "null");
        assertEquals("", missing);

        var legacyBackup = new SystemRefreshPolicy.Backup("60.0", "120.0", "2", 120, "1");
        assertEquals(SystemRefreshPolicy.NS_SYSTEM, legacyBackup.normalizedNamespace());

        var secureBackup = new SystemRefreshPolicy.Backup("60.0", "120.0", "0", 120, "1", SystemRefreshPolicy.NS_SECURE);
        assertEquals(SystemRefreshPolicy.NS_SECURE, secureBackup.normalizedNamespace());

        var invalidBackup = new SystemRefreshPolicy.Backup("60.0", "120.0", "0", 120, "1", "invalid");
        assertEquals(SystemRefreshPolicy.NS_SYSTEM, invalidBackup.normalizedNamespace());
    }
}
