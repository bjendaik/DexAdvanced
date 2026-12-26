package com.dexadvanced.multimonitor;

import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * DEV8 clock-domain synchronizer aligning {@code CLOCK_MONOTONIC} logcat timestamps onto
 * {@code CLOCK_BOOTTIME} ({@link SystemClock#elapsedRealtime()}).
 *
 * <p>Fixes the DEV7 ~7.8s discrepancy caused by a permanent global-minimum offset that stayed
 * stale after suspend/deep sleep. Preserves raw event timestamp, normalized timestamp, collector
 * receipt timestamp, estimated delivery latency, drift, and recalibration count.
 */
final class ClockDomainSynchronizer {
    static final int WINDOW_SIZE = 12;
    static final long DRIFT_THRESHOLD_MS = 250L;
    static final long CONVERGENCE_WINDOW_MS = 2_000L;
    static final long MAX_PLAUSIBLE_DELIVERY_LAG_MS = 2_500L;

    enum CalibrationState {
        UNCALIBRATED,
        CALIBRATED_DIRECT,
        CALIBRATED_LOG_WINDOW,
        RECALIBRATED_DISCONTINUITY
    }

    record NormalizedSample(
            long rawMonotonicMs,
            long normalizedMs,
            long receiptMs,
            long offsetUsedMs,
            long estimatedDeliveryLatencyMs,
            long calibrationEpochId,
            long estimatedUncertaintyMs,
            boolean orderingAmbiguous,
            boolean recalibrated
    ) {}

    private final Deque<Long> recentDeltas = new ArrayDeque<>();
    private final Deque<Long> upwardBurst = new ArrayDeque<>();
    private boolean initialized;
    private long currentOffsetMs;
    private long lastDriftMs;
    private long recalibrationCount;
    private long calibrationEpochId;
    private long estimatedUncertaintyMs = -1L;
    private long totalSamples;
    private CalibrationState state = CalibrationState.UNCALIBRATED;

    /** Attempts a direct read of {@code CLOCK_BOOTTIME - CLOCK_MONOTONIC} via Android APIs. */
    static long sampleDirectOffsetMs() {
        try {
            long bootMs = SystemClock.elapsedRealtime();
            long monoMs = System.nanoTime() / 1_000_000L;
            if (bootMs <= 0L || monoMs <= 0L) return Long.MIN_VALUE;
            return bootMs - monoMs;
        } catch (Throwable ignored) {
            return Long.MIN_VALUE;
        }
    }

    /** Directly recalibrates offset (e.g., on resume, phone screen wake, or display reconnect). */
    synchronized boolean recalibrateDirect(long directOffsetMs) {
        if (directOffsetMs == Long.MIN_VALUE) return false;
        boolean changed = false;
        if (!initialized) {
            currentOffsetMs = directOffsetMs;
            initialized = true;
            calibrationEpochId = 1L;
            estimatedUncertaintyMs = 15L;
            state = CalibrationState.CALIBRATED_DIRECT;
            changed = true;
        } else {
            long drift = directOffsetMs - currentOffsetMs;
            if (Math.abs(drift) > DRIFT_THRESHOLD_MS) {
                lastDriftMs = drift;
                currentOffsetMs = directOffsetMs;
                recalibrationCount++;
                calibrationEpochId++;
                estimatedUncertaintyMs = Math.min(Math.abs(drift), 500L);
                recentDeltas.clear();
                upwardBurst.clear();
                state = CalibrationState.RECALIBRATED_DISCONTINUITY;
                changed = true;
            } else {
                estimatedUncertaintyMs = Math.max(5L, Math.abs(drift));
            }
        }
        return changed;
    }

    /** Normalizes one logcat monotonic sample and detects post-suspend clock discontinuities. */
    synchronized NormalizedSample normalize(long rawMonotonicMs, long receiptElapsedMs) {
        if (rawMonotonicMs < 0L || receiptElapsedMs < 0L) {
            return new NormalizedSample(rawMonotonicMs, receiptElapsedMs, receiptElapsedMs,
                    currentOffsetMs, -1L, calibrationEpochId, -1L, true, false);
        }
        totalSamples++;
        long delta = receiptElapsedMs - rawMonotonicMs;
        boolean recalibrated = false;

        if (!initialized) {
            currentOffsetMs = delta;
            initialized = true;
            calibrationEpochId = 1L;
            estimatedUncertaintyMs = 25L;
            state = CalibrationState.CALIBRATED_LOG_WINDOW;
        } else if (delta < currentOffsetMs) {
            // Strictly lower delivery lag within the same epoch -> tighten offset downward.
            long drift = delta - currentOffsetMs;
            if (Math.abs(drift) > DRIFT_THRESHOLD_MS) {
                lastDriftMs = drift;
                recalibrationCount++;
                calibrationEpochId++;
                state = CalibrationState.RECALIBRATED_DISCONTINUITY;
                recalibrated = true;
                recentDeltas.clear();
            }
            currentOffsetMs = delta;
            upwardBurst.clear();
        } else if (delta - currentOffsetMs > DRIFT_THRESHOLD_MS) {
            // Post-suspend jump OR one stale delayed line. Require 2 consistent upward samples
            // before shifting the epoch upward so a single delayed line never corrupts calibration.
            if (!upwardBurst.isEmpty()) {
                long prevUp = upwardBurst.peekLast();
                if (Math.abs(delta - prevUp) <= CONVERGENCE_WINDOW_MS) {
                    long newOffset = Math.min(prevUp, delta);
                    lastDriftMs = newOffset - currentOffsetMs;
                    currentOffsetMs = newOffset;
                    recalibrationCount++;
                    calibrationEpochId++;
                    state = CalibrationState.RECALIBRATED_DISCONTINUITY;
                    recalibrated = true;
                    recentDeltas.clear();
                    upwardBurst.clear();
                } else {
                    upwardBurst.clear();
                    upwardBurst.addLast(delta);
                }
            } else {
                upwardBurst.addLast(delta);
            }
        } else {
            upwardBurst.clear();
        }

        if (recentDeltas.size() >= WINDOW_SIZE) recentDeltas.removeFirst();
        recentDeltas.addLast(delta);
        updateUncertaintyLocked();

        long normMs = rawMonotonicMs + currentOffsetMs;
        long estLagMs = receiptElapsedMs - normMs;
        boolean ambiguous = estLagMs < -50L || estLagMs > MAX_PLAUSIBLE_DELIVERY_LAG_MS;
        return new NormalizedSample(
                rawMonotonicMs, normMs, receiptElapsedMs, currentOffsetMs,
                estLagMs, calibrationEpochId, estimatedUncertaintyMs, ambiguous, recalibrated);
    }

    private void updateUncertaintyLocked() {
        if (recentDeltas.isEmpty()) {
            estimatedUncertaintyMs = -1L;
            return;
        }
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (long d : recentDeltas) {
            if (d < min) min = d;
            if (d > max) max = d;
        }
        estimatedUncertaintyMs = Math.max(5L, max - min);
    }

    /** Returns safe millisecond delta only when both samples share the same calibration epoch. */
    static long safeDeltaMs(NormalizedSample earlier, NormalizedSample later) {
        if (earlier == null || later == null) return Long.MIN_VALUE;
        if (earlier.calibrationEpochId() > 0 && earlier.calibrationEpochId() == later.calibrationEpochId()) {
            return later.rawMonotonicMs() >= 0 && earlier.rawMonotonicMs() >= 0
                    ? later.rawMonotonicMs() - earlier.rawMonotonicMs()
                    : later.normalizedMs() - earlier.normalizedMs();
        }
        return Long.MIN_VALUE;
    }

    synchronized long offsetMs() { return initialized ? currentOffsetMs : 0L; }
    synchronized boolean hasOffset() { return initialized; }
    synchronized long lastDriftMs() { return lastDriftMs; }
    synchronized long recalibrationCount() { return recalibrationCount; }
    synchronized long epochId() { return calibrationEpochId; }
    synchronized long estimatedUncertaintyMs() { return estimatedUncertaintyMs; }
    synchronized long totalSamples() { return totalSamples; }
    synchronized CalibrationState calibrationState() { return state; }

    synchronized String formatStatus() {
        return "state=" + state.name()
                + " epoch=" + calibrationEpochId
                + " offsetMs=" + (initialized ? currentOffsetMs : "UNKNOWN")
                + " uncertaintyMs=" + (estimatedUncertaintyMs >= 0 ? estimatedUncertaintyMs : "UNKNOWN")
                + " lastDriftMs=" + lastDriftMs
                + " recalibrations=" + recalibrationCount
                + " samples=" + totalSamples;
    }
}
