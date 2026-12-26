package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DEV8 stable-identity display topology registry & directional route capability store.
 *
 * <p>Treats runtime display IDs (e.g. 117/120, 123/124, 125/126) as volatile and keys all
 * directional route verification records by stable {@code uniqueId} pairs. Strictly separates
 * pointer topology participation from desktop task eligibility ({@code d0} phone is never
 * desktop-transfer eligible when {@code isDefaultDisplayDesktopEligible=false}).
 */
final class DisplayTopologyRegistry {
    record DisplayIdentity(
            int runtimeId,
            String uniqueId,
            String kind,
            String name,
            int type,
            int width,
            int height,
            int dpi,
            float refreshHz,
            int state,
            int flags,
            boolean desktopEligible
    ) {
        String stableKey() {
            return (uniqueId != null && !uniqueId.isEmpty()) ? uniqueId : ("runtime:" + runtimeId + ":" + kind);
        }

        String summary() {
            return "d" + runtimeId + "(" + kind + " " + width + "x" + height
                    + " dpi=" + dpi + " desktop=" + desktopEligible
                    + " uid=" + shortUid(uniqueId) + ")";
        }
    }

    record RouteCapability(
            String directionKey,
            String srcStableKey,
            String dstStableKey,
            String srcKind,
            String dstKind,
            String methodKey,
            boolean exactSupported,
            boolean verified,
            String lastVerdict,
            long lastLatencyMs,
            long verifiedGeneration
    ) {}

    enum TopologyChangeType {
        NO_MATERIAL_CHANGE,
        UNRELATED_DISPLAY_CHANGE,
        PARTICIPATING_DISPLAY_REMOVED,
        DISPLAY_IDENTITY_CHANGED,
        GEOMETRY_CHANGED
    }

    record TopologyChange(
            boolean signatureChanged,
            TopologyChangeType changeType,
            String reason,
            String previousSummary,
            String nextSummary,
            long previousGeneration,
            long nextGeneration
    ) {
        boolean invalidatesActiveDrag() {
            return changeType == TopologyChangeType.PARTICIPATING_DISPLAY_REMOVED
                    || changeType == TopologyChangeType.DISPLAY_IDENTITY_CHANGED
                    || changeType == TopologyChangeType.GEOMETRY_CHANGED;
        }
    }

    private long topologyGeneration;
    private String lastSignature = "";
    private String lastDesktopDisplayIdsSig = "";
    private boolean defaultDisplayDesktopEligible;
    private final Map<Integer, DisplayIdentity> byRuntimeId = new LinkedHashMap<>();
    private final Map<String, RouteCapability> directionalRoutes = new LinkedHashMap<>();
    private final Map<String, Integer> observedPointerCrossings = new LinkedHashMap<>();
    private final Map<String, Integer> historicalPointerCrossings = new LinkedHashMap<>();

    synchronized void setDefaultDisplayDesktopEligible(boolean eligible) {
        defaultDisplayDesktopEligible = eligible;
    }

    synchronized boolean defaultDisplayDesktopEligible() {
        return defaultDisplayDesktopEligible;
    }

    synchronized long generation() {
        return topologyGeneration;
    }

