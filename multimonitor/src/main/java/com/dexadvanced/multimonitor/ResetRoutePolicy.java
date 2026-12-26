package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV12 automatic reset-route policy, safe configuration migration, and DEV2/DEV11 baseline protection.
 *
 * <p>Strictly isolated from the protected DEV2 reset engine ({@link EdgeTriggerGeometry}, uinput
 * registration/payload, 2dp threshold, 0.5dp approach, 20ms poll, 0ms default delay) and the
 * user-confirmed DEV11 edge-triggered Display 0 mechanism.
 *
 * <p>Routing policy when Window Drag Assist is enabled:
 * <ol>
 *   <li>Developer/test-only DEV2 baseline override ON -&gt; protected DEV2 external route.</li>
 *   <li>Phone Pointer confirmed OFF and physical Display 0 verified outside pointer topology
 *       -&gt; protected DEV11 edge-triggered Display 0 route.</li>
 *   <li>Phone Pointer confirmed ON and an Independent Reset Display is verified
 *       -&gt; Independent Reset Display route (edge-triggered, same uinput reset engine).</li>
 *   <li>Otherwise (unknown state, ineligible Display 0, or independent display unavailable/unverified)
 *       -&gt; fall back safely to protected DEV2 external route without altering Phone Pointer.</li>
 * </ol>
 */
final class ResetRoutePolicy {
    static final String PREF_FILENAME = "window-drag-reset-policy.json";
    static final String LEGACY_PREF_FILENAME = LegacyResetExperiment.PREF_FILENAME;
    static final int SCHEMA_VERSION = 2;

    private static final Pattern SCHEMA_PATTERN = Pattern.compile("\"schema\"\\s*:\\s*(\\d+)(?=\\s*[,}])");
    private static final Pattern FORCE_DEV2_TRUE = Pattern.compile("\"forceDev2Baseline\"\\s*:\\s*true(?=\\s*[,}])");

    enum BlockedReason {
        NONE("NONE"),
        FEATURE_DISABLED("FEATURE_DISABLED"),
        PHONE_POINTER_ENABLED("PHONE_POINTER_ENABLED"),
        PHONE_POINTER_STATE_UNKNOWN("PHONE_POINTER_STATE_UNKNOWN"),
        PHONE_IN_POINTER_TOPOLOGY("PHONE_IN_POINTER_TOPOLOGY"),
        DISPLAY_0_UNAVAILABLE("DISPLAY_0_UNAVAILABLE"),
        RESET_ROUTE_UNVERIFIED("RESET_ROUTE_UNVERIFIED");

        final String label;

        BlockedReason(String label) {
            this.label = label;
        }
    }

    static boolean resolveStartupPreferredEnabled(boolean storedDragEnabled, Boolean phonePointerEnabled) {
        if (Boolean.TRUE.equals(phonePointerEnabled)) {
            return false;
        }
        return storedDragEnabled;
    }

    static boolean shouldPersistDisabledOnPhonePointer(
            boolean currentPreferredEnabled,
            boolean currentRequested,
            Boolean phonePointerEnabled
    ) {
        return Boolean.TRUE.equals(phonePointerEnabled) && (currentPreferredEnabled || currentRequested);
    }

    static boolean isDragToggleUnlocked(int flowPointerState) {
        return flowPointerState == 0;
    }

    static boolean canAttemptWindowDragReset(
            Boolean phonePointerEnabled,
            Boolean phoneInTopology,
            boolean routeOwned,
            String routeTarget,
            int boundRouteDisplayId
    ) {
        return Boolean.FALSE.equals(phonePointerEnabled)
                && Boolean.FALSE.equals(phoneInTopology)
                && routeOwned
                && boundRouteDisplayId == Display.DEFAULT_DISPLAY
                && routeTarget != null
                && routeTarget.startsWith("local:");
    }

    static MiracastPlatform.Screen findPhysicalDisplay0(List<MiracastPlatform.Screen> screens) {
        if (screens == null) return null;
        for (MiracastPlatform.Screen s : screens) {
            if (s != null
                    && s.id() == Display.DEFAULT_DISPLAY
                    && !s.virtual()
                    && (s.flags() & Display.FLAG_PRIVATE) == 0) {
                return s;
            }
        }
        return null;
    }

    static int findDisplayIdByUniqueId(List<MiracastPlatform.Screen> screens, String uniqueId) {
        if (screens == null || uniqueId == null || uniqueId.isEmpty()) return -1;
        for (MiracastPlatform.Screen s : screens) {
            if (s != null && uniqueId.equals(s.uniqueId())) return s.id();
        }
        return -1;
    }

    static String formatDisplayPowerState(List<MiracastPlatform.Screen> screens) {
        MiracastPlatform.Screen d0 = findPhysicalDisplay0(screens);
        if (d0 == null) return "MISSING";
        return displayStateName(d0.state());
    }

    static String displayStateName(int state) {
        return switch (state) {
            case Display.STATE_OFF -> "OFF";
            case Display.STATE_ON -> "ON";
            case Display.STATE_DOZE -> "DOZE";
            case Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND";
            case Display.STATE_ON_SUSPEND -> "ON_SUSPEND";
            case Display.STATE_VR -> "VR";
            default -> "UNKNOWN(" + state + ")";
        };
    }

