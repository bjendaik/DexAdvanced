package com.nhb.sda;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/** Runtime capability classifier and target-rate resolver without hardcoded device tables. */
final class RenderRateCapability {
    static final int CUSTOM_MIN_HZ = 60;
    static final int CUSTOM_MAX_HZ = 240;

    enum Route {
        NONE,
        EXTERNAL_PACESETTER,
        PHONE_PANEL_MODE,
        PHONE_PANEL_RENDER_CAP
    }

    record CustomPlan(
            int requestedHz,
            boolean exactSupported,
            boolean requiresProbe,
            Route route,
            int appliedHz,
            int nearestSupportedHz,
            AppPacingController.PanelMode panelMode,
            ModeSpec physicalCandidate,
            String reasonCode
    ) {}

    record AdaptiveCapability(
            boolean supported,
            boolean useExternalForHigh,
            boolean usePhoneForIdle,
            int highHz,
            int idleHz,
            AppPacingController.PanelMode highPanelMode,
            AppPacingController.PanelMode idlePanelMode,
            String reasonCode
    ) {}

    private RenderRateCapability() {}

    static List<Integer> supportedRatesWithoutPhysicalSwitch(
            ModeSpec externalSignal,
            boolean externalPacesetterReady,
            boolean phonePanelReady,
            ModeSpec phoneActive,
            List<AppPacingController.PanelMode> phoneModes,
            boolean phoneSupportsRenderCaps
    ) {
        var rates = new TreeSet<Integer>();
        if (externalSignal != null && externalSignal.hz() >= 59.5f) {
            int signalHz = Math.round(externalSignal.hz());
            if (signalHz <= 60 || externalPacesetterReady) {
                rates.add(signalHz);
            }
        }
        if (phonePanelReady && phoneActive != null && phoneModes != null) {
            for (var pm : phoneModes) {
                if (pm == null || pm.timing() == null) continue;
                ModeSpec t = pm.timing();
                if (t.width() != phoneActive.width() || t.height() != phoneActive.height()) continue;
                if (!Float.isFinite(t.hz()) || t.hz() < 59.5f) continue;
                rates.add(Math.round(t.hz()));
                if (phoneSupportsRenderCaps) {
                    for (int div = 2; div <= 4; div++) {
                        float sub = t.hz() / div;
                        if (sub < 59.5f) break;
                        if (Math.abs(sub - Math.round(sub)) < 0.08f) {
                            rates.add(Math.round(sub));
                        }
                    }
                }
            }
        }
        if (rates.isEmpty() && externalSignal != null && externalSignal.hz() >= 59.5f) {
            rates.add(Math.round(externalSignal.hz()));
        }
        return new ArrayList<>(rates);
    }

