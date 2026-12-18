package com.nhb.sda;

/** Event-driven state machine for Adaptive app-pacing (target max Hz <-> 60 Hz idle). */
final class AdaptivePacingController {
    static final long DEFAULT_IDLE_DELAY_MS = 3_000L;
    static final long WAITING_THRESHOLD_MS = 800L;
    static final long FAILURE_BACKOFF_MS = 15_000L;

    enum Action {
        NONE,
        APPLY_TARGET,
        APPLY_IDLE_60
    }

    record Step(RefreshMode.AdaptiveState state, Action action, int targetHz, boolean stateChanged) {}

    private final long idleDelayMs;
    private boolean enabled;
    private boolean capabilityVerified;
    private int targetMaxHz = 60;
    private int idleHz = 60;
    private RefreshMode.AdaptiveState state = RefreshMode.AdaptiveState.INACTIVE;
    private long lastActivityAtMs;
    private long dropBackoffUntilMs;
    private boolean highMotionOrGame;

    AdaptivePacingController() {
        this(DEFAULT_IDLE_DELAY_MS);
    }

    AdaptivePacingController(long idleDelayMs) {
        this.idleDelayMs = Math.max(1_000L, idleDelayMs);
    }

    synchronized Step configure(boolean enable, boolean verified, int maxHz, int idleRate, long nowMs) {
        if (!enable) {
            return stop();
        }
        int clampedMax = Math.max(60, Math.min(240, maxHz));
        int clampedIdle = Math.max(60, Math.min(clampedMax, idleRate));
        boolean changedConfig = !enabled || targetMaxHz != clampedMax || idleHz != clampedIdle
                || capabilityVerified != verified;
        this.enabled = true;
        this.capabilityVerified = verified;
        this.targetMaxHz = clampedMax;
        this.idleHz = clampedIdle;

        if (!verified) {
            boolean changed = state != RefreshMode.AdaptiveState.UNAVAILABLE;
            state = RefreshMode.AdaptiveState.UNAVAILABLE;
            return new Step(state, Action.NONE, 0, changed);
        }

        if (changedConfig || state == RefreshMode.AdaptiveState.INACTIVE || state == RefreshMode.AdaptiveState.UNAVAILABLE) {
            RefreshMode.AdaptiveState prev = state;
            state = RefreshMode.AdaptiveState.ACTIVE;
            lastActivityAtMs = nowMs;
            dropBackoffUntilMs = 0L;
            return new Step(state, Action.APPLY_TARGET, targetMaxHz, prev != state);
        }
        return new Step(state, Action.NONE, targetMaxHz, false);
    }

    synchronized Step stop() {
        boolean changed = enabled || state != RefreshMode.AdaptiveState.INACTIVE;
        enabled = false;
        capabilityVerified = false;
        highMotionOrGame = false;
        dropBackoffUntilMs = 0L;
        state = RefreshMode.AdaptiveState.INACTIVE;
        return new Step(state, Action.NONE, 0, changed);
    }

    synchronized Step onUserActivity(long nowMs) {
        lastActivityAtMs = Math.max(lastActivityAtMs, nowMs);
        if (!enabled || !capabilityVerified) {
            return new Step(state, Action.NONE, 0, false);
        }
        if (state == RefreshMode.AdaptiveState.POWER_SAVING) {
            state = RefreshMode.AdaptiveState.ACTIVE;
            return new Step(state, Action.APPLY_TARGET, targetMaxHz, true);
        }
        if (state == RefreshMode.AdaptiveState.WAITING_IDLE) {
            state = RefreshMode.AdaptiveState.ACTIVE;
            return new Step(state, Action.NONE, targetMaxHz, true);
        }
        return new Step(state, Action.NONE, targetMaxHz, false);
    }

