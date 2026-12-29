package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class DisplayProfileManagerTest {
    private static final ModeSpec QHD_100 = new ModeSpec(2560, 1440, 100f);
    private static final ModeSpec QHD_60 = new ModeSpec(2560, 1440, 60f);
    private static final ModeSpec PHONE_120 = new ModeSpec(1440, 3120, 120f);

    @Test public void tryParseRejectsCorruptAndInvalidModesWithoutThrowing() {
        assertNull(ModeSpec.tryParse(null));
        assertNull(ModeSpec.tryParse(""));
        assertNull(ModeSpec.tryParse("corrupt"));
        assertNull(ModeSpec.tryParse("2560x1440"));
        assertNull(ModeSpec.tryParse("0x1440@100"));
        assertNull(ModeSpec.tryParse("2560x-1@100"));
        assertNull(ModeSpec.tryParse("2560x1440@0"));
        assertNull(ModeSpec.tryParse("2560x1440@NaN"));
        assertNull(ModeSpec.tryParse("2560x1440@Infinity"));
        assertEquals(QHD_100, ModeSpec.tryParse("2560x1440@100.0"));
    }

    @Test public void rejectsTransientLogicalIdentitiesAndDuplicateKeepEvents() {
        assertFalse(DisplayProfileManager.isStableIdentity(null));
        assertFalse(DisplayProfileManager.isStableIdentity(""));
        assertFalse(DisplayProfileManager.isStableIdentity("#5"));
        assertTrue(DisplayProfileManager.isStableIdentity("abc123stable"));
        assertTrue(DisplayProfileManager.isStableIdentity("phone:4630946489962157442"));

        assertTrue(DisplayProfileManager.shouldAcceptConfirmedEvent("evt-1", "", "abc123stable", QHD_100));
        assertFalse(DisplayProfileManager.shouldAcceptConfirmedEvent("evt-1", "evt-1", "abc123stable", QHD_100));
        assertFalse(DisplayProfileManager.shouldAcceptConfirmedEvent("", "evt-1", "abc123stable", QHD_100));
        assertFalse(DisplayProfileManager.shouldAcceptConfirmedEvent("evt-2", "evt-1", "#5", QHD_100));
        assertFalse(DisplayProfileManager.shouldAcceptConfirmedEvent("evt-2", "evt-1", "abc123stable", new ModeSpec(0, 0, 0)));
    }

    @Test public void preservesExternalModeBeforeSettlePhoneTrialClearsIt() {
        // External Phone Panel Pacing trial keeps the external monitor mode instead of phone resolution
        assertEquals(QHD_100, DisplayUserService.resolvePhoneTrialSaveMode(false, QHD_100, PHONE_120));
        // Phone display trial always saves the phone panel mode
        assertEquals(PHONE_120, DisplayUserService.resolvePhoneTrialSaveMode(true, QHD_100, PHONE_120));
        // Falls back to requested when externalMode is null
        assertEquals(PHONE_120, DisplayUserService.resolvePhoneTrialSaveMode(false, null, PHONE_120));
    }

    @Test public void qualcommVerificationAllowsAndroid60HzMetadataMismatchWhenPhysicalAndSfMatch() {
        var verifiedMismatch = ExternalDisplayModeController.verifyQualcomm(
                QHD_100, true, "4613343051347587589",
                true, new ModeSpec(2560, 1440, 100.004f), new ModeSpec(2560, 1440, 99.998f), QHD_60,
                true, "4613343051347587589", "4613343051347587589");
        assertTrue(verifiedMismatch.ok());
        assertEquals(ExternalDisplayModeController.VerifyStatus.VERIFIED_WITH_METADATA_MISMATCH, verifiedMismatch.status());
        assertTrue(verifiedMismatch.physicalMatch());
        assertTrue(verifiedMismatch.sfMatch());
        assertFalse(verifiedMismatch.androidMatch());
        assertTrue(verifiedMismatch.pacingMatch());

        var physicalMismatch = ExternalDisplayModeController.verifyQualcomm(
                QHD_100, true, "4613343051347587589",
                true, QHD_60, QHD_100, QHD_60,
                true, "4613343051347587589", "4613343051347587589");
        assertFalse(physicalMismatch.ok());
        assertEquals(ExternalDisplayModeController.VerifyStatus.MISMATCH, physicalMismatch.status());

        var sfMismatch = ExternalDisplayModeController.verifyQualcomm(
                QHD_100, true, "4613343051347587589",
                true, QHD_100, QHD_60, QHD_60,
                true, "4613343051347587589", "4613343051347587589");
        assertFalse(sfMismatch.ok());
        assertEquals(ExternalDisplayModeController.VerifyStatus.MISMATCH, sfMismatch.status());

        var pacingMismatch = ExternalDisplayModeController.verifyQualcomm(
                QHD_100, true, "4613343051347587589",
                true, QHD_100, QHD_100, QHD_60,
                true, "100", "4613343051347587589");
        assertFalse(pacingMismatch.ok());
        assertEquals(ExternalDisplayModeController.VerifyStatus.MISMATCH, pacingMismatch.status());

        var unreadable = ExternalDisplayModeController.verifyQualcomm(
                QHD_100, true, "4613343051347587589",
                true, null, QHD_100, QHD_60,
                true, "4613343051347587589", "4613343051347587589");
        assertFalse(unreadable.ok());
        assertEquals(ExternalDisplayModeController.VerifyStatus.UNREADABLE, unreadable.status());
    }

    @Test public void runtimeMatchesProfileChecksRealTimingAndTolerance() {
        assertTrue(DisplayCapability.runtimeMatchesProfile(
                QHD_100,
                new ModeSpec(2560, 1440, 100.01f),
                new ModeSpec(2560, 1440, 99.99f),
                QHD_60,
                true, true, "EXTERNAL_MONITOR", "4613343051347587589", "4613343051347587589"));

        // Qualcomm mismatch must NOT pass just because Android reports 100 Hz
        assertFalse(DisplayCapability.runtimeMatchesProfile(
                QHD_100, QHD_60, QHD_100, QHD_100,
                true, true, "EXTERNAL_MONITOR", "4613343051347587589", "4613343051347587589"));

        // Missing pacesetter must NOT pass when external pacing is required
        assertFalse(DisplayCapability.runtimeMatchesProfile(
                QHD_100, QHD_100, QHD_100, QHD_60,
                true, true, "EXTERNAL_MONITOR", "", "4613343051347587589"));

        // Picker tolerance matches 100.005 to 100.0 without confusing 59.94 and 60.0
        assertEquals(QHD_100, DisplayOptions.pickerMode(
                List.of(QHD_60, QHD_100), QHD_60, new ModeSpec(2560, 1440, 100.005f)));
        assertEquals(1, DisplayOptions.ratePickerIndex(
                List.of(QHD_60, QHD_100), new ModeSpec(2560, 1440, 100.005f), QHD_60, false));
        assertFalse(new ModeSpec(2560, 1440, 59.94f).near(QHD_60));
    }

    @Test public void mergesAndroidAndShizukuDisplayIdsAndPreservesSelectionAcrossIdChange() {
        assertEquals(List.of(0, 5, 7), RefreshRateMonitor.mergeDisplayIds(List.of(0, 5), List.of(0, 5, 7)));
        assertEquals(List.of(0, 7), RefreshRateMonitor.mergeDisplayIds(List.of(0), List.of(0, 7)));

        // Reconnect changes logical Display ID while stable identity key stays identical
        assertEquals(1, RefreshRateMonitor.resolvePreferredIndex(
                List.of("phone:1", "stable-monitor-a"), "stable-monitor-a"));
        assertEquals(0, RefreshRateMonitor.resolvePreferredIndex(
                List.of("phone:1"), "stable-monitor-missing"));
        assertEquals(-1, RefreshRateMonitor.resolvePreferredIndex(List.of(), "stable-monitor-a"));

        // Identity verification rejects virtual displays and wired displays missing EDID/PNP/Product
        assertFalse(DisplayDetectionManager.shouldMarkIdentityVerified(
                DisplayDetectionManager.VIRTUAL, "virtual:dexweb", "AOC", "Q27"));
        assertFalse(DisplayDetectionManager.shouldMarkIdentityVerified(
                DisplayDetectionManager.EXTERNAL, "local:461", "", ""));
        assertTrue(DisplayDetectionManager.shouldMarkIdentityVerified(
                DisplayDetectionManager.EXTERNAL, "local:461", "AOC", "Q27"));
        assertEquals("VIRTUAL", DisplayDetectionManager.fallbackDisplayTypeName(9, "Virtual Screen", 0));
        assertEquals("INTERNAL", DisplayDetectionManager.fallbackDisplayTypeName(0, "", 0));
    }

    @Test public void coalescesMidFlightRefreshAndRejectsStaleGenerationResults() {
        var coalescer = new ShizukuManager.RefreshCoalescer();
        assertTrue(coalescer.begin());
        assertFalse(coalescer.begin()); // mid-flight event marked pending, not dropped
        assertFalse(coalescer.begin()); // multiple events coalesce into one follow-up
        assertTrue(coalescer.finish()); // follow-up needed
        assertTrue(coalescer.begin());
        assertFalse(coalescer.finish()); // no extra refresh once drained

        assertTrue(ShizukuManager.shouldAcceptResult(2, 2, true));
        assertFalse(ShizukuManager.shouldAcceptResult(1, 2, true)); // stale generation after reconnect
        assertFalse(ShizukuManager.shouldAcceptResult(2, 2, false)); // different service instance
    }

    @Test public void autoApplyDetectsRuntimeDriftAndKeepsRetryCountAcrossTransientEmptySnapshots() {
        var tracker = new FloatingWidgetService.AutoApplyState();
        String attempt = "monitor-a:false:true:false:2560x1440@100.0";

        // First apply succeeds
        assertTrue(tracker.shouldApply(attempt, false, 1000));
        tracker.onStarted();
        tracker.onFinished(attempt, true, 1200);
        assertFalse(tracker.shouldApply(attempt, true, 2000));

        // Later runtime drifts back to 60 Hz -> must reapply even though previously applied!
        assertTrue(tracker.shouldApply(attempt, false, 5000));
        tracker.onStarted();
        tracker.onFinished(attempt, false, 5200);

        // Backoff blocks immediate retry
        assertFalse(tracker.shouldApply(attempt, false, 6000));

        // Transient empty snapshot (<3s) must NOT reset retry count
        tracker.onDisplayMissing(6500);
        tracker.onDisplayMissing(8000);
        tracker.onDisplayPresent();
        assertEquals(1, tracker.attempts);

        // Second attempt after backoff allowed; third attempt capped (no infinite reconnect loop)
        assertTrue(tracker.shouldApply(attempt, false, 8100));
        tracker.onStarted();
        tracker.onFinished(attempt, false, 8300);
        assertFalse(tracker.shouldApply(attempt, false, 20_000));

        // True disconnect (>=3s) cleanly resets tracker
        tracker.onDisplayMissing(20_000);
        tracker.onDisplayMissing(23_000);
        assertEquals(0, tracker.attempts);
        assertTrue(tracker.shouldApply(attempt, false, 23_100));
    }
}
