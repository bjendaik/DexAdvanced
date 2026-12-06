package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class SamsungHighRefreshTest {
    @Test public void acceptsHigherResolutionOrFasterTiming() {
        var trial = new SamsungHighRefresh.Session("monitor", new ModeSpec(1920, 1080, 60));
        assertTrue(trial.improved(new ModeSpec(1920, 1080, 120)));
        assertFalse(trial.improved(new ModeSpec(1920, 1080, 60.000004f)));
        assertTrue(trial.improved(new ModeSpec(2560, 1440, 60)));
        assertTrue(trial.improved(new ModeSpec(3840, 2160, 30)));
        assertFalse(trial.improved(new ModeSpec(640, 480, 120)));
        assertFalse(trial.improved(new ModeSpec(2560, 1440, 0)));
        assertFalse(trial.improved(null));
    }
}
