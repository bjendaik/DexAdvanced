package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class QualcommModeControllerTest {
    @Test public void rejectsAmbiguousAndDifferentFractionalTimings() {
        var sixty = new ModeSpec(1920, 1080, 60);
        var fractional = new ModeSpec(1920, 1080, 59.94f);
        var first = new QualcommModeController.Timing(0, sixty);
        var second = new QualcommModeController.Timing(1, fractional);
        assertEquals(first, QualcommModeController.uniqueMatch(List.of(first, second), sixty));
        assertEquals(second, QualcommModeController.uniqueMatch(List.of(first, second), fractional));
        assertNull(QualcommModeController.uniqueMatch(List.of(first,
                new QualcommModeController.Timing(2, sixty)), sixty));
    }

    @Test public void comparesTimingSetsIndependentlyOfComposerIndex() {
        var first = new QualcommModeController.Timing(0, new ModeSpec(1920, 1080, 60));
        var second = new QualcommModeController.Timing(1, new ModeSpec(2560, 1440, 120));
        assertEquals(QualcommModeController.signature(List.of(first, second)),
                QualcommModeController.signature(List.of(second, first)));
        assertNotEquals(QualcommModeController.signature(List.of(first)),
                QualcommModeController.signature(List.of(first, second)));
    }

    @Test public void resolvesDirectTimingOnlyWhenSignatureAndModeMatchUniquely() {
        var fhd60 = new QualcommModeController.Timing(0, new ModeSpec(1920, 1080, 60));
        var qhd120 = new QualcommModeController.Timing(1, new ModeSpec(2560, 1440, 120));
        var timings = List.of(fhd60, qhd120);
        String sig = QualcommModeController.signature(timings);
        assertEquals(qhd120, QualcommModeController.resolveMatchingTiming(timings, new ModeSpec(2560, 1440, 120), sig));
        assertNull(QualcommModeController.resolveMatchingTiming(timings, new ModeSpec(2560, 1440, 120), "wrong-sig"));
        assertNull(QualcommModeController.resolveMatchingTiming(timings, new ModeSpec(3840, 2160, 60), sig));
    }
}
