package com.dexadvanced.cursorfx

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Low-overhead rolling performance telemetry & adaptive sampling policy for the Low Latency Cursor Engine.
 *
 * Explicitly separates internal `sample-to-render` age and Binder round-trip latency from
 * end-to-end `input-to-photon` latency (which requires external high-speed camera instrumentation).
 */
class CursorPerfMetrics(private val windowSize: Int = 128) {
    private val lock = Any()
    private val binderRttUs = LongArray(windowSize)
    private var binderCount = 0
    private var binderHead = 0

    private val sampleAgeUs = LongArray(windowSize)
    private var ageCount = 0
    private var ageHead = 0

    private var samplesInWindow = 0
    private var framesInWindow = 0
    private var droppedFramesTotal = 0L
    private var effectFramesSkippedTotal = 0L
    private var rateWindowStartNs = 0L
    private var lastSampleRateHz = 0f
    private var lastRenderFps = 0f
    private var lastParticleCount = 0

    data class Snapshot(
        val sampleRateHz: Float = 0f,
        val renderFps: Float = 0f,
        val binderRttP50Ms: Float = 0f,
        val binderRttP95Ms: Float = 0f,
        val sampleAgeP50Ms: Float = 0f,
        val sampleAgeP95Ms: Float = 0f,
        val droppedFrames: Long = 0L,
        val effectFramesSkipped: Long = 0L,
        val particleCount: Int = 0,
    ) {
        fun formatCompact(): String = String.format(
            Locale.US,
            "sample=%.0fHz · render=%.0fFPS · binder p50=%.2fms/p95=%.2fms · age p50=%.2fms/p95=%.2fms · drop=%d · particles=%d",
            sampleRateHz,
            renderFps,
            binderRttP50Ms,
            binderRttP95Ms,
            sampleAgeP50Ms,
            sampleAgeP95Ms,
            droppedFrames,
            particleCount,
        )
    }

    fun reset(nowNs: Long = 0L) = synchronized(lock) {
        binderCount = 0
        binderHead = 0
        ageCount = 0
        ageHead = 0
        samplesInWindow = 0
        framesInWindow = 0
        droppedFramesTotal = 0L
        effectFramesSkippedTotal = 0L
        rateWindowStartNs = nowNs
        lastSampleRateHz = 0f
        lastRenderFps = 0f
        lastParticleCount = 0
    }

    fun recordSample(binderRttNanos: Long, nowNs: Long) = synchronized(lock) {
        binderRttUs[binderHead] = (binderRttNanos / 1_000L).coerceAtLeast(0L)
        binderHead = (binderHead + 1) % windowSize
        if (binderCount < windowSize) binderCount++
        samplesInWindow++
        rollRatesLocked(nowNs)
    }

    fun recordRenderFrame(sampleAgeNanos: Long, droppedFrame: Boolean, effectSkipped: Boolean, particleCount: Int, nowNs: Long) =
        synchronized(lock) {
            if (sampleAgeNanos >= 0L) {
                sampleAgeUs[ageHead] = (sampleAgeNanos / 1_000L).coerceAtLeast(0L)
                ageHead = (ageHead + 1) % windowSize
                if (ageCount < windowSize) ageCount++
            }
            framesInWindow++
            if (droppedFrame) droppedFramesTotal++
            if (effectSkipped) effectFramesSkippedTotal++
            lastParticleCount = particleCount
            rollRatesLocked(nowNs)
        }

    fun snapshot(): Snapshot = synchronized(lock) {
        val (b50, b95) = percentilesMs(binderRttUs, binderCount)
        val (a50, a95) = percentilesMs(sampleAgeUs, ageCount)
        Snapshot(
            sampleRateHz = lastSampleRateHz,
            renderFps = lastRenderFps,
            binderRttP50Ms = b50,
            binderRttP95Ms = b95,
            sampleAgeP50Ms = a50,
            sampleAgeP95Ms = a95,
            droppedFrames = droppedFramesTotal,
            effectFramesSkipped = effectFramesSkippedTotal,
            particleCount = lastParticleCount,
        )
    }

    private fun rollRatesLocked(nowNs: Long) {
        if (rateWindowStartNs == 0L) {
            rateWindowStartNs = nowNs
            return
        }
        val elapsedNs = nowNs - rateWindowStartNs
        if (elapsedNs >= 500_000_000L) {
            val sec = elapsedNs / 1_000_000_000.0
            lastSampleRateHz = (samplesInWindow / sec).toFloat()
            lastRenderFps = (framesInWindow / sec).toFloat()
            samplesInWindow = 0
            framesInWindow = 0
            rateWindowStartNs = nowNs
        }
    }

    companion object {
        /**
         * Computes adaptive target sampling interval in nanoseconds without saturating Binder
         * and without introducing high wakeup lag when moving from idle.
         */
        fun computeAdaptiveSamplePeriodNs(
            requestedHz: Int,
            displayRefreshHz: Float,
            binderP95Ms: Float,
            idleMs: Long,
        ): Long {
            val baseTargetHz = if (requestedHz <= 0) {
                displayRefreshHz.roundToInt().coerceIn(60, 120)
            } else {
                requestedHz.coerceIn(60, 120)
            }
            var periodNs = 1_000_000_000L / baseTargetHz

            // Back off smoothly if Binder RTT p95 exceeds 40% of the sampling period so we never congest Binder.
            val rttNs = (binderP95Ms * 1_000_000f).toLong()
            val minSafePeriodNs = (rttNs * 25L) / 10L
            if (minSafePeriodNs > periodNs) {
                periodNs = minSafePeriodNs.coerceAtMost(33_333_333L) // floor at >=30Hz while active
            }

            // Two-stage low-lag idle power policy (never 120ms wakeup spike like DEV.2!).
            return when {
                idleMs >= 8_000L -> maxOf(periodNs, 66_666_666L) // 15 Hz deep idle
                idleMs >= 1_200L -> maxOf(periodNs, 33_333_333L) // 30 Hz warm idle (~33ms max wakeup)
                else -> periodNs
            }
        }

        private fun percentilesMs(buf: LongArray, count: Int): Pair<Float, Float> {
            if (count <= 0) return 0f to 0f
            val copy = buf.copyOf(count)
            copy.sort()
            val p50Idx = ((count - 1) * 0.50f).roundToInt().coerceIn(0, count - 1)
            val p95Idx = ((count - 1) * 0.95f).roundToInt().coerceIn(0, count - 1)
            return (copy[p50Idx] / 1000f) to (copy[p95Idx] / 1000f)
        }
    }
}
