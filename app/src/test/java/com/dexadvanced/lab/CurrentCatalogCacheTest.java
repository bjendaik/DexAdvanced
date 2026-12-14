package com.dexadvanced.lab;

import android.content.Context;
import java.io.IOException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CurrentCatalogCacheTest {
    private static final String BUILD = "a".repeat(40) + "-123-2";
    private static final String SIGNER = "b".repeat(64);
    private final Context context = RuntimeEnvironment.getApplication();

    @Test public void verifiedCatalogSurvivesAnOfflineRetry() throws Exception {
        assertEquals(BUILD, fetch(BUILD, 32, SIGNER, false, catalog(BUILD, 32, SIGNER)).buildId);
        assertThrows(IOException.class, () -> ModuleCatalog.fetchBuildCatalog(
                context, BUILD, 32, SIGNER, true, CurrentCatalogCacheTest::offline));
        assertEquals(BUILD, ModuleCatalog.fetchBuildCatalog(
                context, BUILD, 32, SIGNER, false, CurrentCatalogCacheTest::offline).buildId);
    }

    @Test public void cachedCatalogCannotBeUsedForAnotherBuildVersionOrSigner() throws Exception {
        fetch(BUILD, 32, SIGNER, false, catalog(BUILD, 32, SIGNER));
        assertThrows(IOException.class, () -> ModuleCatalog.fetchBuildCatalog(
                context, BUILD, 33, SIGNER, false, CurrentCatalogCacheTest::offline));
        assertThrows(IOException.class, () -> ModuleCatalog.fetchBuildCatalog(
                context, BUILD, 32, "c".repeat(64), false, CurrentCatalogCacheTest::offline));
        assertThrows(IOException.class, () -> ModuleCatalog.fetchBuildCatalog(
                context, "c".repeat(40) + "-123-2", 32, SIGNER, false, CurrentCatalogCacheTest::offline));
    }

    @Test public void invalidDownloadDoesNotPoisonCacheAndCanBeRetried() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> fetch(BUILD, 32, SIGNER, false, catalog(BUILD, 31, SIGNER)));
        assertThrows(IOException.class, () -> ModuleCatalog.fetchBuildCatalog(
                context, BUILD, 32, SIGNER, false, CurrentCatalogCacheTest::offline));
        assertEquals(32, fetch(BUILD, 32, SIGNER, true, catalog(BUILD, 32, SIGNER)).hostVersionCode);
    }

    private ModuleCatalog.CatalogSnapshot fetch(String build, int code, String signer,
            boolean refresh, String response) throws Exception {
        return ModuleCatalog.fetchBuildCatalog(context, build, code, signer, refresh, () -> response);
    }

    private static String offline() throws IOException {
        throw new IOException("No network");
    }

    private static String catalog(String build, int code, String signer) {
        return """
                {"schemaVersion":2,"sdkApiVersion":1,"hostId":"com.dexadvanced.app",
                 "buildId":"%s","hostVersionCode":%d,"hostSigningSha256":"%s","modules":[]}
                """.formatted(build, code, signer);
    }
}
