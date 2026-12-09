package com.dexadvanced.shizuku;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class WiredDisplayRecoveryTest {
    @Test public void recoveryOnlyMatchesTheOriginalWiredDisplay() {
        var target = new WiredDisplayRecovery.Target(38, "local:4613343051347587589");

        assertTrue(target.matches(38, 2, "local:4613343051347587589"));
        assertFalse(target.matches(38, 2, "local:4630946315032985731"));
        assertFalse(target.matches(40, 2, "local:4613343051347587589"));
        assertFalse(target.matches(38, 3, "local:4613343051347587589"));
        assertFalse(target.matches(0, 1, "local:4613343051347587589"));
    }

    @Test public void recoveryCannotTargetThePhoneOrWirelessDisplay() {
        assertThrows(IllegalArgumentException.class,
                () -> new WiredDisplayRecovery.Target(0, "local:4630946315032985731"));
        assertThrows(IllegalArgumentException.class,
                () -> new WiredDisplayRecovery.Target(40, "wifi:desktop:00:11:22:33:44:55"));
    }
}
