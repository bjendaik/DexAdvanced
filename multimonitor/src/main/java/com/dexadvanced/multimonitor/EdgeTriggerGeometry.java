package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure-Java shared-edge geometry and state tracker for edge-triggered cross-display drag resets. */
final class EdgeTriggerGeometry {
    static final int DEFAULT_THRESHOLD_DP = 2;
    static final float EDGE_THRESHOLD_DP = DEFAULT_THRESHOLD_DP;
    static final int[] ALLOWED_THRESHOLDS_DP = {2};
    static final float REARM_HYSTERESIS_DP = 24f;
    static final float EDGE_TOUCH_TOLERANCE_DP = 4f;
    static final float MIN_APPROACH_DP = 0.5f;
    static final float MIN_MOVE_DP = 0.1f;

    enum EdgeEvalAction { NONE, ARMED, TRIGGERED, CANCELLED }

    record EdgeEvalResult(EdgeEvalAction action, SharedEdge edge,
                          long enterElapsedMs, long elapsedMs, int delayMs, String reason) {
        static final EdgeEvalResult NONE = new EdgeEvalResult(EdgeEvalAction.NONE, null, 0L, 0L, 0, "");
    }

    static boolean isValidThresholdDp(int dp) {
        for (int allowed : ALLOWED_THRESHOLDS_DP) {
            if (allowed == dp) return true;
        }
        return false;
    }

    static float effectiveThresholdDp(int configuredDp) {
        return configuredDp;
    }

    static boolean isInsideEdgeZone(SharedEdge edge, int displayId, float dpX, float dpY, float thresholdDp) {
        if (edge == null || edge.fromId() != displayId || !Float.isFinite(dpX) || !Float.isFinite(dpY)) {
            return false;
        }
        float dist;
        boolean inside;
        switch (edge.side()) {
            case RIGHT -> {
                dist = Math.abs(edge.edgePos() - dpX);
                inside = dpY >= edge.overlapStart() && dpY <= edge.overlapEnd();
            }
            case LEFT -> {
                dist = Math.abs(dpX - edge.edgePos());
                inside = dpY >= edge.overlapStart() && dpY <= edge.overlapEnd();
            }
            case BOTTOM -> {
                dist = Math.abs(edge.edgePos() - dpY);
                inside = dpX >= edge.overlapStart() && dpX <= edge.overlapEnd();
            }
            case TOP -> {
                dist = Math.abs(dpY - edge.edgePos());
                inside = dpX >= edge.overlapStart() && dpX <= edge.overlapEnd();
            }
            default -> {
                return false;
            }
        }
        return inside && dist <= thresholdDp;
    }

    enum Side { LEFT, RIGHT, TOP, BOTTOM }

    record DexTile(int id, float x, float y, float width, float height,
                   int logicalWidth, int logicalHeight, int type) {
        float right() { return x + width; }
        float bottom() { return y + height; }

        boolean eligibleDex() {
            return id > Display.DEFAULT_DISPLAY
                    && width > 0f && height > 0f
                    && (type == MiracastPlatform.TYPE_WIRED || type == MiracastPlatform.TYPE_WIFI);
        }

        boolean eligibleForEdge(boolean includePhone) {
            if (width <= 0f || height <= 0f) return false;
            if (eligibleDex()) return true;
            return includePhone && id == Display.DEFAULT_DISPLAY;
        }

        float toDpX(float rawX, float coordWidth) {
            float denom = coordWidth > 0f ? coordWidth : (logicalWidth > 0 ? logicalWidth : width);
            return x + (rawX / denom) * width;
        }

        float toDpY(float rawY, float coordHeight) {
            float denom = coordHeight > 0f ? coordHeight : (logicalHeight > 0 ? logicalHeight : height);
            return y + (rawY / denom) * height;
        }
    }

    record SharedEdge(int fromId, int toId, Side side, float edgePos, float overlapStart, float overlapEnd) {
        String key() { return fromId + "->" + toId + ":" + side.name(); }
    }

    private EdgeTriggerGeometry() {}