    static CustomPlan resolveCustomTarget(
            int rawRequestedHz,
            ModeSpec externalSignal,
            List<ModeSpec> externalModes,
            boolean externalPacesetterReady,
            boolean phonePanelReady,
            ModeSpec phoneActive,
            List<AppPacingController.PanelMode> phoneModes,
            boolean phoneSupportsRenderCaps,
            SurfaceFlingerController.PacesetterOwnership ownership
    ) {
        int requestedHz = Math.max(CUSTOM_MIN_HZ, Math.min(CUSTOM_MAX_HZ, rawRequestedHz));
        if (ownership == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
            return new CustomPlan(requestedHz, false, false, Route.NONE, 0,
                    externalSignal == null ? 60 : Math.round(externalSignal.hz()),
                    null, null, "FOREIGN_CONFLICT");
        }

        // 1. Prefer External Pacesetter whenever the active physical signal matches requestedHz (>60Hz).
        if (externalSignal != null && Math.abs(externalSignal.hz() - requestedHz) <= 0.5f) {
            int signalHz = Math.round(externalSignal.hz());
            if (signalHz > 60 && externalPacesetterReady) {
                return new CustomPlan(requestedHz, true, false, Route.EXTERNAL_PACESETTER,
                        signalHz, signalHz, null, null, "OK");
            }
            if (signalHz == 60 && phonePanelReady) {
                var pm60 = findPhonePanelMode(phoneModes, phoneActive, 60f);
                if (pm60 != null) {
                    return new CustomPlan(requestedHz, true, false, Route.PHONE_PANEL_MODE,
                            60, 60, pm60, null, "OK");
                }
            }
        }

        // 2. Real phone-panel hardware mode at active resolution (<= external signal, or when external is fixed).
        if (phonePanelReady && phoneActive != null && phoneModes != null) {
            var direct = findPhonePanelMode(phoneModes, phoneActive, requestedHz);
            if (direct != null) {
                int applied = Math.round(direct.timing().hz());
                if (externalSignal == null || applied <= externalSignal.hz() + 0.5f
                        || findPhysicalCandidate(externalModes, externalSignal, requestedHz) == null) {
                    return new CustomPlan(requestedHz, true, false, Route.PHONE_PANEL_MODE,
                            applied, applied, direct, null, "OK");
                }
            }

            // 3. Phone-panel render-rate policy within fastest covering panel mode.
            if (phoneSupportsRenderCaps) {
                var covering = findFastestCoveringPhoneMode(phoneModes, phoneActive, requestedHz);
                if (covering != null) {
                    boolean exactDivisor = isWholeDivisor(covering.timing().hz(), requestedHz);
                    if (exactDivisor) {
                        return new CustomPlan(requestedHz, true, false, Route.PHONE_PANEL_RENDER_CAP,
                                requestedHz, requestedHz, covering, null, "OK");
                    }
                    if (externalSignal == null || requestedHz <= externalSignal.hz() + 0.5f) {
                        // Probe at runtime; SurfaceFlinger readback decides whether this firmware honors it.
                        int fallback = nearestRate(requestedHz, supportedRatesWithoutPhysicalSwitch(
                                externalSignal, externalPacesetterReady, true, phoneActive, phoneModes, true));
                        return new CustomPlan(requestedHz, false, true, Route.PHONE_PANEL_RENDER_CAP,
                                requestedHz, fallback, covering,
                                findPhysicalCandidate(externalModes, externalSignal, requestedHz),
                                "NEEDS_RUNTIME_VERIFY");
                    }
                }
            }
        }

        // 4. Not directly achievable without changing physical display mode.
        var supported = supportedRatesWithoutPhysicalSwitch(
                externalSignal, externalPacesetterReady, phonePanelReady, phoneActive, phoneModes, phoneSupportsRenderCaps);
        int nearest = nearestRate(requestedHz, supported);
        ModeSpec physicalCandidate = findPhysicalCandidate(externalModes, externalSignal, requestedHz);
        String reason = physicalCandidate != null && externalSignal != null
                && Math.abs(physicalCandidate.hz() - externalSignal.hz()) > 0.5f
                ? "NEEDS_PHYSICAL_MODE"
                : "UNSUPPORTED_RATE";
        return new CustomPlan(requestedHz, false, false, Route.NONE, 0, nearest,
                null, physicalCandidate, reason);
    }

    static AdaptiveCapability assessAdaptive(
            int targetMaxHz,
            ModeSpec externalSignal,
            boolean externalPacesetterReady,
            boolean phonePanelReady,
            ModeSpec phoneActive,
            List<AppPacingController.PanelMode> phoneModes,
            boolean phoneSupportsRenderCaps,
            SurfaceFlingerController.PacesetterOwnership ownership
    ) {
        if (ownership == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
            return new AdaptiveCapability(false, false, false, targetMaxHz, 60, null, null, "FOREIGN_CONFLICT");
        }
        if (externalSignal == null) {
            return new AdaptiveCapability(false, false, false, targetMaxHz, 60, null, null, "NO_EXTERNAL_SIGNAL");
        }
        if (targetMaxHz <= 60) {
            var idleMode = findPhonePanelMode(phoneModes, phoneActive, 60f);
            return new AdaptiveCapability(true, false, phonePanelReady && idleMode != null,
                    60, 60, null, idleMode, "OK");
        }
        if (!phonePanelReady || phoneActive == null || phoneModes == null) {
            return new AdaptiveCapability(false, false, false, targetMaxHz, 60, null, null, "NO_PHONE_PANEL");
        }
        AppPacingController.PanelMode idleMode = findPhonePanelMode(phoneModes, phoneActive, 60f);
        if (idleMode == null && phoneSupportsRenderCaps) {
            idleMode = findFastestCoveringPhoneMode(phoneModes, phoneActive, 60f);
        }
        if (idleMode == null) {
            return new AdaptiveCapability(false, false, false, targetMaxHz, 60, null, null, "NO_PHONE_60HZ");
        }

        // Preferred path: high rate via External Pacesetter, idle 60Hz via Phone Panel (zero signal change).
        if (externalPacesetterReady && Math.abs(externalSignal.hz() - targetMaxHz) <= 0.5f) {
            return new AdaptiveCapability(true, true, true, Math.round(externalSignal.hz()), 60,
                    null, idleMode, "OK");
        }

        // Secondary path: Phone Panel handles both high rate and 60Hz without changing external signal.
        AppPacingController.PanelMode highPhone = findPhonePanelMode(phoneModes, phoneActive, targetMaxHz);
        if (highPhone != null && targetMaxHz <= externalSignal.hz() + 0.5f) {
            return new AdaptiveCapability(true, false, true, Math.round(highPhone.timing().hz()), 60,
                    highPhone, idleMode, "OK");
        }

        String reason = !externalPacesetterReady && Math.abs(externalSignal.hz() - targetMaxHz) <= 0.5f
                ? "NO_EXTERNAL_PACESETTER"
                : "SIGNAL_MISMATCH";
        return new AdaptiveCapability(false, false, false, targetMaxHz, 60, null, null, reason);
    }

