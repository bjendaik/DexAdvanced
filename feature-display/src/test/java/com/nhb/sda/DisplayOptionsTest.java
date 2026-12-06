package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class DisplayOptionsTest {
    private final ModeSpec active = new ModeSpec(1920, 1080, 60);
    private final ModeSpec high = new ModeSpec(1920, 1080, 240);
    private final ModeSpec large = new ModeSpec(3440, 1440, 165);
    private final List<ModeSpec> modes = List.of(high, active, large);

    @Test public void autoKeepsCurrentResolution() {
        assertEquals(high, DisplayOptions.choose(modes, active, null, true));
    }

    @Test public void filtersRatesByActualResolution() {
        assertEquals(List.of(active, high), DisplayOptions.compatible(modes, 1920, 1080));
        assertEquals(List.of(large), DisplayOptions.compatible(modes, 3440, 1440));
        assertTrue(DisplayOptions.compatible(modes, 3840, 2160).isEmpty());
    }

    @Test public void savedModesAreAppliedOnlyWhenCompatible() {
        assertEquals(large, DisplayOptions.choose(modes, active, large, true));
        assertEquals(active, DisplayOptions.choose(modes, active, large, false));
        assertEquals(active, DisplayOptions.choose(List.of(active, high), active, large, true));
    }

    @Test public void preservesFractionalRefreshRateInProfile() {
        ModeSpec expected = new ModeSpec(3840, 2160, 59.94f);
        assertEquals(expected, ModeSpec.parse(expected.encode()));
        assertFalse(expected.near(new ModeSpec(3840, 2160, 60)));
    }

    @Test public void pickersFollowTheRestoredModeIncludingItsResolution() {
        assertEquals(large, DisplayOptions.pickerMode(modes, large, null));
        assertEquals(active, DisplayOptions.pickerMode(modes, active, null));
    }

    @Test public void pickersRetainAnAvailableDraftForTheSameScreenState() {
        assertEquals(high, DisplayOptions.pickerMode(modes, active, high));
        assertEquals(active, DisplayOptions.pickerMode(List.of(active, large), active, high));
    }

    @Test public void pickersAllowRoundingButDistinguishSixtyFromFiftyNinePointNinetyFour() {
        ModeSpec fractional = new ModeSpec(1920, 1080, 59.94f);
        assertEquals(fractional, DisplayOptions.pickerMode(
                List.of(active, fractional), new ModeSpec(1920, 1080, 59.941f), null));
        assertEquals(active, DisplayOptions.pickerMode(List.of(fractional, active), active, null));
    }

    @Test public void marksSixtyHzAsDefaultInRateLabel() {
        assertEquals("60 Hz (Mặc định)", DisplayOptions.rateLabel(60f, "Mặc định"));
        assertEquals("60 Hz", DisplayOptions.rateLabel(60f, ""));
        assertEquals("120 Hz", DisplayOptions.rateLabel(120f, "Mặc định"));
    }
}