    /** Computes adjoining edges strictly between independent DeX external displays (excludes display 0). */
    static List<SharedEdge> sharedDexEdges(List<DexTile> tiles) {
        return sharedDexEdges(tiles, EDGE_TOUCH_TOLERANCE_DP, false);
    }

    static List<SharedEdge> sharedDexEdges(List<DexTile> tiles, float touchToleranceDp) {
        return sharedDexEdges(tiles, touchToleranceDp, false);
    }

    /** Computes adjoining edges between eligible displays; includes display 0 when includePhone is true. */
    static List<SharedEdge> sharedDexEdges(List<DexTile> tiles, float touchToleranceDp, boolean includePhone) {
        var edges = new ArrayList<SharedEdge>();
        if (tiles == null || tiles.size() < 2) return edges;
        for (DexTile a : tiles) {
            if (!a.eligibleForEdge(includePhone)) continue;
            for (DexTile b : tiles) {
                if (!b.eligibleForEdge(includePhone) || a.id() == b.id()) continue;
                float overlapYStart = Math.max(a.y(), b.y());
                float overlapYEnd = Math.min(a.bottom(), b.bottom());
                if (overlapYEnd > overlapYStart) {
                    if (Math.abs(a.right() - b.x()) <= touchToleranceDp) {
                        edges.add(new SharedEdge(a.id(), b.id(), Side.RIGHT, a.right(), overlapYStart, overlapYEnd));
                    }
                    if (Math.abs(a.x() - b.right()) <= touchToleranceDp) {
                        edges.add(new SharedEdge(a.id(), b.id(), Side.LEFT, a.x(), overlapYStart, overlapYEnd));
                    }
                }
                float overlapXStart = Math.max(a.x(), b.x());
                float overlapXEnd = Math.min(a.right(), b.right());
                if (overlapXEnd > overlapXStart) {
                    if (Math.abs(a.bottom() - b.y()) <= touchToleranceDp) {
                        edges.add(new SharedEdge(a.id(), b.id(), Side.BOTTOM, a.bottom(), overlapXStart, overlapXEnd));
                    }
                    if (Math.abs(a.y() - b.bottom()) <= touchToleranceDp) {
                        edges.add(new SharedEdge(a.id(), b.id(), Side.TOP, a.y(), overlapXStart, overlapXEnd));
                    }
                }
            }
        }
        return edges;
    }

    static final class Tracker {
        private int configuredThresholdDp;
        private float thresholdDp;
        private float rearmDp;
        private final Map<Integer, float[]> lastPos = new HashMap<>();
        private final Set<String> firedEdges = new HashSet<>();
        private boolean dragActive;
        private boolean resetFiredThisDrag;
        private SharedEdge pendingEdge;
        private long pendingEnterElapsedMs;
        private int pendingDelayMs;
        private long edgeTriggers;
        private long suppressedHold;
        private long samplesProcessed;
        private int lastDisplayId = -1;
        private float lastDpX;
        private float lastDpY;
        private String lastDecision = "idle";

        Tracker() {
            this(DEFAULT_THRESHOLD_DP, REARM_HYSTERESIS_DP);
        }

        Tracker(float thresholdDp, float rearmDp) {
            this.configuredThresholdDp = Math.round(thresholdDp);
            this.thresholdDp = thresholdDp;
            this.rearmDp = Math.max(rearmDp, thresholdDp + 4f);
        }

        synchronized void setThresholdDp(int dp) {
            if (!isValidThresholdDp(dp)) {
                throw new IllegalArgumentException("Invalid edge trigger threshold (dp): " + dp);
            }
            this.configuredThresholdDp = dp;
            this.thresholdDp = effectiveThresholdDp(dp);
            this.rearmDp = Math.max(REARM_HYSTERESIS_DP, this.thresholdDp + 4f);
            this.lastDecision = "threshold_" + dp + "dp";
        }

        synchronized int thresholdDp() {
            return configuredThresholdDp;
        }

