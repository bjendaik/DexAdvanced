package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase A read-only discovery and eligibility verification for existing non-participating logical
 * displays (never hardcodes display IDs such as 21 or 23).
 *
 * <p>Inspects {@code dumpsys display}, {@code dumpsys input}, {@code dumpsys window displays}, and
 * {@code dumpsys activity displays} under Shizuku shell UID 2000 to classify every logical display
 * at runtime. Strictly rejects:
 * <ul>
 *   <li>Display 0 (handled separately by the protected DEV11 Display 0 path when Phone Pointer is OFF).</li>
 *   <li>Real external user desktop displays (wired HDMI/DP or wireless Miracast).</li>
 *   <li>Displays owned by unrelated Android/Samsung system components or third-party apps.</li>
 *   <li>Stale, OFF, DOZE, invalid, or negative-layerStack displays.</li>
 *   <li>Displays inside or unknown to the physical pointer topology.</li>
 *   <li>Displays with desktop mode, active user tasks, presentation, or mirror flags.</li>
 *   <li>Displays without an active {@code DisplayViewport} in {@code dumpsys input}.</li>
 * </ul>
 */
final class IndependentResetDisplayResolver {

    record LogicalDisplayInfo(
            int displayId,
            String uniqueId,
            String name,
            String typeName,
            String ownerPackage,
            String powerState,
            boolean valid,
            int layerStack,
            int flags,
            int width,
            int height
    ) {}

    record WindowDisplayMeta(
            int displayId,
            boolean desktopModeSupported,
            boolean hasActiveTasks,
            boolean isSystemContent
    ) {}

    record CandidateEvaluation(
            LogicalDisplayInfo info,
            boolean eligible,
            Boolean inPointerTopology,
            boolean viewportActive,
            String reason
    ) {
        String formatCompact() {
            String owner = info.ownerPackage().isEmpty() ? "none" : info.ownerPackage();
            String topo = inPointerTopology == null ? "UNKNOWN" : Boolean.toString(inPointerTopology);
            return "d" + info.displayId()
                    + "(type=" + (info.typeName().isEmpty() ? "?" : info.typeName())
                    + ",state=" + (info.powerState().isEmpty() ? "?" : info.powerState())
                    + ",owner=" + owner
                    + ",topo=" + topo
                    + ",vp=" + viewportActive
                    + "," + (eligible ? "ELIGIBLE" : "REJECT:" + reason) + ")";
        }
    }

    record DiscoveryResult(
            LogicalDisplayInfo selected,
            List<CandidateEvaluation> evaluations,
            String summary
    ) {
        static final DiscoveryResult NONE = new DiscoveryResult(null, List.of(), "none");

        boolean hasCandidate() {
            return selected != null;
        }
    }

