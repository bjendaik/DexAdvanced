package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class AppPacingControllerTest {
    @Test public void consecutiveWiredChangesRetainThePhonePolicyFromBeforeTheConnection() {
        var original = AppPacingController.forPanelMode(new AppPacingController.PanelMode(1, new ModeSpec(1080, 2340, 60)));
        var standalone = AppPacingController.forPanelMode(new AppPacingController.PanelMode(2, new ModeSpec(1440, 3120, 60)));
        var docked = AppPacingController.forPanelMode(new AppPacingController.PanelMode(3, new ModeSpec(1440, 3120, 120)));
        var before = AppPacingController.phoneChange(null, "phone:99", "99", original, standalone, 60, "");
        var first = AppPacingController.phoneChange(before, "phone:99", "99", standalone, docked, 120, "monitor");
        var second = AppPacingController.phoneChange(first, "phone:99", "99", docked, original, 60, "monitor");
        assertEquals("monitor", second.wiredDisplay());
        assertSame(before, second.beforeWired());
        assertEquals(standalone, second.beforeWired().applied());
        assertEquals(original, second.original());
        assertNull(AppPacingController.phoneChange(null, "phone:99", "99", original, docked, 120, "monitor").beforeWired());
    }

    @Test public void decodesPhonePolicyFromEarlierVersions() {
        var policy = new AppPacingController.Policy(2, List.of(
                Float.floatToIntBits(119.5f), Float.floatToIntBits(120.5f),
                Float.floatToIntBits(59.5f), Float.floatToIntBits(60.5f),
                Float.floatToIntBits(119.5f), Float.floatToIntBits(120.5f),
                Float.floatToIntBits(59.5f), Float.floatToIntBits(60.5f)));
        assertEquals(policy, AppPacingController.Policy.decode(policy.encode()));
    }
    @Test public void panelPolicyPinsOnlyTheChosenModeAndRate() {
        var mode = new AppPacingController.PanelMode(8, new ModeSpec(1440, 3120, 120));
        var policy = AppPacingController.forPanelMode(mode);
        assertEquals(8, policy.mode());
        for (int i = 0; i < policy.bounds().size(); i += 2) {
            assertEquals(119.5f, Float.intBitsToFloat(policy.bounds().get(i)), 0);
            assertEquals(120.5f, Float.intBitsToFloat(policy.bounds().get(i + 1)), 0);
        }
    }
}