        synchronized void resetCounters() {
            dragActive = false;
            resetFiredThisDrag = false;
            pendingEdge = null;
            pendingEnterElapsedMs = 0L;
            pendingDelayMs = 0;
            lastPos.clear();
            firedEdges.clear();
            edgeTriggers = 0L;
            suppressedHold = 0L;
            samplesProcessed = 0L;
            lastDisplayId = -1;
            lastDpX = 0f;
            lastDpY = 0f;
            lastDecision = "idle";
        }

        synchronized void onDragStarted() {
            dragActive = true;
            resetFiredThisDrag = false;
            pendingEdge = null;
            pendingEnterElapsedMs = 0L;
            pendingDelayMs = 0;
            lastPos.clear();
            firedEdges.clear();
            lastDecision = "tracking_started";
        }

        synchronized void onDragEnded() {
            dragActive = false;
            resetFiredThisDrag = false;
            pendingEdge = null;
            pendingEnterElapsedMs = 0L;
            pendingDelayMs = 0;
            lastPos.clear();
            firedEdges.clear();
            lastDecision = "tracking_stopped";
        }

        synchronized boolean isDragActive() {
            return dragActive;
        }

        synchronized SharedEdge pendingEdge() {
            return pendingEdge;
        }

        synchronized EdgeEvalResult cancelPending(long nowElapsedMs, String reason) {
            if (pendingEdge == null) {
                return null;
            }
            SharedEdge cancelled = pendingEdge;
            long enter = pendingEnterElapsedMs;
            int delay = pendingDelayMs;
            long elapsed = Math.max(0L, nowElapsedMs - enter);
            pendingEdge = null;
            pendingEnterElapsedMs = 0L;
            pendingDelayMs = 0;
            lastDecision = "cancelled_" + cancelled.key() + "_" + reason;
            return new EdgeEvalResult(EdgeEvalAction.CANCELLED, cancelled, enter, elapsed, delay, reason);
        }

        synchronized EdgeEvalResult evaluatePending(int displayId, float dpX, float dpY, long nowElapsedMs) {
            if (pendingEdge == null) {
                return EdgeEvalResult.NONE;
            }
            if (!dragActive || displayId < Display.DEFAULT_DISPLAY || !Float.isFinite(dpX) || !Float.isFinite(dpY)) {
                return cancelPending(nowElapsedMs, "inactive");
            }
            samplesProcessed++;
            lastPos.put(displayId, new float[]{dpX, dpY});
            lastDisplayId = displayId;
            lastDpX = dpX;
            lastDpY = dpY;
            if (!isInsideEdgeZone(pendingEdge, displayId, dpX, dpY, thresholdDp)) {
                return cancelPending(nowElapsedMs, "left_edge_zone");
            }
            long elapsed = Math.max(0L, nowElapsedMs - pendingEnterElapsedMs);
            if (elapsed >= pendingDelayMs) {
                SharedEdge edge = pendingEdge;
                long enter = pendingEnterElapsedMs;
                int delay = pendingDelayMs;
                pendingEdge = null;
                pendingEnterElapsedMs = 0L;
                pendingDelayMs = 0;
                String key = edge.key();
                if (!resetFiredThisDrag && !firedEdges.contains(key)) {
                    firedEdges.add(key);
                    resetFiredThisDrag = true;
                    edgeTriggers++;
                    lastDecision = "trigger_" + key + "_after" + elapsed + "ms";
                    return new EdgeEvalResult(EdgeEvalAction.TRIGGERED, edge, enter, elapsed, delay, "delay_elapsed");
                }
            }
            return EdgeEvalResult.NONE;
        }

