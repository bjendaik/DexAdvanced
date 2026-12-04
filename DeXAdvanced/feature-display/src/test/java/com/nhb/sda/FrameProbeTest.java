package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class FrameProbeTest {
    @Test public void measuresOneHundredDrawsPerSecondFromTimestamps() {
        var probe = new FrameProbe.Sample();
        for (int i = 0; i < 100; i++) assertTrue(Double.isNaN(probe.onDraw(i * 10_000_000L)));
        assertEquals(100, probe.onDraw(1_000_000_000L), .001);
    }

    @Test public void excludesTimeSpentSuspended() {
        var probe = new FrameProbe.Sample();
        probe.onDraw(0);
        probe.onDraw(10_000_000L);
        assertTrue(Double.isNaN(probe.onDraw(4_000_000_000L)));
        for (int i = 1; i < 50; i++) probe.onDraw(4_000_000_000L + i * 20_000_000L);
        assertEquals(50, probe.onDraw(5_000_000_000L), .001);
    }
}