    private static final Pattern LOGICAL_HEADER = Pattern.compile(
            "mDisplayId\\s*=\\s*(\\d+)|Display\\s+(\\d+)\\s*:\\s*mDisplayInfo|LogicalDisplay\\s+displayId=(\\d+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_INFO_LINE = Pattern.compile(
            "DisplayInfo\\{\"([^\"]*)\",\\s*displayId\\s+(\\d+).*?uniqueId\\s+\"([^\"]*)\".*?type\\s+([A-Z_]+).*?state\\s+([A-Z_]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LAYER_STACK_PATTERN = Pattern.compile(
            "\\bm?layerStack\\s*[=:]?\\s*(-?\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern OWNER_PKG_PATTERN = Pattern.compile(
            "\\b(?:m?ownerPackageName|owner)\\s*[=:]?\\s*\"?([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+|android)\\b\"?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FLAGS_TEXT_PATTERN = Pattern.compile("\\bFLAG_([A-Z0-9_]+)\\b");
    private static final Pattern SIZE_PATTERN = Pattern.compile("\\breal\\s+(\\d+)\\s*x\\s*(\\d+)|\\bapp\\s+(\\d+)\\s*x\\s*(\\d+)");
    private static final Pattern VALID_FALSE_PATTERN = Pattern.compile("\\bisValid\\s*=\\s*false|\\bvalid\\s*=\\s*false", Pattern.CASE_INSENSITIVE);
    private static final Pattern WINDOW_DISPLAY_HEADER = Pattern.compile(
            "Display\\s*#(\\d+)|DisplayContent\\{[^}]*displayId=(\\d+)", Pattern.CASE_INSENSITIVE);

    private IndependentResetDisplayResolver() {}

    /** Parses logical display entries from {@code dumpsys display} without hardcoding any display ID. */
    static List<LogicalDisplayInfo> parseDumpsysDisplay(String dumpsysDisplay) {
        if (dumpsysDisplay == null || dumpsysDisplay.isEmpty()) return List.of();
        Map<Integer, LogicalDisplayInfo> byId = new LinkedHashMap<>();
        int currentId = -1;
        String currentOwner = "";
        int currentLayerStack = -1;
        boolean currentValid = true;
        String currentName = "";
        String currentUid = "";
        String currentType = "";
        String currentState = "";
        int currentFlags = 0;
        int currentW = 0;
        int currentH = 0;
        boolean hasInfo = false;

        for (String raw : dumpsysDisplay.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;

            Matcher hdr = LOGICAL_HEADER.matcher(line);
            if (hdr.find()) {
                if (hasInfo && currentId >= 0) {
                    byId.putIfAbsent(currentId, new LogicalDisplayInfo(
                            currentId, currentUid, currentName, currentType, currentOwner,
                            currentState, currentValid, currentLayerStack, currentFlags, currentW, currentH));
                }
                int parsedId = firstIntGroup(hdr);
                if (parsedId >= 0) {
                    currentId = parsedId;
                    currentOwner = "";
                    currentLayerStack = parsedId == 0 ? 0 : -1;
                    currentValid = true;
                    currentName = "";
                    currentUid = "";
                    currentType = "";
                    currentState = "";
                    currentFlags = 0;
                    currentW = 0;
                    currentH = 0;
                    hasInfo = false;
                }
            }

            Matcher info = DISPLAY_INFO_LINE.matcher(line);
            if (info.find()) {
                int id = safeParseInt(info.group(2), currentId);
                if (hasInfo && currentId >= 0 && currentId != id) {
                    byId.putIfAbsent(currentId, new LogicalDisplayInfo(
                            currentId, currentUid, currentName, currentType, currentOwner,
                            currentState, currentValid, currentLayerStack, currentFlags, currentW, currentH));
                    currentOwner = "";
                    currentLayerStack = id == 0 ? 0 : -1;
                    currentValid = true;
                    currentFlags = 0;
                    currentW = 0;
                    currentH = 0;
                }
                currentId = id;
                currentName = info.group(1) == null ? "" : info.group(1).trim();
                currentUid = info.group(3) == null ? "" : info.group(3).trim();
                currentType = info.group(4) == null ? "" : info.group(4).trim().toUpperCase(Locale.ROOT);
                currentState = info.group(5) == null ? "" : info.group(5).trim().toUpperCase(Locale.ROOT);
                hasInfo = true;
            }

            if (currentId >= 0) {
                if (VALID_FALSE_PATTERN.matcher(line).find()) {
                    currentValid = false;
                }
                Matcher ls = LAYER_STACK_PATTERN.matcher(line);
                if (ls.find()) {
                    int parsedLs = firstIntGroup(ls);
                    if (parsedLs >= 0) currentLayerStack = parsedLs;
                }
                Matcher own = OWNER_PKG_PATTERN.matcher(line);
                if (own.find()) {
                    String pkg = own.group(1);
                    if (pkg != null && !"null".equalsIgnoreCase(pkg) && !pkg.isEmpty()) {
                        currentOwner = pkg;
                    }
                }
                Matcher sz = SIZE_PATTERN.matcher(line);
                if (sz.find()) {
                    String gw = sz.group(1) != null ? sz.group(1) : sz.group(3);
                    String gh = sz.group(2) != null ? sz.group(2) : sz.group(4);
                    int w = safeParseInt(gw, 0);
                    int h = safeParseInt(gh, 0);
                    if (w > 0 && h > 0) {
                        currentW = w;
                        currentH = h;
                    }
                }
                Matcher fl = FLAGS_TEXT_PATTERN.matcher(line);
                while (fl.find()) {
                    currentFlags |= flagBitForName(fl.group(1));
                }
            }
        }
        if (hasInfo && currentId >= 0) {
            byId.putIfAbsent(currentId, new LogicalDisplayInfo(
                    currentId, currentUid, currentName, currentType, currentOwner,
                    currentState, currentValid, currentLayerStack, currentFlags, currentW, currentH));
        }
        return new ArrayList<>(byId.values());
    }

    /** Parses read-only desktop-mode and active-task indicators from {@code dumpsys window/activity displays}. */
    static Map<Integer, WindowDisplayMeta> parseWindowDisplays(String dumpsysWindow, String dumpsysActivity) {
        Map<Integer, WindowDisplayMeta> map = new LinkedHashMap<>();
        parseWindowSource(dumpsysWindow, map);
        parseWindowSource(dumpsysActivity, map);
        return map;
    }

    private static void parseWindowSource(String dump, Map<Integer, WindowDisplayMeta> out) {
        if (dump == null || dump.isEmpty()) return;
        int currentDisplay = -1;
        boolean desktop = false;
        boolean tasks = false;
        boolean sysContent = false;
        for (String raw : dump.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            Matcher hdr = WINDOW_DISPLAY_HEADER.matcher(line);
            if (hdr.find()) {
                if (currentDisplay >= 0) {
                    mergeMeta(out, currentDisplay, desktop, tasks, sysContent);
                }
                currentDisplay = firstIntGroup(hdr);
                desktop = false;
                tasks = false;
                sysContent = false;
            }
            if (currentDisplay < 0) continue;
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.contains("desktopmode") || lower.contains("dexmode") || lower.contains("freeform")) {
                desktop = true;
            }
            if (lower.contains("task{") || lower.contains("* task{") || lower.contains("rootTaskId=")) {
                tasks = true;
            }
            if (lower.contains("systemui") || lower.contains("keyguard") || lower.contains("dexdisplay")
                    || lower.contains("smartview") || lower.contains("mirror")) {
                sysContent = true;
            }
        }
        if (currentDisplay >= 0) {
            mergeMeta(out, currentDisplay, desktop, tasks, sysContent);
        }
    }

