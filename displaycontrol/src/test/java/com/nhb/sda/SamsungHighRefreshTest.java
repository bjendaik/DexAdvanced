package com.nhb.sda;

import java.lang.reflect.Method;
import java.util.regex.Pattern;
import org.junit.Test;
import static org.junit.Assert.*;

public class SamsungHighRefreshTest {
    private interface BinderWithGetter {
        boolean isHighResolutionsForExternalDesktopEnabled();
        void enableHighResolutionsForExternalDesktop(boolean enabled);
    }

    private interface BinderWithHeuristicGetter {
        int getEnableHighResolutionExternalDisplay();
    }

    private interface BinderWithoutGetter {
        void enableHighResolutionsForExternalDesktop(boolean enabled);
    }

    @Test public void acceptsHigherResolutionOrFasterTiming() {
        var trial = new SamsungHighRefresh.Session("monitor", new ModeSpec(1920, 1080, 60));
        assertTrue(trial.improved(new ModeSpec(1920, 1080, 120)));
        assertFalse(trial.improved(new ModeSpec(1920, 1080, 60.000004f)));
        assertTrue(trial.improved(new ModeSpec(2560, 1440, 60)));
        assertTrue(trial.improved(new ModeSpec(3840, 2160, 30)));
        assertFalse(trial.improved(new ModeSpec(640, 480, 120)));
        assertFalse(trial.improved(new ModeSpec(2560, 1440, 0)));
        assertFalse(trial.improved(null));
    }

    @Test public void detectsManagedAndExternalMultiStarOwnershipCorrectly() {
        var binderOn = SamsungHighRefresh.assembleInspection(
                true,
                SamsungHighRefresh.SystemState.ON,
                "isHighResolutionsForExternalDesktopEnabled=true",
                new SamsungHighRefresh.ProviderReading(false, SamsungHighRefresh.SystemState.UNKNOWN, "", "SettingsProvider không tồn tại"),
                SamsungHighRefresh.SystemState.UNKNOWN,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "");
        assertEquals(SamsungHighRefresh.SystemState.ON, binderOn.systemState());
        assertEquals(SamsungHighRefresh.Backend.SAMSUNG_BINDER, binderOn.backend());
        assertEquals(SamsungHighRefresh.Capability.SUPPORTED, binderOn.capability());
        assertEquals(SamsungHighRefresh.Ownership.MANAGED,
                SamsungHighRefresh.resolveOwnership(binderOn.systemState(), true));
        assertEquals(SamsungHighRefresh.Ownership.EXTERNAL,
                SamsungHighRefresh.resolveOwnership(binderOn.systemState(), false));
    }

    @Test public void detectsMultiStarToggledOffAndLegacyProviderStates() {
        var multiStarOff = SamsungHighRefresh.assembleInspection(
                true,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "IMultiTaskingBinder thiếu getter",
                new SamsungHighRefresh.ProviderReading(true, SamsungHighRefresh.SystemState.OFF, "false", ""),
                SamsungHighRefresh.SystemState.OFF,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "DisplayPortState { mExternalDisplayConnected=true }");
        assertEquals(SamsungHighRefresh.SystemState.OFF, multiStarOff.systemState());
        assertEquals(SamsungHighRefresh.Backend.SAMSUNG_BINDER, multiStarOff.backend());
        assertEquals(SamsungHighRefresh.Ownership.NONE,
                SamsungHighRefresh.resolveOwnership(multiStarOff.systemState(), false));

        var legacyOnlyOn = SamsungHighRefresh.assembleInspection(
                false,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "Không khả dụng (NoSuchMethodException)",
                new SamsungHighRefresh.ProviderReading(true, SamsungHighRefresh.SystemState.ON, "true", ""),
                SamsungHighRefresh.SystemState.ON,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "");
        assertEquals(SamsungHighRefresh.SystemState.ON, legacyOnlyOn.systemState());
        assertEquals(SamsungHighRefresh.Backend.LEGACY_PROVIDER, legacyOnlyOn.backend());
        assertEquals(SamsungHighRefresh.Capability.SUPPORTED, legacyOnlyOn.capability());
        assertEquals(SamsungHighRefresh.Ownership.EXTERNAL,
                SamsungHighRefresh.resolveOwnership(legacyOnlyOn.systemState(), false));
    }

