package com.dexadvanced.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReportTest {
    @Test
    fun includesRootCauseAndAppLocationWithoutExceptionMessages() {
        val cause = IllegalStateException("http://192.168.1.9:8090/session-token").apply {
            stackTrace = arrayOf(
                StackTraceElement("android.os.Binder", "call", "Binder.java", 40),
                StackTraceElement("dev.dexweb.DexService", "run", "DexService.java", 193),
            )
        }
        val error = RuntimeException("Private receiver name", cause)

        val report = formatCrash(error)

        assertTrue(report.startsWith("dev.dexweb.DexService.run(DexService.java:193)"))
        assertTrue(report.contains("java.lang.IllegalStateException"))
        assertTrue(report.contains("java.lang.RuntimeException"))
        assertFalse(report.contains("session-token"))
        assertFalse(report.contains("192.168.1.9"))
        assertFalse(report.contains("Private receiver name"))
    }

    @Test
    fun excludesPathsThatAreNotSourceFileNames() {
        val error = IllegalStateException().apply {
            stackTrace = arrayOf(StackTraceElement("com.dexadvanced.app.MainActivity", "onCreate", "/data/local/user/Notes.kt", 45))
        }

        val report = formatCrash(error)

        assertTrue(report.contains("MainActivity.onCreate(?:45)"))
        assertFalse(report.contains("/data/local"))
    }
}
