package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class AppPacingControllerTest {
    @Test public void consecutiveWiredChangesRetainThePhonePolicyFromBeforeTheConnection() {
        var original = AppPacingController.forPanelMode(new AppPacingController.PanelMode(1, new ModeSpec(1080, 2340, 60)));
        var standalone = AppPacingController.forPanelMode(new AppPacingController.PanelMode(2, new ModeSpec(1440, 3120, 60)));
        var docked = AppPacingController.forPanelMode(new AppPacingController.PanelMode(3, new ModeSpec(1440, 3120, 120)));
        var before = AppPacingController.phoneChange(null, "phone:99", "99", original, standalone, 60, "");
        var first = AppPacingController.phoneChange(before, "phone:99", "99", standalone, docked, 120, "monitor");
        var second = AppPacingController.phoneChange(first, "phone:99", "99", docked, original, 60, "monitor");
        assertEquals("monitor", second.wiredDisplay());
        assertSame(before, second.beforeWired());
        assertEquals(standalone, second.beforeWired().applied());
        assertEquals(original, second.original());
        assertNull(AppPacingController.phoneChange(null, "phone:99", "99", original, docked, 120, "monitor").beforeWired());
    }

    @Test public void decodesPhonePolicyFromEarlierVersions() {
        var policy = new AppPacingController.Policy(2, List.of(
                Float.floatToIntBits(119.5f), Float.floatToIntBits(120.5f),
                Float.floatToIntBits(59.5f), Float.floatToIntBits(60.5f),
                Float.floatToIntBits(119.5f), Float.floatToIntBits(120.5f),
                Float.floatToIntBits(59.5f), Float.floatToIntBits(60.5f)));
        assertEquals(policy, AppPacingController.Policy.decode(policy.encode()));
    }
    @Test public void panelPolicyPinsOnlyTheChosenModeAndRate() {
        var mode = new AppPacingController.PanelMode(8, new ModeSpec(1440, 3120, 120));
        var policy = AppPacingController.forPanelMode(mode);
        assertEquals(8, policy.mode());
        assertFalse(policy.legacy());
        for (int i = 0; i < policy.bounds().size(); i += 2) {
            assertEquals(119.5f, Float.intBitsToFloat(policy.bounds().get(i)), 0);
            assertEquals(120.5f, Float.intBitsToFloat(policy.bounds().get(i + 1)), 0);
        }
    }

    public static final class FakeLegacySpecs {
        public int defaultMode;
        public float primaryRefreshRateMin;
        public float primaryRefreshRateMax;
        public float appRequestRefreshRateMin;
        public float appRequestRefreshRateMax;
        public boolean allowGroupSwitching = true;
    }

    public static final class FakeModernRange {
        public float min;
        public float max;
    }

    public static final class FakeModernGroup {
        public final FakeModernRange physical = new FakeModernRange();
        public final FakeModernRange render = new FakeModernRange();
    }

    public static final class FakeModernSpecs {
        public int defaultMode;
        public final FakeModernGroup primaryRanges = new FakeModernGroup();
        public final FakeModernGroup appRequestRanges = new FakeModernGroup();
    }

    public static final class FakeLegacyDisplayMode {
        public int id;
        public int width;
        public int height;
        public float refreshRate;
        FakeLegacyDisplayMode(int id, int width, int height, float refreshRate) {
            this.id = id;
            this.width = width;
            this.height = height;
            this.refreshRate = refreshRate;
        }
    }

    public static final class FakeDynamicDisplayInfo {
        public final FakeLegacyDisplayMode[] supportedDisplayModes;
        FakeDynamicDisplayInfo(FakeLegacyDisplayMode... modes) {
            this.supportedDisplayModes = modes;
        }
    }

    @Test public void android13LegacySpecsReadWriteReadbackAndRollbackPreserveOriginalPolicy() throws Exception {
        var specs = new FakeLegacySpecs();
        specs.defaultMode = 1;
        specs.primaryRefreshRateMin = 60f;
        specs.primaryRefreshRateMax = 120f;
        specs.appRequestRefreshRateMin = 48f;
        specs.appRequestRefreshRateMax = 120f;

        var original = AppPacingController.readFromSpecs(specs);
        assertTrue(original.legacy());
        assertEquals(4, original.bounds().size());
        assertTrue(original.encode().startsWith("L:1:"));
        assertEquals(original, AppPacingController.Policy.decode(original.encode()));

        var targetMode = new AppPacingController.PanelMode(3, new ModeSpec(1440, 3088, 120));
        var applied = AppPacingController.forPanelMode(targetMode, true);
        assertTrue(applied.legacy());
        AppPacingController.applyToSpecs(specs, applied);

        var readBack = AppPacingController.readFromSpecs(specs);
        assertEquals(applied, readBack);
        assertEquals(3, specs.defaultMode);
        assertEquals(119.5f, specs.primaryRefreshRateMin, 0.001f);
        assertEquals(120.5f, specs.primaryRefreshRateMax, 0.001f);
        assertEquals(119.5f, specs.appRequestRefreshRateMin, 0.001f);
        assertEquals(120.5f, specs.appRequestRefreshRateMax, 0.001f);
        assertTrue(specs.allowGroupSwitching);

        // Rollback restores exact pre-existing bounds
        AppPacingController.applyToSpecs(specs, original);
        assertEquals(original, AppPacingController.readFromSpecs(specs));
        assertEquals(60f, specs.primaryRefreshRateMin, 0.001f);
        assertEquals(48f, specs.appRequestRefreshRateMin, 0.001f);
    }

    @Test public void modernSpecsRemainUnchangedAndDecodePreviousJournalFormat() throws Exception {
        var specs = new FakeModernSpecs();
        specs.defaultMode = 4;
        specs.primaryRanges.physical.min = 60f;
        specs.primaryRanges.physical.max = 120f;
        specs.primaryRanges.render.min = 24f;
        specs.primaryRanges.render.max = 120f;
        specs.appRequestRanges.physical.min = 60f;
        specs.appRequestRanges.physical.max = 120f;
        specs.appRequestRanges.render.min = 10f;
        specs.appRequestRanges.render.max = 120f;

        var original = AppPacingController.readFromSpecs(specs);
        assertFalse(original.legacy());
        assertEquals(8, original.bounds().size());
        assertFalse(original.encode().startsWith("L:"));
        assertEquals(original, AppPacingController.Policy.decode(original.encode()));

        var applied = AppPacingController.forPanelMode(new AppPacingController.PanelMode(5, new ModeSpec(1440, 3120, 120)), false);
        AppPacingController.applyToSpecs(specs, applied);
        assertEquals(applied, AppPacingController.readFromSpecs(specs));
        AppPacingController.applyToSpecs(specs, original);
        assertEquals(original, AppPacingController.readFromSpecs(specs));
    }

    @Test public void parsesLegacyDisplayModeUsingRefreshRateFallback() throws Exception {
        var info = new FakeDynamicDisplayInfo(
                new FakeLegacyDisplayMode(1, 1440, 3088, 60f),
                new FakeLegacyDisplayMode(2, 1440, 3088, 120f));
        var parsed = AppPacingController.parsePanelModes(info);
        assertEquals(2, parsed.size());
        assertEquals(60f, parsed.get(0).timing().hz(), 0.01f);
        assertEquals(120f, parsed.get(1).timing().hz(), 0.01f);
    }

    @Test public void decodesBothLegacyAndPreviousVersionPolicyFormats() {
        String priorModern = "7:" + Float.floatToIntBits(59.5f) + "," + Float.floatToIntBits(60.5f) + ","
                + Float.floatToIntBits(59.5f) + "," + Float.floatToIntBits(60.5f) + ","
                + Float.floatToIntBits(59.5f) + "," + Float.floatToIntBits(60.5f) + ","
                + Float.floatToIntBits(59.5f) + "," + Float.floatToIntBits(60.5f);
        var modernDecoded = AppPacingController.Policy.decode(priorModern);
        assertFalse(modernDecoded.legacy());
        assertEquals(7, modernDecoded.mode());
        assertEquals(8, modernDecoded.bounds().size());

        String legacyFour = "3:" + Float.floatToIntBits(59.5f) + "," + Float.floatToIntBits(120.5f) + ","
                + Float.floatToIntBits(48f) + "," + Float.floatToIntBits(120f);
        var legacyDecoded = AppPacingController.Policy.decode(legacyFour);
        assertTrue(legacyDecoded.legacy());
        assertEquals(3, legacyDecoded.mode());
        assertEquals(4, legacyDecoded.bounds().size());
        assertEquals("L:" + legacyFour, legacyDecoded.encode());
    }

    @Test public void splitsPhysicalAndRenderRateInModernSpecs() throws Exception {
        var specs = new FakeModernSpecs();
        specs.defaultMode = 1;
        specs.primaryRanges.physical.min = 0f;
        specs.primaryRanges.physical.max = 120f;
        specs.primaryRanges.render.min = 0f;
        specs.primaryRanges.render.max = 120f;
        specs.appRequestRanges.physical.min = 0f;
        specs.appRequestRanges.physical.max = 120f;
        specs.appRequestRanges.render.min = 0f;
        specs.appRequestRanges.render.max = 120f;

        var mode120 = new AppPacingController.PanelMode(2, new ModeSpec(1440, 3120, 120));
        var splitPolicy = AppPacingController.forPanelModeAndRenderRate(mode120, 60f, false);
        AppPacingController.applyToSpecs(specs, splitPolicy);
        assertEquals(119.5f, specs.primaryRanges.physical.min, 0.001f);
        assertEquals(120.5f, specs.primaryRanges.physical.max, 0.001f);
        assertEquals(59.5f, specs.primaryRanges.render.min, 0.001f);
        assertEquals(60.5f, specs.primaryRanges.render.max, 0.001f);
        assertEquals(splitPolicy, AppPacingController.readFromSpecs(specs));
    }
}
