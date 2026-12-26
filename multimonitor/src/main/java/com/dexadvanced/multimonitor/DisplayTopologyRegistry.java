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

    private long topologyGeneration;
    private String lastSignature = "";
    private boolean defaultDisplayDesktopEligible;
    private final Map<Integer, DisplayIdentity> byRuntimeId = new LinkedHashMap<>();
    private final Map<String, RouteCapability> directionalRoutes = new LinkedHashMap<>();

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
     * Updates active display identities and increments {@code topologyGeneration} if any display
     * identity, state, resolution, or DPI changed. Returns {@code true} if topology changed.
     */
    synchronized boolean update(List<MiracastPlatform.Screen> screens) {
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
        StringBuilder sig = new StringBuilder();
        for (var d : list) {
            sig.append(d.runtimeId()).append(':').append(d.stableKey())
                    .append(':').append(d.state()).append(':').append(d.width()).append('x').append(d.height())
                    .append('@').append(d.dpi()).append(';');
        }
        String newSig = sig.toString();
        boolean changed = !newSig.equals(lastSignature);
        byRuntimeId.clear();
        for (var d : list) {
            byRuntimeId.put(d.runtimeId(), d);
        }
        if (changed) {
            lastSignature = newSig;
            topologyGeneration++;
            // Invalidate routes whose source or target stable identity disappeared or changed eligibility.
            directionalRoutes.entrySet().removeIf(entry -> {
                RouteCapability r = entry.getValue();
                DisplayIdentity src = findByStableKeyLocked(r.srcStableKey());
                DisplayIdentity dst = findByStableKeyLocked(r.dstStableKey());
                return src == null || dst == null || !src.desktopEligible() || !dst.desktopEligible();
            });
        }
        return changed;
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
