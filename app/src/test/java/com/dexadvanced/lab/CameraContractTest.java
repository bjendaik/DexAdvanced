package com.dexadvanced.lab;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import com.dexadvanced.sdk.CoreContract;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CameraContractTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();

    @Test
    public void bundledCameraContractMatchesStableMetadataAndCoreCompatibility() {
        var camera = ModuleRegistry.find("camera");
        assertNotNull(camera);
        assertFalse(ModuleRegistry.isPrincipal("camera"));
        assertEquals(ModuleReleaseState.STABLE, camera.releaseState());
        assertTrue(ModuleRegistry.isVisibleInCatalog(camera, camera.releaseState(), false, false));
        var req = camera.requirements();
        assertEquals(31, req.minSdk());
        assertEquals(2, req.minCoreApiVersion());
        assertTrue(req.compatibleWith(CoreContract.CURRENT, 31));
        assertTrue(req.compatibleWith(CoreContract.CURRENT, 35));
    }

    @Test
    public void readsTheInstalledCameraRevisionFromItsOwnApkWithoutACatalog() throws Exception {
        var apk = files.newFile("installed-camera.apk");
        try (var zip = new ZipOutputStream(new FileOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry("assets/dexadvanced/modules/camera.json"));
            zip.write("""
                    {"id":"camera","version":"0.1.0-dev.3","releaseState":"dev"}
                    """.getBytes(StandardCharsets.UTF_8));
        }
        var context = RuntimeEnvironment.getApplication();
        var info = new PackageInfo();
        info.packageName = context.getPackageName();
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.splitNames = new String[] { "camera" };
        info.applicationInfo.splitSourceDirs = new String[] { apk.getAbsolutePath() };
        shadowOf(context.getPackageManager()).installPackage(info);

        assertEquals(new CatalogPolicy.ModuleRevision("0.1.0-dev.3", ModuleReleaseState.DEV),
                ModuleRegistry.installedRevision(context, "camera"));
    }
}
