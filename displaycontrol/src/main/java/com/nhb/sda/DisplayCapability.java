package com.nhb.sda;

/** Pure capability classification and pacing-source routing rules across Android 12–16 firmware. */
final class DisplayCapability {
    enum Level {
        FULL,
        PARTIAL,
        LIMITED,
        UNSUPPORTED
    }

    enum PacingSource {
        NONE,
        EXTERNAL_MONITOR,
        PHONE_PANEL
    }

    private DisplayCapability() {}

    static Level classify(boolean dmsModeControl, boolean samsungApi, boolean qualcommApi,
                          boolean externalPacesetter, boolean phonePanelPacing,
                          SurfaceFlingerController.PacesetterOwnership ownership) {
        boolean blockedByForeign = ownership == SurfaceFlingerController.PacesetterOwnership.CONFLICT;
        boolean canControlSignal = dmsModeControl || (samsungApi && qualcommApi);
        boolean canPaceExternal = externalPacesetter
                && (ownership == SurfaceFlingerController.PacesetterOwnership.IDLE
                || ownership == SurfaceFlingerController.PacesetterOwnership.OWNED);

        if (canControlSignal && canPaceExternal) return Level.FULL;
        if ((canControlSignal && !blockedByForeign) || canPaceExternal) return Level.PARTIAL;
        if (phonePanelPacing && !blockedByForeign) return Level.LIMITED;
        return Level.UNSUPPORTED;
    }

    static boolean shouldUseLegacyPhonePacing(boolean externalPacesetter, boolean dmsModeControl,
                                             boolean samsungApi, boolean qualcommApi,
                                             boolean phonePanelPacing) {
        return (!externalPacesetter || (!dmsModeControl && !qualcommApi))
                && !(samsungApi && qualcommApi)
                && phonePanelPacing;
    }

    static boolean canAutoApplyExternal(boolean autoApplySetting, boolean wiredSingle, boolean recovering,
                                        boolean trialPending, String identity, boolean samsungTargetMatch,
                                        boolean samsungSession, boolean dexActive, String modeUnavailable,
                                        boolean externalPacesetter, boolean legacyPhonePacing) {
        return canAutoApplyExternal(autoApplySetting, wiredSingle, recovering, trialPending, identity,
                samsungTargetMatch, samsungSession, dexActive, modeUnavailable, externalPacesetter,
                legacyPhonePacing, false);
    }

    static boolean canAutoApplyExternal(boolean autoApplySetting, boolean wiredSingle, boolean recovering,
                                        boolean trialPending, String identity, boolean samsungTargetMatch,
                                        boolean samsungSession, boolean dexActive, String modeUnavailable,
                                        boolean externalPacesetter, boolean legacyPhonePacing,
                                        boolean externalHighRefresh) {
        if (!autoApplySetting || !wiredSingle || identity == null || identity.isEmpty()
                || recovering || trialPending) {
            return false;
        }
        if (samsungTargetMatch) return true;
        if (samsungSession) return false;
        if (externalHighRefresh && dexActive) return true;
        if (!externalPacesetter && legacyPhonePacing) {
            return dexActive;
        }
        return dexActive && (modeUnavailable == null || modeUnavailable.isEmpty());
    }

    static boolean runtimeMatchesProfile(ModeSpec saved, ModeSpec composerTiming, ModeSpec sfTiming,
                                         ModeSpec androidTiming, boolean useQualcomm,
                                         boolean requireExternalPacing, String pacingSource,
                                         String pacingForcedId, String physicalId) {
        if (saved == null || !saved.isValid()) return false;
        boolean pacingOk = !requireExternalPacing
                || (PacingSource.EXTERNAL_MONITOR.name().equals(pacingSource)
                && physicalId != null && !physicalId.isEmpty()
                && physicalId.equals(pacingForcedId));
        if (!pacingOk) return false;
        if (useQualcomm) {
            return saved.near(composerTiming) && saved.near(sfTiming);
        }
        if (sfTiming != null) {
            return saved.near(sfTiming) && (androidTiming == null || saved.near(androidTiming));
        }
        return saved.near(androidTiming);
    }

    enum UnlockCapability {
        BINDER_WRITABLE,
        LEGACY_WRITABLE,
        LEGACY_READ_ONLY,
        DENIED,
        UNAVAILABLE
    }

    enum ModeControlBackend {
        DMS,
        QUALCOMM,
        NONE
    }

    static UnlockCapability classifyUnlock(SamsungHighRefresh.Backend backend,
                                           SamsungHighRefresh.Capability capability) {
        if (backend == SamsungHighRefresh.Backend.SAMSUNG_BINDER) {
            if (capability == SamsungHighRefresh.Capability.SUPPORTED) return UnlockCapability.BINDER_WRITABLE;
            if (capability == SamsungHighRefresh.Capability.DENIED) return UnlockCapability.DENIED;
        }
        if (backend == SamsungHighRefresh.Backend.LEGACY_PROVIDER) {
            if (capability == SamsungHighRefresh.Capability.SUPPORTED) return UnlockCapability.LEGACY_WRITABLE;
            if (capability == SamsungHighRefresh.Capability.READ_ONLY) return UnlockCapability.LEGACY_READ_ONLY;
            if (capability == SamsungHighRefresh.Capability.DENIED) return UnlockCapability.DENIED;
        }
        if (capability == SamsungHighRefresh.Capability.DENIED) return UnlockCapability.DENIED;
        if (capability == SamsungHighRefresh.Capability.READ_ONLY) return UnlockCapability.LEGACY_READ_ONLY;
        return UnlockCapability.UNAVAILABLE;
    }

    /** Independent of Qualcomm HAL or FULL/PARTIAL/LIMITED signal control level. */
    static boolean canToggleSamsungUnlock(UnlockCapability unlock) {
        return unlock == UnlockCapability.BINDER_WRITABLE || unlock == UnlockCapability.LEGACY_WRITABLE;
    }

    static ModeControlBackend selectModeBackend(boolean dmsAvailable, boolean qualcommAvailable, boolean unlockActive) {
        if (dmsAvailable) return ModeControlBackend.DMS;
        if (qualcommAvailable && unlockActive) return ModeControlBackend.QUALCOMM;
        return ModeControlBackend.NONE;
    }
}
