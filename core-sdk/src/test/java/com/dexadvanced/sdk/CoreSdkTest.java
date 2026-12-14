package com.dexadvanced.sdk;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class CoreSdkTest {
    @Test public void exclusiveOperationsDoNotStopIndependentOnes() {
        ResourceManager resources = new ResourceManager();
        String shared = ResourceCatalog.DISPLAY_WIRELESS_MIRACAST;
        String independent = ResourceCatalog.DISPLAY_VIRTUAL_MIRROR;
        assertNull(resources.acquire("multimonitor", Set.of(shared)));
        assertNull(resources.acquire("phonemirror", Set.of(independent)));
        assertNotNull(resources.acquire("dexweb", Set.of(shared, ResourceCatalog.DISPLAY_VIRTUAL_DEXWEB)));
        assertNull(resources.ownerOf(ResourceCatalog.DISPLAY_VIRTUAL_DEXWEB));
        resources.release("multimonitor");
        assertNull(resources.acquire("dexweb", Set.of(shared)));
        assertEquals("phonemirror", resources.ownerOf(independent));
    }
}
