package com.dexadvanced.lab;

import org.junit.Test;
import static org.junit.Assert.*;

public class ModuleRegistryTest {
    @Test public void detectsExactInstalledSplit() {
        assertFalse(ModuleRegistry.contains(null, "testmodule"));
        assertFalse(ModuleRegistry.contains(new String[]{"config.en"}, "testmodule"));
        assertFalse(ModuleRegistry.contains(new String[]{"testmodule.config.en"}, "testmodule"));
        assertTrue(ModuleRegistry.contains(new String[]{"testmodule"}, "testmodule"));
    }

    @Test public void listsOnlyTheSixStableModulesWithNoDevOrMockModules() {
        assertEquals(java.util.Set.of("bypass", "displaycontrol", "phonemirror", "multimonitor", "dexweb", "spen"),
                ModuleRegistry.visibleSpecs().stream()
                .filter(spec -> spec.kind != ModuleRegistry.Kind.MOCK_REGRESSION)
                .map(spec -> spec.id).collect(java.util.stream.Collectors.toSet()));
        assertNull(ModuleRegistry.find("devtest"));
        assertNull(ModuleRegistry.find("batterymonitor"));
        assertNull(ModuleRegistry.find("displayinventory"));
        assertTrue(ModuleRegistry.MOCK_SPECS.isEmpty());
        assertEquals(6, ModuleRegistry.ALL.size());
        for (String principal : java.util.List.of("bypass", "displaycontrol", "phonemirror", "multimonitor", "dexweb", "spen")) {
            assertTrue(ModuleRegistry.isPrincipal(principal));
            assertNotNull(ModuleRegistry.find(principal));
        }
    }

    @Test public void spenUsesTheHostNavigationInsteadOfAStandaloneActivity() {
        var spen = ModuleRegistry.find("spen");
        assertNotNull(spen.entryClass);
        assertNull(spen.activityClass);
    }

    @Test(expected = java.io.IOException.class)
    public void rejectsInvalidManifest() throws Exception {
        ApkIdentity.requireManifest(new byte[0]);
    }
}
