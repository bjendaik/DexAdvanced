package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class RenderRateCapabilityTest {
    private static final ModeSpec PHONE_ACTIVE = new ModeSpec(1440, 3120, 120f);
    private static final List<AppPacingController.PanelMode> PHONE_MODES = List.of(
            new AppPacingController.PanelMode(1, new ModeSpec(1440, 3120, 60f)),
            new AppPacingController.PanelMode(2, new ModeSpec(1440, 3120, 120f))
    );

    @Test public void customSupportsRatesAbove120HzViaExternalPacesetter() {
        var ext144 = new ModeSpec(2560, 1440, 144f);
        var plan = RenderRateCapability.resolveCustomTarget(
                144, ext144, List.of(new ModeSpec(2560, 1440, 60f), ext144),
                true, true, PHONE_ACTIVE, PHONE_MODES, true,
                SurfaceFlingerController.PacesetterOwnership.IDLE);

        assertTrue(plan.exactSupported());
        assertEquals(RenderRateCapability.Route.EXTERNAL_PACESETTER, plan.route());
        assertEquals(144, plan.appliedHz());
    }

    @Test public void customUsesPhonePanelFor60Or120WithoutChangingSignal() {
        var ext144 = new ModeSpec(2560, 1440, 144f);
        var plan = RenderRateCapability.resolveCustomTarget(
                60, ext144, List.of(ext144),
                true, true, PHONE_ACTIVE, PHONE_MODES, true,
                SurfaceFlingerController.PacesetterOwnership.OWNED);

        assertTrue(plan.exactSupported());
        assertEquals(RenderRateCapability.Route.PHONE_PANEL_MODE, plan.route());
        assertEquals(60, plan.appliedHz());
    }

    @Test public void customRejectsAutoPhysicalSwitchForHigherMonitorRateAndSuggestsNearest() {
        var ext120 = new ModeSpec(1920, 1080, 120f);
        var ext240 = new ModeSpec(1920, 1080, 240f);
        var plan = RenderRateCapability.resolveCustomTarget(
                240, ext120, List.of(new ModeSpec(1920, 1080, 60f), ext120, ext240),
                true, true, PHONE_ACTIVE, PHONE_MODES, true,
                SurfaceFlingerController.PacesetterOwnership.IDLE);

        assertFalse(plan.exactSupported());
        assertEquals(RenderRateCapability.Route.NONE, plan.route());
        assertEquals(120, plan.nearestSupportedHz());
        assertEquals(ext240, plan.physicalCandidate());
        assertEquals("NEEDS_PHYSICAL_MODE", plan.reasonCode());
    }

    @Test public void customFlagsNonDivisorIntermediateRateForRuntimeProbeWithFallback() {
        var ext144 = new ModeSpec(1920, 1080, 144f);
        var plan = RenderRateCapability.resolveCustomTarget(
                90, ext144, List.of(ext144),
                true, true, PHONE_ACTIVE, PHONE_MODES, true,
                SurfaceFlingerController.PacesetterOwnership.IDLE);

        assertFalse(plan.exactSupported());
        assertTrue(plan.requiresProbe());
        assertEquals(RenderRateCapability.Route.PHONE_PANEL_RENDER_CAP, plan.route());
        assertEquals(120, plan.nearestSupportedHz());
    }

    @Test public void adaptiveRequiresVerifiedExternalPacesetterAndPhone60Hz() {
        var ext144 = new ModeSpec(2560, 1440, 144f);
        var supported = RenderRateCapability.assessAdaptive(
                144, ext144, true, true, PHONE_ACTIVE, PHONE_MODES, true,
                SurfaceFlingerController.PacesetterOwnership.IDLE);
        assertTrue(supported.supported());
        assertTrue(supported.useExternalForHigh());
        assertTrue(supported.usePhoneForIdle());
        assertEquals(144, supported.highHz());
        assertEquals(60, supported.idleHz());

        var noPacesetter = RenderRateCapability.assessAdaptive(
                144, ext144, false, true, PHONE_ACTIVE, PHONE_MODES, true,
                SurfaceFlingerController.PacesetterOwnership.UNSUPPORTED);
        assertFalse(noPacesetter.supported());
        assertEquals("NO_EXTERNAL_PACESETTER", noPacesetter.reasonCode());

        var conflict = RenderRateCapability.assessAdaptive(
                144, ext144, true, true, PHONE_ACTIVE, PHONE_MODES, true,
                SurfaceFlingerController.PacesetterOwnership.CONFLICT);
        assertFalse(conflict.supported());
        assertEquals("FOREIGN_CONFLICT", conflict.reasonCode());
    }
}