    /**
     * Updates active display identities and returns semantic change metadata so active native
     * drags are NOT cancelled on benign {@code displays_changed} callbacks.
     */
    synchronized TopologyChange updateWithDiff(List<MiracastPlatform.Screen> screens,
                                               int activeSourceDisplayId,
                                               int activeTargetDisplayId) {
        long prevGen = topologyGeneration;
        String prevSummary = formatInlineSummaryLocked();
        Map<Integer, DisplayIdentity> prevMap = new LinkedHashMap<>(byRuntimeId);

        List<DisplayIdentity> list = buildIdentityList(screens);
        String newSig = computeSignature(list);
        String newDesktopIdsSig = computeDesktopIdsSignature(list);
        boolean changed = !newSig.equals(lastSignature);

        byRuntimeId.clear();
        for (var d : list) byRuntimeId.put(d.runtimeId(), d);

        TopologyChangeType changeType = TopologyChangeType.NO_MATERIAL_CHANGE;
        String reason = "no_material_change";
        if (changed) {
            lastSignature = newSig;
            topologyGeneration++;
            if (!lastDesktopDisplayIdsSig.isEmpty() && !newDesktopIdsSig.equals(lastDesktopDisplayIdsSig)) {
                // DEV11: Archive previous-topology crossings so stale IDs (e.g. d137->d138) never pollute active d140/d141!
                for (var e : observedPointerCrossings.entrySet()) {
                    String histKey = "g" + prevGen + ":" + e.getKey();
                    historicalPointerCrossings.put(histKey, historicalPointerCrossings.getOrDefault(histKey, 0) + e.getValue());
                }
                observedPointerCrossings.clear();
            }
            lastDesktopDisplayIdsSig = newDesktopIdsSig;
            // Evaluate semantic impact against the active drag's participating displays.
            if (activeSourceDisplayId >= 0 || activeTargetDisplayId >= 0) {
                changeType = classifyForPairLocked(prevMap, byRuntimeId, activeSourceDisplayId, activeTargetDisplayId);
                reason = describePairChangeLocked(prevMap, byRuntimeId, activeSourceDisplayId, activeTargetDisplayId, changeType);
            } else {
                changeType = TopologyChangeType.UNRELATED_DISPLAY_CHANGE;
                reason = "no_active_drag_displays_changed";
            }
            // Invalidate configured routes whose source or target stable identity disappeared or changed eligibility.
            directionalRoutes.entrySet().removeIf(entry -> {
                RouteCapability r = entry.getValue();
                DisplayIdentity src = findByStableKeyLocked(r.srcStableKey());
                DisplayIdentity dst = findByStableKeyLocked(r.dstStableKey());
                return src == null || dst == null || !src.desktopEligible() || !dst.desktopEligible();
            });
        }
        String nextSummary = formatInlineSummaryLocked();
        return new TopologyChange(changed, changeType, reason, prevSummary, nextSummary, prevGen, topologyGeneration);
    }

    /** Backwards-compatible update returning whether topology signature changed. */
    synchronized boolean update(List<MiracastPlatform.Screen> screens) {
        return updateWithDiff(screens, -1, -1).signatureChanged();
    }

    private List<DisplayIdentity> buildIdentityList(List<MiracastPlatform.Screen> screens) {
        List<DisplayIdentity> list = new ArrayList<>();
        if (screens != null) {
            for (var s : screens) {
                if (s == null) continue;
                String kind = s.id() == Display.DEFAULT_DISPLAY ? "phone"
                        : s.type() == MiracastPlatform.TYPE_WIRED ? "wired"
                        : s.type() == MiracastPlatform.TYPE_WIFI ? "wifi"
                        : s.type() == MiracastPlatform.TYPE_VIRTUAL ? "virtual" : "other";
                boolean activeExternal = s.id() > Display.DEFAULT_DISPLAY
                        && s.state() == Display.STATE_ON
                        && s.type() != MiracastPlatform.TYPE_VIRTUAL
                        && (s.flags() & Display.FLAG_PRIVATE) == 0;
                boolean desktopEligible = activeExternal
                        || (s.id() == Display.DEFAULT_DISPLAY && s.state() == Display.STATE_ON && defaultDisplayDesktopEligible);
                list.add(new DisplayIdentity(
                        s.id(), s.uniqueId() == null ? "" : s.uniqueId(), kind,
                        s.name() == null ? "" : s.name(), s.type(),
                        s.width(), s.height(), s.dpi(), s.hz(), s.state(), s.flags(), desktopEligible));
            }
        }
        list.sort(Comparator.comparingInt(DisplayIdentity::runtimeId));
        return list;
    }

    private static String computeSignature(List<DisplayIdentity> list) {
        StringBuilder sig = new StringBuilder();
        for (var d : list) {
            sig.append(d.runtimeId()).append(':').append(d.stableKey())
                    .append(':').append(d.state()).append(':').append(d.width()).append('x').append(d.height())
                    .append('@').append(d.dpi()).append(';');
        }
        return sig.toString();
    }

    private static String computeDesktopIdsSignature(List<DisplayIdentity> list) {
        StringBuilder sig = new StringBuilder();
        for (var d : list) {
            if (!d.desktopEligible()) continue;
            sig.append(d.runtimeId()).append(':').append(d.stableKey()).append(';');
        }
        return sig.toString();
    }

