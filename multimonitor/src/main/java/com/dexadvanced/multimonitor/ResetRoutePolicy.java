package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.List;

/**
 * DEV12 Display 0-only reset-route policy and strict Phone Pointer mutual exclusion.
 *
 * <p>Preserves the user-confirmed DEV11 edge-triggered Display 0 mechanism
 * ({@code uinput}, {@code REL_X=1}, 2dp edge threshold, 0.5dp minimum approach, 20ms poll, 0ms
 * delay, Display 0 {@code local:} association) as the sole supported window drag assistance route.
 *
 * <p>Mutual exclusion invariants:
 * <ul>
 *   <li>Phone Pointer ON always blocks and disables cross-display window drag assistance.</li>
 *   <li>Unknown Phone Pointer setting or unknown/active Display 0 topology membership blocks all
 *       window drag resets.</li>
 *   <li>No DEV2 external-display fallback, no immediate drag-start reset, and no independent or
 *       virtual reset display are ever selected.</li>
 * </ul>
 */
final class ResetRoutePolicy {
    static final String RESET_TRIGGER_MODE = "edge_triggered";
    static final String RESET_TARGET = "display0_legacy_phone";
    static final String OBSOLETE_LEGACY_PREF_FILENAME = "window-drag-legacy-experiment.json";
    static final String OBSOLETE_POLICY_PREF_FILENAME = "window-drag-reset-policy.json";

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

    /** Temporary UI compatibility labels retired in the UI simplification step. */
    enum RouteKind {
        DISPLAY_0("display0"),
        INDEPENDENT_DISPLAY("independent_display"),
        DEV2_EXTERNAL("dev2_external");

        final String label;

        RouteKind(String label) {
            this.label = label;
        }
    }

    /** Temporary UI compatibility labels retired in the UI simplification step. */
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

    record RouteDecision(
            boolean assistanceRequested,
            boolean assistanceEffective,
            BlockedReason blockedReason,
            int displayId,
            String uniqueId,
            boolean routeVerified,
            String failureReason,
            String phonePowerState
    ) {
        boolean usesDisplay0() {
            return assistanceEffective
                    && blockedReason == BlockedReason.NONE
                    && routeVerified
                    && displayId == Display.DEFAULT_DISPLAY
                    && uniqueId != null
                    && uniqueId.startsWith("local:");
        }
    }

    private ResetRoutePolicy() {}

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

    /**
     * Evaluates whether the DEV11 edge-triggered Display 0 route may operate.
     *
     * <p>Display 0 is the only supported destination. Power state (ON/OFF/DOZE) is observed
     * independently and does not block routing while Display 0 is confirmed outside pointer
     * topology and Phone Pointer is confirmed OFF.
     */
    static RouteDecision evaluate(
            boolean assistanceRequested,
            Boolean phonePointerEnabled,
            Boolean phoneInTopology,
            List<MiracastPlatform.Screen> screens
    ) {
        String powerState = formatDisplayPowerState(screens);

        // 1. Strict mutual exclusion: Phone Pointer ON always blocks window drag assistance.
        if (Boolean.TRUE.equals(phonePointerEnabled)) {
            return new RouteDecision(
                    assistanceRequested, false, BlockedReason.PHONE_POINTER_ENABLED,
                    -1, "", false, "phone_pointer_enabled", powerState);
        }

        // 2. Feature disabled by user.
        if (!assistanceRequested) {
            return new RouteDecision(
                    false, false, BlockedReason.FEATURE_DISABLED,
                    -1, "", false, "feature_disabled", powerState);
        }

        // 3. Unknown Phone Pointer setting -> fail closed.
        if (phonePointerEnabled == null) {
            return new RouteDecision(
                    true, false, BlockedReason.PHONE_POINTER_STATE_UNKNOWN,
                    -1, "", false, "phone_pointer_setting_unknown", powerState);
        }

        // 4. Unknown Display 0 pointer topology membership -> fail closed.
        if (phoneInTopology == null) {
            return new RouteDecision(
                    true, false, BlockedReason.RESET_ROUTE_UNVERIFIED,
                    -1, "", false, "phone_topology_membership_unknown", powerState);
        }

        // 5. Display 0 still participating in physical pointer topology -> fail closed.
        if (Boolean.TRUE.equals(phoneInTopology)) {
            return new RouteDecision(
                    true, false, BlockedReason.PHONE_IN_POINTER_TOPOLOGY,
                    -1, "", false, "display0_still_in_pointer_topology", powerState);
        }

        // 6. Verify physical Display 0 exists (independent of screen power state).
        MiracastPlatform.Screen d0 = findPhysicalDisplay0(screens);
        if (d0 == null) {
            return new RouteDecision(
                    true, false, BlockedReason.DISPLAY_0_UNAVAILABLE,
                    -1, "", false, "physical_display0_missing", powerState);
        }

        // 7. Verify local: physical display unique ID.
        String d0Uid = d0.uniqueId();
        if (d0Uid == null || !d0Uid.startsWith("local:")) {
            return new RouteDecision(
                    true, false, BlockedReason.RESET_ROUTE_UNVERIFIED,
                    Display.DEFAULT_DISPLAY, "", false, "display0_unique_id_not_local", powerState);
        }

        return new RouteDecision(
                true, true, BlockedReason.NONE,
                Display.DEFAULT_DISPLAY, d0Uid, true, "", powerState);
    }
}
