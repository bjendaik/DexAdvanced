package com.nhb.sda;

import java.util.Locale;

/** Operating modes for Display Control refresh pacing. */
public enum RefreshMode {
    STANDARD,
    HIGH,
    ADAPTIVE,
    CUSTOM;

    public enum AdaptiveState {
        INACTIVE,
        ACTIVE,
        WAITING_IDLE,
        POWER_SAVING,
        UNAVAILABLE;

        static AdaptiveState fromWire(String raw) {
            if (raw == null || raw.isEmpty()) return INACTIVE;
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return INACTIVE;
            }
        }
    }

    public boolean isManaged() {
        return this != STANDARD;
    }

    static RefreshMode fromWire(String raw) {
        if (raw == null || raw.isEmpty()) return STANDARD;
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return STANDARD;
        }
    }

    static RefreshMode parseNullable(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
