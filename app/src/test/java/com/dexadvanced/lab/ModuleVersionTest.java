package com.dexadvanced.lab;

import org.junit.Test;

import static org.junit.Assert.*;

public class ModuleVersionTest {
    @Test public void comparesModuleVersionsIndependentlyOfAndroidBuild() {
        assertTrue(ModuleVersion.newer("1.0.0-rc.10", "1.0.0-rc2"));
        assertTrue(ModuleVersion.newer("1.0.0", "1.0.0-rc3"));
        assertFalse(ModuleVersion.newer("1.0.0+new", "1.0.0+old"));
        assertFalse(ModuleVersion.newer("1.0.0-beta9", "1.0.0-rc1"));
        assertFalse(ModuleVersion.newer("not-a-version", "1.0.0"));
    }

    @Test public void stableInstallCannotBeReplacedByPreviewWithoutOptIn() {
        assertFalse(ModuleVersion.permitsReplacement(ModuleReleaseState.STABLE, ModuleReleaseState.RC, false));
        assertTrue(ModuleVersion.permitsReplacement(ModuleReleaseState.STABLE, ModuleReleaseState.RC, true));
        assertTrue(ModuleVersion.permitsReplacement(ModuleReleaseState.RC, ModuleReleaseState.RC, false));
    }

    @Test public void ordersEveryReleaseStageWithinTheSameVersion() {
        var versions = new String[]{"1.0.0-dev99", "1.0.0-alpha99", "1.0.0-beta99", "1.0.0-rc99", "1.0.0"};
        for (int i = 1; i < versions.length; i++) {
            assertEquals(ModuleVersion.Order.NEWER, ModuleVersion.compare(versions[i], versions[i - 1]));
            assertEquals(ModuleVersion.Order.OLDER, ModuleVersion.compare(versions[i - 1], versions[i]));
        }
        assertEquals(ModuleVersion.Order.NEWER, ModuleVersion.compare("1.0.1-dev", "1.0.0"));
        assertEquals(ModuleVersion.Order.OLDER, ModuleVersion.compare("1.0.0-rc9", "1.0.0-rc10"));
    }

    @Test public void equalPrecedenceDoesNotCreateAnUpdateAndInvalidVersionsAreNotEqual() {
        assertEquals(ModuleVersion.Order.SAME, ModuleVersion.compare("1.0.0-rc.4+rebuilt", "1.0.0-rc4"));
        assertFalse(ModuleVersion.newer("1.0.0-rc.4+rebuilt", "1.0.0-rc4"));
        assertEquals(ModuleVersion.Order.INVALID, ModuleVersion.compare("unknown", "unknown"));
        assertEquals(ModuleVersion.Order.INVALID, ModuleVersion.compare("1.0.0", ""));
    }
}
