package com.nhb.sda;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Pure session state machine and mode-selection policy for initializing each new wired
 * Samsung DeX physical connection to default 100% Scale/DPI and a verified 60 Hz (or 59.94 Hz)
 * baseline before high-refresh switching or saved-profile auto-apply runs.
 */
final class WiredDexInitializer {
    static final long DISCONNECT_GRACE_MS = 3_000L;
    static final long STABLE_SETTLE_MS = 800L;
    static final long DPI_VERIFY_TIMEOUT_MS = 3_000L;
    static final long MODE_VERIFY_TIMEOUT_MS = 3_500L;
    static final long RETRY_BACKOFF_MS = 1_500L;
    static final int MAX_ATTEMPTS = 3;
    private static final int MAX_LOGS = 24;

    enum Phase {
        NONE,
        WAITING_READY,
        INITIALIZING,
        READY,
        FAILED
    }

    record Decision(boolean runNow, long nextDelayMs, String reason) {}

    private Phase phase = Phase.NONE;
    private String sessionIdentity = "";
    private long stableSinceMs = -1L;
    private long missingSinceMs = -1L;
    private long nextRetryAtMs = -1L;
    private boolean waitingForHighRefresh;
    private int attempts;
    private String lastMessage = "";
    private final ArrayDeque<String> logs = new ArrayDeque<>();

    synchronized Phase phase() { return phase; }

    synchronized String sessionIdentity() { return sessionIdentity; }

    synchronized int attempts() { return attempts; }

    synchronized String lastMessage() { return lastMessage; }

    synchronized List<String> logs() { return new ArrayList<>(logs); }

    synchronized void recordLog(long nowMs, String event) {
        if (event == null || event.trim().isEmpty()) return;
        if (logs.size() >= MAX_LOGS) logs.removeFirst();
        logs.addLast(nowMs + "ms · " + event);
    }

    synchronized boolean isReadyFor(String identity) {
        return identity != null && !identity.isEmpty()
                && phase == Phase.READY && identity.equals(sessionIdentity);
    }

    synchronized boolean isFailedFor(String identity) {
        return identity != null && !identity.isEmpty()
                && phase == Phase.FAILED && identity.equals(sessionIdentity);
    }

    synchronized boolean isActiveFor(String identity) {
        return identity != null && !identity.isEmpty()
                && phase == Phase.INITIALIZING && identity.equals(sessionIdentity);
    }

    synchronized boolean isSessionTracked(String identity) {
        return identity != null && !identity.isEmpty()
                && phase != Phase.NONE && identity.equals(sessionIdentity);
    }

    /**
     * Observes the current wired external display topology and decides whether initialization
     * should run now, wait for High Refresh / settle / retry, or stay idle.
     *
     * <p>Keyed strictly by stable monitor {@code identity}, never by transient Android Display ID,
     * mode, DPI, resolution, or high-refresh flags.</p>
     */
    synchronized Decision observe(String wiredIdentity, boolean dexActive, boolean recoveryBusy,
                                    boolean forceImmediate, long nowMs) {
        return observe(wiredIdentity, dexActive, true, recoveryBusy, forceImmediate, nowMs);
    }

