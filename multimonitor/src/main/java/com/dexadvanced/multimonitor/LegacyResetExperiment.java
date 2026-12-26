package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Isolated DEV10 Legacy Reset Experiment configuration, persistence, and routing eligibility.
 *
 * <p>Reproduces the historical DEV combination observed on SM-S928B without altering DEV2:
 * <ul>
 *   <li>{@code c37d219} (1.1.0-dev.1): Immediate reset on {@code notifyWindowDragStarted} using
 *       uinput {@code DexAdvanced Drag Reset} (6353:57005, {@code REL_X=1}) routed to physical
 *       display 0 ({@code local:...}).</li>
 *   <li>{@code 1dbe29f} (1.2.0-dev.6): Immediate drag-start reset via {@code DragEventTracker}
 *       (once per gesture, zero delay).</li>
 *   <li>{@code 49a5e9f} (1.2.0-dev.7): Display 0 target selection when phone is excluded from
 *       pointer topology ({@code Boolean.FALSE.equals(phoneInTopology)}).</li>
 *   <li>{@code 33c5483} (1.2.0-dev.10): Introduction of {@code Mode.EDGE_TRIGGERED}.</li>
 *   <li>{@code 8ad47f6} (1.2.0-dev.12): External-only DEV2 routing baseline.</li>
 * </ul>
 *
 * <p>When {@link Config#enabled()} is {@code false}, ALL stored experimental settings are ignored
 * and the original DEV2 edge-triggered + external-only baseline is strictly enforced.
 */
final class LegacyResetExperiment {
    static final String PREF_FILENAME = "window-drag-legacy-experiment.json";
    static final int SCHEMA_VERSION = 1;

    static final int TARGET_EXTERNAL = 0;
    static final int TARGET_DISPLAY_0 = 1;

    private static final Pattern SCHEMA_PATTERN = Pattern.compile("\"schema\"\\s*:\\s*(\\d+)(?=\\s*[,}])");
    private static final Pattern ENABLED_TRUE = Pattern.compile("\"enabled\"\\s*:\\s*true(?=\\s*[,}])");
    private static final Pattern IMMEDIATE_FALSE = Pattern.compile("\"immediateOnDragStart\"\\s*:\\s*false(?=\\s*[,}])");
    private static final Pattern TARGET_PATTERN = Pattern.compile("\"target\"\\s*:\\s*\"([a-z0-9_]+)\"");

    enum TriggerMode {
        EDGE_TRIGGERED("edge_triggered"),
        IMMEDIATE_ON_DRAG_START("immediate_on_drag_start");

        final String label;

        TriggerMode(String label) { this.label = label; }
    }

    enum ResetTargetChoice {
        EXTERNAL(TARGET_EXTERNAL, "external"),
        DISPLAY_0(TARGET_DISPLAY_0, "display0_legacy_phone");

        final int code;
        final String label;

        ResetTargetChoice(int code, String label) {
            this.code = code;
            this.label = label;
        }

        static ResetTargetChoice fromCode(int code) {
            return code == TARGET_DISPLAY_0 ? DISPLAY_0 : EXTERNAL;
        }

        static ResetTargetChoice fromLabel(String raw) {
            if (raw == null) return DISPLAY_0;
            String lower = raw.trim().toLowerCase(Locale.ROOT);
            if ("external".equals(lower)) return EXTERNAL;
            if ("display0".equals(lower) || "display0_legacy_phone".equals(lower) || "phone".equals(lower)) {
                return DISPLAY_0;
            }
            return DISPLAY_0;
        }
    }

    record Config(boolean enabled, boolean immediateOnDragStart, ResetTargetChoice target) {
        /** Safe default: experiment OFF, historical defaults ready only when user turns it ON. */
        static final Config DISABLED = new Config(false, true, ResetTargetChoice.DISPLAY_0);

        TriggerMode requestedTriggerMode() {
            return immediateOnDragStart ? TriggerMode.IMMEDIATE_ON_DRAG_START : TriggerMode.EDGE_TRIGGERED;
        }

        String toJson() {
            return "{\"schema\":" + SCHEMA_VERSION
                    + ",\"enabled\":" + enabled
                    + ",\"immediateOnDragStart\":" + immediateOnDragStart
                    + ",\"target\":\"" + (target == ResetTargetChoice.EXTERNAL ? "external" : "display0") + "\"}";
        }
    }

    record Resolution(
            boolean experimentEnabled,
            TriggerMode requestedTrigger,
            TriggerMode effectiveTrigger,
            ResetTargetChoice requestedTarget,
            ResetTargetChoice effectiveTarget,
            int resolvedDisplayId,
            String resolvedUniqueId,
            String phoneDisplayPowerState,
            boolean routeVerified,
            String failureReason
    ) {
        boolean usesImmediateReset() {
            return effectiveTrigger == TriggerMode.IMMEDIATE_ON_DRAG_START;
        }

        boolean usesLegacyPhoneDisplay() {
            return experimentEnabled && effectiveTarget == ResetTargetChoice.DISPLAY_0 && routeVerified;
        }
    }

    static WindowDragAssist.Mode effectiveWindowDragMode(Config config, Resolution resolution) {
        if (config == null || !config.enabled() || resolution == null) {
            return WindowDragAssist.Mode.EDGE_TRIGGERED;
        }
        return resolution.usesImmediateReset()
                ? WindowDragAssist.Mode.FULL
                : WindowDragAssist.Mode.EDGE_TRIGGERED;
    }

    private LegacyResetExperiment() {}

    static Config parseConfig(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Config.DISABLED;
        Matcher sm = SCHEMA_PATTERN.matcher(raw);
        if (!sm.find()) return Config.DISABLED;
        if (!"1".equals(sm.group(1))) return Config.DISABLED;
        boolean enabled = ENABLED_TRUE.matcher(raw).find();
        boolean immediate = !IMMEDIATE_FALSE.matcher(raw).find();
        Matcher tm = TARGET_PATTERN.matcher(raw);
        ResetTargetChoice target = tm.find() ? ResetTargetChoice.fromLabel(tm.group(1)) : ResetTargetChoice.DISPLAY_0;
        return new Config(enabled, immediate, target);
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

    /**
     * Resolves the effective reset trigger and routing target.
     *
     * <p>Invariants:
     * <ul>
     *   <li>If {@code config.enabled()} is {@code false}: ignores ALL experimental fields and
     *       returns DEV2 baseline ({@code EDGE_TRIGGERED + EXTERNAL}).</li>
     *   <li>Display 0 never becomes effective while Phone Pointer is ON (overridden to EXTERNAL).</li>
     *   <li>If Phone Pointer is OFF and Display 0 is requested, checks topology exclusion
     *       independently of display power state; fails closed without substituting another target
     *       if topology is unknown, phone is still in topology, or display 0 lacks a verified
     *       {@code local:} unique ID.</li>
     * </ul>
     */
    static Resolution resolve(
            Config config,
            Boolean phonePointerEnabled,
            Boolean phoneInTopology,
            List<MiracastPlatform.Screen> screens
    ) {
        Config safe = config == null ? Config.DISABLED : config;
        String powerState = formatDisplayPowerState(screens);

        // Master switch OFF -> strictly ignore ALL stored experimental settings!
        if (!safe.enabled()) {
            String extUid = WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.EXTERNAL);
            int extId = findDisplayIdByUniqueId(screens, extUid);
            boolean ok = extUid != null && !extUid.isEmpty()
                    && !WindowDragAssist.isDefaultDisplayUniqueId(screens, extUid);
            return new Resolution(
                    false,
                    TriggerMode.EDGE_TRIGGERED,
                    TriggerMode.EDGE_TRIGGERED,
                    ResetTargetChoice.EXTERNAL,
                    ResetTargetChoice.EXTERNAL,
                    ok ? extId : -1,
                    ok ? extUid : "",
                    powerState,
                    ok,
                    ok ? "" : "no_valid_external_display");
        }

        TriggerMode reqTrigger = safe.requestedTriggerMode();
        ResetTargetChoice reqTarget = safe.target();

        if (reqTarget == ResetTargetChoice.EXTERNAL) {
            String extUid = WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.EXTERNAL);
            int extId = findDisplayIdByUniqueId(screens, extUid);
            boolean ok = extUid != null && !extUid.isEmpty()
                    && !WindowDragAssist.isDefaultDisplayUniqueId(screens, extUid);
            return new Resolution(
                    true, reqTrigger, reqTrigger,
                    reqTarget, ResetTargetChoice.EXTERNAL,
                    ok ? extId : -1,
                    ok ? extUid : "",
                    powerState,
                    ok,
                    ok ? "" : "no_valid_external_display");
        }

        // Display 0 — Legacy Phone requested:
        // 1. Phone Pointer ON -> disable Display 0, make effective target External.
        if (Boolean.TRUE.equals(phonePointerEnabled)) {
            String extUid = WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.EXTERNAL);
            int extId = findDisplayIdByUniqueId(screens, extUid);
            boolean ok = extUid != null && !extUid.isEmpty()
                    && !WindowDragAssist.isDefaultDisplayUniqueId(screens, extUid);
            return new Resolution(
                    true, reqTrigger, reqTrigger,
                    ResetTargetChoice.DISPLAY_0, ResetTargetChoice.EXTERNAL,
                    ok ? extId : -1,
                    ok ? extUid : "",
                    powerState,
                    ok,
                    ok ? "phone_pointer_on_effective_external" : "phone_pointer_on_and_no_external_display");
        }

        // 2. Phone Pointer setting unknown -> fail closed (never guess).
        if (phonePointerEnabled == null) {
            return new Resolution(
                    true, reqTrigger, reqTrigger,
                    ResetTargetChoice.DISPLAY_0, ResetTargetChoice.DISPLAY_0,
                    -1, "", powerState, false, "phone_pointer_setting_unknown");
        }

        // 3. Phone Pointer OFF: verify display 0 is excluded from active pointer topology
        //    independently of display power state!
        if (phoneInTopology == null) {
            return new Resolution(
                    true, reqTrigger, reqTrigger,
                    ResetTargetChoice.DISPLAY_0, ResetTargetChoice.DISPLAY_0,
                    -1, "", powerState, false, "phone_topology_membership_unknown");
        }
        if (Boolean.TRUE.equals(phoneInTopology)) {
            return new Resolution(
                    true, reqTrigger, reqTrigger,
                    ResetTargetChoice.DISPLAY_0, ResetTargetChoice.DISPLAY_0,
                    -1, "", powerState, false, "display0_still_in_pointer_topology");
        }

        // 4. Verify physical display 0 exists with verified local: unique ID (do NOT require STATE_ON).
        MiracastPlatform.Screen d0 = findPhysicalDisplay0(screens);
        if (d0 == null) {
            return new Resolution(
                    true, reqTrigger, reqTrigger,
                    ResetTargetChoice.DISPLAY_0, ResetTargetChoice.DISPLAY_0,
                    -1, "", powerState, false, "physical_display0_missing");
        }
        String uid = d0.uniqueId();
        if (uid == null || !uid.startsWith("local:")) {
            return new Resolution(
                    true, reqTrigger, reqTrigger,
                    ResetTargetChoice.DISPLAY_0, ResetTargetChoice.DISPLAY_0,
                    Display.DEFAULT_DISPLAY, "", powerState, false, "display0_unique_id_not_local");
        }

        return new Resolution(
                true, reqTrigger, reqTrigger,
                ResetTargetChoice.DISPLAY_0, ResetTargetChoice.DISPLAY_0,
                Display.DEFAULT_DISPLAY, uid, powerState, true, "");
    }

    static int findDisplayIdByUniqueId(List<MiracastPlatform.Screen> screens, String uniqueId) {
        if (screens == null || uniqueId == null || uniqueId.isEmpty()) return -1;
        for (MiracastPlatform.Screen s : screens) {
            if (s != null && uniqueId.equals(s.uniqueId())) return s.id();
        }
        return -1;
    }
}
