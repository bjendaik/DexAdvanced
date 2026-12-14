package com.dexadvanced.lab;

import com.dexadvanced.sdk.CoreContract;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CameraContractTest {
    @Test
    public void bundledCameraContractMatchesDevMetadataAndCoreCompatibility() {
        var camera = ModuleRegistry.find("camera");
        assertNotNull(camera);
        assertFalse(ModuleRegistry.isPrincipal("camera"));
        assertEquals(ModuleReleaseState.DEV, camera.releaseState());
        assertEquals("0.1.0-dev.1", camera.version());
        var req = camera.requirements();
        assertEquals(31, req.minSdk());
        assertEquals(2, req.minCoreApiVersion());
        assertTrue(req.compatibleWith(CoreContract.CURRENT, 31));
        assertTrue(req.compatibleWith(CoreContract.CURRENT, 35));
    }
}
