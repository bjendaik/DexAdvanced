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

    @Test public void listsSixPrincipalModulesPlusDevCameraWithDeveloperVisibilityPolicy() {
        assertEquals(java.util.Set.of("bypass", "displaycontrol", "phonemirror", "multimonitor", "dexweb", "spen", "camera"),
                ModuleRegistry.visibleSpecs().stream()
                .filter(spec -> spec.kind != ModuleRegistry.Kind.MOCK_REGRESSION)
                .map(spec -> spec.id).collect(java.util.stream.Collectors.toSet()));
        assertNull(ModuleRegistry.find("devtest"));
        assertNull(ModuleRegistry.find("batterymonitor"));
        assertNull(ModuleRegistry.find("displayinventory"));
        assertTrue(ModuleRegistry.MOCK_SPECS.isEmpty());
        assertEquals(7, ModuleRegistry.ALL.size());
        for (String principal : java.util.List.of("bypass", "displaycontrol", "phonemirror", "multimonitor", "dexweb", "spen")) {
            assertTrue(ModuleRegistry.isPrincipal(principal));
            assertNotNull(ModuleRegistry.find(principal));
        }

        var camera = ModuleRegistry.find("camera");
        assertNotNull(camera);
        assertFalse(ModuleRegistry.isPrincipal("camera"));
        assertEquals(java.util.Set.of(com.dexadvanced.sdk.ResourceCatalog.CAMERA_PREVIEW), camera.resources);
        assertFalse(ModuleRegistry.isVisibleInCatalog(camera, ModuleReleaseState.DEV, false, false));
        assertTrue(ModuleRegistry.isVisibleInCatalog(camera, ModuleReleaseState.DEV, true, false));
        assertTrue(ModuleRegistry.isVisibleInCatalog(camera, ModuleReleaseState.DEV, false, true));

        var resources = new com.dexadvanced.sdk.ResourceManager();
        var phoneMirror = ModuleRegistry.find("phonemirror");
        assertNotNull(phoneMirror);
        assertNull(resources.acquire("phonemirror", phoneMirror.resources));
        assertNull(resources.acquire("camera", camera.resources));
        assertNotNull(resources.acquire("other", camera.resources));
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