    private static TopologyChangeType classifyForPairLocked(
            Map<Integer, DisplayIdentity> prev, Map<Integer, DisplayIdentity> next, int srcId, int dstId) {
        int[] watched = {srcId, dstId};
        boolean unrelated = false;
        for (int id : watched) {
            if (id < 0) continue;
            DisplayIdentity before = prev.get(id);
            DisplayIdentity after = next.get(id);
            if (before != null && (after == null || after.state() != Display.STATE_ON)) {
                return TopologyChangeType.PARTICIPATING_DISPLAY_REMOVED;
            }
            if (before != null && after != null) {
                if (!before.stableKey().equals(after.stableKey())) {
                    return TopologyChangeType.DISPLAY_IDENTITY_CHANGED;
                }
                if (before.width() != after.width() || before.height() != after.height() || before.dpi() != after.dpi()) {
                    return TopologyChangeType.GEOMETRY_CHANGED;
                }
            } else if (before == null && after != null) {
                unrelated = true;
            }
        }
        return unrelated ? TopologyChangeType.UNRELATED_DISPLAY_CHANGE : TopologyChangeType.NO_MATERIAL_CHANGE;
    }

    private static String describePairChangeLocked(
            Map<Integer, DisplayIdentity> prev, Map<Integer, DisplayIdentity> next,
            int srcId, int dstId, TopologyChangeType type) {
        if (type == TopologyChangeType.NO_MATERIAL_CHANGE) {
            return "benign_callback_participating_displays_unchanged";
        }
        if (type == TopologyChangeType.UNRELATED_DISPLAY_CHANGE) {
            return "unrelated_display_changed_active_drag_preserved";
        }
        int[] watched = {srcId, dstId};
        for (int id : watched) {
            if (id < 0) continue;
            DisplayIdentity b = prev.get(id);
            DisplayIdentity a = next.get(id);
            if (b != null && (a == null || a.state() != Display.STATE_ON)) {
                return "display_removed_or_off:d" + id;
            }
            if (b != null && a != null && !b.stableKey().equals(a.stableKey())) {
                return "display_identity_changed:d" + id;
            }
            if (b != null && a != null && (b.width() != a.width() || b.height() != a.height() || b.dpi() != a.dpi())) {
                return "display_geometry_changed:d" + id + "(" + b.width() + "x" + b.height() + "@" + b.dpi()
                        + "->" + a.width() + "x" + a.height() + "@" + a.dpi() + ")";
            }
        }
        return type.name().toLowerCase();
    }

    synchronized DisplayIdentity byRuntimeId(int runtimeId) {
        return byRuntimeId.get(runtimeId);
    }

    synchronized boolean isDesktopTransferTargetEligible(int runtimeId) {
        DisplayIdentity d = byRuntimeId.get(runtimeId);
        return d != null && d.desktopEligible();
    }

    synchronized List<DisplayIdentity> snapshotDisplays() {
        return new ArrayList<>(byRuntimeId.values());
    }

    /** Records an empirically observed pointer crossing scoped to the current topology generation. */
    synchronized void recordObservedPointerCrossing(int srcRuntimeId, int dstRuntimeId) {
        if (srcRuntimeId < 0 || dstRuntimeId < 0 || srcRuntimeId == dstRuntimeId) return;
        DisplayIdentity src = byRuntimeId.get(srcRuntimeId);
        DisplayIdentity dst = byRuntimeId.get(dstRuntimeId);
        if (!byRuntimeId.isEmpty() && (src == null || dst == null)) return;
        String key = (src != null ? "d" + srcRuntimeId + "(" + src.kind() + ")" : "d" + srcRuntimeId)
                + "->" + (dst != null ? "d" + dstRuntimeId + "(" + dst.kind() + ")" : "d" + dstRuntimeId);
        observedPointerCrossings.put(key, observedPointerCrossings.getOrDefault(key, 0) + 1);
    }

