package com.dexadvanced.phonemirror

/**
 * Pure heuristic detector for active biometric / device-credential prompts across
 * AOSP and Samsung One UI system dumps (`biometric`, `fingerprint`, `face`, `window`).
 *
 * Intentionally ignores passive LockScreen (`com.android.systemui` Keyguard) fingerprint
 * listeners so the phone screen stays off while locked on a desk unless an actual
 * biometric prompt/dialog is actively requesting user authentication.
 */
object BiometricPromptDetector {
    private val WINDOW_INDICATORS = listOf(
        "com.samsung.android.biometrics.app.setting",
        "BiometricPrompt",
        "AuthContainerView",
        "BiometricDialog",
        "FingerprintDialog",
        "FacePrompt",
        "ConfirmDeviceCredential",
        "ConfirmLockPassword",
        "ConfirmLockPattern",
        "com.samsung.android.samsungpass",
        "com.samsung.android.authfw",
    )

    private val NON_PROMPT_WINDOW_MARKERS = listOf(
        "NotificationShade",
        "StatusBar",
        "NavigationBar",
        "InputMethod",
        "EdgePanel",
        "CocktailBar",
        "BiometricPromptTest", // ignore nothing real, guard against keyguard only
        "Bouncer",
    )

    fun isBiometricAuthActive(
        biometricDump: String,
        fingerprintDump: String,
        faceDump: String,
        windowDump: String,
    ): Boolean {
        if (hasActiveBiometricSession(biometricDump)) return true
        if (hasVisibleBiometricWindow(windowDump)) return true
        if (hasNonKeyguardBiometricClient(fingerprintDump)) return true
        if (hasNonKeyguardBiometricClient(faceDump)) return true
        return false
    }

    internal fun hasActiveBiometricSession(dump: String): Boolean {
        if (dump.isBlank()) return false
        for (rawLine in dump.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("Previous", ignoreCase = true) ||
                line.startsWith("Last", ignoreCase = true) ||
                line.startsWith("History", ignoreCase = true)
            ) {
                continue
            }
            if (line.contains("Current AuthSession:", ignoreCase = true) ||
                line.contains("Current session:", ignoreCase = true)
            ) {
                val value = line.substringAfter(':').trim()
                if (isNonEmptyActiveValue(value)) return true
            }
            if (line.contains("STATE_AUTH_STARTED", ignoreCase = true) ||
                line.contains("STATE_AUTH_PAUSED", ignoreCase = true) ||
                line.contains("STATE_AUTHENTICATING", ignoreCase = true) ||
                line.contains("STATE_CLIENT_AUTHENTICATING", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    internal fun hasVisibleBiometricWindow(windowDump: String): Boolean {
        if (windowDump.isBlank()) return false
        var currentHasBiometricTitle = false
        var currentExplicitlyHidden = false

        fun flushBlock(): Boolean = currentHasBiometricTitle && !currentExplicitlyHidden

        for (rawLine in windowDump.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            // `dumpsys window windows` starts each window block with `Window #N Window{...}`.
            // `dumpsys window visible-apps` lists single lines per visible window/token.
            if (line.startsWith("Window #") || line.startsWith("Window{")) {
                if (flushBlock()) return true
                val matchesPrompt = WINDOW_INDICATORS.any { line.contains(it, ignoreCase = true) }
                val matchesExclusion = NON_PROMPT_WINDOW_MARKERS.any {
                    line.contains(it, ignoreCase = true)
                } && !line.contains("com.samsung.android.biometrics.app.setting", ignoreCase = true)
                currentHasBiometricTitle = matchesPrompt && !matchesExclusion
                currentExplicitlyHidden = line.contains("isVisible=false", ignoreCase = true) ||
                    line.contains("mViewVisibility=0x8", ignoreCase = true) ||
                    line.contains("mViewVisibility=0x4", ignoreCase = true) ||
                    line.contains("mHasSurface=false", ignoreCase = true)
            } else if (currentHasBiometricTitle) {
                if (line.contains("mViewVisibility=0x8", ignoreCase = true) ||
                    line.contains("mViewVisibility=0x4", ignoreCase = true) ||
                    line.contains("isVisible=false", ignoreCase = true) ||
                    line.contains("isOnScreen=false", ignoreCase = true) ||
                    line.contains("mHasSurface=false", ignoreCase = true)
                ) {
                    currentExplicitlyHidden = true
                }
            } else {
                // `visible-apps` / `tokens` formats without `Window{` prefix
                if ((line.contains("ActivityRecord{", ignoreCase = true) ||
                        line.contains("WindowToken{", ignoreCase = true)) &&
                    WINDOW_INDICATORS.any { line.contains(it, ignoreCase = true) }
                ) {
                    return true
                }
            }
        }
        return flushBlock()
    }

    internal fun hasNonKeyguardBiometricClient(dump: String): Boolean {
        if (dump.isBlank()) return false
        for (rawLine in dump.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("Previous", ignoreCase = true) ||
                line.startsWith("Last", ignoreCase = true) ||
                line.startsWith("History", ignoreCase = true)
            ) {
                continue
            }
            val isCurrentLine = line.startsWith("Current operation:", ignoreCase = true) ||
                line.startsWith("Current client:", ignoreCase = true) ||
                line.startsWith("ClientMonitor:", ignoreCase = true) ||
                line.contains("AuthenticationClient", ignoreCase = true)
            if (!isCurrentLine) continue

            val payload = if (line.contains(':')) line.substringAfter(':').trim() else line
            if (!isNonEmptyActiveValue(payload)) continue

            // Ignore passive Keyguard / LockScreen SystemUI sensor listeners unless BiometricPrompt / AuthSession reported it.
            val isPassiveSystemUi = line.contains("com.android.systemui", ignoreCase = true) &&
                !line.contains("BiometricPrompt", ignoreCase = true)
            val isKeyguardFlag = line.contains("isKeyguard=true", ignoreCase = true)
            if (isPassiveSystemUi || isKeyguardFlag) continue

            if (line.contains("AuthenticationClient", ignoreCase = true) ||
                line.contains("BiometricPrompt", ignoreCase = true) ||
                line.contains("DetectInteractionClient", ignoreCase = true) ||
                line.contains("owner=", ignoreCase = true) ||
                line.contains("package=", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun isNonEmptyActiveValue(value: String): Boolean {
        if (value.isEmpty()) return false
        val lower = value.lowercase()
        return lower != "null" &&
            lower != "(null)" &&
            lower != "none" &&
            lower != "(none)" &&
            lower != "0" &&
            !lower.startsWith("null ") &&
            !lower.startsWith("null,")
    }
}
