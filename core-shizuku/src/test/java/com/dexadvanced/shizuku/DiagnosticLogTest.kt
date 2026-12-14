package com.dexadvanced.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogTest {
    @Test fun removesSigningCredentialsAndPrivateKeyBlocks() {
        val result = DiagnosticLog.redact("""
            LAB_KEYSTORE_BASE64=c29tZS10ZXN0LXZhbHVl
            LAB_KEY_PASSWORD=private-test-password
            -----BEGIN PRIVATE KEY-----
            sample-private-key-material
            -----END PRIVATE KEY-----
            at com.dexadvanced.lab.MainActivity.onCreate(MainActivity.kt:145)
        """.trimIndent())
        assertFalse(result.contains("c29tZS10ZXN0LXZhbHVl"))
        assertFalse(result.contains("private-test-password"))
        assertFalse(result.contains("sample-private-key-material"))
        assertTrue(result.contains("MainActivity.kt:145"))
    }
    @Test fun removesCredentialsAndAddressesWithoutLosingStackFrames() {
        val result = DiagnosticLog.redact("""
            Authorization: Bearer abc.def
            token=private-value; endpoint=https://example.test/path?q=private-url
            connected 192.168.1.10 and person@example.org
            at dev.dexweb.DexService.run(DexService.java:225)
            Suppressed: java.io.IOException
            Caused by: android.os.DeadObjectException
        """.trimIndent())
        listOf("abc.def", "private-value", "private-url", "192.168.1.10", "person@example.org").forEach {
            assertFalse(result.contains(it))
        }
        assertTrue(result.contains("DexService.java:225"))
        assertTrue(result.contains("Suppressed: java.io.IOException"))
        assertTrue(result.contains("Caused by: android.os.DeadObjectException"))
    }

    @Test fun identifiesTheSplitFromOriginalSourcePackages() {
        assertEquals("dexweb", DiagnosticLog.ownerOf("dev.dexweb.DexService"))
        assertEquals("displaycontrol", DiagnosticLog.ownerOf("com.nhb.sda.DisplayUserService"))
        assertEquals("multimonitor", DiagnosticLog.ownerOf("com.dexadvanced.lab.multimonitor.MultiMonitorFeatureEntry"))
        assertEquals("host", DiagnosticLog.ownerOf("com.dexadvanced.lab.MainActivity"))
        assertEquals("unknown", DiagnosticLog.ownerOf("java.lang.Thread"))
    }
}