    static AppPacingController.PanelMode findPhonePanelMode(
            List<AppPacingController.PanelMode> phoneModes,
            ModeSpec phoneActive,
            float targetHz
    ) {
        if (phoneModes == null || phoneActive == null) return null;
        AppPacingController.PanelMode best = null;
        for (var pm : phoneModes) {
            if (pm == null || pm.timing() == null) continue;
            ModeSpec t = pm.timing();
            if (t.width() != phoneActive.width() || t.height() != phoneActive.height()) continue;
            if (Math.abs(t.hz() - targetHz) <= 0.5f) {
                if (best == null || Math.abs(t.hz() - targetHz) < Math.abs(best.timing().hz() - targetHz)) {
                    best = pm;
                }
            }
        }
        return best;
    }

    static AppPacingController.PanelMode findFastestCoveringPhoneMode(
            List<AppPacingController.PanelMode> phoneModes,
            ModeSpec phoneActive,
            float targetHz
    ) {
        if (phoneModes == null || phoneActive == null) return null;
        AppPacingController.PanelMode best = null;
        for (var pm : phoneModes) {
            if (pm == null || pm.timing() == null) continue;
            ModeSpec t = pm.timing();
            if (t.width() != phoneActive.width() || t.height() != phoneActive.height()) continue;
            if (t.hz() + 0.5f < targetHz) continue;
            if (best == null || t.hz() < best.timing().hz()) {
                best = pm;
            }
        }
        return best;
    }

    static ModeSpec findPhysicalCandidate(List<ModeSpec> externalModes, ModeSpec currentSignal, int requestedHz) {
        if (externalModes == null || externalModes.isEmpty()) return null;
        ModeSpec sameResMatch = null;
        ModeSpec anyResMatch = null;
        for (ModeSpec candidate : externalModes) {
            if (candidate == null || candidate.hz() < 49.5f) continue;
            boolean sameRes = currentSignal != null
                    && candidate.width() == currentSignal.width()
                    && candidate.height() == currentSignal.height();
            if (sameRes) {
                if (sameResMatch == null || Math.abs(candidate.hz() - requestedHz) < Math.abs(sameResMatch.hz() - requestedHz)) {
                    sameResMatch = candidate;
                }
            } else if (Math.abs(candidate.hz() - requestedHz) <= 1.0f) {
                if (anyResMatch == null || (long) candidate.width() * candidate.height()
                        > (long) anyResMatch.width() * anyResMatch.height()) {
                    anyResMatch = candidate;
                }
            }
        }
        if (sameResMatch != null && (anyResMatch == null || Math.abs(sameResMatch.hz() - requestedHz) <= 1.0f)) {
            return sameResMatch;
        }
        return anyResMatch != null ? anyResMatch : sameResMatch;
    }

    static int nearestRate(int requestedHz, List<Integer> supported) {
        if (supported == null || supported.isEmpty()) return 60;
        return supported.stream()
                .min(Comparator.<Integer>comparingInt(rate -> Math.abs(rate - requestedHz))
                        .thenComparing(Comparator.reverseOrder()))
                .orElse(60);
    }

    private static boolean isWholeDivisor(float panelHz, float targetHz) {
        if (targetHz <= 0 || panelHz < targetHz - 0.5f) return false;
        float ratio = panelHz / targetHz;
        long whole = Math.round(ratio);
        return whole >= 1 && Math.abs(ratio - whole) < 0.03f;
    }
}
