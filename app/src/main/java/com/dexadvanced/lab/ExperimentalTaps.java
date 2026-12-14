package com.dexadvanced.lab;

final class ExperimentalTaps {
    private static final long MAX_GAP_MS = 1_500;
    private long lastTap;
    private int count;

    boolean tap(long now) {
        if (now - lastTap > MAX_GAP_MS) count = 0;
        lastTap = now;
        if (++count < 7) return false;
        count = 0;
        return true;
    }

    void reset() { count = 0; }
}
