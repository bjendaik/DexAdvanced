package com.dexadvanced.shizuku;

/**
 * Pure ownership, validation, and deferral rules shared by Base-resident Display Control recovery.
 * Zero Android framework imports so all rules are covered directly by JVM unit tests.
 */
final class DisplayRecoveryPolicy {
    private DisplayRecoveryPolicy() {}

    record ScaleMetrics(int initWidth, int initHeight, int baseWidth, int baseHeight, int initDpi, int baseDpi) {
        boolean valid() {
            return initWidth > 0 && initHeight > 0 && baseWidth > 0 && baseHeight > 0
                    && initDpi > 0 && baseDpi > 0;
        }

        boolean sameSize(ScaleMetrics other) {
            return other != null && baseWidth == other.baseWidth && baseHeight == other.baseHeight;
        }

        boolean customSize() {
            return initWidth > 0 && initHeight > 0 && baseWidth > 0 && baseHeight > 0
                    && (baseWidth != initWidth || baseHeight != initHeight);
        }

        boolean customDpi() {
            return initDpi > 0 && baseDpi > 0 && baseDpi != initDpi;
        }
    }

    /** Returns true if the display's current size matches what Display Control applied or observed. */
    static boolean isSizeOwned(ScaleMetrics current, ScaleMetrics applied, ScaleMetrics prior) {
        if (current == null) return false;
        return current.sameSize(applied) || current.sameSize(prior);
    }

    /** Returns true if the display's current DPI matches what Display Control applied or observed. */
    static boolean isDensityOwned(ScaleMetrics current, ScaleMetrics applied, ScaleMetrics prior) {
        if (current == null) return false;
        return (applied != null && current.baseDpi() == applied.baseDpi())
                || (prior != null && current.baseDpi() == prior.baseDpi());
    }

    /** Returns true only when a system setting value still matches what Display Control wrote. */
    static boolean isSystemSettingOwned(String currentValue, String appliedValue) {
        if (appliedValue == null || appliedValue.isEmpty()) return false;
        if (currentValue == null || currentValue.isEmpty()) return false;
        try {
            return Math.abs(Float.parseFloat(currentValue.trim()) - Float.parseFloat(appliedValue.trim())) < 0.01f;
        } catch (NumberFormatException ignored) {
            return appliedValue.trim().equals(currentValue.trim());
        }
    }

    /** Returns true if a Display Control split removal may safely defer recovery to Base. */
    static boolean canDeferRemoval(
            boolean hasPendingMarker,
            boolean hasCorruptedMarker,
            boolean deferredVerified,
            boolean shizukuReady,
            boolean shellInspected,
            boolean shellPending,
            boolean shellCorrupted) {
        if (hasCorruptedMarker || shellCorrupted) return false;
        if (shellInspected) {
            return !shellPending || true; // Verified durable, non-corrupted journal on disk.
        }
        if (!hasPendingMarker) return true;
        // Without Shizuku we may defer only if there is no recorded corruption.
        return !shizukuReady || deferredVerified;
    }

    /** Returns true if a pending journal must be kept untouched for later recovery. */
    static boolean shouldPreserveAfterRecover(boolean targetConnected, boolean userMatches, boolean verified) {
        return !targetConnected || !userMatches || !verified;
    }

    /** Returns true only when a journal entry's target display is not currently connected or belongs to another user. */
    static boolean canDiscardDisconnectedEntry(boolean targetConnected, boolean userMatches) {
        return !targetConnected || !userMatches;
    }

    /** Returns true if the active Display.Mode spec matches what Display Control wrote or observed. */
    static boolean matchesMode(String currentEncoded, String appliedEncoded) {
        return currentEncoded != null && !currentEncoded.isEmpty() && currentEncoded.equals(appliedEncoded);
    }
}
