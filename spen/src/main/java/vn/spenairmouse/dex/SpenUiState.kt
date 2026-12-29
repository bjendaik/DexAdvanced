package vn.spenairmouse.dex

internal data class SpenSwitchUiState(
    val enabled: Boolean,
    val checked: Boolean,
    val starting: Boolean,
)

internal enum class SpenPointerMode { POINTER, SCROLL }

internal enum class SpenConnectionTone { ACTIVE, BUSY, IDLE }

internal object SpenUiStateResolver {
    fun resolveSessionSwitch(
        hardwareAvailable: Boolean,
        sdkPackaged: Boolean,
        running: Boolean,
        starting: Boolean,
    ): SpenSwitchUiState {
        val enabled = hardwareAvailable && sdkPackaged
        val activeStart = enabled && starting && !running
        val checked = enabled && (running || activeStart)
        return SpenSwitchUiState(
            enabled = enabled,
            checked = checked,
            starting = activeStart,
        )
    }

    fun resolveBatteryPercent(
        sessionRunning: Boolean,
        penConnected: Boolean,
        rawBatteryPercent: Int?,
    ): Int? {
        if (!sessionRunning || !penConnected) return null
        return rawBatteryPercent?.takeIf { it in 0..100 }
    }

    fun resolvePointerMode(sessionRunning: Boolean, scrollActive: Boolean): SpenPointerMode =
        if (sessionRunning && scrollActive) SpenPointerMode.SCROLL else SpenPointerMode.POINTER

    fun resolveConnectionTone(
        hardwareAvailable: Boolean,
        sdkPackaged: Boolean,
        hasPermission: Boolean,
        running: Boolean,
        starting: Boolean,
        penConnected: Boolean,
        powerMode: PenPowerMode,
    ): SpenConnectionTone = when {
        !hardwareAvailable || !sdkPackaged || !hasPermission -> SpenConnectionTone.IDLE
        running && penConnected && powerMode == PenPowerMode.ACTIVE -> SpenConnectionTone.ACTIVE
        running || starting -> SpenConnectionTone.BUSY
        else -> SpenConnectionTone.IDLE
    }
}
