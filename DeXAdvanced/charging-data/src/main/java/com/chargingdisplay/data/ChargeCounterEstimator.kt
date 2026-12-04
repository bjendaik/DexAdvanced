package com.chargingdisplay.data

import kotlin.math.roundToLong

internal class ChargeCounterEstimator {
    data class Estimate(val currentUa: Long?, val elapsedMs: Long)
    private data class Point(val chargeUah: Long, val elapsedMs: Long)

    private val history = ArrayDeque<Point>()

    fun observe(chargeUah: Long, elapsedMs: Long): Estimate {
        val previous = history.lastOrNull()
        if (previous != null && (chargeUah < previous.chargeUah || elapsedMs < previous.elapsedMs ||
                elapsedMs - previous.elapsedMs > MAX_GAP_MS)) {
            reset()
        }
        val last = history.lastOrNull()
        if (last == null || elapsedMs - last.elapsedMs >= SAMPLE_SPACING_MS) {
            history.addLast(Point(chargeUah, elapsedMs))
        }
        while (elapsedMs - history.first().elapsedMs > MAX_WINDOW_MS) history.removeFirst()

        val start = history.first()
        val durationMs = elapsedMs - start.elapsedMs
        val gainedUah = chargeUah - start.chargeUah
        // Convert net gain per millisecond into microamperes over the sampling window.
        val currentUa = if (durationMs >= MIN_WINDOW_MS && gainedUah > 0) {
            (gainedUah * 3_600_000.0 / durationMs).roundToLong()
        } else null
        return Estimate(currentUa, durationMs)
    }

    fun reset() = history.clear()

    companion object {
        const val MIN_WINDOW_MS = 30_000L
        private const val MAX_WINDOW_MS = 90_000L
        private const val MAX_GAP_MS = 12_000L
        private const val SAMPLE_SPACING_MS = 1_000L
    }
}
