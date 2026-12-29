package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class DexScaleControllerTest {
    private static DexScaleController.SizeOption findTier(
            List<DexScaleController.SizeOption> options, DexScaleController.ResolutionTier tier) {
        return options.stream().filter(o -> o.tier() == tier).findFirst().orElse(null);
    }

    @Test public void providesFourUnifiedTiersAcrossAllFiveRatios() {
        int[][] expected16_9 = {{1280, 720}, {1920, 1080}, {2560, 1440}, {3840, 2160}};
        int[][] expected16_10 = {{1280, 800}, {1920, 1200}, {2560, 1600}, {3840, 2400}};
        int[][] expected21_9 = {{1680, 720}, {2560, 1080}, {3440, 1440}, {5120, 2160}};
        int[][] expected32_9 = {{2560, 720}, {3840, 1080}, {5120, 1440}, {7680, 2160}};
        int[][] expected4_3 = {{960, 720}, {1440, 1080}, {1920, 1440}, {2880, 2160}};
        DexScaleController.AspectRatio[] ratios = {
                DexScaleController.AspectRatio.RATIO_16_9,
                DexScaleController.AspectRatio.RATIO_16_10,
                DexScaleController.AspectRatio.RATIO_21_9,
                DexScaleController.AspectRatio.RATIO_32_9,
                DexScaleController.AspectRatio.RATIO_4_3
        };
        int[][][] tables = {expected16_9, expected16_10, expected21_9, expected32_9, expected4_3};
        DexScaleController.ResolutionTier[] tiers = {
                DexScaleController.ResolutionTier.HD,
                DexScaleController.ResolutionTier.FHD,
                DexScaleController.ResolutionTier.QHD,
                DexScaleController.ResolutionTier.UHD
        };
        // Use an unusual native size (1280x1024, 5:4) so none of the 5 standard ratio presets collapse to (0,0).
        for (int r = 0; r < ratios.length; r++) {
            var opts = DexScaleController.sizeOptionsForRatio(1280, 1024, ratios[r], "Default");
            assertEquals(ratios[r].name(), 4, opts.size());
            for (int t = 0; t < tiers.length; t++) {
                var opt = findTier(opts, tiers[t]);
                assertNotNull(ratios[r] + " missing " + tiers[t], opt);
                assertEquals(ratios[r] + " " + tiers[t] + " w", tables[r][t][0], opt.width());
                assertEquals(ratios[r] + " " + tiers[t] + " h", tables[r][t][1], opt.height());
            }
        }
    }

    @Test public void preserves2KTierAcrossRatioSwitches() {
        var initW = 2560;
        var initH = 1440;
        var tier = DexScaleController.detectTier(2560, 1440, initW, initH);
        assertEquals(DexScaleController.ResolutionTier.QHD, tier);

        var r16_9 = DexScaleController.sizeOptionsForRatio(initW, initH, DexScaleController.AspectRatio.RATIO_16_9, "Default");
        int idx9 = DexScaleController.selectSizeIndex(r16_9, tier, 0, 0, initW, initH);
        assertEquals("2K · 2560 × 1440 (Default)", r16_9.get(idx9).label());
        assertEquals(0, r16_9.get(idx9).width());
        assertEquals(0, r16_9.get(idx9).height());

        var r16_10 = DexScaleController.sizeOptionsForRatio(initW, initH, DexScaleController.AspectRatio.RATIO_16_10, "Default");
        int idx10 = DexScaleController.selectSizeIndex(r16_10, tier, -1, -1, initW, initH);
        assertEquals(2560, r16_10.get(idx10).width());
        assertEquals(1600, r16_10.get(idx10).height());
        assertEquals(DexScaleController.ResolutionTier.QHD, r16_10.get(idx10).tier());

        var r21_9 = DexScaleController.sizeOptionsForRatio(initW, initH, DexScaleController.AspectRatio.RATIO_21_9, "Default");
        int idx21 = DexScaleController.selectSizeIndex(r21_9, tier, -1, -1, initW, initH);
        assertEquals(3440, r21_9.get(idx21).width());
        assertEquals(1440, r21_9.get(idx21).height());

        var r32_9 = DexScaleController.sizeOptionsForRatio(initW, initH, DexScaleController.AspectRatio.RATIO_32_9, "Default");
        int idx32 = DexScaleController.selectSizeIndex(r32_9, tier, -1, -1, initW, initH);
        assertEquals(5120, r32_9.get(idx32).width());
        assertEquals(1440, r32_9.get(idx32).height());
    }

    @Test public void preservesUnusual5By4NativeAndLegacyCustomSizes() {
        var native5by4 = DexScaleController.sizeOptionsForRatio(
                1280, 1024, DexScaleController.AspectRatio.DEFAULT, "Mặc định");
        assertTrue(native5by4.stream().anyMatch(o -> o.width() == 0 && o.height() == 0
                && o.tier() == DexScaleController.ResolutionTier.DEFAULT
                && o.label().equals("1280 × 1024 (Mặc định)")));
        assertEquals("5:4 (Mặc định)",
                DexScaleController.AspectRatio.DEFAULT.label("Mặc định", 1280, 1024));

        var legacyCustom = DexScaleController.sizeOptionsForRatio(
                2560, 1440, DexScaleController.AspectRatio.RATIO_16_9, "Default", 1600, 900);
        assertTrue(legacyCustom.stream().anyMatch(o -> o.width() == 1600 && o.height() == 900
                && o.tier() == DexScaleController.ResolutionTier.CUSTOM));
    }

    @Test public void usesFixed160DpiScaleFrom25To200PercentForAllResolutions() {
        assertEquals(40, DexScaleController.dpiForPercent(25));
        assertEquals(48, DexScaleController.dpiForPercent(30));
        assertEquals(64, DexScaleController.dpiForPercent(40));
        assertEquals(80, DexScaleController.dpiForPercent(50));
        assertEquals(96, DexScaleController.dpiForPercent(60));
        assertEquals(120, DexScaleController.dpiForPercent(75));
        assertEquals(136, DexScaleController.dpiForPercent(85));
        assertEquals(160, DexScaleController.dpiForPercent(100));
        assertEquals(184, DexScaleController.dpiForPercent(115));
        assertEquals(200, DexScaleController.dpiForPercent(125));
        assertEquals(240, DexScaleController.dpiForPercent(150));
        assertEquals(280, DexScaleController.dpiForPercent(175));
        assertEquals(320, DexScaleController.dpiForPercent(200));

        // Same 13 presets for HD and 4K (no 225%, 250%, 300%).
        var hd = DexScaleController.densityOptions(160, 1280, 720, 0, "Default");
        var uhd = DexScaleController.densityOptions(160, 3840, 2160, 0, "Default");
        assertEquals(13, hd.size());
        assertEquals(hd, uhd);
        assertTrue(hd.stream().noneMatch(o -> o.label().startsWith("225%")
                || o.label().startsWith("250%") || o.label().startsWith("300%")));
        assertTrue(hd.stream().anyMatch(o -> o.density() == 160 && o.isDefault()
                && o.label().equals("100% · 160 DPI (Default)")));
    }

    @Test public void distinguishes100PercentFromSamsungDefault213AndPreservesLegacyCustomDpi() {
        var options = DexScaleController.densityOptions(213, 2560, 1440, 0, "Mặc định");
        assertEquals(14, options.size());
        // 100% is strictly 160 DPI (density == 160, NOT sentinel 0).
        var hundred = options.get(DexScaleController.selectDensityIndex(options, 160));
        assertEquals(160, hundred.density());
        assertFalse(hundred.isDefault());
        assertEquals("100% · 160 DPI", hundred.label());

        // Samsung default 213 DPI uses sentinel 0 so Restore restores real 213 DPI.
        var samsungDef = options.get(DexScaleController.selectDensityIndex(options, 0));
        assertEquals(0, samsungDef.density());
        assertTrue(samsungDef.isDefault());
        assertEquals("133% · 213 DPI (Mặc định)", samsungDef.label());

        // Legacy custom DPI outside 25..200% (e.g. 428 DPI from older version) is kept unclamped.
        var withLegacy = DexScaleController.densityOptions(213, 2560, 1440, 428, "Mặc định");
        assertTrue(withLegacy.stream().anyMatch(o -> o.density() == 428
                && o.label().equals("268% · 428 DPI")));
        assertEquals(428, withLegacy.get(DexScaleController.selectDensityIndex(withLegacy, 428)).density());

        // target() allows 40 DPI without clamping up to 96, and restores exact 213 DPI when dpi == 0.
        var before = new DexScaleController.Info(2560, 1440, 2560, 1440, 213, 213);
        assertEquals(40, DexScaleController.target(before, 2560, 1440, 40).baseDpi());
        assertEquals(213, DexScaleController.target(before, 0, 0, 0).baseDpi());
        assertEquals(160, DexScaleController.target(before, 2560, 1440, 160).baseDpi());
    }

    @Test public void marksDefaultOnRightSideOfMatchingAspectRatio() {
        assertEquals("16:9 (Mặc định)", DexScaleController.AspectRatio.RATIO_16_9.label("Mặc định", 1920, 1080));
        assertEquals("21:9", DexScaleController.AspectRatio.RATIO_21_9.label("Mặc định", 1920, 1080));
        assertEquals("21:9 (Mặc định)", DexScaleController.AspectRatio.RATIO_21_9.label("Mặc định", 3440, 1440));
        assertEquals("3:2 (Mặc định)", DexScaleController.AspectRatio.DEFAULT.label("Mặc định", 1920, 1280));
        assertEquals(5, DexScaleController.ratioOptions(1920, 1080).size());
        assertEquals(6, DexScaleController.ratioOptions(1920, 1280).size());
    }
}
