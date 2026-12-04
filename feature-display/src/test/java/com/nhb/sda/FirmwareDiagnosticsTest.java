package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class FirmwareDiagnosticsTest {
    @Test public void onlyDecodesPhysicalLocalAddresses() {
        assertEquals("4630946315032985731", DisplayDetectionManager.physicalFromUniqueId("local:4630946315032985731"));
        assertEquals("18446744073709551615", DisplayDetectionManager.physicalFromUniqueId("local:-1"));
        assertEquals("", DisplayDetectionManager.physicalFromUniqueId("virtual:61"));
        assertEquals("", DisplayDetectionManager.physicalFromUniqueId("61"));
        assertEquals("", DisplayDetectionManager.physicalFromUniqueId("local:18446744073709551616"));
    }

    @Test public void distinguishesUnsetPreferenceAndUnconfirmedDex() {
        assertTrue(new ModeSpec(-1, -1, 0).isDefaultSentinel());
        assertFalse(new ModeSpec(1920, 1080, 60).isDefaultSentinel());
        assertTrue(new WiredDexController.Status(4, 102, "").dual());
        assertFalse(new WiredDexController.Status(4, 101, "").dual());
        assertFalse(new WiredDexController.Status(-1, -1, "Không đọc được").dual());
    }

    @Test public void brightnessRequiresIdentifiedWiredExternalDisplay() {
        String externalPhysical = "4613343051347587589";
        assertTrue(BrightnessController.supportsTarget(63, DisplayDetectionManager.EXTERNAL, externalPhysical, "monitor"));
        assertFalse(BrightnessController.supportsTarget(0, DisplayDetectionManager.EXTERNAL, externalPhysical, "monitor"));
        assertFalse(BrightnessController.supportsTarget(63, DisplayDetectionManager.WIFI, externalPhysical, "monitor"));
        assertFalse(BrightnessController.supportsTarget(63, DisplayDetectionManager.EXTERNAL, "", "monitor"));
        assertFalse(BrightnessController.supportsTarget(63, DisplayDetectionManager.EXTERNAL, externalPhysical, ""));
    }
}
