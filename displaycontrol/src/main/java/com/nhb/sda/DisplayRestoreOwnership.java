package com.nhb.sda;

/**
 * Pure ownership rules for display restore work. The service keeps these flags on its handler
 * thread; extracting the decision lets JVM tests cover cleanup without Android framework classes.
 */
final class DisplayRestoreOwnership {
    private DisplayRestoreOwnership() {}

    record Snapshot(
            boolean state,
            boolean samsung,
            boolean samsungRestore,
            boolean pacing,
            boolean externalPacing,
            boolean externalPacingRestore,
            boolean liveForcedPhysical,
            boolean externalPolicy,
            boolean systemRefresh,
            boolean phoneScaleBackup,
            boolean phoneTrial,
            boolean lights,
            boolean scaledDisplays,
            boolean nonStandardRefreshMode,
            boolean adaptiveEnabled) {
        boolean ownsChanges() {
            return state || samsung || samsungRestore || pacing || externalPacing || externalPacingRestore
                    || liveForcedPhysical || externalPolicy || systemRefresh || phoneScaleBackup || phoneTrial
                    || lights || scaledDisplays || nonStandardRefreshMode || adaptiveEnabled;
        }
    }

    /** Adaptive refresh can force SurfaceFlinger onto a display without an external pacing backup. */
    static boolean holdsForcedPacesetter(boolean externalPacing, boolean liveForcedPhysical) {
        return externalPacing || liveForcedPhysical;
    }

    static boolean shouldResetExternalPacing(
            boolean externalPacing,
            boolean liveForcedPhysical,
            boolean externalPacingRestore,
            boolean externalDisplayMissing,
            boolean confirmedReconnecting,
            boolean samsungRestore,
            boolean stateNeedsRollback) {
        if (!holdsForcedPacesetter(externalPacing, liveForcedPhysical)) return false;
        return externalPacingRestore
                || (externalDisplayMissing && !confirmedReconnecting)
                || samsungRestore
                || stateNeedsRollback;
    }

    /** The restore request must leave the pacesetter reset pending when either source is live. */
    static boolean needsExternalPacingRestore(boolean externalPacing, boolean liveForcedPhysical) {
        return holdsForcedPacesetter(externalPacing, liveForcedPhysical);
    }
}
