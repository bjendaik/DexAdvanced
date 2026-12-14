package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class DisplayCapabilityTest {
    @Test public void classifiesCapabilitiesWithoutModelHardcoding() {
        assertEquals(DisplayCapability.Level.FULL, DisplayCapability.classify(
                false, true, true, true, true, SurfaceFlingerController.PacesetterOwnership.IDLE));

        assertEquals(DisplayCapability.Level.FULL, DisplayCapability.classify(
                true, false, false, true, true, SurfaceFlingerController.PacesetterOwnership.OWNED));

        assertEquals(DisplayCapability.Level.PARTIAL, DisplayCapability.classify(
                false, false, false, true, true, SurfaceFlingerController.PacesetterOwnership.IDLE));

        // Note20 Ultra / SM-N986U1 Android 13 One UI 5.1: missing Samsung API, Qualcomm HAL, and External Pacesetter.
        assertEquals(DisplayCapability.Level.LIMITED, DisplayCapability.classify(
                false, false, false, false, true, SurfaceFlingerController.PacesetterOwnership.UNSUPPORTED));

        assertEquals(DisplayCapability.Level.UNSUPPORTED, DisplayCapability.classify(
                false, false, false, false, false, SurfaceFlingerController.PacesetterOwnership.UNSUPPORTED));

        // Foreign app owns forcedPacesetterDisplayId -> never overwrite.
        assertEquals(DisplayCapability.Level.UNSUPPORTED, DisplayCapability.classify(
                false, true, true, true, true, SurfaceFlingerController.PacesetterOwnership.CONFLICT));
    }

    @Test public void distinguishesSurfaceFlingerOwnershipStates() {
        assertEquals(SurfaceFlingerController.PacesetterOwnership.UNKNOWN,
                SurfaceFlingerController.classifyOwnership("", "461"));
        assertEquals(SurfaceFlingerController.PacesetterOwnership.UNSUPPORTED,
                SurfaceFlingerController.classifyOwnership("Display 0 activeMode=1920x1080@120Hz\n", "461"));
        assertEquals(SurfaceFlingerController.PacesetterOwnership.IDLE,
                SurfaceFlingerController.classifyOwnership("Scheduler:\n  forcedPacesetterDisplayId=nullopt\n", "461"));
        assertEquals(SurfaceFlingerController.PacesetterOwnership.OWNED,
                SurfaceFlingerController.classifyOwnership("Scheduler:\n  forcedPacesetterDisplayId=461\n", "461"));
        assertEquals(SurfaceFlingerController.PacesetterOwnership.CONFLICT,
                SurfaceFlingerController.classifyOwnership("Scheduler:\n  forcedPacesetterDisplayId=999\n", "461"));
    }

    @Test public void autoApplySupportsLegacyWithoutSamsungSessionWhilePreservingS24UltraSafety() {
        // Legacy One UI 5.1 without External Pacesetter / Samsung session: allowed when DeX active.
        assertTrue(DisplayCapability.canAutoApplyExternal(
                true, true, false, false, "monitor-1",
                false, false, true, "RESTRICT_DISPLAY_MODES missing", false, true));

        // S24 Ultra with External Pacesetter and Samsung High Refresh NOT active yet: still waits for samsungTargetMatch.
        assertFalse(DisplayCapability.canAutoApplyExternal(
                true, true, false, false, "monitor-1",
                false, false, true, "RESTRICT_DISPLAY_MODES missing", true, false));

        // S24 Ultra with samsungTargetMatch: allowed.
        assertTrue(DisplayCapability.canAutoApplyExternal(
                true, true, false, false, "monitor-1",
                true, true, true, "RESTRICT_DISPLAY_MODES missing", true, false));

        // S24 Ultra with MultiStar enabled externally (no samsungSession): allowed without forcing toggle off/on.
        assertTrue(DisplayCapability.canAutoApplyExternal(
                true, true, false, false, "monitor-1",
                false, false, true, "RESTRICT_DISPLAY_MODES missing", true, false, true));

        // Safety preserved when MultiStar is NOT verified active externally and samsungSession is false.
        assertFalse(DisplayCapability.canAutoApplyExternal(
                true, true, false, false, "monitor-1",
                false, false, true, "RESTRICT_DISPLAY_MODES missing", true, false, false));
    }

    @Test public void inspectsForeignPacesetterSourceBetweenExternalAndPhonePanel() {
        var controller = new SurfaceFlingerController();
        var foreignExternal = controller.inspect(
                "Scheduler:\n  pacesetterDisplayId=461\n  forcedPacesetterDisplayId=461\n",
                "", "461", "100");
        assertEquals(SurfaceFlingerController.PacesetterOwnership.CONFLICT, foreignExternal.ownership());
        assertEquals(DisplayCapability.PacingSource.EXTERNAL_MONITOR, foreignExternal.foreignSource());
        assertEquals("461", foreignExternal.forcedDisplayId());

        var foreignPhone = controller.inspect(
                "Scheduler:\n  pacesetterDisplayId=100\n  forcedPacesetterDisplayId=100\n",
                "", "461", "100");
        assertEquals(SurfaceFlingerController.PacesetterOwnership.CONFLICT, foreignPhone.ownership());
        assertEquals(DisplayCapability.PacingSource.PHONE_PANEL, foreignPhone.foreignSource());

        var ownManaged = controller.inspect(
                "Scheduler:\n  pacesetterDisplayId=461\n  forcedPacesetterDisplayId=461\n",
                "461", "461", "100");
        assertEquals(SurfaceFlingerController.PacesetterOwnership.OWNED, ownManaged.ownership());
        assertEquals(DisplayCapability.PacingSource.NONE, ownManaged.foreignSource());
    }

    @Test public void allowsLegacyPhonePacingFallbackWithoutSamsungOrQualcommApis() {
        assertTrue(DisplayCapability.shouldUseLegacyPhonePacing(false, false, false, false, true));
        assertTrue(DisplayCapability.shouldUseLegacyPhonePacing(false, true, false, false, true));
        assertFalse(DisplayCapability.shouldUseLegacyPhonePacing(false, true, true, true, true));
        // Exynos blocked from RESTRICT_DISPLAY_MODES (!dmsModeControl) and without Qualcomm HAL (!qualcommApi) falls back even if ExternalPacesetter exists.
        assertTrue(DisplayCapability.shouldUseLegacyPhonePacing(true, false, true, false, true));
        assertFalse(DisplayCapability.shouldUseLegacyPhonePacing(true, true, false, false, true));
    }
}
