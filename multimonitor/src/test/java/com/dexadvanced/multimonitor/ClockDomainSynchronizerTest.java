package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.*;

public class ClockDomainSynchronizerTest {

    @Test public void recalibratesAfterDev7SevenPointEightSecondSuspendJumpAndBumpsEpoch() {
        var sync = new ClockDomainSynchronizer();
        // Initial calibration before suspend: boottime - monotonic = 8_326_712ms.
        var s0 = sync.normalize(68_548_082L, 76_874_800L); // delta = 8_326_718
        assertEquals(8_326_718L, sync.offsetMs());
        assertEquals(1L, s0.calibrationEpochId());
        assertFalse(s0.orderingAmbiguous());

        // Phone sleeps ~7.78s -> first shifted sample flags ambiguity without shifting epoch.
        var s1 = sync.normalize(68_548_082L, 76_882_575L); // delta = 8_334_493 (+7775ms)
        assertTrue(s1.orderingAmbiguous());
        assertFalse(s1.recalibrated());
        assertEquals(1L, s1.calibrationEpochId());

        // Second consistent post-resume sample confirms discontinuity -> recalibrates & bumps epoch!
        var s2 = sync.normalize(68_548_250L, 76_882_743L); // delta = 8_334_493 (+7775ms)
        assertTrue(s2.recalibrated());
        assertEquals(2L, s2.calibrationEpochId());
        assertEquals(2L, sync.epochId());
        assertEquals(ClockDomainSynchronizer.CalibrationState.RECALIBRATED_DISCONTINUITY, sync.calibrationState());
        assertEquals(1L, sync.recalibrationCount());
        assertEquals(7_775L, sync.lastDriftMs());
        assertEquals(76_882_743L, s2.normalizedMs());
        assertFalse(s2.orderingAmbiguous());

        // Cross-epoch delta MUST refuse silently comparing samples from different epochs.
        assertEquals(Long.MIN_VALUE, ClockDomainSynchronizer.safeDeltaMs(s0, s2));
        var s3 = sync.normalize(68_548_400L, 76_882_893L);
        assertEquals(150L, ClockDomainSynchronizer.safeDeltaMs(s2, s3));
        assertTrue(sync.formatStatus().contains("epoch=2"));
        assertTrue(sync.formatStatus().contains("uncertaintyMs="));
    }

    @Test public void directRecalibrationOverridesStaleOffsetAndUpdatesEpoch() {
        var sync = new ClockDomainSynchronizer();
        assertTrue(sync.recalibrateDirect(5_000L));
        assertEquals(1L, sync.epochId());
        assertEquals(5_000L, sync.offsetMs());
        assertTrue(sync.recalibrateDirect(12_800L));
        assertEquals(2L, sync.epochId());
        assertEquals(12_800L, sync.offsetMs());
        assertEquals(7_800L, sync.lastDriftMs());
        assertEquals(1L, sync.recalibrationCount());
    }

    @Test public void singleDelayedLogLineDoesNotCorruptCalibration() {
        var sync = new ClockDomainSynchronizer();
        sync.normalize(1_000L, 6_005L);
        sync.normalize(1_050L, 6_055L);
        var stale = sync.normalize(1_100L, 14_105L);
        assertTrue(stale.orderingAmbiguous());
        assertFalse(stale.recalibrated());
        var normal = sync.normalize(1_200L, 6_205L);
        assertEquals(5_005L, sync.offsetMs());
        assertEquals(1L, sync.epochId());
        assertFalse(normal.orderingAmbiguous());
    }
}