    private static void mergeMeta(Map<Integer, WindowDisplayMeta> out, int displayId,
                                  boolean desktop, boolean tasks, boolean sysContent) {
        WindowDisplayMeta prev = out.get(displayId);
        if (prev == null) {
            out.put(displayId, new WindowDisplayMeta(displayId, desktop, tasks, sysContent));
        } else {
            out.put(displayId, new WindowDisplayMeta(
                    displayId,
                    prev.desktopModeSupported() || desktop,
                    prev.hasActiveTasks() || tasks,
                    prev.isSystemContent() || sysContent));
        }
    }

    /**
     * Evaluates all discovered existing logical displays and picks at most one strictly verified,
     * non-system-owned, out-of-topology candidate with an active input viewport. Rejects ambiguous,
     * stale, system-owned, desktop, external, or in-topology displays.
     */
    static DiscoveryResult evaluateExistingDisplays(
            List<LogicalDisplayInfo> logicalDisplays,
            List<MiracastPlatform.Screen> knownScreens,
            String dumpsysInput,
            Map<Integer, WindowDisplayMeta> windowMeta,
            WindowDragAssist.TopologyProbe topologyProbe,
            String ownPackageName
    ) {
        if (logicalDisplays == null || logicalDisplays.isEmpty()) {
            return new DiscoveryResult(null, List.of(), "no_extra_logical_displays");
        }
        List<CandidateEvaluation> evaluations = new ArrayList<>();
        LogicalDisplayInfo chosen = null;

        for (LogicalDisplayInfo info : logicalDisplays) {
            if (info == null || info.displayId() <= Display.DEFAULT_DISPLAY) continue;
            // Ignore our own Phase B virtual display here; Phase B manages it directly.
            if (WindowDragAssist.isIsolatedResetDisplay(info.name(),
                    "VIRTUAL".equalsIgnoreCase(info.typeName()) ? MiracastPlatform.TYPE_VIRTUAL : -1)) {
                continue;
            }
            // Skip known real external wired/wifi desktop monitors (user displays).
            if (isKnownExternalDisplay(knownScreens, info)) continue;

            Boolean inTopo = topologyProbe != null
                    ? topologyProbe.inTopology(knownScreens, info.displayId())
                    : null;
            WindowDragAssist.ViewportCheck vp = WindowDragAssist.parseInputViewport(
                    dumpsysInput, info.displayId(), info.uniqueId());
            boolean vpActive = vp.found() && vp.active();
            WindowDisplayMeta wm = windowMeta != null ? windowMeta.get(info.displayId()) : null;

            String reject = rejectionReason(info, inTopo, vp, wm, ownPackageName);
            boolean eligible = reject.isEmpty();
            evaluations.add(new CandidateEvaluation(info, eligible, inTopo, vpActive, reject));
            if (eligible && chosen == null) {
                chosen = info;
            }
        }

        if (evaluations.isEmpty()) {
            return new DiscoveryResult(null, List.of(), "no_non_external_logical_displays");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < evaluations.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(evaluations.get(i).formatCompact());
        }
        return new DiscoveryResult(chosen, evaluations, sb.toString());
    }

