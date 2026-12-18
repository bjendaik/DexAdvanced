package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class DisplayProfileMigrationTest {
    @Test public void migratesLegacyProfilesAndCustomDefaultsSafely() {
        var highMode = new ModeSpec(1920, 1080, 144f);
        var standardMode = new ModeSpec(1920, 1080, 60f);

        // Legacy profile without explicit refreshMode migrates >60Hz to HIGH, <=60Hz to STANDARD.
        assertEquals(RefreshMode.HIGH, DisplayProfileManager.resolveRefreshMode("", highMode));
        assertEquals(RefreshMode.STANDARD, DisplayProfileManager.resolveRefreshMode(null, standardMode));
        assertEquals(RefreshMode.STANDARD, DisplayProfileManager.resolveRefreshMode("", null));

        // Explicit mode always wins over saved ModeSpec.
        assertEquals(RefreshMode.ADAPTIVE, DisplayProfileManager.resolveRefreshMode("ADAPTIVE", highMode));
        assertEquals(RefreshMode.CUSTOM, DisplayProfileManager.resolveRefreshMode("CUSTOM", standardMode));
        assertEquals(RefreshMode.STANDARD, DisplayProfileManager.resolveRefreshMode("STANDARD", highMode));

        // Custom Hz resolves from explicit value, else falls back to saved ModeSpec, else 120.
        assertEquals(165, DisplayProfileManager.resolveCustomHz(165, highMode));
        assertEquals(144, DisplayProfileManager.resolveCustomHz(-1, highMode));
        assertEquals(120, DisplayProfileManager.resolveCustomHz(-1, null));
    }

    @Test public void validatesBothLegacyAndUpgradedBackupEntries() {
        assertTrue(DisplayProfileManager.isSupportedBackupEntry("last_saved_display", "mon-1"));
        assertTrue(DisplayProfileManager.isSupportedBackupEntry("mon-1.name", "Odyssey G40B"));
        assertTrue(DisplayProfileManager.isSupportedBackupEntry("mon-1.mode", "1920x1080@144.0"));
        assertTrue(DisplayProfileManager.isSupportedBackupEntry("mon-1.brightness", 80));
        assertTrue(DisplayProfileManager.isSupportedBackupEntry("mon-1.auto", true));
        assertTrue(DisplayProfileManager.isSupportedBackupEntry("mon-1.refreshMode", "ADAPTIVE"));
        assertTrue(DisplayProfileManager.isSupportedBackupEntry("mon-1.customHz", 165));

        assertFalse(DisplayProfileManager.isSupportedBackupEntry("mon-1.refreshMode", "UNKNOWN_MODE"));
        assertFalse(DisplayProfileManager.isSupportedBackupEntry("mon-1.customHz", 300));
        assertFalse(DisplayProfileManager.isSupportedBackupEntry("mon-1.customHz", 30));
        assertFalse(DisplayProfileManager.isSupportedBackupEntry("mon-1.unknown", "foo"));
    }
}