    enum RouteKind {
        DISPLAY_0("display0"),
        INDEPENDENT_DISPLAY("independent_display"),
        DEV2_EXTERNAL("dev2_external");

        final String label;

        RouteKind(String label) {
            this.label = label;
        }
    }

    enum IndependentDisplayStatus {
        NOT_NEEDED("NOT_NEEDED"),
        AVAILABLE("AVAILABLE"),
        UNAVAILABLE("UNAVAILABLE"),
        UNVERIFIED("UNVERIFIED");

        final String label;

        IndependentDisplayStatus(String label) {
            this.label = label;
        }
    }

    enum IndependentDisplayType {
        NONE("NONE"),
        EXISTING_LOGICAL("EXISTING_LOGICAL"),
        DEDICATED_VIRTUAL("DEDICATED_VIRTUAL");

        final String label;

        IndependentDisplayType(String label) {
            this.label = label;
        }
    }

    record PolicyConfig(boolean forceDev2Baseline) {
        static final PolicyConfig DEFAULT = new PolicyConfig(false);

        String toJson() {
            return "{\"schema\":" + SCHEMA_VERSION
                    + ",\"forceDev2Baseline\":" + forceDev2Baseline + "}";
        }
    }

    record IndependentDisplayState(
            IndependentDisplayStatus status,
            IndependentDisplayType type,
            int displayId,
            String uniqueId,
            boolean ownedByModule,
            Boolean inPointerTopology,
            boolean associationVerified,
            String failureReason
    ) {
        static final IndependentDisplayState NOT_NEEDED = new IndependentDisplayState(
                IndependentDisplayStatus.NOT_NEEDED, IndependentDisplayType.NONE,
                -1, "", false, null, false, "");

        static IndependentDisplayState unavailable(String reason) {
            return new IndependentDisplayState(
                    IndependentDisplayStatus.UNAVAILABLE, IndependentDisplayType.NONE,
                    -1, "", false, null, false, reason == null ? "" : reason);
        }

        static IndependentDisplayState unverified(
                IndependentDisplayType type,
                int displayId,
                String uniqueId,
                boolean ownedByModule,
                Boolean inPointerTopology,
                String reason
        ) {
            return new IndependentDisplayState(
                    IndependentDisplayStatus.UNVERIFIED,
                    type == null ? IndependentDisplayType.NONE : type,
                    displayId,
                    uniqueId == null ? "" : uniqueId,
                    ownedByModule,
                    inPointerTopology,
                    false,
                    reason == null ? "" : reason);
        }

        static IndependentDisplayState verified(
                IndependentDisplayType type,
                int displayId,
                String uniqueId,
                boolean ownedByModule
        ) {
            return new IndependentDisplayState(
                    IndependentDisplayStatus.AVAILABLE,
                    type == null ? IndependentDisplayType.NONE : type,
                    displayId,
                    uniqueId == null ? "" : uniqueId,
                    ownedByModule,
                    Boolean.FALSE,
                    true,
                    "");
        }

        boolean usable() {
            return status == IndependentDisplayStatus.AVAILABLE
                    && type != IndependentDisplayType.NONE
                    && displayId > Display.DEFAULT_DISPLAY
                    && uniqueId != null && !uniqueId.isEmpty()
                    && Boolean.FALSE.equals(inPointerTopology)
                    && associationVerified;
        }
    }

    record RouteDecision(
            RouteKind routeKind,
            int displayId,
            String uniqueId,
            boolean routeVerified,
            String failureReason,
            String phonePowerState,
            boolean dev2BaselineForced,
            IndependentDisplayState independentState
    ) {
        boolean usesDisplay0() {
            return routeKind == RouteKind.DISPLAY_0 && routeVerified;
        }

        boolean usesIndependentDisplay() {
            return routeKind == RouteKind.INDEPENDENT_DISPLAY && routeVerified;
        }

        boolean usesDev2External() {
            return routeKind == RouteKind.DEV2_EXTERNAL;
        }
    }

    private ResetRoutePolicy() {}

    static PolicyConfig parseConfig(String raw) {
        if (raw == null || raw.trim().isEmpty()) return PolicyConfig.DEFAULT;
        Matcher sm = SCHEMA_PATTERN.matcher(raw);
        if (!sm.find() || !Integer.toString(SCHEMA_VERSION).equals(sm.group(1))) {
            return PolicyConfig.DEFAULT;
        }
        return new PolicyConfig(FORCE_DEV2_TRUE.matcher(raw).find());
    }

    /**
     * Migrates DEV10/DEV11 {@code window-drag-legacy-experiment.json} safely into DEV12 automatic
     * routing. Obsolete immediate-reset and manual target flags are retired while DEV2 preferences
     * ({@code window-drag-pref.json}) remain untouched.
     */
    static PolicyConfig migrateLegacyConfig(String legacyRaw) {
        return PolicyConfig.DEFAULT;
    }

