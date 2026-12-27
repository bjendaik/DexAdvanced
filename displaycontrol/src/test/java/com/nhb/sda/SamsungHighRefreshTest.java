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

    @Test public void syncsToggleVerifiesRuntimeAndRollsBackOnFailures() {
        String primaryInitial = "{\"version\":1,\"settings\":{\"keep\":123,\"dexHighResolutionExternalDisplay\":false}}";
        String secondaryInitial = "{\"dexHighResolutionExternalDisplay\":0}#0.3#0/0////0/0//#0#";
        var store = new java.util.HashMap<String, String>();
        store.put(SamsungHighRefresh.MULTISTAR_JSON_REPO, primaryInitial);
        store.put(SamsungHighRefresh.MULTISTAR_ALL_REPO, secondaryInitial);
        var binderState = new boolean[]{false};
        var allowPut = new boolean[]{true};

        SamsungHighRefresh.SettingsAccess settings = new SamsungHighRefresh.SettingsAccess() {
            @Override public String getSecure(String key) { return store.get(key); }
            @Override public boolean putSecure(String key, String value) {
                if (!allowPut[0]) return false;
                store.put(key, value);
                return true;
            }
        };
        SamsungHighRefresh.BinderAccess binder = enabled -> binderState[0] = enabled;

        // Happy path: ON syncs binder + primary + secondary + runtime verified
        var okOn = SamsungHighRefresh.syncMultiStarToggle(
                true, binder, settings,
                () -> binderState[0] ? SamsungHighRefresh.SystemState.ON : SamsungHighRefresh.SystemState.OFF);
        assertTrue(okOn.ok());
        assertTrue(okOn.primarySynced());
        assertTrue(okOn.secondarySynced());
        assertEquals(SamsungHighRefresh.SystemState.ON, okOn.runtimeState());
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parsePrimaryMultiStar(store.get(SamsungHighRefresh.MULTISTAR_JSON_REPO)).state());
        assertTrue(store.get(SamsungHighRefresh.MULTISTAR_ALL_REPO).endsWith("#0.3#0/0////0/0//#0#"));

        // Binder failure leaves MultiStar untouched
        var binderFail = SamsungHighRefresh.syncMultiStarToggle(
                false,
                ignored -> { throw new SecurityException("denied"); },
                settings,
                () -> SamsungHighRefresh.SystemState.ON);
        assertFalse(binderFail.ok());
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parsePrimaryMultiStar(store.get(SamsungHighRefresh.MULTISTAR_JSON_REPO)).state());

        // Settings write failure rolls back Binder to ON
        allowPut[0] = false;
        var writeFail = SamsungHighRefresh.syncMultiStarToggle(
                false, binder, settings, () -> SamsungHighRefresh.SystemState.OFF);
        assertFalse(writeFail.ok());
        assertTrue(binderState[0]);
        allowPut[0] = true;

        // Runtime contradiction rolls back both MultiStar and Binder
        var runtimeFail = SamsungHighRefresh.syncMultiStarToggle(
                false, binder, settings, () -> SamsungHighRefresh.SystemState.ON);
        assertFalse(runtimeFail.ok());
        assertTrue(binderState[0]);
        assertEquals(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.parsePrimaryMultiStar(store.get(SamsungHighRefresh.MULTISTAR_JSON_REPO)).state());
        assertTrue(store.get(SamsungHighRefresh.MULTISTAR_ALL_REPO).contains(":1}"));

        // Runtime unreadable still succeeds and accurately reports UNKNOWN runtime
        var unknownRuntime = SamsungHighRefresh.syncMultiStarToggle(
                false, binder, settings, () -> SamsungHighRefresh.SystemState.UNKNOWN);
        assertTrue(unknownRuntime.ok());
        assertTrue(unknownRuntime.primarySynced());
        assertEquals(SamsungHighRefresh.SystemState.UNKNOWN, unknownRuntime.runtimeState());
    }

    @Test public void multiStarOffTakesPrecedenceInInspectionAndNeverGetsReenabledAsManaged() {
        var multiStarOff = SamsungHighRefresh.assembleInspection(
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
                SamsungHighRefresh.SystemState.ON);
        assertEquals(SamsungHighRefresh.SystemState.OFF, multiStarOff.systemState());
        assertEquals(SamsungHighRefresh.SystemState.OFF, multiStarOff.multiStarState());
        assertEquals(SamsungHighRefresh.SystemState.ON, multiStarOff.runtimeState());
        assertEquals(SamsungHighRefresh.Ownership.NONE,
                SamsungHighRefresh.resolveOwnership(multiStarOff.systemState(), false));
    }
}
