package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AdaptiveControlVisibilityTest {
    @Test public void visibleWhenWiredExternalAndHighRefreshVerified() {
        assertTrue(DisplayPanel.shouldShowAdaptiveControl(
                true, false, false, false,
                DisplayDetectionManager.EXTERNAL, true,
                true, true, "ON", true));
        assertTrue(DisplayPanel.shouldShowAdaptiveControl(
                true, false, false, false,
                DisplayDetectionManager.EXTERNAL, true,
                true, false, "UNKNOWN", false));
        assertTrue(DisplayPanel.shouldShowAdaptiveControl(
                true, false, false, false,
                DisplayDetectionManager.EXTERNAL, true,
                false, false, "ON", false));
        assertTrue(DisplayPanel.shouldShowAdaptiveControl(
                true, false, false, false,
                DisplayDetectionManager.EXTERNAL, true,
                false, false, "OFF", true));
    }

    @Test public void hiddenForNonWiredOrHighRefreshOffOrMissingDisplay() {
        // High Refresh OFF everywhere
        assertFalse(DisplayPanel.shouldShowAdaptiveControl(
                true, false, false, false,
                DisplayDetectionManager.EXTERNAL, true,
                false, false, "OFF", false));
        // Phone display selected
        assertFalse(DisplayPanel.shouldShowAdaptiveControl(
                true, false, false, true,
                DisplayDetectionManager.INTERNAL, false,
                true, true, "ON", true));
        // Wireless DeX / WIFI
        assertFalse(DisplayPanel.shouldShowAdaptiveControl(
                true, false, false, false,
                DisplayDetectionManager.WIFI, false,
                true, true, "ON", true));
        // DeX Web / virtual display
        assertFalse(DisplayPanel.shouldShowAdaptiveControl(
                true, true, false, false,
                DisplayDetectionManager.EXTERNAL, true,
                true, true, "ON", true));
        // Internal DeX display
        assertFalse(DisplayPanel.shouldShowAdaptiveControl(
                true, false, true, false,
                DisplayDetectionManager.EXTERNAL, true,
                true, true, "ON", true));
        // No wired display selected
        assertFalse(DisplayPanel.shouldShowAdaptiveControl(
                false, false, false, false,
                DisplayDetectionManager.EXTERNAL, true,
                true, true, "ON", true));
    }
}
