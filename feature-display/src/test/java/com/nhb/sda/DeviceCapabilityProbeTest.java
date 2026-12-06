package com.nhb.sda;

import org.junit.Test;

import static org.junit.Assert.*;

public class DeviceCapabilityProbeTest {
    private static DeviceCapabilityProbe.DeviceIdentity sampleIdentity(String model, String soc, int sdk, String oneUi) {
        return new DeviceCapabilityProbe.DeviceIdentity(
                "samsung", model, "device", soc, "qcom", "Adreno",
                sdk == 33 ? "13" : "15", sdk, oneUi, "fingerprint"
        );
    }

    @Test public void parsesSurfaceFlingerOwnershipWithoutAssumingLockWhenFieldAbsent() {
        assertEquals(SurfaceFlingerController.Ownership.IDLE,
                SurfaceFlingerController.parseOwnership("  forcedPacesetterDisplayId = none\n"));
        assertEquals(SurfaceFlingerController.Ownership.IDLE,
                SurfaceFlingerController.parseOwnership("  forcedPacesetterDisplayId=nullopt"));
        assertEquals(SurfaceFlingerController.Ownership.OWNED_BY_OTHER,
                SurfaceFlingerController.parseOwnership("  forcedPacesetterDisplayId = 4630946315032985731"));
        assertEquals(SurfaceFlingerController.Ownership.FIELD_ABSENT,
                SurfaceFlingerController.parseOwnership("Scheduler:\n  pacesetterDisplayId = 0\n  appRequest = 60.00 Hz"));
        assertEquals(SurfaceFlingerController.Ownership.UNREADABLE,
                SurfaceFlingerController.parseOwnership(""));
    }

    @Test public void formatsSamsungOneUiVersionFromSepProperty() {
        assertEquals("5.1", DeviceCapabilityProbe.formatOneUiVersion("140100"));
        assertEquals("6.1", DeviceCapabilityProbe.formatOneUiVersion("150100"));
        assertEquals("7.0", DeviceCapabilityProbe.formatOneUiVersion("160000"));
        assertEquals("", DeviceCapabilityProbe.formatOneUiVersion("invalid"));
    }

    @Test public void classifiesFullCapabilityProfile() {
        var input = new DeviceCapabilityProbe.ProbeInput(
                sampleIdentity("SM-S928B", "SM8650", 35, "7.0"),
                true,
                "Samsung High Refresh · ok",
                new WiredDexController.Status(4, 102, ""),
                SurfaceFlingerController.Ownership.IDLE,
                true,
                true,
                true,
                new ExternalDisplayModeController.ProbeResult(true, true, true,
                        ExternalDisplayModeController.Method.REQUEST_DISPLAY_MODES, ""),
                new QualcommModeController.ProbeResult(true, false, "",
                        QualcommModeController.Transport.AIDL, true, 2, "AIDL")
        );
        var report = DeviceCapabilityProbe.evaluate(input);
        assertEquals(DeviceCapabilityProbe.SupportLevel.FULL, report.supportLevel());
        assertEquals(DeviceCapabilityProbe.SignalStrategy.REQUEST_DISPLAY_MODES, report.signalStrategy());
        assertEquals(DeviceCapabilityProbe.PacingStrategy.EXTERNAL_PACESETTER, report.pacingStrategy());
        assertTrue(report.dexUnlockSupported());
        assertTrue(report.externalSignalSupported());
        assertTrue(report.appPacingSupported());
    }

    @Test public void classifiesNote20UltraAndroid13OneUi51WithFallbacksAndNoModelGate() {
        // Missing forcedPacesetterDisplayId + no requestDisplayModes + no libgui pacesetter -> PARTIAL with fallbacks.
        var input = new DeviceCapabilityProbe.ProbeInput(
                sampleIdentity("SM-N986U1", "SM8250", 33, "5.1"),
                true,
                "Samsung High Refresh · ok",
                new WiredDexController.Status(4, 102, ""),
                SurfaceFlingerController.Ownership.FIELD_ABSENT,
                true,
                false,
                true,
                new ExternalDisplayModeController.ProbeResult(false, true, true,
                        ExternalDisplayModeController.Method.USER_PREFERRED_MODE, ""),
                new QualcommModeController.ProbeResult(false, true, "2.0",
                        QualcommModeController.Transport.HIDL, true, 1, "HIDL@2.0")
        );
        var report = DeviceCapabilityProbe.evaluate(input);
        assertEquals(DeviceCapabilityProbe.SupportLevel.PARTIAL, report.supportLevel());
        assertEquals(DeviceCapabilityProbe.SignalStrategy.USER_PREFERRED_MODE, report.signalStrategy());
        assertTrue(report.fallbackSignalChain().contains(DeviceCapabilityProbe.SignalStrategy.SURFACE_CONTROL_SPECS));
        assertTrue(report.fallbackSignalChain().contains(DeviceCapabilityProbe.SignalStrategy.QUALCOMM_HIDL));
        assertEquals(DeviceCapabilityProbe.PacingStrategy.PHONE_DISPLAY_FALLBACK, report.pacingStrategy());
        assertTrue(report.dexUnlockSupported());
        assertTrue(report.externalSignalSupported());
        assertTrue(report.appPacingSupported());
    }

