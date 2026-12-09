package com.nhb.sda;

import org.junit.Test;

import static org.junit.Assert.*;
import static com.nhb.sda.DexScaleController.AspectRatio;

public final class PhoneScaleOptionsTest {
    private static final DexScaleController.Info PHONE = new DexScaleController.Info(1080, 2340, 1080, 2340, 450, 450);

    @Test public void portraitPresetsFitThePhoneAndOfferAnEditableAspectRatio() {
        assertTrue(PhoneScaleOptions.ratios(PHONE).contains(AspectRatio.RATIO_16_9));
        assertEquals("9:16", PhoneScaleOptions.label(PHONE, AspectRatio.RATIO_16_9, "Default"));
        assertTrue(PhoneScaleOptions.sizes(PHONE, AspectRatio.DEFAULT, "Default").stream()
                .anyMatch(option -> option.width() == 720 && option.height() == 1560));
        for (var ratio : PhoneScaleOptions.ratios(PHONE)) {
            var sizes = PhoneScaleOptions.sizes(PHONE, ratio, "Default");
            assertFalse(sizes.isEmpty());
            for (var size : sizes) {
                assertTrue(size.width() <= PHONE.initWidth());
                assertTrue(size.height() <= PHONE.initHeight());
                assertTrue(size.width() < size.height() || size.width() == 0 && size.height() == 0);
            }
        }
    }

    @Test public void smallResolutionOffersADensityThatKeepsControlsUsable() {
        var options = PhoneScaleOptions.densities(PHONE, 720, 1560, 450, "Default");
        assertTrue(options.stream().allMatch(option -> option.density() > 0 && option.density() <= 360));
        int index = PhoneScaleOptions.densityIndex(options, 450, PHONE.initDpi());
        assertEquals(360, options.get(index).density());
        PhoneScaleController.validate(new PhoneScaleController.Config(720, 1560, 360), PHONE);
    }

    @Test public void backupPreservesExistingOverridesAndCanRecognizeDefaultScale() {
        var overridden = new DexScaleController.Info(1080, 2340, 720, 1560, 450, 350);
        var config = PhoneScaleController.backup(overridden);
        assertEquals(new PhoneScaleController.Config(720, 1560, 350), config);
        assertTrue(config.matches(overridden));
        assertFalse(config.matches(PHONE));
        assertTrue(PhoneScaleController.backup(PHONE).isDefault());
    }
}
