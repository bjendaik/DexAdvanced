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
}
