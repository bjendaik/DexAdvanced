package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class DexScaleControllerTest {
    @Test public void preservesAspectRatioForStandardAndUltrawideScreens() {
        List<DexScaleController.SizeOption> fhd16by9 = DexScaleController.sizeOptions(1920, 1080, "Default");
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 0 && o.height() == 0));
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 1600 && o.height() == 900));
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 2560 && o.height() == 1440));
        assertTrue(fhd16by9.stream().anyMatch(o -> o.width() == 3840 && o.height() == 2160));

        List<DexScaleController.SizeOption> ultrawide = DexScaleController.sizeOptions(3440, 1440, "Default");
        assertTrue(ultrawide.stream().anyMatch(o -> o.width() == 3440 && o.height() == 1440));
        assertTrue(ultrawide.stream().anyMatch(o -> o.width() == 2560 && o.height() == 1080));

        List<DexScaleController.SizeOption> explicit21by9 = DexScaleController.sizeOptionsForRatio(
                1920, 1080, DexScaleController.AspectRatio.RATIO_21_9, "Default");
        assertTrue(explicit21by9.stream().anyMatch(o -> o.width() == 3440 && o.height() == 1440));
        assertEquals(DexScaleController.AspectRatio.RATIO_21_9,
                DexScaleController.detectRatio(3440, 1440, 1920, 1080));
    }

    @Test public void generatesScaledDensityOptionsAroundBaseDpi() {
        List<DexScaleController.DensityOption> options = DexScaleController.densityOptions(213, "Default");
        assertEquals(0, options.get(0).density());
        assertTrue(options.stream().anyMatch(o -> o.density() == 160));
        assertTrue(options.stream().anyMatch(o -> o.density() == 320));
    }
}