    static RouteDecision select(
            PolicyConfig config,
            Boolean phonePointerEnabled,
            Boolean phoneInTopology,
            List<MiracastPlatform.Screen> screens,
            IndependentDisplayState independentState
    ) {
        PolicyConfig safe = config == null ? PolicyConfig.DEFAULT : config;
        String powerState = LegacyResetExperiment.formatDisplayPowerState(screens);
        IndependentDisplayState safeInd = independentState == null
                ? IndependentDisplayState.NOT_NEEDED : independentState;

        // 1. Developer/test-only DEV2 baseline override -> 100% original DEV2 external path.
        if (safe.forceDev2Baseline()) {
            return resolveExternalFallback(screens, powerState, true, IndependentDisplayState.NOT_NEEDED, "");
        }

        // 2. Phone Pointer confirmed OFF -> protected DEV11 edge-triggered Display 0 route when eligible.
        if (Boolean.FALSE.equals(phonePointerEnabled)) {
            if (phoneInTopology == null) {
                return resolveExternalFallback(screens, powerState, false, IndependentDisplayState.NOT_NEEDED,
                        "phone_topology_membership_unknown");
            }
            if (Boolean.TRUE.equals(phoneInTopology)) {
                return resolveExternalFallback(screens, powerState, false, IndependentDisplayState.NOT_NEEDED,
                        "display0_still_in_pointer_topology");
            }
            MiracastPlatform.Screen d0 = LegacyResetExperiment.findPhysicalDisplay0(screens);
            if (d0 == null) {
                return resolveExternalFallback(screens, powerState, false, IndependentDisplayState.NOT_NEEDED,
                        "physical_display0_missing");
            }
            String d0Uid = d0.uniqueId();
            if (d0Uid == null || !d0Uid.startsWith("local:")) {
                return resolveExternalFallback(screens, powerState, false, IndependentDisplayState.NOT_NEEDED,
                        "display0_unique_id_not_local");
            }
            return new RouteDecision(
                    RouteKind.DISPLAY_0,
                    Display.DEFAULT_DISPLAY,
                    d0Uid,
                    true,
                    "",
                    powerState,
                    false,
                    IndependentDisplayState.NOT_NEEDED);
        }

        // 3. Phone Pointer confirmed ON -> verified Independent Reset Display, else safe DEV2 fallback.
        if (Boolean.TRUE.equals(phonePointerEnabled)) {
            if (safeInd.usable()
                    && !WindowDragAssist.isDefaultDisplayUniqueId(screens, safeInd.uniqueId())
                    && !isRealExternalUniqueId(screens, safeInd.uniqueId())) {
                return new RouteDecision(
                        RouteKind.INDEPENDENT_DISPLAY,
                        safeInd.displayId(),
                        safeInd.uniqueId(),
                        true,
                        "",
                        powerState,
                        false,
                        safeInd);
            }
            String indReason = safeInd.failureReason();
            if (indReason == null || indReason.isEmpty()) {
                if (safeInd.usable() && WindowDragAssist.isDefaultDisplayUniqueId(screens, safeInd.uniqueId())) {
                    indReason = "independent_display_matched_display0";
                } else if (safeInd.usable() && isRealExternalUniqueId(screens, safeInd.uniqueId())) {
                    indReason = "independent_display_matched_external";
                } else {
                    indReason = "independent_display_unavailable";
                }
            }
            return resolveExternalFallback(screens, powerState, false, safeInd, indReason);
        }

        // 4. Phone Pointer state unknown -> never guess OFF/ON; fall back safely to protected DEV2.
        return resolveExternalFallback(screens, powerState, false, IndependentDisplayState.NOT_NEEDED,
                "phone_pointer_setting_unknown");
    }

    private static RouteDecision resolveExternalFallback(
            List<MiracastPlatform.Screen> screens,
            String powerState,
            boolean dev2BaselineForced,
            IndependentDisplayState independentState,
            String fallbackReason
    ) {
        String extUid = WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.EXTERNAL);
        int extId = LegacyResetExperiment.findDisplayIdByUniqueId(screens, extUid);
        boolean ok = extUid != null && !extUid.isEmpty()
                && !WindowDragAssist.isDefaultDisplayUniqueId(screens, extUid);
        String reason;
        if (ok) {
            reason = fallbackReason == null ? "" : fallbackReason;
        } else if (fallbackReason == null || fallbackReason.isEmpty()) {
            reason = "no_valid_external_display";
        } else {
            reason = fallbackReason + ":no_valid_external_display";
        }
        return new RouteDecision(
                RouteKind.DEV2_EXTERNAL,
                ok ? extId : -1,
                ok ? extUid : "",
                ok,
                reason,
                powerState,
                dev2BaselineForced,
                independentState);
    }

    private static boolean isRealExternalUniqueId(List<MiracastPlatform.Screen> screens, String uniqueId) {
        if (screens == null || uniqueId == null || uniqueId.isEmpty()) return false;
        for (MiracastPlatform.Screen s : screens) {
            if (WindowDragAssist.isRealExternalDisplay(s) && uniqueId.equals(s.uniqueId())) {
                return true;
            }
        }
        return false;
    }
}
