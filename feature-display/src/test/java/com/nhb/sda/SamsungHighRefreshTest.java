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
}
