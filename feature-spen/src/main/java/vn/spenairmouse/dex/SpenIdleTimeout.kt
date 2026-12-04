package vn.spenairmouse.dex

internal enum class PenPowerMode { ACTIVE, LIGHT_STANDBY, DEEP_STANDBY }

internal data class PenIdleStep(
    val mode: PenPowerMode,
    val listenForMotion: Boolean,
    val checkAfterMillis: Long?
)

internal object SpenIdleTimeout {
    const val LIGHT_AFTER = 3_000L
    const val WINDOW_MILLIS = 600L
    private const val DEEP_AFTER = 15_000L

    fun nextStep(lastActivityAt: Long, now: Long): PenIdleStep {
        val idle = now - lastActivityAt
        if (idle < LIGHT_AFTER) return PenIdleStep(PenPowerMode.ACTIVE, true, LIGHT_AFTER - idle)
        if (idle >= DEEP_AFTER) return PenIdleStep(PenPowerMode.DEEP_STANDBY, false, null)

        // Without a sample-rate setting in the SDK, alternate quiet and listening windows.
        val lightIdle = idle - LIGHT_AFTER
        val listening = (lightIdle / WINDOW_MILLIS) % 2 == 1L
        val untilNextWindow = WINDOW_MILLIS - lightIdle % WINDOW_MILLIS
        return PenIdleStep(PenPowerMode.LIGHT_STANDBY, listening, minOf(untilNextWindow, DEEP_AFTER - idle))
    }
}
