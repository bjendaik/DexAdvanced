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

    @Test public void phoneRatesFollowTheSamsungPanelResolution() {
        var fullHd = new ModeSpec(1080, 2340, 120);
        var quadHd = new ModeSpec(1440, 3120, 60);
        var quadHdHigh = new ModeSpec(1440, 3120, 80);
        var timings = List.of(fullHd, quadHd, quadHdHigh);
        var rates = DisplayOptions.compatible(timings, 1440, 3120);

        assertEquals(List.of(quadHd, quadHdHigh), rates);
        assertEquals(quadHdHigh, rates.get(DisplayOptions.ratePickerIndex(rates, fullHd, fullHd, true)));
        assertTrue(DisplayOptions.compatible(timings, 1080, 1920).isEmpty());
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

    @Test public void refreshRatePickerOpensBeforeModeDataIsAvailable() {
        var empty = List.<ModeSpec>of();
        assertEquals(-1, DisplayOptions.ratePickerIndex(empty, null, null, true));
        assertEquals(-1, DisplayOptions.ratePickerIndex(empty, null, null, false));
        assertEquals(-1, DisplayOptions.ratePickerIndex(empty, high, null, false));
        assertEquals(1, DisplayOptions.ratePickerIndex(modes, null, active, true));
        assertEquals(0, DisplayOptions.ratePickerIndex(modes, high, active, true));
        assertEquals(1, DisplayOptions.ratePickerIndex(modes, null, null, true));
    }

    @Test public void filtersRealPanelModesAtCurrentResolutionAndExternalSignalCeiling() {
        var active = new ModeSpec(1440, 3088, 60f);
        var panelModes = List.of(
                new AppPacingController.PanelMode(1, new ModeSpec(1080, 2316, 60f)),
                new AppPacingController.PanelMode(2, new ModeSpec(1080, 2316, 120f)),
                new AppPacingController.PanelMode(3, new ModeSpec(1440, 3088, 60f)),
                new AppPacingController.PanelMode(4, new ModeSpec(1440, 3088, 96f)),
                new AppPacingController.PanelMode(5, new ModeSpec(1440, 3088, 120f)),
                new AppPacingController.PanelMode(6, new ModeSpec(1440, 3088, 144f)));

        var on120HzMonitor = DisplayOptions.compatiblePanelModesForExternal(
                panelModes, active, new ModeSpec(2560, 1600, 120f));
        assertEquals(3, on120HzMonitor.size());
        assertEquals(60f, on120HzMonitor.get(0).timing().hz(), 0.1f);
        assertEquals(96f, on120HzMonitor.get(1).timing().hz(), 0.1f);
        assertEquals(120f, on120HzMonitor.get(2).timing().hz(), 0.1f);
        assertFalse(on120HzMonitor.stream().anyMatch(m -> m.timing().width() == 1080));

        var on60HzMonitor = DisplayOptions.compatiblePanelModesForExternal(
                panelModes, active, new ModeSpec(1920, 1080, 60f));
        assertEquals(1, on60HzMonitor.size());
        assertEquals(60f, on60HzMonitor.get(0).timing().hz(), 0.1f);
    }
}