    synchronized Decision observe(String wiredIdentity, boolean dexActive, boolean highRefreshActive,
                                    boolean recoveryBusy, boolean forceImmediate, long nowMs) {
        if (wiredIdentity == null || wiredIdentity.isEmpty()) {
            if (phase == Phase.NONE) {
                return new Decision(false, -1L, "no_wired_display");
            }
            if (missingSinceMs < 0L) {
                missingSinceMs = nowMs;
                recordLog(nowMs, "session.missing identity=" + shortId(sessionIdentity) + " phase=" + phase);
            }
            long elapsed = nowMs - missingSinceMs;
            if (elapsed >= DISCONNECT_GRACE_MS) {
                recordLog(nowMs, "session.reset identity=" + shortId(sessionIdentity) + " disconnectedMs=" + elapsed);
                reset();
                return new Decision(false, -1L, "session_disconnected");
            }
            return new Decision(false, Math.max(50L, DISCONNECT_GRACE_MS - elapsed), "disconnect_grace");
        }

        // Single wired external monitor is present.
        missingSinceMs = -1L;

        if (!wiredIdentity.equals(sessionIdentity)) {
            if (!sessionIdentity.isEmpty()) {
                recordLog(nowMs, "session.switch from=" + shortId(sessionIdentity) + " to=" + shortId(wiredIdentity));
            } else {
                recordLog(nowMs, "session.detected identity=" + shortId(wiredIdentity));
            }
            sessionIdentity = wiredIdentity;
            phase = Phase.WAITING_READY;
            stableSinceMs = -1L;
            nextRetryAtMs = -1L;
            waitingForHighRefresh = false;
            attempts = 0;
            lastMessage = "";
        }

        if (phase == Phase.READY) {
            waitingForHighRefresh = false;
            return new Decision(false, -1L, "already_ready");
        }

        if (phase == Phase.INITIALIZING) {
            waitingForHighRefresh = false;
            return new Decision(false, 250L, "already_initializing");
        }

        if (!highRefreshActive) {
            stableSinceMs = -1L;
            nextRetryAtMs = -1L;
            waitingForHighRefresh = true;
            if (phase == Phase.FAILED) {
                phase = Phase.WAITING_READY;
                attempts = 0;
            }
            lastMessage = "";
            return new Decision(false, -1L, "waiting_high_refresh");
        }
        waitingForHighRefresh = false;

        if (phase == Phase.FAILED) {
            if (attempts >= MAX_ATTEMPTS) {
                return new Decision(false, -1L, "max_attempts_exhausted");
            }
            if (nextRetryAtMs > nowMs && !forceImmediate) {
                return new Decision(false, nextRetryAtMs - nowMs, "retry_backoff");
            }
        }

        if (!dexActive) {
            stableSinceMs = -1L;
            lastMessage = "Chờ Samsung DeX hai màn hình sẵn sàng trước khi khởi tạo";
            return new Decision(false, 1_000L, "waiting_dex");
        }

        if (recoveryBusy) {
            stableSinceMs = -1L;
            lastMessage = "Chờ quá trình khôi phục màn hình hoàn tất trước khi khởi tạo";
            return new Decision(false, 700L, "waiting_recovery");
        }

        if (stableSinceMs < 0L) {
            stableSinceMs = nowMs;
            if (!forceImmediate) {
                recordLog(nowMs, "session.settling identity=" + shortId(wiredIdentity) + " waitMs=" + STABLE_SETTLE_MS);
                return new Decision(false, STABLE_SETTLE_MS, "settling");
            }
        }

        long settled = nowMs - stableSinceMs;
        if (!forceImmediate && settled < STABLE_SETTLE_MS) {
            return new Decision(false, STABLE_SETTLE_MS - settled, "settling");
        }

        if (phase == Phase.FAILED && nextRetryAtMs > nowMs && !forceImmediate) {
            return new Decision(false, nextRetryAtMs - nowMs, "retry_backoff");
        }

        return new Decision(true, 0L, "ready_to_initialize");
    }

    synchronized void onHighRefreshDisabled(long nowMs) {
        if (phase == Phase.NONE) return;
        recordLog(nowMs, "session.high_refresh_off identity=" + shortId(sessionIdentity) + " prevPhase=" + phase);
        phase = Phase.WAITING_READY;
        stableSinceMs = -1L;
        nextRetryAtMs = -1L;
        waitingForHighRefresh = true;
        attempts = 0;
        lastMessage = "";
    }

    synchronized boolean beginAttempt(String identity, long nowMs) {
        if (identity == null || identity.isEmpty() || !identity.equals(sessionIdentity)) return false;
        if (phase == Phase.READY || phase == Phase.INITIALIZING || attempts >= MAX_ATTEMPTS) return false;
        phase = Phase.INITIALIZING;
        attempts++;
        nextRetryAtMs = -1L;
        waitingForHighRefresh = false;
        recordLog(nowMs, "init.start identity=" + shortId(identity) + " attempt=" + attempts + "/" + MAX_ATTEMPTS);
        return true;
    }

    synchronized void markReady(String identity, long nowMs, String detail) {
        if (identity == null || !identity.equals(sessionIdentity)) return;
        phase = Phase.READY;
        nextRetryAtMs = -1L;
        waitingForHighRefresh = false;
        lastMessage = detail == null ? "" : detail;
        recordLog(nowMs, "init.ready identity=" + shortId(identity)
                + (lastMessage.isEmpty() ? "" : " " + lastMessage));
    }

