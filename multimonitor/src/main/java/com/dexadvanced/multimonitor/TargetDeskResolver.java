package com.dexadvanced.multimonitor;

import android.os.Bundle;
import android.view.Display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV9 Target Desk Resolver mapping runtime Display IDs to valid One UI 9 Desktop Desk IDs
 * using the full task hierarchy from {@code dumpsys activity activities}.
 *
 * <p>Never invokes {@code getActivateDeskId} / {@code getActiveDeskId} (confirmed unimplemented /
 * invalid on One UI 9), never hardcodes display or desk IDs, and accepts empty/invisible desks
 * ({@code visible=false, visibleRequested=false, sz=0}) when they belong unambiguously to the
 * target display.
 */
final class TargetDeskResolver {
    private static final Pattern DISPLAY_HEADER = Pattern.compile("Display #(\\d+)\\b");
    private static final Pattern NON_HIERARCHY_SECTION = Pattern.compile(
            "^(?:Resumed activities|Recent tasks|Last reported|VisibleActivityProcess|KeyguardController|LockTaskController|ACTIVITY MANAGER RECENT TASKS|DesktopUserRepositories|RootTaskDesksOrganizer|TaskOrganizer)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_HEADER = Pattern.compile("Task\\{[0-9a-fA-F]+\\s+#(\\d+)\\s+(.*)");
    private static final Pattern TASK_DISPLAY_ID_PATTERN = Pattern.compile("\\bdisplayId\\s*[=:]\\s*(\\d+)\\b");
    private static final Pattern NAME_PATTERN = Pattern.compile("name=([^\\s}]+)");
    private static final Pattern TYPE_PATTERN = Pattern.compile("type=([a-zA-Z0-9_]+)");
    private static final Pattern MODE_PATTERN = Pattern.compile("(?:mode|windowingMode)=([a-zA-Z0-9_]+)");
    private static final Pattern ROOT_TASK_ID_PATTERN = Pattern.compile("rootTaskId=(\\d+)");
    private static final Pattern VISIBLE_PATTERN = Pattern.compile("\\bvisible=(true|false)\\b");
    private static final Pattern VISIBLE_REQ_PATTERN = Pattern.compile("\\bvisibleRequested=(true|false)\\b");
    private static final Pattern SIZE_PATTERN = Pattern.compile("\\bsz=(\\d+)\\b");
    private static final Pattern IS_LEAF_PATTERN = Pattern.compile("isLeafTask=(true|false)");

    enum ResolveStatus {
        RESOLVED,
        TARGET_DESK_NOT_FOUND,
        TARGET_DESK_AMBIGUOUS
    }

    record DesktopDeskInfo(
            int displayId,
            int deskId,
            String stableDisplayId,
            boolean visible,
            boolean visibleRequested,
            String windowingMode,
            int childCount,
            long topologyGeneration
    ) {
        String summary() {
            return "d" + displayId + "->desk#" + deskId
                    + "(vis=" + visible + ",req=" + visibleRequested
                    + ",sz=" + childCount + ",mode=" + windowingMode + ")";
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            b.putInt("displayId", displayId);
            b.putInt("deskId", deskId);
            b.putString("stableDisplayId", stableDisplayId == null ? "" : stableDisplayId);
            b.putBoolean("visible", visible);
            b.putBoolean("visibleRequested", visibleRequested);
            b.putString("windowingMode", windowingMode);
            b.putInt("childCount", childCount);
            b.putLong("topologyGeneration", topologyGeneration);
            return b;
        }
    }

    record ResolveResult(ResolveStatus status, DesktopDeskInfo desk, List<DesktopDeskInfo> candidates, String reason) {}

    private final Map<Integer, List<DesktopDeskInfo>> desksByDisplay = new LinkedHashMap<>();
    private final Map<Integer, Integer> userSelectedDeskByDisplay = new LinkedHashMap<>();
    private long cacheGeneration = -1L;

    /**
     * Parses desktop Desk containers from {@code dumpsys activity activities}.
     * Distinguishes real {@code Desk} from {@code MinimizedDesk}, home, launcher, and app tasks,
     * honors explicit {@code displayId=} attributes on tasks, resets display context outside
     * hierarchy sections, and ignores obsolete/non-desktop displays when topology is supplied.
     */
    static List<DesktopDeskInfo> parseDesks(
            String dumpsysOutput,
            DisplayTopologyRegistry topology,
            long topologyGeneration
    ) {
        if (dumpsysOutput == null || dumpsysOutput.isBlank()) return List.of();
        Map<Integer, DesktopDeskInfo> byDeskId = new LinkedHashMap<>();

        int currentDisplay = -1;
        int curTaskDisplay = -1;
        int curTaskId = -1;
        int curRootTaskId = -1;
        String curName = "";
        String curType = "";
        String curMode = "unknown";
        boolean curVisible = false;
        boolean curVisibleSeen = false;
        boolean curVisibleReq = false;
        boolean curIsDesk = false;
        boolean curMinimizedDesk = false;
        boolean curHasDeskRootFlag = false;
        boolean curLeaf = true;
        int curSize = -1;

        for (String raw : dumpsysOutput.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;

            if (NON_HIERARCHY_SECTION.matcher(line).find()) {
                flushDesk(byDeskId, curTaskDisplay >= 0 ? curTaskDisplay : currentDisplay, curTaskId, curRootTaskId,
                        curName, curType, curMode, curVisible, curVisibleReq, curIsDesk, curMinimizedDesk,
                        curHasDeskRootFlag, curLeaf, curSize, topology, topologyGeneration);
                curTaskId = -1;
                curTaskDisplay = -1;
                currentDisplay = -1;
                continue;
            }

            Matcher dm = DISPLAY_HEADER.matcher(line);
            if (dm.find() && line.startsWith("Display #")) {
                flushDesk(byDeskId, curTaskDisplay >= 0 ? curTaskDisplay : currentDisplay, curTaskId, curRootTaskId,
                        curName, curType, curMode, curVisible, curVisibleReq, curIsDesk, curMinimizedDesk,
                        curHasDeskRootFlag, curLeaf, curSize, topology, topologyGeneration);
                curTaskId = -1;
                curTaskDisplay = -1;
                currentDisplay = safeParseInt(dm.group(1), -1);
                continue;
            }

            Matcher tm = TASK_HEADER.matcher(line);
            if (tm.find() && (line.startsWith("* Task{") || line.startsWith("Task{"))) {
                flushDesk(byDeskId, curTaskDisplay >= 0 ? curTaskDisplay : currentDisplay, curTaskId, curRootTaskId,
                        curName, curType, curMode, curVisible, curVisibleReq, curIsDesk, curMinimizedDesk,
                        curHasDeskRootFlag, curLeaf, curSize, topology, topologyGeneration);
                curTaskId = safeParseInt(tm.group(1), -1);
                String rest = tm.group(2);
                curTaskDisplay = extractInt(TASK_DISPLAY_ID_PATTERN, rest, -1);
                curRootTaskId = curTaskId;
                curName = extractString(NAME_PATTERN, rest, "");
                curType = extractString(TYPE_PATTERN, rest, "");
                curMode = extractString(MODE_PATTERN, rest, "unknown");
                curVisible = false;
                curVisibleSeen = false;
                curVisibleReq = false;
                curSize = extractInt(SIZE_PATTERN, rest, -1);
                curLeaf = true;
                String lowerRest = rest.toLowerCase(Locale.ROOT);
                curMinimizedDesk = "minimizeddesk".equalsIgnoreCase(curName) || lowerRest.contains("minimizeddesk");
                curIsDesk = !curMinimizedDesk && "desk".equalsIgnoreCase(curName);
                curHasDeskRootFlag = false;
                Matcher rm = ROOT_TASK_ID_PATTERN.matcher(rest);
                if (rm.find()) curRootTaskId = safeParseInt(rm.group(1), curTaskId);
                Matcher lm = IS_LEAF_PATTERN.matcher(rest);
                if (lm.find()) curLeaf = Boolean.parseBoolean(lm.group(1));
                Matcher vm = VISIBLE_PATTERN.matcher(rest);
                if (vm.find()) { curVisible = Boolean.parseBoolean(vm.group(1)); curVisibleSeen = true; }
                Matcher vrm = VISIBLE_REQ_PATTERN.matcher(rest);
                if (vrm.find()) curVisibleReq = Boolean.parseBoolean(vrm.group(1));
                continue;
            }

            if (curTaskId <= 0) continue;
            if (curTaskDisplay < 0) {
                int attrDisp = extractInt(TASK_DISPLAY_ID_PATTERN, line, -1);
                if (attrDisp >= 0) curTaskDisplay = attrDisp;
            }
            if (!curVisibleSeen) {
                Matcher vm = VISIBLE_PATTERN.matcher(line);
                if (vm.find()) { curVisible = Boolean.parseBoolean(vm.group(1)); curVisibleSeen = true; }
            }
            if (!curVisibleReq) {
                Matcher vrm = VISIBLE_REQ_PATTERN.matcher(line);
                if (vrm.find()) curVisibleReq = Boolean.parseBoolean(vrm.group(1));
            }
            if (curSize < 0) {
                Matcher sm = SIZE_PATTERN.matcher(line);
                if (sm.find()) curSize = safeParseInt(sm.group(1), -1);
            }
            if ("unknown".equals(curMode)) {
                Matcher mm = MODE_PATTERN.matcher(line);
                if (mm.find()) curMode = mm.group(1);
            }
            if (curRootTaskId == curTaskId) {
                Matcher rm = ROOT_TASK_ID_PATTERN.matcher(line);
                if (rm.find()) curRootTaskId = safeParseInt(rm.group(1), curTaskId);
            }
            String lowerLine = line.toLowerCase(Locale.ROOT);
            if (lowerLine.contains("isdeskroot=true")) curHasDeskRootFlag = true;
            if (lowerLine.contains("minimizeddesk")) { curMinimizedDesk = true; curIsDesk = false; }
        }
        flushDesk(byDeskId, curTaskDisplay >= 0 ? curTaskDisplay : currentDisplay, curTaskId, curRootTaskId,
                curName, curType, curMode, curVisible, curVisibleReq, curIsDesk, curMinimizedDesk,
                curHasDeskRootFlag, curLeaf, curSize, topology, topologyGeneration);
        return new ArrayList<>(byDeskId.values());
    }

    private static void flushDesk(
            Map<Integer, DesktopDeskInfo> out,
            int displayId, int taskId, int rootTaskId,
            String name, String type, String mode,
            boolean visible, boolean visibleReq,
            boolean isDesk, boolean isMinimizedDesk, boolean hasDeskRootFlag, boolean isLeaf,
            int size, DisplayTopologyRegistry topology, long topoGen
    ) {
        if (taskId <= 0 || displayId < Display.DEFAULT_DISPLAY) return;
        if (isMinimizedDesk) return;
        String lowerType = type.toLowerCase(Locale.ROOT);
        if ("home".equals(lowerType) || "recents".equals(lowerType) || "dream".equals(lowerType)) return;
        if ("standard".equals(lowerType) && !isDesk && !hasDeskRootFlag) return;
        if (!isDesk && !hasDeskRootFlag) return;
        if (rootTaskId > 0 && rootTaskId != taskId && !hasDeskRootFlag) return;
        if (isLeaf && !isDesk && !hasDeskRootFlag) return;

        String stableId = "";
        if (topology != null) {
            var activeDisplays = topology.snapshotDisplays();
            if (!activeDisplays.isEmpty()) {
                var d = topology.byRuntimeId(displayId);
                // DEV11: Ignore obsolete, removed, private/virtual, or unrelated displays (e.g. stale d21).
                if (d == null || !d.desktopEligible()) return;
                stableId = d.uniqueId();
            }
        }
        DesktopDeskInfo candidate = new DesktopDeskInfo(
                displayId, taskId, stableId, visible, visibleReq, mode, Math.max(0, size), topoGen);
        DesktopDeskInfo prev = out.get(taskId);
        // Deduplicate repeated dumpsys sections: prefer entry with richer visibility/child count.
        if (prev != null && prev.visible() && !candidate.visible()) return;
        if (prev != null && prev.childCount() > candidate.childCount() && prev.visible() == candidate.visible()) return;
        out.put(taskId, candidate);
    }

    synchronized void updateCache(List<DesktopDeskInfo> desks, long topologyGeneration) {
        desksByDisplay.clear();
        cacheGeneration = topologyGeneration;
        if (desks != null) {
            for (DesktopDeskInfo d : desks) {
                desksByDisplay.computeIfAbsent(d.displayId(), k -> new ArrayList<>()).add(d);
            }
        }
        // Invalidate user-selected desk if it no longer exists on that display.
        userSelectedDeskByDisplay.entrySet().removeIf(e -> {
            List<DesktopDeskInfo> list = desksByDisplay.get(e.getKey());
            if (list == null) return true;
            return list.stream().noneMatch(d -> d.deskId() == e.getValue());
        });
    }

    /**
     * Observational enrichment from correlated native {@code addDeskActivationChanges} events.
     * Ignores obsolete/non-desktop displays when topology is populated.
     */
    synchronized void recordCorrelatedDeskActivation(int displayId, int deskId, DisplayTopologyRegistry topology) {
        if (displayId < Display.DEFAULT_DISPLAY || deskId <= 0) return;
        String stableId = "";
        long gen = cacheGeneration;
        if (topology != null) {
            gen = topology.generation();
            var activeDisplays = topology.snapshotDisplays();
            if (!activeDisplays.isEmpty()) {
                var d = topology.byRuntimeId(displayId);
                if (d == null || !d.desktopEligible()) return;
                stableId = d.uniqueId();
            }
        }
        // Remove any stale mapping of this deskId from a different/obsolete display.
        for (var entry : desksByDisplay.entrySet()) {
            if (entry.getKey() != displayId) {
                entry.getValue().removeIf(info -> info.deskId() == deskId);
            }
        }
        desksByDisplay.entrySet().removeIf(e -> e.getValue().isEmpty());
        List<DesktopDeskInfo> list = desksByDisplay.computeIfAbsent(displayId, k -> new ArrayList<>());
        for (int i = 0; i < list.size(); i++) {
            DesktopDeskInfo existing = list.get(i);
            if (existing.deskId() == deskId) {
                list.set(i, new DesktopDeskInfo(displayId, deskId,
                        stableId.isEmpty() ? existing.stableDisplayId() : stableId,
                        true, true, existing.windowingMode(), existing.childCount(), gen));
                return;
            }
        }
        list.add(new DesktopDeskInfo(displayId, deskId, stableId, true, true, "freeform", 0, gen));
    }

    synchronized void invalidateAll() {
        desksByDisplay.clear();
        userSelectedDeskByDisplay.clear();
        cacheGeneration = -1L;
    }

    synchronized void setUserSelectedDesk(int displayId, int deskId) {
        if (deskId <= 0) userSelectedDeskByDisplay.remove(displayId);
        else userSelectedDeskByDisplay.put(displayId, deskId);
    }

    synchronized long cacheGeneration() { return cacheGeneration; }

    synchronized List<DesktopDeskInfo> desksForDisplay(int displayId) {
        List<DesktopDeskInfo> list = desksByDisplay.get(displayId);
        return list == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(list));
    }

    synchronized List<DesktopDeskInfo> allDesks() {
        List<DesktopDeskInfo> out = new ArrayList<>();
        for (var list : desksByDisplay.values()) out.addAll(list);
        return out;
    }

    synchronized ResolveResult resolveTargetDesk(int targetDisplayId, int explicitDeskId) {
        List<DesktopDeskInfo> list = desksByDisplay.getOrDefault(targetDisplayId, List.of());
        if (list.isEmpty()) {
            return new ResolveResult(ResolveStatus.TARGET_DESK_NOT_FOUND, null, List.of(),
                    "no_desk_on_d" + targetDisplayId);
        }
        if (explicitDeskId > 0) {
            for (DesktopDeskInfo d : list) {
                if (d.deskId() == explicitDeskId) {
                    return new ResolveResult(ResolveStatus.RESOLVED, d, list, "explicit_desk");
                }
            }
            return new ResolveResult(ResolveStatus.TARGET_DESK_NOT_FOUND, null, list,
                    "explicit_desk_" + explicitDeskId + "_not_on_d" + targetDisplayId);
        }
        Integer userPref = userSelectedDeskByDisplay.get(targetDisplayId);
        if (userPref != null) {
            for (DesktopDeskInfo d : list) {
                if (d.deskId() == userPref) {
                    return new ResolveResult(ResolveStatus.RESOLVED, d, list, "user_selected_desk");
                }
            }
        }
        if (list.size() == 1) {
            // Single desk on target display is unambiguous — valid even if visible=false / sz=0!
            DesktopDeskInfo only = list.get(0);
            return new ResolveResult(ResolveStatus.RESOLVED, only, list,
                    only.visible() ? "single_visible_desk" : "single_empty_or_invisible_desk");
        }
        // Multiple desks: pick single visible/requested desk only if unambiguous.
        List<DesktopDeskInfo> active = new ArrayList<>();
        for (DesktopDeskInfo d : list) {
            if (d.visible() || d.visibleRequested()) active.add(d);
        }
        if (active.size() == 1) {
            return new ResolveResult(ResolveStatus.RESOLVED, active.get(0), list, "unique_active_desk");
        }
        return new ResolveResult(ResolveStatus.TARGET_DESK_AMBIGUOUS, null, list,
                "multiple_desks_on_d" + targetDisplayId + "(" + list.size() + ")");
    }

    synchronized String formatDisplayDeskMap() {
        if (desksByDisplay.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var entry : desksByDisplay.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append('d').append(entry.getKey()).append("=[");
            for (int i = 0; i < entry.getValue().size(); i++) {
                if (i > 0) sb.append(',');
                var d = entry.getValue().get(i);
                sb.append('#').append(d.deskId())
                        .append(d.visible() ? "(vis)" : "(hid,sz=" + d.childCount() + ")");
            }
            sb.append(']');
        }
        return sb.toString();
    }

    private static String extractString(Pattern p, String line, String fallback) {
        Matcher m = p.matcher(line);
        return m.find() ? m.group(1) : fallback;
    }

    private static int extractInt(Pattern p, String line, int fallback) {
        Matcher m = p.matcher(line);
        return m.find() ? safeParseInt(m.group(1), fallback) : fallback;
    }

    private static int safeParseInt(String s, int fallback) {
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return fallback; }
    }
}
