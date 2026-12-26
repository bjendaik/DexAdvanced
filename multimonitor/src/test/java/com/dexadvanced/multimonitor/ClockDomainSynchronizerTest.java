package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.*;

public class ClockDomainSynchronizerTest {

    @Test public void recalibratesAfterDev7SevenPointEightSecondSuspendJump() {
        var sync = new ClockDomainSynchronizer();
        // Initial calibration before suspend: boottime - monotonic = 8_326_712ms.
        var s0 = sync.normalize(68_548_082L, 76_874_800L); // delta = 8_326_718
        assertEquals(8_326_718L, sync.offsetMs());
        assertFalse(s0.orderingAmbiguous());

        // Phone sleeps ~7.78s -> subsequent logcat samples arrive with delta ~8_334_500ms!
        // First shifted sample flags ambiguity without corrupting epoch on a single delayed line.
        var s1 = sync.normalize(68_548_082L, 76_882_575L); // delta = 8_334_493 (+7775ms)
        assertTrue(s1.orderingAmbiguous());
        assertFalse(s1.recalibrated());

        // Second consistent post-resume sample confirms real clock discontinuity -> recalibrates!
        var s2 = sync.normalize(68_548_250L, 76_882_743L); // delta = 8_334_493 (+7775ms)
        assertTrue(s2.recalibrated());
        assertEquals(ClockDomainSynchronizer.CalibrationState.RECALIBRATED_DISCONTINUITY, sync.calibrationState());
        assertEquals(1L, sync.recalibrationCount());
        assertEquals(7_775L, sync.lastDriftMs());
        assertEquals(76_882_743L, s2.normalizedMs());
        assertFalse(s2.orderingAmbiguous());
    }

    @Test public void directRecalibrationOverridesStaleOffset() {
        var sync = new ClockDomainSynchronizer();
        assertTrue(sync.recalibrateDirect(5_000L));
        assertEquals(5_000L, sync.offsetMs());
        assertTrue(sync.recalibrateDirect(12_800L));
        assertEquals(12_800L, sync.offsetMs());
        assertEquals(7_800L, sync.lastDriftMs());
        assertEquals(1L, sync.recalibrationCount());
    }

    @Test public void singleDelayedLogLineDoesNotCorruptCalibration() {
        var sync = new ClockDomainSynchronizer();
        sync.normalize(1_000L, 6_005L);
        sync.normalize(1_050L, 6_055L);
        // One stale line delivered 8s late
        var stale = sync.normalize(1_100L, 14_105L);
        assertTrue(stale.orderingAmbiguous());
        assertFalse(stale.recalibrated());
        // Next normal line stays accurate in original epoch!
        var normal = sync.normalize(1_200L, 6_205L);
        assertEquals(5_005L, sync.offsetMs());
        assertFalse(normal.orderingAmbiguous());
    }
}