    synchronized Step onMotionState(boolean activeHighMotionOrGame, long nowMs) {
        boolean wasActive = this.highMotionOrGame;
        this.highMotionOrGame = activeHighMotionOrGame;
        if (activeHighMotionOrGame || wasActive) {
            lastActivityAtMs = Math.max(lastActivityAtMs, nowMs);
        }
        if (activeHighMotionOrGame) {
            if (enabled && capabilityVerified) {
                if (state == RefreshMode.AdaptiveState.POWER_SAVING) {
                    state = RefreshMode.AdaptiveState.ACTIVE;
                    return new Step(state, Action.APPLY_TARGET, targetMaxHz, true);
                }
                if (state == RefreshMode.AdaptiveState.WAITING_IDLE) {
                    state = RefreshMode.AdaptiveState.ACTIVE;
                    return new Step(state, Action.NONE, targetMaxHz, true);
                }
            }
        }
        return new Step(state, Action.NONE, currentTargetHz(), false);
    }

    synchronized Step onTick(long nowMs) {
        if (!enabled || !capabilityVerified || targetMaxHz <= idleHz) {
            return new Step(state, Action.NONE, currentTargetHz(), false);
        }
        if (highMotionOrGame) {
            lastActivityAtMs = Math.max(lastActivityAtMs, nowMs);
        }
        if (highMotionOrGame || nowMs < dropBackoffUntilMs) {
            if (state == RefreshMode.AdaptiveState.WAITING_IDLE) {
                state = RefreshMode.AdaptiveState.ACTIVE;
                return new Step(state, Action.NONE, targetMaxHz, true);
            }
            return new Step(state, Action.NONE, currentTargetHz(), false);
        }
        long idleElapsed = Math.max(0L, nowMs - lastActivityAtMs);
        if (idleElapsed >= idleDelayMs) {
            if (state != RefreshMode.AdaptiveState.POWER_SAVING) {
                state = RefreshMode.AdaptiveState.POWER_SAVING;
                return new Step(state, Action.APPLY_IDLE_60, idleHz, true);
            }
            return new Step(state, Action.NONE, idleHz, false);
        }
        if (state == RefreshMode.AdaptiveState.ACTIVE && idleElapsed >= WAITING_THRESHOLD_MS) {
            state = RefreshMode.AdaptiveState.WAITING_IDLE;
            return new Step(state, Action.NONE, targetMaxHz, true);
        }
        return new Step(state, Action.NONE, currentTargetHz(), false);
    }

    synchronized Step onApplyResult(int attemptedHz, boolean success, long nowMs) {
        if (!enabled) {
            return new Step(state, Action.NONE, 0, false);
        }
        if (success) {
            return new Step(state, Action.NONE, currentTargetHz(), false);
        }
        // Prevent oscillation between high and 60Hz when SurfaceFlinger refuses an idle drop.
        dropBackoffUntilMs = nowMs + FAILURE_BACKOFF_MS;
        if (attemptedHz == idleHz && state == RefreshMode.AdaptiveState.POWER_SAVING) {
            state = RefreshMode.AdaptiveState.ACTIVE;
            lastActivityAtMs = nowMs;
            return new Step(state, Action.NONE, targetMaxHz, true);
        }
        return new Step(state, Action.NONE, currentTargetHz(), false);
    }

    synchronized long nextDeadlineDelayMs(long nowMs) {
        if (!enabled || !capabilityVerified || targetMaxHz <= idleHz) return -1L;
        if (state == RefreshMode.AdaptiveState.POWER_SAVING) return -1L;
        if (highMotionOrGame) return 1000L;
        if (nowMs < dropBackoffUntilMs) return Math.min(2000L, dropBackoffUntilMs - nowMs);
        long idleElapsed = Math.max(0L, nowMs - lastActivityAtMs);
        if (state == RefreshMode.AdaptiveState.ACTIVE && idleElapsed < WAITING_THRESHOLD_MS) {
            return Math.max(50L, WAITING_THRESHOLD_MS - idleElapsed);
        }
        return Math.max(50L, idleDelayMs - idleElapsed);
    }

    synchronized RefreshMode.AdaptiveState state() {
        return state;
    }

    synchronized int targetMaxHz() {
        return targetMaxHz;
    }

    synchronized int currentTargetHz() {
        if (!enabled || !capabilityVerified) return 0;
        return state == RefreshMode.AdaptiveState.POWER_SAVING ? idleHz : targetMaxHz;
    }

    synchronized boolean isEnabled() {
        return enabled;
    }
}
