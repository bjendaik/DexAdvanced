package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class DexScaleControllerTest {
    @Test public void preservesAspectRatioForStandardAndUltrawideScreens() {
        List<DexScaleController.SizeOption> fhd16by9 = DexScaleController.sizeOptions(1920, 1080, "Default");
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 1600 && o.height() == 900));
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 0 && o.height() == 0 && o.label().equals("FHD · 1920 × 1080 (Default)")));
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 2560 && o.height() == 1440));
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 3840 && o.height() == 2160));
        assertEquals(4, fhd16by9.size());

        List<DexScaleController.SizeOption> ultrawide = DexScaleController.sizeOptions(3440, 1440, "Default");
        assertTrue(ultrawide.stream().anyMatch(o -> o.width() == 0 && o.height() == 0 && o.label().equals("UWQHD · 3440 × 1440 (Default)")));
        assertTrue(ultrawide.stream().anyMatch(o -> o.width() == 2560 && o.height() == 1080));

        List<DexScaleController.SizeOption> explicit21by9 = DexScaleController.sizeOptionsForRatio(
                1920, 1080, DexScaleController.AspectRatio.RATIO_21_9, "Default");
        assertTrue(explicit21by9.stream().anyMatch(o -> o.width() == 3440 && o.height() == 1440));
        assertFalse(explicit21by9.stream().anyMatch(o -> o.label().contains("Default")));
        assertEquals(DexScaleController.AspectRatio.RATIO_21_9,
                DexScaleController.detectRatio(3440, 1440, 1920, 1080));
    }

    @Test public void generatesScaledDensityOptionsAroundBaseDpi() {
        List<DexScaleController.DensityOption> options = DexScaleController.densityOptions(213, "Default");
        assertTrue(options.stream().anyMatch(o -> o.density() == 0 && o.label().equals("100% · 213 DPI (Default)")));
        assertTrue(options.stream().anyMatch(o -> o.density() == 160));
        assertTrue(options.stream().anyMatch(o -> o.density() == 320));
        assertTrue(options.stream().anyMatch(o -> o.density() == 428));

        List<DexScaleController.DensityOption> qhdOptions = DexScaleController.densityOptions(213, 2560, 1440, 284, "Default");
        assertTrue(qhdOptions.stream().anyMatch(o -> o.density() == 480));
        assertTrue(qhdOptions.stream().anyMatch(o -> o.density() == 640));
        assertTrue(qhdOptions.stream().anyMatch(o -> o.density() == 284));
        assertEquals(284, qhdOptions.get(DexScaleController.selectDensityIndex(qhdOptions, 284)).density());
        // Unmatched DPI must fall back to 100% (density == 0), never index 0 (75%).
        assertEquals(0, qhdOptions.get(DexScaleController.selectDensityIndex(qhdOptions, 999)).density());

        List<DexScaleController.DensityOption> custom160 = DexScaleController.densityOptions(240, 1920, 1080, 160, "Default");
        assertTrue(custom160.stream().anyMatch(o -> o.density() == 160 && o.label().equals("67% · 160 DPI")));
    }

    @Test public void marksDefaultOnRightSideOfMatchingAspectRatio() {
        assertEquals("16:9 (Mặc định)", DexScaleController.AspectRatio.RATIO_16_9.label("Mặc định", 1920, 1080));
        assertEquals("21:9", DexScaleController.AspectRatio.RATIO_21_9.label("Mặc định", 1920, 1080));
        assertEquals("21:9 (Mặc định)", DexScaleController.AspectRatio.RATIO_21_9.label("Mặc định", 3440, 1440));
        assertEquals("3:2 (Mặc định)", DexScaleController.AspectRatio.DEFAULT.label("Mặc định", 1920, 1280));
        assertEquals(5, DexScaleController.ratioOptions(1920, 1080).size());
        assertEquals(6, DexScaleController.ratioOptions(1920, 1280).size());
    }

    @Test public void rejectsUnverifiedDpiInsteadOfFallingBackTo213() {
        var missingInitDpi = new DexScaleController.Info(1920, 1080, 1920, 1080, 0, 228);
        assertFalse(missingInitDpi.valid());
        assertFalse(missingInitDpi.isDefaultDpi());
        assertFalse(missingInitDpi.isSystemDefault());

        var scaled107 = new DexScaleController.Info(1920, 1080, 1920, 1080, 213, 228);
        assertTrue(scaled107.valid());
        assertFalse(scaled107.isDefaultDpi());
        assertFalse(scaled107.isSystemDefault());
        assertTrue(scaled107.customDpi());

        var default100 = new DexScaleController.Info(1920, 1080, 1920, 1080, 213, 213);
        assertTrue(default100.valid());
        assertTrue(default100.isDefaultDpi());
        assertTrue(default100.isSystemDefault());
        assertFalse(default100.customDpi());

        assertTrue(DexScaleController.densityOptions(0, 1920, 1080, 0, "Default").isEmpty());
    }
}
