package com.nhb.sda;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class PhysicalModeMatcherTest {

    private static final List<ModeSpec> QHD_MONITOR = List.of(
            new ModeSpec(2560, 1440, 60f),
            new ModeSpec(2560, 1440, 75f),
            new ModeSpec(2560, 1440, 100f),
            new ModeSpec(1920, 1080, 50f),
            new ModeSpec(1920, 1080, 60f),
            new ModeSpec(1920, 1080, 120f),
            new ModeSpec(1280, 720, 50f),
            new ModeSpec(1280, 720, 60f)
    );

    private static final List<ModeSpec> FHD_MONITOR = List.of(
            new ModeSpec(1920, 1080, 50f),
            new ModeSpec(1920, 1080, 60f),
            new ModeSpec(1920, 1080, 120f),
            new ModeSpec(1280, 720, 50f),
            new ModeSpec(1280, 720, 60f)
    );

    @Test
    public void tableCase1_qhdToFhd16x9_matchesExactPhysical() {
        var match = PhysicalModeMatcher.resolve(1920, 1080, 2560, 1440, 2560, 1440, QHD_MONITOR);
        assertEquals(PhysicalModeMatcher.MatchKind.EXACT, match.kind());
        assertEquals(1920, match.physicalWidth());
        assertEquals(1080, match.physicalHeight());
        assertTrue(match.matchesLogical(1920, 1080));
    }

    @Test
    public void tableCase2_qhdToQhd16x9_matchesExactPhysical() {
        var match = PhysicalModeMatcher.resolve(2560, 1440, 2560, 1440, 2560, 1440, QHD_MONITOR);
        assertEquals(PhysicalModeMatcher.MatchKind.EXACT, match.kind());
        assertEquals(2560, match.physicalWidth());
        assertEquals(1440, match.physicalHeight());
    }

    @Test
    public void tableCase3_qhdToQhd16x10_matchesSameTierQhd16x9() {
        var match = PhysicalModeMatcher.resolve(2560, 1600, 2560, 1440, 2560, 1440, QHD_MONITOR);
        assertEquals(PhysicalModeMatcher.MatchKind.SAME_TIER, match.kind());
        assertEquals(2560, match.physicalWidth());
        assertEquals(1440, match.physicalHeight());
    }

    @Test
    public void tableCase4_qhdToFhd16x10_matchesSameTierFhd16x9() {
        var match = PhysicalModeMatcher.resolve(1920, 1200, 2560, 1440, 2560, 1440, QHD_MONITOR);
        assertEquals(PhysicalModeMatcher.MatchKind.SAME_TIER, match.kind());
        assertEquals(1920, match.physicalWidth());
        assertEquals(1080, match.physicalHeight());
    }

    @Test
    public void tableCase5_fhdMonitorToQhd16x9_keepsCurrentFhd() {
        var match = PhysicalModeMatcher.resolve(2560, 1440, 1920, 1080, 1920, 1080, FHD_MONITOR);
        assertEquals(PhysicalModeMatcher.MatchKind.FALLBACK_CURRENT, match.kind());
        assertEquals(1920, match.physicalWidth());
        assertEquals(1080, match.physicalHeight());
    }

    @Test
    public void tableCase6_fhdMonitorTo4k16x9_keepsCurrentFhd() {
        var match = PhysicalModeMatcher.resolve(3840, 2160, 1920, 1080, 1920, 1080, FHD_MONITOR);
        assertEquals(PhysicalModeMatcher.MatchKind.FALLBACK_CURRENT, match.kind());
        assertEquals(1920, match.physicalWidth());
        assertEquals(1080, match.physicalHeight());
    }

    @Test
    public void tableCase7_fhdMonitorToHd16x9_matchesExactHd() {
        var match = PhysicalModeMatcher.resolve(1280, 720, 1920, 1080, 1920, 1080, FHD_MONITOR);
        assertEquals(PhysicalModeMatcher.MatchKind.EXACT, match.kind());
        assertEquals(1280, match.physicalWidth());
        assertEquals(720, match.physicalHeight());
    }

    @Test
    public void ratesForPhysical_andChooseRate_prefers60HzWhenPreviousHzMissing() {
        List<ModeSpec> fhdRates = PhysicalModeMatcher.ratesForPhysical(QHD_MONITOR, 1920, 1080);
        assertEquals(3, fhdRates.size());

        ModeSpec chosen = PhysicalModeMatcher.chooseRate(
                fhdRates, new ModeSpec(2560, 1440, 100f), new ModeSpec(2560, 1440, 100f));
        assertNotNull(chosen);
        assertEquals(60f, chosen.hz(), 0.01f);
        assertEquals(1920, chosen.width());
        assertEquals(1080, chosen.height());
    }

    @Test
    public void chooseRate_preservesCompatibleHzAndHandlesNtscTolerance() {
        List<ModeSpec> ntscRates = List.of(
                new ModeSpec(1920, 1080, 50f),
                new ModeSpec(1920, 1080, 59.94f),
                new ModeSpec(1920, 1080, 120f)
        );
        ModeSpec preserved120 = PhysicalModeMatcher.chooseRate(
                ntscRates, new ModeSpec(2560, 1440, 120f), new ModeSpec(2560, 1440, 60f));
        assertNotNull(preserved120);
        assertEquals(120f, preserved120.hz(), 0.01f);

        ModeSpec fallbackNtsc60 = PhysicalModeMatcher.chooseRate(
                ntscRates, new ModeSpec(2560, 1440, 100f), new ModeSpec(2560, 1440, 100f));
        assertNotNull(fallbackNtsc60);
        assertEquals(59.94f, fallbackNtsc60.hz(), 0.01f);
    }

    @Test
    public void chooseRate_fallsBackToFirstRateWhenNeitherPreferredNor60Exists() {
        List<ModeSpec> rates = List.of(
                new ModeSpec(1920, 1080, 30f),
                new ModeSpec(1920, 1080, 50f)
        );
        ModeSpec picked = PhysicalModeMatcher.chooseRate(rates, new ModeSpec(2560, 1440, 100f), null);
        assertNotNull(picked);
        assertEquals(30f, picked.hz(), 0.01f);
        assertNull(PhysicalModeMatcher.chooseRate(List.of(), null, null));
    }

    @Test
    public void resolveLogicalSize_handlesNativeZeroAndCustom() {
        assertArrayEquals(new int[]{2560, 1440},
                PhysicalModeMatcher.resolveLogicalSize(0, 0, 1920, 1080, 2560, 1440));
        assertArrayEquals(new int[]{1920, 1080},
                PhysicalModeMatcher.resolveLogicalSize(0, 0, 1920, 1080, 0, 0));
        assertArrayEquals(new int[]{3440, 1440},
                PhysicalModeMatcher.resolveLogicalSize(3440, 1440, 2560, 1440, 2560, 1440));
    }

    @Test
    public void tierForDimensions_coversUltrawideAndEmptyModesFallback() {
        assertEquals(DexScaleController.ResolutionTier.HD, PhysicalModeMatcher.tierForDimensions(2560, 720));
        assertEquals(DexScaleController.ResolutionTier.FHD, PhysicalModeMatcher.tierForDimensions(3840, 1080));
        assertEquals(DexScaleController.ResolutionTier.QHD, PhysicalModeMatcher.tierForDimensions(3440, 1440));
        assertEquals(DexScaleController.ResolutionTier.QHD, PhysicalModeMatcher.tierForDimensions(5120, 1440));
        assertEquals(DexScaleController.ResolutionTier.UHD, PhysicalModeMatcher.tierForDimensions(3840, 2400));

        var empty = PhysicalModeMatcher.resolve(1920, 1080, 2560, 1440, 2560, 1440, List.of());
        assertEquals(PhysicalModeMatcher.MatchKind.FALLBACK_CURRENT, empty.kind());
        assertEquals(2560, empty.physicalWidth());
        assertEquals(1440, empty.physicalHeight());
    }
}
