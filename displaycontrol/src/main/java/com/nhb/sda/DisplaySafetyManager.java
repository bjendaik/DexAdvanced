package com.nhb.sda;

import java.util.UUID;

/** The persisted snapshot is written before the first hardware request. */
final class DisplaySafetyManager {
    static final long TIMEOUT_MS = 15_000;
    record State(String identity, ModeSpec baseline, ModeSpec confirmed, ModeSpec requested,
                 String token, long deadline, boolean rollback, boolean restoreAll) {
        boolean pending() { return !token.isEmpty(); }
    }

    static State begin(State current, String identity, ModeSpec active, ModeSpec requested, long now) {
        if (current != null && (current.pending() || current.rollback || !identity.equals(current.identity))) {
            throw new IllegalStateException("Đang chờ xác nhận hoặc khôi phục màn hình trước");
        }
        return new State(identity, current == null ? active : current.baseline,
                current == null ? null : current.confirmed, requested, UUID.randomUUID().toString(),
                now + TIMEOUT_MS, false, false);
    }

    static State decide(State state, String token, boolean keep, long now) {
        if (state == null || !state.pending() || !state.token.equals(token)) {
            throw new IllegalStateException("Phiên xác nhận đã kết thúc");
        }
        if (!keep || now >= state.deadline) return rollback(state, false);
        return new State(state.identity, state.baseline, state.requested, state.requested, "", 0, false, false);
    }

    static State rollback(State state, boolean all) {
        return new State(state.identity, state.baseline, state.confirmed, state.requested, "", 0,
                true, all || state.restoreAll);
    }

    static ModeSpec rollbackPreference(State state) {
        return state.restoreAll ? null : state.confirmed;
    }

    static ModeSpec rollbackActive(State state) {
        ModeSpec old = rollbackPreference(state);
        return old == null ? state.baseline : old;
    }

    static State settled(State state) {
        ModeSpec old = rollbackPreference(state);
        return old == null ? null : new State(state.identity, state.baseline, old, old, "", 0, false, false);
    }
}
