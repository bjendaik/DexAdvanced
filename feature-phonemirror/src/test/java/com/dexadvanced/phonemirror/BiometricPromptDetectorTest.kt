package com.dexadvanced.phonemirror

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BiometricPromptDetectorTest {
    @Test
    fun idleSystemDumpsDoNotTriggerWake() {
        val biometricDump = """
            Current AuthSession: null
            Previous AuthSession: {State=7, Sensors=[0], Client=com.example.bank}
        """.trimIndent()
        val fingerprintDump = """
            Current operation: null
            Pending operations: 0
        """.trimIndent()
        val faceDump = """
            Current client: (none)
        """.trimIndent()
        val windowDump = """
            Window #1 Window{1234 u0 com.android.systemui/NotificationShade}:
              mHasSurface=true mViewVisibility=0x0
            Window #2 Window{5678 u0 com.dexadvanced.app/com.dexadvanced.app.MainActivity}:
              mHasSurface=true mViewVisibility=0x0
        """.trimIndent()

        assertFalse(
            BiometricPromptDetector.isBiometricAuthActive(
                biometricDump = biometricDump,
                fingerprintDump = fingerprintDump,
                faceDump = faceDump,
                windowDump = windowDump,
            ),
        )
    }

    @Test
    fun passiveKeyguardFingerprintOnLockScreenDoesNotTriggerWake() {
        val fingerprintDump = """
            Current operation: {com.android.server.biometrics.sensors.fingerprint.aidl.FingerprintAuthenticationClient, owner=com.android.systemui, isKeyguard=true}
        """.trimIndent()

        assertFalse(
            BiometricPromptDetector.isBiometricAuthActive(
                biometricDump = "Current AuthSession: null",
                fingerprintDump = fingerprintDump,
                faceDump = "Current operation: null",
                windowDump = "Window #0 Window{aa u0 StatusBar}",
            ),
        )
    }

    @Test
    fun activeBiometricServiceAuthSessionTriggersWake() {
        val biometricDump = """
            Current AuthSession: {AuthSession, State=STATE_AUTH_STARTED, UserId=0, Client=com.vnpay.bank}
        """.trimIndent()

        assertTrue(
            BiometricPromptDetector.isBiometricAuthActive(
                biometricDump = biometricDump,
                fingerprintDump = "",
                faceDump = "",
                windowDump = "",
            ),
        )
    }

    @Test
    fun visibleSamsungBiometricsWindowTriggersWake() {
        val windowDump = """
            Window #0 Window{abcd u0 com.samsung.android.biometrics.app.setting/com.samsung.android.biometrics.app.setting.prompt.BiometricPromptActivity}:
              mViewVisibility=0x0 mHasSurface=true isVisible=true
        """.trimIndent()

        assertTrue(
            BiometricPromptDetector.isBiometricAuthActive(
                biometricDump = "",
                fingerprintDump = "",
                faceDump = "",
                windowDump = windowDump,
            ),
        )
    }

    @Test
    fun hiddenBiometricWindowDoesNotTriggerWake() {
        val windowDump = """
            Window #0 Window{abcd u0 com.samsung.android.biometrics.app.setting/PromptActivity}:
              mViewVisibility=0x8 mHasSurface=false isVisible=false
        """.trimIndent()

        assertFalse(
            BiometricPromptDetector.isBiometricAuthActive(
                biometricDump = "Current AuthSession: null",
                fingerprintDump = "Current operation: null",
                faceDump = "Current operation: null",
                windowDump = windowDump,
            ),
        )
    }

    @Test
    fun thirdPartyAppFingerprintClientTriggersWake() {
        val fingerprintDump = """
            Current operation: {com.android.server.biometrics.sensors.fingerprint.aidl.FingerprintAuthenticationClient, owner=com.vietcombank.smartbanking}
        """.trimIndent()

        assertTrue(
            BiometricPromptDetector.isBiometricAuthActive(
                biometricDump = "",
                fingerprintDump = fingerprintDump,
                faceDump = "",
                windowDump = "",
            ),
        )
    }
}