    synchronized Map<String, Integer> snapshotObservedCrossings() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(observedPointerCrossings));
    }

    synchronized Map<String, Integer> snapshotHistoricalCrossings() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(historicalPointerCrossings));
    }

    synchronized String formatObservedCrossingsSummary() {
        if (observedPointerCrossings.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var e : observedPointerCrossings.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append('x').append(e.getValue());
        }
        return sb.toString();
    }

    synchronized String formatHistoricalCrossingsSummary() {
        if (historicalPointerCrossings.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var e : historicalPointerCrossings.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append('x').append(e.getValue());
        }
        return sb.toString();
    }

    /** Records a directional route outcome keyed by stable uniqueId (never unlocks the reverse direction!). */
    synchronized void recordRouteResult(
            int srcRuntimeId,
            int dstRuntimeId,
            String methodKey,
            boolean exactSupported,
            boolean verified,
            String verdict,
            long latencyMs
    ) {
        DisplayIdentity src = byRuntimeId.get(srcRuntimeId);
        DisplayIdentity dst = byRuntimeId.get(dstRuntimeId);
        if (src == null || dst == null || src.runtimeId() == dst.runtimeId()) return;
        String key = src.stableKey() + "->" + dst.stableKey();
        directionalRoutes.put(key, new RouteCapability(
                key, src.stableKey(), dst.stableKey(), src.kind(), dst.kind(),
                methodKey == null ? "NONE" : methodKey,
                exactSupported, verified,
                verdict == null ? "UNKNOWN" : verdict,
                latencyMs, topologyGeneration));
    }

    synchronized void invalidateDirection(int srcRuntimeId, int dstRuntimeId, String reason) {
        DisplayIdentity src = byRuntimeId.get(srcRuntimeId);
        DisplayIdentity dst = byRuntimeId.get(dstRuntimeId);
        if (src == null || dst == null) return;
        String key = src.stableKey() + "->" + dst.stableKey();
        RouteCapability old = directionalRoutes.get(key);
        if (old != null) {
            directionalRoutes.put(key, new RouteCapability(
                    old.directionKey(), old.srcStableKey(), old.dstStableKey(),
                    old.srcKind(), old.dstKind(), old.methodKey(),
                    false, false, reason == null ? "INVALIDATED" : reason,
                    old.lastLatencyMs(), topologyGeneration));
        }
    }

    synchronized RouteCapability routeCapability(int srcRuntimeId, int dstRuntimeId) {
        DisplayIdentity src = byRuntimeId.get(srcRuntimeId);
        DisplayIdentity dst = byRuntimeId.get(dstRuntimeId);
        if (src == null || dst == null) return null;
        return directionalRoutes.get(src.stableKey() + "->" + dst.stableKey());
    }

    synchronized Map<String, RouteCapability> snapshotRoutes() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(directionalRoutes));
    }

    synchronized String formatRoutesSummary() {
        if (directionalRoutes.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var r : directionalRoutes.values()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(r.srcKind()).append("->").append(r.dstKind())
                    .append('[').append(r.methodKey())
                    .append(r.verified() && r.exactSupported() ? ":EXACT_OK" : (r.verified() ? ":REL_ONLY" : ":" + r.lastVerdict()))
                    .append(']');
        }
        return sb.toString();
    }

    synchronized String formatInlineSummary() {
        return formatInlineSummaryLocked();
    }

    private String formatInlineSummaryLocked() {
        if (byRuntimeId.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var d : byRuntimeId.values()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append('d').append(d.runtimeId()).append('(').append(d.kind())
                    .append(' ').append(d.width()).append('x').append(d.height())
                    .append('@').append(d.dpi()).append(')');
        }
        return sb.toString();
    }

    synchronized String formatDisplaysSummary() {
        if (byRuntimeId.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var d : byRuntimeId.values()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("- ").append(d.summary());
        }
        return sb.toString();
    }

    private DisplayIdentity findByStableKeyLocked(String stableKey) {
        for (var d : byRuntimeId.values()) {
            if (d.stableKey().equals(stableKey)) return d;
        }
        return null;
    }

    private static String shortUid(String uid) {
        if (uid == null || uid.isEmpty()) return "none";
        return uid.length() <= 18 ? uid : uid.substring(0, 8) + "…" + uid.substring(uid.length() - 6);
    }
}