    @Test public void fallsBackToQualcommHidlWhenDisplayManagerApisUnavailable() {
        var input = new DeviceCapabilityProbe.ProbeInput(
                sampleIdentity("Generic-Device", "SM8250", 31, "4.1"),
                false,
                "Unavailable",
                new WiredDexController.Status(-1, -1, "No DeX"),
                SurfaceFlingerController.Ownership.FIELD_ABSENT,
                false,
                false,
                true,
                new ExternalDisplayModeController.ProbeResult(false, false, false,
                        ExternalDisplayModeController.Method.NONE, "No DisplayManager API"),
                new QualcommModeController.ProbeResult(false, true, "1.12",
                        QualcommModeController.Transport.HIDL, true, 1, "HIDL@1.12")
        );
        var report = DeviceCapabilityProbe.evaluate(input);
        assertEquals(DeviceCapabilityProbe.SupportLevel.PARTIAL, report.supportLevel());
        assertEquals(DeviceCapabilityProbe.SignalStrategy.QUALCOMM_HIDL, report.signalStrategy());
        assertEquals(DeviceCapabilityProbe.PacingStrategy.PHONE_DISPLAY_FALLBACK, report.pacingStrategy());
        assertFalse(report.dexUnlockSupported());
        assertTrue(report.externalSignalSupported());
    }

    @Test public void classifiesLimitedAndUnsupportedProperly() {
        var limited = new DeviceCapabilityProbe.ProbeInput(
                sampleIdentity("SM-A546E", "Exynos", 33, "5.1"),
                false,
                "No DeX binder",
                new WiredDexController.Status(-1, -1, "No DeX"),
                SurfaceFlingerController.Ownership.OWNED_BY_OTHER,
                false,
                false,
                true,
                new ExternalDisplayModeController.ProbeResult(false, false, false,
                        ExternalDisplayModeController.Method.NONE, "Blocked"),
                new QualcommModeController.ProbeResult(false, false, "",
                        QualcommModeController.Transport.NONE, false, -1, "")
        );
        var limitedReport = DeviceCapabilityProbe.evaluate(limited);
        assertEquals(DeviceCapabilityProbe.SupportLevel.LIMITED, limitedReport.supportLevel());
        assertFalse(limitedReport.dexUnlockSupported());
        assertFalse(limitedReport.externalSignalSupported());
        assertTrue(limitedReport.appPacingSupported());
        assertEquals(DeviceCapabilityProbe.PacingStrategy.PHONE_DISPLAY_FALLBACK, limitedReport.pacingStrategy());

        var unsupported = new DeviceCapabilityProbe.ProbeInput(
                sampleIdentity("NoSupport", "Unknown", 31, ""),
                false,
                "Missing",
                new WiredDexController.Status(-1, -1, "Missing"),
                SurfaceFlingerController.Ownership.UNREADABLE,
                false,
                false,
                false,
                new ExternalDisplayModeController.ProbeResult(false, false, false,
                        ExternalDisplayModeController.Method.NONE, "Missing"),
                new QualcommModeController.ProbeResult(false, false, "",
                        QualcommModeController.Transport.NONE, false, -1, "")
        );
        var unsupportedReport = DeviceCapabilityProbe.evaluate(unsupported);
        assertEquals(DeviceCapabilityProbe.SupportLevel.UNSUPPORTED, unsupportedReport.supportLevel());
        assertFalse(unsupportedReport.dexUnlockSupported());
        assertFalse(unsupportedReport.externalSignalSupported());
        assertFalse(unsupportedReport.appPacingSupported());
    }
}