    @Test public void distinguishesMissingBinderMissingProviderAndReadOnlyProvider() {
        var missingAll = SamsungHighRefresh.assembleInspection(
                false,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "Không khả dụng (ClassNotFoundException)",
                new SamsungHighRefresh.ProviderReading(false, SamsungHighRefresh.SystemState.UNKNOWN, "", "SettingsProvider không tồn tại"),
                SamsungHighRefresh.SystemState.UNKNOWN,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "");
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, missingAll.systemState());
        assertEquals(SamsungHighRefresh.Backend.UNKNOWN, missingAll.backend());
        assertEquals(SamsungHighRefresh.Capability.UNSUPPORTED, missingAll.capability());
        assertEquals(SamsungHighRefresh.Ownership.UNKNOWN,
                SamsungHighRefresh.resolveOwnership(missingAll.systemState(), false));
        assertTrue(missingAll.unverifiableReason().contains("IMultiTaskingBinder"));

        var readOnlyLegacy = SamsungHighRefresh.assembleInspection(
                false,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "Không khả dụng",
                new SamsungHighRefresh.ProviderReading(true, SamsungHighRefresh.SystemState.UNKNOWN, "", "Không có quyền đọc SettingsProvider"),
                SamsungHighRefresh.SystemState.ON,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "high_resolutions_for_external=true");
        assertEquals(SamsungHighRefresh.SystemState.ON, readOnlyLegacy.systemState());
        assertEquals(SamsungHighRefresh.Backend.LEGACY_PROVIDER, readOnlyLegacy.backend());
        assertEquals(SamsungHighRefresh.Capability.READ_ONLY, readOnlyLegacy.capability());
        assertEquals(SamsungHighRefresh.Ownership.EXTERNAL,
                SamsungHighRefresh.resolveOwnership(readOnlyLegacy.systemState(), false));
    }

    @Test public void neverMarksUnknownAsOnWhenNoAuthoritativeSourceResponds() {
        var unverified = SamsungHighRefresh.assembleInspection(
                true,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "IMultiTaskingBinder thiếu getter",
                new SamsungHighRefresh.ProviderReading(false, SamsungHighRefresh.SystemState.UNKNOWN, "", "SettingsProvider không tồn tại"),
                SamsungHighRefresh.SystemState.UNKNOWN,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "DisplayPortState { mExternalDisplayConnected=true }");
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, unverified.systemState());
        assertEquals(SamsungHighRefresh.Ownership.UNKNOWN,
                SamsungHighRefresh.resolveOwnership(unverified.systemState(), false));
        // Managed session still maps to MANAGED for internal rollback tracking only when owned by DexAdvanced.
        assertEquals(SamsungHighRefresh.Ownership.MANAGED,
                SamsungHighRefresh.resolveOwnership(unverified.systemState(), true));
    }

    @Test public void resolvesBinderGettersAndDumpsysFlagsAcrossFirmwares() {
        Method direct = SamsungHighRefresh.findBinderGetter(BinderWithGetter.class);
        assertNotNull(direct);
        assertEquals("isHighResolutionsForExternalDesktopEnabled", direct.getName());

        Method heuristic = SamsungHighRefresh.findBinderGetter(BinderWithHeuristicGetter.class);
        assertNotNull(heuristic);
        assertEquals("getEnableHighResolutionExternalDisplay", heuristic.getName());

        assertNull(SamsungHighRefresh.findBinderGetter(BinderWithoutGetter.class));

        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parseGetterResult(Boolean.TRUE));
        assertEquals(SamsungHighRefresh.SystemState.OFF, SamsungHighRefresh.parseGetterResult(Boolean.FALSE));
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parseGetterResult(1));
        assertEquals(SamsungHighRefresh.SystemState.OFF, SamsungHighRefresh.parseGetterResult(0));
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, SamsungHighRefresh.parseGetterResult("true"));

        String dump = "Settings:\n  high_resolutions_for_external=true\n  mDualModeEnabled=true\n";
        assertEquals(SamsungHighRefresh.SystemState.ON,
                SamsungHighRefresh.parseFlag(dump, Pattern.compile("(?i)high_resolutions_for_external\\s*[:=]\\s*(true|false|1|0)")));
        assertTrue(SamsungHighRefresh.extractDisplayPortState(dump).contains("high_resolutions_for_external=true"));

        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parseSettingFlag("1"));
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parseSettingFlag("true"));
        assertEquals(SamsungHighRefresh.SystemState.OFF, SamsungHighRefresh.parseSettingFlag("0"));
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, SamsungHighRefresh.parseSettingFlag("invalid"));
        assertTrue(SamsungHighRefresh.summarizeCandidateMethods(BinderWithGetter.class)
                .contains("isHighResolutionsForExternalDesktopEnabled(0)"));

        var fromSettings = SamsungHighRefresh.assembleInspection(
                true,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "IMultiTaskingBinder thiếu getter",
                new SamsungHighRefresh.ProviderReading(false, SamsungHighRefresh.SystemState.UNKNOWN, "", "SettingsProvider không tồn tại"),
                SamsungHighRefresh.SystemState.UNKNOWN,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "",
                SamsungHighRefresh.SystemState.ON,
                "Global:high_resolutions_for_external=1");
        assertEquals(SamsungHighRefresh.SystemState.ON, fromSettings.systemState());
        assertEquals(SamsungHighRefresh.Ownership.EXTERNAL,
                SamsungHighRefresh.resolveOwnership(fromSettings.systemState(), false));
    }

    @Test public void parsesAndUpdatesMultiStarJsonV1PreservingOtherFieldsAndTypes() {
        String repoOn = "{\"version\":1,\"settings\":{\"otherFlag\":false,\"nested\":{\"a\":[1,2,\"x}\"]},\"dexHighResolutionExternalDisplay\":true,\"count\":42}}";
        var readOn = SamsungHighRefresh.parsePrimaryMultiStar(repoOn);
        assertTrue(readOn.present());
        assertTrue(readOn.validSchema());
        assertEquals(SamsungHighRefresh.SystemState.ON, readOn.state());

        String turnedOff = SamsungHighRefresh.updatePrimaryMultiStar(repoOn, false);
        assertNotNull(turnedOff);
        assertEquals(repoOn.replace("\"dexHighResolutionExternalDisplay\":true", "\"dexHighResolutionExternalDisplay\":false"), turnedOff);
        var readOff = SamsungHighRefresh.parsePrimaryMultiStar(turnedOff);
        assertEquals(SamsungHighRefresh.SystemState.OFF, readOff.state());

        String turnedOnAgain = SamsungHighRefresh.updatePrimaryMultiStar(turnedOff, true);
        assertEquals(repoOn, turnedOnAgain);

        // Inserts cleanly when key is absent inside a valid v1 settings object
        String withoutKey = "{\"version\":1,\"settings\":{\"foo\":\"bar\"}}";
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, SamsungHighRefresh.parsePrimaryMultiStar(withoutKey).state());
        String inserted = SamsungHighRefresh.updatePrimaryMultiStar(withoutKey, true);
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parsePrimaryMultiStar(inserted).state());
        assertTrue(inserted.contains("\"foo\":\"bar\""));

        // Missing, malformed, unsupported schema, wrong field type
        assertFalse(SamsungHighRefresh.parsePrimaryMultiStar(null).validSchema());
        assertFalse(SamsungHighRefresh.parsePrimaryMultiStar("").validSchema());
        assertFalse(SamsungHighRefresh.parsePrimaryMultiStar("{broken").validSchema());
        assertFalse(SamsungHighRefresh.parsePrimaryMultiStar("{\"version\":2,\"settings\":{\"dexHighResolutionExternalDisplay\":true}}").validSchema());
        assertFalse(SamsungHighRefresh.parsePrimaryMultiStar("{\"version\":1,\"settings\":\"bad\"}").validSchema());
        assertFalse(SamsungHighRefresh.parsePrimaryMultiStar("{\"version\":1,\"settings\":{\"dexHighResolutionExternalDisplay\":\"true\"}}").validSchema());
        assertNull(SamsungHighRefresh.updatePrimaryMultiStar("{\"version\":2,\"settings\":{}}", true));
    }

    @Test public void preservesSecondaryRepositoryLegacySuffixAndTypes() {
        String suffix = "#0.3#0/0////0/0//#0#";
        String secBool = "{\"alpha\":1,\"dexHighResolutionExternalDisplay\":false,\"nested\":{\"brace\":\"}\"}}" + suffix;
        var updatedBool = SamsungHighRefresh.updateSecondaryMultiStar(secBool, true);
        assertEquals("{\"alpha\":1,\"dexHighResolutionExternalDisplay\":true,\"nested\":{\"brace\":\"}\"}}" + suffix, updatedBool);
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parseSecondaryMultiStar(updatedBool).state());

        String secInt = "{\"settings\":{\"dexHighResolutionExternalDisplay\":0,\"keep\":9}}" + suffix;
        var updatedInt = SamsungHighRefresh.updateSecondaryMultiStar(secInt, true);
        assertEquals("{\"settings\":{\"dexHighResolutionExternalDisplay\":1,\"keep\":9}}" + suffix, updatedInt);

        String secStr = "{\"dexHighResolutionExternalDisplay\":\"false\"}" + suffix;
        var updatedStr = SamsungHighRefresh.updateSecondaryMultiStar(secStr, true);
        assertEquals("{\"dexHighResolutionExternalDisplay\":\"true\"}" + suffix, updatedStr);

        // Missing key or invalid suffix must not be touched
        assertNull(SamsungHighRefresh.updateSecondaryMultiStar("{\"unrelated\":true}" + suffix, true));
        assertNull(SamsungHighRefresh.updateSecondaryMultiStar("{\"dexHighResolutionExternalDisplay\":false}garbage", true));
    }

    @Test public void syncsToggleOneWayWithoutWritingMultiStarAndHandlesDeniedOrLegacyBackends() {
        var binderState = new boolean[]{false};
        var binderCalls = new int[]{0};
        SamsungHighRefresh.BinderAccess binder = enabled -> {
            binderCalls[0]++;
            binderState[0] = enabled;
        };

        // DexAdvanced turns ON while MultiStar remains untouched (one-way policy)
        var onVerified = SamsungHighRefresh.applyUnlockToggle(
                true, binder, null,
                () -> binderState[0] ? SamsungHighRefresh.SystemState.ON : SamsungHighRefresh.SystemState.OFF);
        assertTrue(onVerified.ok());
        assertFalse(onVerified.primarySynced());
        assertFalse(onVerified.secondarySynced());
        assertEquals(SamsungHighRefresh.SystemState.ON, onVerified.runtimeState());
        assertEquals(SamsungHighRefresh.Backend.SAMSUNG_BINDER, onVerified.usedBackend());
        assertEquals(1, binderCalls[0]);

        // Runtime unreadable still succeeds and accurately reports UNKNOWN runtime
        var onUnknown = SamsungHighRefresh.applyUnlockToggle(
                false, binder, null, () -> SamsungHighRefresh.SystemState.UNKNOWN);
        assertTrue(onUnknown.ok());
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, onUnknown.runtimeState());

        // Runtime contradiction fails without mutating MultiStar
        var mismatch = SamsungHighRefresh.applyUnlockToggle(
                false, binder, null, () -> SamsungHighRefresh.SystemState.ON);
        assertFalse(mismatch.ok());
        assertEquals(SamsungHighRefresh.SystemState.ON, mismatch.runtimeState());

        // Binder denied falls back to writable Legacy Provider
        var legacyApplied = new boolean[]{false};
        var fallbackOk = SamsungHighRefresh.applyUnlockToggle(
                true,
                ignored -> { throw new SecurityException("denied"); },
                enabled -> legacyApplied[0] = enabled,
                () -> SamsungHighRefresh.SystemState.UNKNOWN);
        assertTrue(fallbackOk.ok());
        assertTrue(legacyApplied[0]);
        assertEquals(SamsungHighRefresh.Backend.LEGACY_PROVIDER, fallbackOk.usedBackend());

        // Binder denied + Legacy read-only reports READ_ONLY cleanly
        var legacyReadOnly = SamsungHighRefresh.applyUnlockToggle(
                true,
                ignored -> { throw new SecurityException("denied"); },
                ignored -> { throw new SamsungHighRefresh.ReadOnlyBackendException("ro", null); },
                () -> SamsungHighRefresh.SystemState.UNKNOWN);
        assertFalse(legacyReadOnly.ok());
        assertEquals(SamsungHighRefresh.Capability.READ_ONLY, legacyReadOnly.capability());

        // Binder denied + no Legacy Provider reports DENIED cleanly
        var deniedOnly = SamsungHighRefresh.applyUnlockToggle(
                true,
                ignored -> { throw new SecurityException("denied"); },
                null,
                () -> SamsungHighRefresh.SystemState.UNKNOWN);
        assertFalse(deniedOnly.ok());
        assertEquals(SamsungHighRefresh.Capability.DENIED, deniedOnly.capability());

        // Legacy Provider writable standalone
        var legacyOnly = SamsungHighRefresh.applyUnlockToggle(
                true, null, enabled -> legacyApplied[0] = enabled, null);
        assertTrue(legacyOnly.ok());
        assertEquals(SamsungHighRefresh.Backend.LEGACY_PROVIDER, legacyOnly.usedBackend());
    }

    @Test public void multiStarMasterOffAndUninstalledAndOneWayStateResolution() {
        // MultiStar not installed
        var missing = SamsungHighRefresh.readMultiStarConfigured(null, null, null);
        assertFalse(missing.present());
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, missing.state());

        // MultiStar master OFF reports OFF even when repository JSON says true
        String repoOn = "{\"version\":1,\"settings\":{\"dexHighResolutionExternalDisplay\":true}}";
        var masterOff = SamsungHighRefresh.readMultiStarConfigured(repoOn, null, "0");
        assertEquals(SamsungHighRefresh.SystemState.OFF, masterOff.state());

        // Secondary repository fallback read-only when primary absent
        var fromSecondary = SamsungHighRefresh.readMultiStarConfigured(
                null, "{\"dexHighResolutionExternalDisplay\":1}#0.3#0/0////0/0//#0#", "1");
        assertEquals(SamsungHighRefresh.SystemState.ON, fromSecondary.state());

        // Watchdog/UI keeps DexAdvanced ON when MultiStar stays unchanged OFF
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.resolveEffectiveState(
                SamsungHighRefresh.SystemState.OFF,
                SamsungHighRefresh.SystemState.OFF,
                SamsungHighRefresh.SystemState.UNKNOWN,
                SamsungHighRefresh.SystemState.ON,
                true));

        // Watchdog/UI flips OFF immediately when MultiStar genuinely changes ON -> OFF externally
        assertEquals(SamsungHighRefresh.SystemState.OFF, SamsungHighRefresh.resolveEffectiveState(
                SamsungHighRefresh.SystemState.OFF,
                SamsungHighRefresh.SystemState.ON,
                SamsungHighRefresh.SystemState.ON,
                SamsungHighRefresh.SystemState.ON,
                true));

        // Live runtime takes precedence in inspect() over stale MultiStar configured value
        var runtimeWins = SamsungHighRefresh.assembleInspection(
                true,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "IMultiTaskingBinder thiếu getter",
                new SamsungHighRefresh.ProviderReading(false, SamsungHighRefresh.SystemState.UNKNOWN, "", "SettingsProvider không tồn tại"),
                SamsungHighRefresh.SystemState.ON,
                SamsungHighRefresh.SystemState.UNKNOWN,
                "",
                SamsungHighRefresh.SystemState.UNKNOWN,
                "",
                SamsungHighRefresh.SystemState.OFF,
                "MultiStar JSON v1=false",
                SamsungHighRefresh.SystemState.ON,
                SamsungHighRefresh.SystemState.ON);
        assertEquals(SamsungHighRefresh.SystemState.ON, runtimeWins.systemState());
        assertEquals(SamsungHighRefresh.SystemState.OFF, runtimeWins.multiStarState());
        assertEquals(SamsungHighRefresh.SystemState.ON, runtimeWins.runtimeState());

        // Exynos without Qualcomm HAL still allows Samsung Resolution Unlock and never selects QUALCOMM mode backend
        var unlockCap = DisplayCapability.classifyUnlock(
                SamsungHighRefresh.Backend.SAMSUNG_BINDER, SamsungHighRefresh.Capability.SUPPORTED);
        assertTrue(DisplayCapability.canToggleSamsungUnlock(unlockCap));
        assertEquals(DisplayCapability.ModeControlBackend.DMS,
                DisplayCapability.selectModeBackend(true, false, true));
        assertEquals(DisplayCapability.ModeControlBackend.NONE,
                DisplayCapability.selectModeBackend(false, false, true));
        assertEquals(DisplayCapability.ModeControlBackend.QUALCOMM,
                DisplayCapability.selectModeBackend(false, true, true));
    }

    @Test public void syncStateHandlesLaggingRuntimeAndMultipleReadersWithoutLosingEvents() {
        var sync = new SamsungHighRefresh.SyncState();
        // Initial baseline: MultiStar OFF, Runtime OFF
        assertFalse(sync.observeMultiStar(SamsungHighRefresh.SystemState.OFF, SamsungHighRefresh.SystemState.ON));
        sync.observeRuntime(SamsungHighRefresh.SystemState.OFF);
        assertEquals(SamsungHighRefresh.SystemState.OFF, sync.effectiveState(false));
        assertEquals(SamsungHighRefresh.ActionSource.NONE, sync.lastActionSource);
        assertFalse(sync.needsVerification);

        // MultiStar OFF -> ON while Samsung Runtime lags at OFF (observed SM-S928B behavior)
        assertTrue(sync.observeMultiStar(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.SystemState.ON));
        assertEquals(1L, sync.multiStarEventSeq);
        assertTrue(sync.needsVerification);
        // Repeated reads by tick(), recovery(), status(), appPacing() must NOT lose the ON transition
        assertFalse(sync.observeMultiStar(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.SystemState.ON));
        sync.observeRuntime(SamsungHighRefresh.SystemState.OFF);
        assertEquals(SamsungHighRefresh.ActionSource.MULTISTAR, sync.lastActionSource);
        assertEquals(SamsungHighRefresh.SystemState.ON, sync.effectiveState(false));
        assertTrue(sync.needsVerification);

        // Runtime catches up to ON
        sync.observeRuntime(SamsungHighRefresh.SystemState.ON);
        assertFalse(sync.needsVerification);
        assertEquals(SamsungHighRefresh.SystemState.ON, sync.effectiveState(false));

        // MultiStar ON -> OFF while Samsung Runtime lags at ON
        assertTrue(sync.observeMultiStar(SamsungHighRefresh.SystemState.OFF, SamsungHighRefresh.SystemState.ON));
        assertEquals(2L, sync.multiStarEventSeq);
        sync.observeRuntime(SamsungHighRefresh.SystemState.ON);
        assertEquals(SamsungHighRefresh.ActionSource.MULTISTAR, sync.lastActionSource);
        // Must report OFF even if managed session boolean is still transiently true
        assertEquals(SamsungHighRefresh.SystemState.OFF, sync.effectiveState(true));
        assertTrue(sync.needsVerification);

        // User independently turns ON inside DexAdvanced while MultiStar remains OFF
        sync.recordDexAction(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.SystemState.OFF);
        assertEquals(SamsungHighRefresh.ActionSource.DEX_ADVANCED, sync.lastActionSource);
        assertEquals(SamsungHighRefresh.SystemState.OFF, sync.multiStarConfigured);
        assertEquals(SamsungHighRefresh.SystemState.ON, sync.effectiveState(true));
        assertTrue(sync.needsVerification);

        // Stale unchanged MultiStar OFF read must NOT override DexAdvanced ON toggle
        assertFalse(sync.observeMultiStar(SamsungHighRefresh.SystemState.OFF, SamsungHighRefresh.SystemState.ON));
        assertEquals(SamsungHighRefresh.SystemState.ON, sync.effectiveState(true));

        // UNKNOWN must never be converted to OFF
        sync.resetRuntimeCache();
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, sync.effectiveState(false));
        assertFalse(sync.observeMultiStar(SamsungHighRefresh.SystemState.UNKNOWN, SamsungHighRefresh.SystemState.UNKNOWN));
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, sync.effectiveState(false));
        assertEquals(SamsungHighRefresh.SystemState.ON, sync.effectiveState(true));
    }

    @Test public void primaryWinsOverStaleSecondaryAndHandlesRepeatedToggles() {
        String primaryOn = "{\"version\":1,\"settings\":{\"dexHighResolutionExternalDisplay\":true}}";
        String primaryOff = "{\"version\":1,\"settings\":{\"dexHighResolutionExternalDisplay\":false}}";
        String secondaryStaleFalse = "{\"dexHighResolutionExternalDisplay\":false}#0.3#0/0////0/0//#0#";

        var sync = new SamsungHighRefresh.SyncState();
        var r0 = SamsungHighRefresh.readMultiStarConfigured(primaryOff, secondaryStaleFalse, "1");
        assertEquals(SamsungHighRefresh.SystemState.OFF, r0.state());
        assertFalse(sync.observeMultiStar(r0.state(), SamsungHighRefresh.parseMultiStarMaster("1")));

        // OFF -> ON while Secondary stays false
        var r1 = SamsungHighRefresh.readMultiStarConfigured(primaryOn, secondaryStaleFalse, "1");
        assertEquals(SamsungHighRefresh.SystemState.ON, r1.state());
        assertTrue(sync.observeMultiStar(r1.state(), SamsungHighRefresh.parseMultiStarMaster("1")));
        assertEquals(SamsungHighRefresh.SystemState.ON, sync.effectiveState(false));
        assertEquals(SamsungHighRefresh.ActionSource.MULTISTAR, sync.lastActionSource);
        assertEquals(1L, sync.multiStarEventSeq);

        // ON -> OFF while Secondary stays false
        var r2 = SamsungHighRefresh.readMultiStarConfigured(primaryOff, secondaryStaleFalse, "1");
        assertEquals(SamsungHighRefresh.SystemState.OFF, r2.state());
        assertTrue(sync.observeMultiStar(r2.state(), SamsungHighRefresh.parseMultiStarMaster("1")));
        assertEquals(SamsungHighRefresh.SystemState.OFF, sync.effectiveState(true));
        assertEquals(2L, sync.multiStarEventSeq);

        // OFF -> ON again
        var r3 = SamsungHighRefresh.readMultiStarConfigured(primaryOn, secondaryStaleFalse, "1");
        assertTrue(sync.observeMultiStar(r3.state(), SamsungHighRefresh.parseMultiStarMaster("1")));
        assertEquals(SamsungHighRefresh.SystemState.ON, sync.effectiveState(false));
        assertEquals(3L, sync.multiStarEventSeq);

        // Master OFF forces OFF even when Primary says true
        var masterOff = SamsungHighRefresh.readMultiStarConfigured(primaryOn, secondaryStaleFalse, "0");
        assertEquals(SamsungHighRefresh.SystemState.OFF, masterOff.state());
    }
}