        synchronized EdgeEvalResult evaluateSampleWithDelay(int displayId, float dpX, float dpY,
                                                            List<SharedEdge> edges, long nowElapsedMs, int delayMs) {
            if (pendingEdge != null) {
                return evaluatePending(displayId, dpX, dpY, nowElapsedMs);
            }
            if (delayMs <= 0) {
                SharedEdge hit = findCandidate(displayId, dpX, dpY, edges, true);
                if (hit == null) return EdgeEvalResult.NONE;
                return new EdgeEvalResult(EdgeEvalAction.TRIGGERED, hit, nowElapsedMs, 0L, 0, "immediate");
            }
            SharedEdge candidate = findCandidate(displayId, dpX, dpY, edges, false);
            if (candidate == null) return EdgeEvalResult.NONE;
            pendingEdge = candidate;
            pendingEnterElapsedMs = nowElapsedMs;
            pendingDelayMs = delayMs;
            lastDecision = "armed_" + candidate.key() + "_" + delayMs + "ms";
            return new EdgeEvalResult(EdgeEvalAction.ARMED, candidate, nowElapsedMs, 0L, delayMs, "entered_edge_zone");
        }

        synchronized SharedEdge evaluateSample(int displayId, float dpX, float dpY, List<SharedEdge> edges) {
            return findCandidate(displayId, dpX, dpY, edges, true);
        }

        private SharedEdge findCandidate(int displayId, float dpX, float dpY, List<SharedEdge> edges, boolean commit) {
            if (!dragActive || displayId < Display.DEFAULT_DISPLAY || !Float.isFinite(dpX) || !Float.isFinite(dpY)) {
                return null;
            }
            samplesProcessed++;
            float[] prev = lastPos.put(displayId, new float[]{dpX, dpY});
            lastDisplayId = displayId;
            lastDpX = dpX;
            lastDpY = dpY;
            if (prev == null) {
                lastDecision = "baseline_d" + displayId;
                return null;
            }
            if (resetFiredThisDrag) {
                suppressedHold++;
                lastDecision = "already_reset_this_drag";
                return null;
            }
            float dx = dpX - prev[0];
            float dy = dpY - prev[1];
            if (Math.hypot(dx, dy) < MIN_MOVE_DP) {
                return null;
            }
            if (edges == null || edges.isEmpty()) {
                lastDecision = "no_shared_edges";
                return null;
            }
            for (SharedEdge edge : edges) {
                if (edge.fromId() != displayId) continue;
                float dist;
                float toward;
                boolean inside;
                switch (edge.side()) {
                    case RIGHT -> {
                        dist = Math.abs(edge.edgePos() - dpX);
                        toward = dx;
                        inside = dpY >= edge.overlapStart() && dpY <= edge.overlapEnd();
                    }
                    case LEFT -> {
                        dist = Math.abs(dpX - edge.edgePos());
                        toward = -dx;
                        inside = dpY >= edge.overlapStart() && dpY <= edge.overlapEnd();
                    }
                    case BOTTOM -> {
                        dist = Math.abs(edge.edgePos() - dpY);
                        toward = dy;
                        inside = dpX >= edge.overlapStart() && dpX <= edge.overlapEnd();
                    }
                    case TOP -> {
                        dist = Math.abs(dpY - edge.edgePos());
                        toward = -dy;
                        inside = dpX >= edge.overlapStart() && dpX <= edge.overlapEnd();
                    }
                    default -> {
                        continue;
                    }
                }
                String key = edge.key();
                if (firedEdges.contains(key)) {
                    continue;
                }
                if (inside && dist <= thresholdDp && toward >= MIN_APPROACH_DP) {
                    if (commit) {
                        firedEdges.add(key);
                        resetFiredThisDrag = true;
                        edgeTriggers++;
                        lastDecision = "trigger_" + key + "_d" + Math.round(dist) + "dp";
                    }
                    return edge;
                }
            }
            return null;
        }

        synchronized String summary() {
            return "dragTrack=" + dragActive
                    + " thresholdDp=" + configuredThresholdDp
                    + " pendingEdge=" + (pendingEdge != null ? pendingEdge.key() + "@" + pendingDelayMs + "ms" : "none")
                    + " edgeTriggers=" + edgeTriggers
                    + " edgeSuppressed=" + suppressedHold
                    + " samples=" + samplesProcessed
                    + " lastCursor=" + (lastDisplayId >= 0 ? "d" + lastDisplayId + "(" + Math.round(lastDpX) + "," + Math.round(lastDpY) + ")" : "none")
                    + " decision=" + lastDecision;
        }
    }
}