    synchronized void markFailed(String identity, long nowMs, String reason, boolean retryable) {
        if (identity == null || !identity.equals(sessionIdentity)) return;
        phase = Phase.FAILED;
        waitingForHighRefresh = false;
        lastMessage = reason == null ? "Khởi tạo màn hình DeX thất bại" : reason;
        if (retryable && attempts < MAX_ATTEMPTS) {
            nextRetryAtMs = nowMs + RETRY_BACKOFF_MS;
        } else {
            if (!retryable) attempts = MAX_ATTEMPTS;
            nextRetryAtMs = -1L;
        }
        recordLog(nowMs, "init.fail identity=" + shortId(identity)
                + " attempt=" + attempts + "/" + MAX_ATTEMPTS
                + " retryable=" + retryable + " reason=" + lastMessage);
    }

    synchronized void reset() {
        phase = Phase.NONE;
        sessionIdentity = "";
        stableSinceMs = -1L;
        missingSinceMs = -1L;
        nextRetryAtMs = -1L;
        waitingForHighRefresh = false;
        attempts = 0;
        lastMessage = "";
    }

    synchronized long pendingDelayMs(long nowMs) {
        if (missingSinceMs >= 0L && phase != Phase.NONE) {
            long left = DISCONNECT_GRACE_MS - (nowMs - missingSinceMs);
            return left > 0 ? Math.max(50L, left) : 50L;
        }
        if (phase == Phase.WAITING_READY) {
            if (waitingForHighRefresh) return -1L;
            if (stableSinceMs < 0L) return 1_000L;
            long left = STABLE_SETTLE_MS - (nowMs - stableSinceMs);
            return left > 0 ? Math.max(50L, left) : 50L;
        }
        if (phase == Phase.INITIALIZING) {
            return 250L;
        }
        if (phase == Phase.FAILED && attempts < MAX_ATTEMPTS && nextRetryAtMs > 0L) {
            long left = nextRetryAtMs - nowMs;
            return left > 0 ? Math.max(50L, left) : 50L;
        }
        return -1L;
    }

    synchronized boolean needsTick(long nowMs) {
        return pendingDelayMs(nowMs) > 0L;
    }

    /**
     * Selects the baseline ~60 Hz mode (accepting 59.94 Hz within +/-0.5 Hz) at the active
     * external display resolution. Keeps the active mode when it already matches ~60 Hz to
     * avoid unnecessary reconnect flashes; otherwise prefers closest to 60.0 Hz.
     */
    static ModeSpec chooseBaseline60Mode(Collection<ModeSpec> candidates, ModeSpec active) {
        if (active == null || active.width() <= 0 || active.height() <= 0) return null;
        if (isSixtyHz(active.hz())) return active;
        if (candidates == null || candidates.isEmpty()) return null;

        ModeSpec best = null;
        float bestErr = Float.MAX_VALUE;
        for (ModeSpec candidate : candidates) {
            if (candidate == null) continue;
            if (candidate.width() != active.width() || candidate.height() != active.height()) continue;
            if (!isSixtyHz(candidate.hz())) continue;
            float err = Math.abs(candidate.hz() - 60f);
            if (best == null
                    || err + 0.001f < bestErr
                    || (Math.abs(err - bestErr) <= 0.001f && candidate.hz() > best.hz())) {
                best = candidate;
                bestErr = err;
            }
        }
        return best;
    }

    static boolean isSixtyHz(float hz) {
        return Float.isFinite(hz) && Math.abs(hz - 60f) <= 0.5f;
    }

    static boolean isEligibleWiredScreen(DisplayDetectionManager.Screen screen) {
        return screen != null && screen.external() && screen.wired()
                && screen.identity != null && !screen.identity.isEmpty();
    }

    static String singleWiredIdentity(List<DisplayDetectionManager.Screen> screens) {
        if (screens == null) return "";
        int externalCount = 0;
        DisplayDetectionManager.Screen single = null;
        for (var screen : screens) {
            if (!screen.external()) continue;
            externalCount++;
            single = screen;
        }
        if (externalCount != 1 || !isEligibleWiredScreen(single)) return "";
        return single.identity;
    }

    static String shortId(String identity) {
        if (identity == null || identity.isEmpty()) return "-";
        return identity.length() <= 8 ? identity : identity.substring(0, 8);
    }
}
