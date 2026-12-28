package com.nhb.sda;

import java.util.List;

/**
 * Maps requested DeX logical resolution and aspect ratio onto the best verified physical timing
 * without removing DEV 5 logical scaling presets or inventing unsupported physical modes.
 */
final class PhysicalModeMatcher {
    private PhysicalModeMatcher() {}

    enum MatchKind {
        EXACT,
        SAME_TIER,
        FALLBACK_CURRENT,
        UNSUPPORTED
    }

    record ResolutionMatch(int physicalWidth, int physicalHeight, MatchKind kind, String reason) {
        boolean matchesLogical(int logicalW, int logicalH) {
            return physicalWidth == logicalW && physicalHeight == logicalH;
        }
    }

    static DexScaleController.ResolutionTier tierForDimensions(int width, int height) {
        if (width <= 0 || height <= 0) return DexScaleController.ResolutionTier.DEFAULT;
        if (height <= 820 || (width == 2560 && height == 720)) return DexScaleController.ResolutionTier.HD;
        if (height <= 1220) return DexScaleController.ResolutionTier.FHD;
        if (height <= 1620) return DexScaleController.ResolutionTier.QHD;
        if (height <= 2420) return DexScaleController.ResolutionTier.UHD;
        return DexScaleController.ResolutionTier.CUSTOM;
    }

    static ResolutionMatch resolve(int logicalW, int logicalH,
                                   int currentPhysW, int currentPhysH,
                                   int nativeW, int nativeH,
                                   List<ModeSpec> physicalModes) {
        int fallbackW = currentPhysW > 0 ? currentPhysW : nativeW;
        int fallbackH = currentPhysH > 0 ? currentPhysH : nativeH;
        if (physicalModes == null || physicalModes.isEmpty()) {
            return fallbackW > 0 && fallbackH > 0
                    ? new ResolutionMatch(fallbackW, fallbackH, MatchKind.FALLBACK_CURRENT, "no-physical-modes")
                    : new ResolutionMatch(0, 0, MatchKind.UNSUPPORTED, "no-physical-modes");
        }
        int targetW = logicalW > 0 ? logicalW : fallbackW;
        int targetH = logicalH > 0 ? logicalH : fallbackH;
        if (targetW <= 0 || targetH <= 0) {
            ModeSpec first = physicalModes.get(0);
            return new ResolutionMatch(first.width(), first.height(), MatchKind.FALLBACK_CURRENT, "invalid-target");
        }

        // Case 1: exact physical resolution exists.
        if (containsSize(physicalModes, targetW, targetH)) {
            return new ResolutionMatch(targetW, targetH, MatchKind.EXACT, "exact-match");
        }

        // Case 2: same resolution tier with a physical aspect ratio the monitor actually supports.
        DexScaleController.ResolutionTier desiredTier = tierForDimensions(targetW, targetH);
        double preferredRatio = nativeW > 0 && nativeH > 0
                ? (double) nativeW / nativeH
                : (fallbackW > 0 && fallbackH > 0 ? (double) fallbackW / fallbackH : 16.0 / 9.0);
        int bestW = 0;
        int bestH = 0;
        int bestScore = Integer.MIN_VALUE;
        for (ModeSpec mode : physicalModes) {
            if (mode == null || mode.width() <= 0 || mode.height() <= 0) continue;
            if (tierForDimensions(mode.width(), mode.height()) != desiredTier) continue;
            int score = 0;
            if (mode.width() == nativeW && mode.height() == nativeH) score += 1000;
            if (mode.width() == currentPhysW && mode.height() == currentPhysH) score += 200;
            double aspect = (double) mode.width() / mode.height();
            if (Math.abs(aspect - preferredRatio) < 0.08) score += 500;
            if (Math.abs(aspect - (16.0 / 9.0)) < 0.08) score += 100;
            score += Math.min(99, (mode.width() * mode.height()) / 100_000);
            if (score > bestScore) {
                bestScore = score;
                bestW = mode.width();
                bestH = mode.height();
            }
        }
        if (bestW > 0 && bestH > 0) {
            return new ResolutionMatch(bestW, bestH, MatchKind.SAME_TIER, "same-tier:" + desiredTier.name());
        }

        // Case 3: monitor lacks the requested resolution tier; keep current valid physical timing and scale logically.
        if (fallbackW > 0 && fallbackH > 0 && containsSize(physicalModes, fallbackW, fallbackH)) {
            return new ResolutionMatch(fallbackW, fallbackH, MatchKind.FALLBACK_CURRENT,
                    "tier-unavailable:" + desiredTier.name());
        }
        if (nativeW > 0 && nativeH > 0 && containsSize(physicalModes, nativeW, nativeH)) {
            return new ResolutionMatch(nativeW, nativeH, MatchKind.FALLBACK_CURRENT,
                    "fallback-native:" + desiredTier.name());
        }
        ModeSpec first = physicalModes.get(0);
        return new ResolutionMatch(first.width(), first.height(), MatchKind.FALLBACK_CURRENT,
                "fallback-first:" + desiredTier.name());
    }

    static List<ModeSpec> ratesForPhysical(List<ModeSpec> physicalModes, int physW, int physH) {
        if (physicalModes == null || physW <= 0 || physH <= 0) return List.of();
        return DisplayOptions.compatible(physicalModes, physW, physH);
    }

    static ModeSpec chooseRate(List<ModeSpec> rates, ModeSpec preferred, ModeSpec fallbackActive) {
        if (rates == null || rates.isEmpty()) return null;
        if (preferred != null && Float.isFinite(preferred.hz()) && preferred.hz() > 0f) {
            ModeSpec byHz = findByHz(rates, preferred.hz());
            if (byHz != null) return byHz;
        }
        ModeSpec sixty = findByHz(rates, 60f);
        if (sixty != null) return sixty;
        if (fallbackActive != null && Float.isFinite(fallbackActive.hz()) && fallbackActive.hz() > 0f) {
            ModeSpec byActive = findByHz(rates, fallbackActive.hz());
            if (byActive != null) return byActive;
        }
        return rates.get(0);
    }

    static int[] resolveLogicalSize(int reqW, int reqH, int physW, int physH, int initW, int initH) {
        if (reqW > 0 && reqH > 0) return new int[]{reqW, reqH};
        if (initW > 0 && initH > 0) return new int[]{initW, initH};
        if (physW > 0 && physH > 0) return new int[]{physW, physH};
        return new int[]{0, 0};
    }

    private static boolean containsSize(List<ModeSpec> modes, int width, int height) {
        for (ModeSpec mode : modes) {
            if (mode != null && mode.width() == width && mode.height() == height) return true;
        }
        return false;
    }

    private static ModeSpec findByHz(List<ModeSpec> rates, float hz) {
        ModeSpec best = null;
        float bestDiff = 0.5f;
        for (ModeSpec mode : rates) {
            if (mode == null || !Float.isFinite(mode.hz())) continue;
            float diff = Math.abs(mode.hz() - hz);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = mode;
            }
        }
        return best;
    }
}
