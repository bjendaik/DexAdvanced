package vn.spenairmouse.dex

internal class PenReconnectBackoff {
    private var attempt = 0

    fun nextDelayMillis(): Long? {
        val delay = DELAYS.getOrNull(attempt) ?: return null
        attempt++
        return delay
    }

    fun reset() {
        attempt = 0
    }

    private companion object {
        val DELAYS = longArrayOf(1_000, 3_000, 8_000, 20_000)
    }
}