    private static String rejectionReason(
            LogicalDisplayInfo info,
            Boolean inTopo,
            WindowDragAssist.ViewportCheck viewport,
            WindowDisplayMeta wm,
            String ownPackageName
    ) {
        if (info.uniqueId() == null || info.uniqueId().isEmpty()) {
            return "missing_unique_id";
        }
        if (info.uniqueId().startsWith("local:") && info.displayId() == Display.DEFAULT_DISPLAY) {
            return "default_display";
        }
        if (!info.valid()) {
            return "display_invalid";
        }
        if (!"ON".equalsIgnoreCase(info.powerState())) {
            return "power_state_" + (info.powerState().isEmpty() ? "unknown" : info.powerState().toLowerCase(Locale.ROOT));
        }
        if (info.layerStack() < 0) {
            return "negative_layer_stack";
        }
        if ("EXTERNAL".equalsIgnoreCase(info.typeName()) || "WIFI".equalsIgnoreCase(info.typeName())) {
            return "user_external_display";
        }
        if ("INTERNAL".equalsIgnoreCase(info.typeName()) || "OVERLAY".equalsIgnoreCase(info.typeName())) {
            return "system_internal_or_overlay_display";
        }
        if ((info.flags() & FLAG_BIT_PRESENTATION) != 0 || (info.flags() & FLAG_BIT_AUTO_MIRROR) != 0) {
            return "presentation_or_mirror_display";
        }
        if (isForeignSystemOwner(info.ownerPackage(), ownPackageName)) {
            return "foreign_owner:" + info.ownerPackage();
        }
        if (info.ownerPackage().isEmpty() && isAmbiguousSystemDisplay(info.name(), info.uniqueId())) {
            return "ambiguous_system_display";
        }
        if (inTopo == null) {
            return "topology_membership_unknown";
        }
        if (Boolean.TRUE.equals(inTopo)) {
            return "in_pointer_topology";
        }
        if (wm != null) {
            if (wm.desktopModeSupported()) return "desktop_mode_display";
            if (wm.hasActiveTasks()) return "has_active_tasks";
            if (wm.isSystemContent()) return "system_content_display";
        }
        if (viewport == null || !viewport.found()) {
            return "no_input_viewport";
        }
        if (!viewport.active()) {
            return "input_viewport_inactive";
        }
        return "";
    }

    private static boolean isKnownExternalDisplay(List<MiracastPlatform.Screen> screens, LogicalDisplayInfo info) {
        if (screens == null) return false;
        for (MiracastPlatform.Screen s : screens) {
            if (WindowDragAssist.isRealExternalDisplay(s)
                    && (s.id() == info.displayId()
                    || (!info.uniqueId().isEmpty() && info.uniqueId().equals(s.uniqueId())))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isForeignSystemOwner(String ownerPackage, String ownPackageName) {
        if (ownerPackage == null || ownerPackage.isEmpty()) return false;
        if (ownPackageName != null && !ownPackageName.isEmpty() && ownPackageName.equals(ownerPackage)) {
            return false;
        }
        // Reject system, Samsung, and any other third-party owned display so we never hijack it.
        return true;
    }

    private static boolean isAmbiguousSystemDisplay(String name, String uniqueId) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        String u = uniqueId == null ? "" : uniqueId.toLowerCase(Locale.ROOT);
        return n.contains("dex") && !n.contains("dexadvanced")
                || n.contains("samsung")
                || n.contains("sec_")
                || n.contains("smartview")
                || n.contains("builtin")
                || n.contains("built-in")
                || n.contains("screenrecord")
                || n.contains("scrcpy")
                || u.contains("com.sec.")
                || u.contains("com.samsung.")
                || u.contains("android,1000")
                || u.contains("com.android.systemui");
    }

    private static final int FLAG_BIT_PRIVATE = 1 << 0;
    private static final int FLAG_BIT_PRESENTATION = 1 << 1;
    private static final int FLAG_BIT_AUTO_MIRROR = 1 << 2;
    private static final int FLAG_BIT_TRUSTED = 1 << 3;

    private static int flagBitForName(String name) {
        if (name == null) return 0;
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "PRIVATE" -> FLAG_BIT_PRIVATE;
            case "PRESENTATION" -> FLAG_BIT_PRESENTATION;
            case "AUTO_MIRROR" -> FLAG_BIT_AUTO_MIRROR;
            case "TRUSTED" -> FLAG_BIT_TRUSTED;
            default -> 0;
        };
    }

    private static int firstIntGroup(Matcher m) {
        for (int i = 1; i <= m.groupCount(); i++) {
            String g = m.group(i);
            if (g != null && !g.isEmpty()) {
                return safeParseInt(g, -1);
            }
        }
        return -1;
    }

    private static int safeParseInt(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
