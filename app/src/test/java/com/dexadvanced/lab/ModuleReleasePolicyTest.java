package com.dexadvanced.lab;

import org.junit.Test;

import static org.junit.Assert.*;

public class ModuleReleasePolicyTest {
    @Test public void unreleasedModulesStayHiddenUnlessOptedInOrInstalled() {
        for (var state : ModuleReleaseState.values()) {
            assertTrue(state.visible(true, false));
            assertTrue(state.visible(false, true));
            assertEquals(state == ModuleReleaseState.STABLE, state.visible(false, false));
        }
    }

    @Test public void activationUsesSevenConsecutiveTapsAndResets() {
        var taps = new ExperimentalTaps();
        for (int i = 0; i < 6; i++) assertFalse(taps.tap(i * 100));
        assertFalse(taps.tap(3000));
        for (int i = 1; i < 6; i++) assertFalse(taps.tap(3000 + i * 100));
        assertTrue(taps.tap(3600));
        for (int i = 1; i < 7; i++) assertFalse(taps.tap(3600 + i * 100));
        assertTrue(taps.tap(4300));
    }
}
