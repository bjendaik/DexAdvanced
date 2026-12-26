package com.dexadvanced.multimonitor;

import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** DEV-only Samsung cross-display drag workaround; all system changes are owned and journaled. */
final class WindowDragAssist {
    static final int MODE_FULL = 0;
    static final int MODE_COMPAT_ONLY = 1;
    static final int MODE_RESET_ONLY = 2;
    static final int MODE_ROUTE_ONLY = 3;
    static final int MODE_EDGE_TRIGGERED = 4;
    static final int TARGET_PHONE = 0;
    static final int TARGET_UNASSOCIATED = 1;
    static final int TARGET_EXTERNAL = 2;
    static final int TARGET_AUTO = 3;
    static final int TARGET_ISOLATED_VIRTUAL = 4;
    static final String VIRTUAL_DISPLAY_NAME = IsolatedResetDisplay.NAME;
    static final String LEGACY_VIRTUAL_DISPLAY_NAME = IsolatedResetDisplay.LEGACY_NAME;
    static final long RESET_DEBOUNCE_MS = 100L;
    static final long EDGE_POLL_MS = 20L;
    private static final long EDGE_IDLE_STOP_MS = 10_000L;
    private static final int MAX_RECENT_EVENTS = 24;
    private static final int MAX_EVENT_DETAIL = 140;

    static boolean isIsolatedResetDisplay(String name, int type) {
        return type == MiracastPlatform.TYPE_VIRTUAL
                && (VIRTUAL_DISPLAY_NAME.equals(name) || LEGACY_VIRTUAL_DISPLAY_NAME.equals(name));
    }

    private static final String TAG = "DeXWindowDrag";
    private static final String PORT = "dexadvanced-window-drag-reset";
    private static final String DEVICE = "DexAdvanced Drag Reset";
    private static final long RESCAN_MS = 60_000;
    private static final long CLEANUP_RETRY_BACKOFF_MS = 5_000;
    private static final long SESSION_RESTART_COOLDOWN_MS = 60_000;
    private static final int LIMIT = 2048;
    static final String REGISTER = "{\"id\":1,\"command\":\"register\",\"name\":\"" + DEVICE +
            "\",\"vid\":6353,\"pid\":57005,\"bus\":\"usb\",\"port\":\"" + PORT +
            "\",\"configuration\":[{\"type\":100,\"data\":[1,2]},{\"type\":101,\"data\":[272,273,274]},{\"type\":102,\"data\":[0,1]}]}";
    static final String RESET = "{\"id\":1,\"command\":\"updateTimeBase\"}\n" +
            "{\"id\":1,\"command\":\"inject\",\"events\":[2,0,1,0,0,0]}\n";

    enum Mode {
        FULL(MODE_FULL, true, true, true, false, "full"),
        COMPAT_ONLY(MODE_COMPAT_ONLY, true, false, false, false, "compat_only"),
        RESET_ONLY(MODE_RESET_ONLY, false, true, true, false, "reset_only"),
        ROUTE_ONLY(MODE_ROUTE_ONLY, false, true, false, false, "route_only"),
        EDGE_TRIGGERED(MODE_EDGE_TRIGGERED, true, true, true, true, "edge_triggered");

        final int code;
        final boolean usesCompat;
        final boolean usesReset;
        final boolean injectsReset;
        final boolean edgeTriggered;
        final String label;

        Mode(int code, boolean usesCompat, boolean usesReset, boolean injectsReset, boolean edgeTriggered, String label) {
            this.code = code;
            this.usesCompat = usesCompat;
            this.usesReset = usesReset;
            this.injectsReset = injectsReset;
            this.edgeTriggered = edgeTriggered;
            this.label = label;
        }

        static Mode fromCode(int code) {
            for (Mode value : values()) {
                if (value.code == code) return value;
            }
            throw new IllegalArgumentException("Invalid window drag mode: " + code);
        }
    }

    enum ResetTarget {
        PHONE(TARGET_PHONE, "display0"),
        UNASSOCIATED(TARGET_UNASSOCIATED, "unassociated"),
        EXTERNAL(TARGET_EXTERNAL, "external"),
        AUTO(TARGET_AUTO, "auto"),
        ISOLATED_VIRTUAL(TARGET_ISOLATED_VIRTUAL, "isolated_virtual");

        final int code;
        final String label;

        ResetTarget(int code, String label) {
            this.code = code;
            this.label = label;
        }

        static ResetTarget fromCode(int code) {
            for (ResetTarget value : values()) {
                if (value.code == code) return value;
            }
            throw new IllegalArgumentException("Invalid reset target: " + code);
        }
    }

    static ResetTarget effectiveResetTarget(Boolean phoneInTopology, ResetTarget configured) {
        // DEV 12: Always route reset helper to an external display for both Phone Pointer ON and OFF.
        // Never fall back to Phone / display 0.
        return ResetTarget.EXTERNAL;
    }

    static boolean isRealExternalDisplay(MiracastPlatform.Screen s) {
        return s != null
                && s.id() > Display.DEFAULT_DISPLAY
                && s.state() == Display.STATE_ON
                && (s.flags() & Display.FLAG_PRIVATE) == 0
                && s.layerStack() >= 0
                && !s.virtual()
                && !isIsolatedResetDisplay(s.name(), s.type())
                && (s.type() == MiracastPlatform.TYPE_WIRED || s.type() == MiracastPlatform.TYPE_WIFI);
    }

    static boolean isRealPhoneDisplay(MiracastPlatform.Screen s) {
        return s != null
                && s.id() == Display.DEFAULT_DISPLAY
                && s.state() == Display.STATE_ON
                && (s.flags() & Display.FLAG_PRIVATE) == 0
                && s.layerStack() >= 0
                && !s.virtual();
    }

    static boolean isDefaultDisplayUniqueId(List<MiracastPlatform.Screen> current, String uniqueId) {
        if (uniqueId == null || uniqueId.isEmpty() || current == null) return false;
        for (MiracastPlatform.Screen s : current) {
            if (s != null && s.id() == Display.DEFAULT_DISPLAY && uniqueId.equals(s.uniqueId())) {
                return true;
            }
        }
        return false;
    }

    static int participatingDisplayCount(List<MiracastPlatform.Screen> screens, Boolean phoneInTopology) {
        if (screens == null || screens.isEmpty()) return 0;
        boolean includePhone = Boolean.TRUE.equals(phoneInTopology);
        Set<Integer> layerStacks = new LinkedHashSet<>();
        for (MiracastPlatform.Screen s : screens) {
            if (isRealExternalDisplay(s) || (includePhone && isRealPhoneDisplay(s))) {
                layerStacks.add(s.layerStack());
            }
        }
        return layerStacks.size();
    }

    static boolean hasMultipleParticipatingDisplays(List<MiracastPlatform.Screen> screens, Boolean phoneInTopology) {
        return participatingDisplayCount(screens, phoneInTopology) >= 2;
    }

    static String resolveTargetUniqueId(List<MiracastPlatform.Screen> current, ResetTarget target) {
        if (current == null || target != ResetTarget.EXTERNAL) return "";
        // Prefer a wired independent external display; otherwise any eligible external display.
        // Never fall back to Phone / display 0, private, virtual, or off displays.
        var wired = current.stream()
                .filter(s -> isRealExternalDisplay(s)
                        && s.type() == MiracastPlatform.TYPE_WIRED
                        && s.uniqueId() != null && !s.uniqueId().isEmpty())
                .map(MiracastPlatform.Screen::uniqueId)
                .findFirst();
        if (wired.isPresent()) return wired.get();
        return current.stream()
                .filter(s -> isRealExternalDisplay(s)
                        && s.uniqueId() != null && !s.uniqueId().isEmpty())
                .map(MiracastPlatform.Screen::uniqueId)
                .findFirst()
                .orElse("");
    }

    static String routeTargetLabel(String uniqueId) {
        if (uniqueId == null || uniqueId.isEmpty()) return "none";
        int colon = uniqueId.indexOf(':');
        return colon > 0 ? uniqueId.substring(0, colon + 1) + Integer.toHexString(uniqueId.hashCode()) : "bound";
    }

    static String routeTargetLabel(List<MiracastPlatform.Screen> current, String uniqueId) {
        String base = routeTargetLabel(uniqueId);
        if ("none".equals(base) || current == null) return base;
        for (var s : current) {
            if (uniqueId.equals(s.uniqueId())) {
                String kind = s.id() == Display.DEFAULT_DISPLAY ? "phone"
                        : s.type() == MiracastPlatform.TYPE_WIRED ? "wired"
                        : s.type() == MiracastPlatform.TYPE_WIFI ? "wifi" : "other";
                return "d" + s.id() + ":" + kind + ":" + base;
            }
        }
        return base;
    }

    static final int[] ALLOWED_RESET_DELAYS_MS = {0, 200, 500, 1000};

    static boolean validResetDelayMs(int delayMs) {
        return delayMs == 0 || delayMs == 200 || delayMs == 500 || delayMs == 1000;
    }

    static int effectiveResetDelayMs(Boolean phoneInTopology, int configuredDelayMs) {
        return effectiveResetDelayMs(phoneInTopology, ResetTarget.AUTO, configuredDelayMs);
    }

    static int effectiveResetDelayMs(Boolean phoneInTopology, ResetTarget configuredTarget, int configuredDelayMs) {
        // AUTO keeps the verified 0ms behavior unchanged when display 0 is outside the pointer topology.
        if ((configuredTarget == null || configuredTarget == ResetTarget.AUTO)
                && Boolean.FALSE.equals(phoneInTopology)) {
            return 0;
        }
        return validResetDelayMs(configuredDelayMs) ? configuredDelayMs : 0;
    }

    enum DragEventType { NONE, START, END, CANCEL }
    enum DragDecision { NO_ACTION, INJECT_RESET, SUPPRESSED_DEBOUNCE, SUPPRESSED_ACTIVE, SUPPRESSED_PENDING, IGNORED }

    record DragEvent(DragEventType type, long timestampMs, String detail, boolean ignoredStart, boolean actionCancel) {
        DragEvent(DragEventType type, long timestampMs, String detail, boolean ignoredStart) {
            this(type, timestampMs, detail, ignoredStart, false);
        }
        static final DragEvent NONE = new DragEvent(DragEventType.NONE, 0L, "", false, false);
    }

    record ViewportCheck(boolean found, boolean active, String summary) {}
    record MouseBindingCheck(boolean found, String associatedPort, String associatedUniqueId,
                             int boundDisplayId, String boundUniqueId, String rawSummary) {
        boolean matchesDisplay(int displayId, String uniqueId) {
            if (!found) return false;
            boolean uniqueMatches = uniqueId != null && !uniqueId.isEmpty()
                    && (uniqueId.equals(boundUniqueId) || uniqueId.equals(associatedUniqueId));
            boolean idMatches = displayId > Display.DEFAULT_DISPLAY && boundDisplayId == displayId;
            return uniqueMatches || idMatches;
        }
    }
    record IsolationVerdict(boolean verified, String reason) {}

    interface Screens { List<MiracastPlatform.Screen> get() throws Exception; }
    interface PhoneTopology { Boolean inTopology(List<MiracastPlatform.Screen> screens); }
    interface TopologyProbe { Boolean inTopology(List<MiracastPlatform.Screen> screens, int displayId); }
    interface TopologyTilesProbe { List<EdgeTriggerGeometry.DexTile> tiles(List<MiracastPlatform.Screen> screens); }

    private final Context context;
    private final String packageName;
    private final Screens screens;
    private final TopologyProbe topologyProbe;
    private final TopologyTilesProbe topologyTilesProbe;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dex-window-drag"); t.setDaemon(true); return t;
    });
    private final Set<String> owned = new LinkedHashSet<>();
    private final Set<String> attempted = new LinkedHashSet<>();
    private final DragEventTracker tracker = new DragEventTracker();
    private final EdgeTriggerGeometry.Tracker edgeTracker = new EdgeTriggerGeometry.Tracker();
    private final EdgeSnapDiagnostics edgeSnapDiag = new EdgeSnapDiagnostics();
    private final EdgeSnapRecoveryStateMachine recoveryFsm = new EdgeSnapRecoveryStateMachine();
    private final DisplayTopologyRegistry topologyRegistry = new DisplayTopologyRegistry();
    private final TargetDeskResolver deskResolver = new TargetDeskResolver();
    private final PhysicalButtonStateObserver buttonObserver = new PhysicalButtonStateObserver();
    private final ScheduledExecutorService recoveryWorker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dex-snap-recovery"); t.setDaemon(true); return t;
    });
    private volatile boolean recoveryEnabled; // DEV8: Default OFF, independent of DEV2 reset.
    private volatile List<EdgeTriggerGeometry.DexTile> cachedDexTiles = List.of();
    private volatile List<EdgeTriggerGeometry.SharedEdge> cachedSharedEdges = List.of();
    private volatile CursorPositionReader cursorReader;
    private volatile String cursorApiStatus = "not_checked";
    private volatile String cursorMethods = "";
    private volatile long lastEdgeActivityMs;
    private AtomicFile journal;
    private AtomicFile prefFile;
    private boolean loaded;
    private boolean preferenceLoaded;
    private volatile boolean preferredEnabled = true;
    private volatile boolean pausedForPackageChange;
    private volatile boolean autoStartSuppressed;
    private volatile boolean routeOwned;
    private boolean virtualDisplayOwned;
    private volatile String virtualDisplayUniqueId = "";
    private volatile IsolatedResetDisplay isolatedDisplay;
    private volatile int isolatedDisplayId = -1;
    private volatile boolean isolatedDisplayPrivate;
    private volatile String inputViewportStatus = "not_checked";
    private volatile String virtualInTopologyStatus = "not_checked";
    private volatile String mouseActualTarget = "not_checked";
    private volatile String isolationStatus = "not_checked";
    private volatile String cleanupStatus = "idle";
    private volatile String routeTarget = "";
    private volatile Mode mode = Mode.EDGE_TRIGGERED;
    private volatile ResetTarget resetTarget = ResetTarget.EXTERNAL;
    private volatile int resetDelayMs;
    private volatile int edgeThresholdDp = EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP;
    private volatile Boolean phoneInTopology;
    private AtomicFile policyPrefFile;
    private boolean policyPreferenceLoaded;
    private volatile ResetRoutePolicy.PolicyConfig policyConfig = ResetRoutePolicy.PolicyConfig.DEFAULT;
    private volatile Boolean phonePointerSettingEnabled;
    private volatile ResetRoutePolicy.RouteDecision lastRouteDecision;
    private volatile ResetRoutePolicy.IndependentDisplayState independentDisplayState = ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED;
    private volatile long lastIndependentAttemptTopoGen = Long.MIN_VALUE;
    private volatile long lastIndependentVerifiedTopoGen = Long.MIN_VALUE;
    private volatile String lastPhaseADiscoverySummary = "not_checked";
    private volatile int lastKnownPhonePowerState = -1;
    private volatile boolean phoneScreenWakeObserved;
    private volatile String phonePowerBeforeLastReset = "UNKNOWN";
    private volatile String phonePowerAfterLastReset = "UNKNOWN";
    private volatile long lastResetElapsedMs = -1L;
    private volatile long phoneWakeTransitionAtMs = -1L;
    private volatile String phoneWakeCorrelation = "NONE";
    private volatile String phoneWakeCauseConfidence = "NONE";
    private volatile int boundRouteDisplayId = -1;
    private volatile int virtualMouseDeviceId = -1;
    private volatile boolean routeChangeDeferred;
    private volatile boolean deferredTeardownForActiveDrag;
    private volatile ResetRoutePolicy.BlockedReason lastBlockedReason = ResetRoutePolicy.BlockedReason.FEATURE_DISABLED;
    private volatile String inputMonitorProbe = "not_checked";
    private volatile boolean requested, busy, pending = true, active, closed, displayRecheck;
    private volatile int applied, existing, failed;
    private volatile String error = "";
    private volatile String lastDragError = "";
    private volatile long lastDragErrorAtMs;
    private volatile String lastResetFailure = "";
    private volatile long lastResetFailureAtMs;
    private volatile String lastResetSkipReason = "";
    private volatile int lastEdgeFromId = -1;
    private volatile int lastEdgeToId = -1;
    private volatile long lastEdgeEnterAtMs;
    private volatile long lastEdgeElapsedMs = -1L;
    private volatile long lastEdgeCancelAtMs;
    private volatile String lastEdgeCancelReason = "";
    private volatile int lastEdgeDelayMs;
    private volatile Session session;
    private long lastScan;
    private long cleanupBackoffUntil;
    private long lastSessionRestart;
    private String lastLoggedError = "";

    WindowDragAssist(String packageName, Screens screens) {
        this(null, packageName, screens, (s, id) -> null, s -> List.of());
    }

    WindowDragAssist(String packageName, Screens screens, PhoneTopology phoneTopology) {
        this(null, packageName, screens,
                (s, id) -> id == Display.DEFAULT_DISPLAY ? phoneTopology.inTopology(s) : null,
                s -> List.of());
    }

    WindowDragAssist(Context context, String packageName, Screens screens, TopologyProbe topologyProbe) {
        this(context, packageName, screens, topologyProbe, s -> List.of());
    }

    WindowDragAssist(Context context, String packageName, Screens screens,
                     TopologyProbe topologyProbe, TopologyTilesProbe topologyTilesProbe) {
        this.context = context;
        this.packageName = packageName;
        this.screens = screens;
        this.topologyProbe = topologyProbe;
        this.topologyTilesProbe = topologyTilesProbe;
        edgeSnapDiag.setRecoverySignalListener(new EdgeSnapDiagnostics.RecoverySignalListener() {
            @Override public void onDragCandidate(EdgeSnapRecoveryStateMachine.PendingDragCandidate candidate) {
                recoveryFsm.onDragCandidate(candidate);
            }
            @Override public void onTaskIdentifiedLate(long sessionId, int taskId, int displayId, int ctrlType,
                                                       String bounds, String source) {
                recoveryFsm.onTaskIdentifiedLate(sessionId, taskId, displayId, ctrlType, bounds, source);
            }
            @Override public void onSnapOutcome(long sessionId, int taskId, String outcome, String bounds) {
                recoveryFsm.onSnapOutcome(sessionId, taskId, outcome, bounds);
            }
            @Override public void onActionCancel(long sessionId, long nowMs) {
                recoveryFsm.onActionCancel(sessionId, nowMs);
                edgeSnapDiag.syncFromRecoverySnapshot(recoveryFsm.snapshot());
            }
            @Override public void onWmDragEnd(long sessionId, int taskId, int displayId, long nowMs, boolean snapCommitted) {
                recoveryFsm.onWmDragEnd(sessionId, taskId, displayId, nowMs, snapCommitted);
                edgeSnapDiag.syncFromRecoverySnapshot(recoveryFsm.snapshot());
            }
            @Override public void onNativeTransferCommitted(long sessionId, int taskId, int srcDisp, int dstDisp, int deskId) {
                recoveryFsm.onNativeTransferCommitted(sessionId, taskId, srcDisp, dstDisp, deskId);
                edgeSnapDiag.syncFromRecoverySnapshot(recoveryFsm.snapshot());
            }
            @Override public void onDeskActivated(int displayId, int deskId) {
                deskResolver.recordCorrelatedDeskActivation(displayId, deskId, topologyRegistry);
            }
        });
        worker.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
    }

    int isolatedDisplayId() {
        return isolatedDisplayId;
    }

    static boolean supported() {
        return Build.VERSION.SDK_INT == 37 && "samsung".equalsIgnoreCase(Build.MANUFACTURER);
    }

    static boolean dualDisplays(List<MiracastPlatform.Screen> screens) {
        // Exclude mirror/virtual/private/phone displays. Only two independent physical DeX targets.
        return screens.stream().filter(s -> s.id() > Display.DEFAULT_DISPLAY
                && s.state() == Display.STATE_ON
                && (s.flags() & Display.FLAG_PRIVATE) == 0
                && s.layerStack() >= 0
                && (s.type() == MiracastPlatform.TYPE_WIRED || s.type() == MiracastPlatform.TYPE_WIFI))
                .map(MiracastPlatform.Screen::layerStack).distinct().count() >= 2;
    }

    boolean canEnable(List<MiracastPlatform.Screen> current) {
        if (!supported()) return false;
        if (!Boolean.FALSE.equals(phonePointerSettingEnabled)) return false;
        Boolean probed = topologyProbe.inTopology(current, Display.DEFAULT_DISPLAY);
        if (probed != null) phoneInTopology = probed;
        if (!Boolean.FALSE.equals(phoneInTopology)) return false;
        var d0 = ResetRoutePolicy.findPhysicalDisplay0(current);
        if (d0 == null || d0.uniqueId() == null || !d0.uniqueId().startsWith("local:")) return false;
        return dualDisplays(current);
    }

    private void activateEdgeAssist() {
        mode = Mode.EDGE_TRIGGERED;
        resetTarget = ResetTarget.EXTERNAL;
        error = "";
        lastLoggedError = "";
        busy = true;
        pending = true;
        deferredTeardownForActiveDrag = false;
        cleanupBackoffUntil = 0;
        lastSessionRestart = 0;
        lastScan = 0;
        lastEdgeFromId = -1;
        lastEdgeToId = -1;
        lastEdgeEnterAtMs = 0L;
        lastEdgeElapsedMs = -1L;
        lastEdgeCancelAtMs = 0L;
        lastEdgeCancelReason = "";
        lastEdgeDelayMs = 0;
        tracker.resetForNewRun();
        edgeTracker.resetCounters();
    }

    void setEnabled(boolean enabled) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        if (enabled) {
            if (Boolean.TRUE.equals(phonePointerSettingEnabled)) {
                throw new IllegalStateException("Disable Phone Pointer before enabling window drag assistance");
            }
            if (phonePointerSettingEnabled == null) {
                throw new IllegalStateException("Phone Pointer state is unknown");
            }
            if (Boolean.TRUE.equals(phoneInTopology)) {
                throw new IllegalStateException("Display 0 is still in pointer topology");
            }
            if (!supported() || (pending && !requested)) {
                throw new IllegalStateException("Window drag is unsupported or recovery is pending");
            }
        }
        boolean changed = requested != enabled;
        if (changed || (!enabled && preferredEnabled)) {
            preferredEnabled = enabled;
            savePreferenceSafe(enabled, edgeThresholdDp, 0);
        }
        if (enabled) {
            autoStartSuppressed = false;
            pausedForPackageChange = false;
            deferredTeardownForActiveDrag = false;
        }
        requested = enabled;
        if (enabled && changed) {
            activateEdgeAssist();
        }
        if (!enabled) {
            var currentSession = session;
            if (currentSession != null) {
                currentSession.cancelPendingReset("disabled");
            }
            edgeTracker.onDragEnded();
            if (hasActiveNativeDrag() && session != null) {
                deferredTeardownForActiveDrag = true;
                active = false;
                tracker.appendNote("DISABLE_DEFERRED -> waiting_for_native_drag_end");
            } else {
                deferredTeardownForActiveDrag = false;
                stopInput();
            }
            cleanupBackoffUntil = 0;
            lastSessionRestart = 0;
            if (pending && !changed) {
                error = "";
                lastLoggedError = "";
                autoStartSuppressed = false;
            }
        }
        if (changed || (!enabled && pending)) {
            worker.execute(this::tick);
        }
    }

    void stopForPackageChange() {
        if (closed) return;
        pausedForPackageChange = true;
        requested = false;
        edgeTracker.onDragEnded();
        stopInput();
        cleanupBackoffUntil = 0;
        lastSessionRestart = 0;
        worker.execute(this::tick);
    }

    void resumeAfterPackageChange() {
        if (closed) return;
        pausedForPackageChange = false;
        autoStartSuppressed = false;
        worker.execute(this::tick);
    }

    void setMode(int modeCode) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        Mode next = Mode.fromCode(modeCode);
        Mode prev = mode;
        mode = next;
        if (prev == next) return;
        error = "";
        lastLoggedError = "";
        edgeTracker.onDragEnded();
        if (requested) {
            var currentSession = session;
            if (!next.usesReset) {
                stopInput();
            } else if (!next.injectsReset && currentSession != null) {
                currentSession.cancelPendingReset("mode_" + next.label);
            }
            if (!next.usesCompat) {
                lastScan = 0;
            }
            busy = true;
            lastSessionRestart = 0;
            tracker.onModeChanged(next);
            worker.execute(this::tick);
        }
    }

    void setResetDelay(int delayMs) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        if (!validResetDelayMs(delayMs)) {
            throw new IllegalArgumentException("Invalid reset delay (allowed: 0, 200, 500, 1000): " + delayMs);
        }
        int prev = resetDelayMs;
        resetDelayMs = delayMs;
        if (prev != delayMs) {
            savePreferenceSafe(preferredEnabled, edgeThresholdDp, delayMs);
            var currentSession = session;
            if (currentSession != null) {
                currentSession.cancelPendingReset("delay_changed");
            }
            tracker.appendNote("DELAY -> " + delayMs + "ms");
        }
    }

    void setResetTarget(int targetCode) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        ResetTarget.fromCode(targetCode); // Validate code; DEV 12 keeps target fixed to EXTERNAL.
        if (resetTarget != ResetTarget.EXTERNAL) {
            resetTarget = ResetTarget.EXTERNAL;
            var currentSession = session;
            if (currentSession != null) {
                currentSession.cancelPendingReset("target_external");
            }
            tracker.appendNote("TARGET -> external (fixed)");
        }
    }

    void setEdgeThresholdDp(int thresholdDp) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        // Fixed to 2dp (DEV 13 tested baseline).
        edgeThresholdDp = EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP;
        edgeTracker.setThresholdDp(EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP);
    }

    void displaysChanged() {
        if (closed) return;
        displayRecheck = true;
        worker.execute(this::tick);
    }

    boolean quiescent() { return !requested && !pending && !busy && session == null; }

    void snapshot(Bundle result, List<MiracastPlatform.Screen> current) {
        Mode currentMode = mode;
        Boolean phoneState = phoneInTopology;
        int participatingCount = participatingDisplayCount(current, phoneState);
        boolean available = supported() && participatingCount >= 2;
        ResetTarget configuredTarget = ResetTarget.EXTERNAL;
        ResetTarget effectiveTarget = effectiveResetTarget(phoneState, configuredTarget);
        int configuredDelay = resetDelayMs;
        int effectiveDelay = currentMode.injectsReset ? effectiveResetDelayMs(phoneState, configuredTarget, configuredDelay) : 0;
        int thresholdDp = edgeThresholdDp;
        String targetLabel = (isolatedDisplayId > 0 && !virtualDisplayUniqueId.isEmpty() && virtualDisplayUniqueId.equals(routeTarget))
                ? "d" + isolatedDisplayId + ":virtual:" + routeTargetLabel(routeTarget)
                : routeTargetLabel(current, routeTarget);
        DragDiagnostics diag = tracker.snapshot();
        result.putBoolean("dragSupported", supported());
        result.putBoolean("dragAvailable", available);
        result.putInt("dragParticipatingDisplays", participatingCount);
        result.putBoolean("dragEnabled", requested);
        result.putBoolean("dragActive", active);
        result.putBoolean("dragBusy", busy);
        result.putBoolean("dragPending", pending);
        result.putInt("dragMode", currentMode.code);
        result.putInt("dragResetTarget", configuredTarget.code);
        result.putInt("dragEffectiveTarget", effectiveTarget.code);
        result.putString("dragRouteTarget", targetLabel);
        result.putInt("dragResetDelayMs", configuredDelay);
        result.putInt("dragEffectiveDelayMs", effectiveDelay);
        result.putInt("dragEdgeThresholdDp", thresholdDp);
        result.putInt("dragPhoneInTopology", phoneState == null ? -1 : (phoneState ? 1 : 0));
        result.putInt("dragVirtualDisplayId", isolatedDisplayId);
        result.putString("dragVirtualUniqueId", virtualDisplayUniqueId);
        result.putBoolean("dragVirtualPrivate", isolatedDisplayPrivate);
        result.putString("dragInputViewport", inputViewportStatus);
        result.putString("dragVirtualInTopology", virtualInTopologyStatus);
        result.putString("dragMouseActualTarget", mouseActualTarget);
        result.putString("dragIsolationStatus", isolationStatus);
        result.putString("dragCleanupStatus", cleanupStatus);
        result.putString("dragInputMonitorProbe", inputMonitorProbe);
        result.putString("dragCursorApi", cursorApiStatus);
        result.putString("dragCursorMethods", cursorMethods);
        result.putString("dragEdgeSummary", edgeTracker.summary());
        result.putInt("dragApplied", applied);
        result.putInt("dragExisting", existing);
        result.putInt("dragFailed", failed);
        result.putLong("dragResets", diag.resets());
        result.putLong("dragResetFailures", diag.resetFailures());
        result.putString("dragLastResetSkipReason", lastResetSkipReason);
        result.putString("dragLastError", lastDragError);
        result.putLong("dragLastErrorAtMs", lastDragErrorAtMs);
        result.putString("dragLastResetFailure", lastResetFailure);
        result.putLong("dragLastResetFailureAtMs", lastResetFailureAtMs);
        result.putInt("dragLastEdgeFromId", lastEdgeFromId);
        result.putInt("dragLastEdgeToId", lastEdgeToId);
        result.putLong("dragLastEdgeEnterAtMs", lastEdgeEnterAtMs);
        result.putLong("dragLastEdgeElapsedMs", lastEdgeElapsedMs);
        result.putLong("dragLastEdgeCancelAtMs", lastEdgeCancelAtMs);
        result.putString("dragLastEdgeCancelReason", lastEdgeCancelReason);
        result.putInt("dragLastEdgeDelayMs", lastEdgeDelayMs);
        result.putString("dragRecentEvents", diag.recentEvents());
        result.putString("dragDisplaySummary", displaySummary(current, phoneState));
        result.putString("dragState", diag.state());
        result.putLong("dragStartEvents", diag.startEvents());
        result.putLong("dragEndEvents", diag.endEvents());
        result.putLong("dragCancelEvents", diag.cancelEvents());
        result.putLong("dragActionCancelEvents", diag.actionCancelEvents());
        result.putLong("dragChoreographerFinished", diag.choreographerFinished());
        result.putLong("dragSuppressed", diag.suppressed());
        result.putLong("dragIgnored", diag.ignored());
        result.putLong("dragPendingCancelled", diag.pendingCancelled());
        result.putBoolean("dragEndSignalSeen", diag.endSignalSeen());
        result.putLong("dragLastGapMs", diag.lastGapMs());
        result.putString("dragDiagnostics", diag.format(
                currentMode, routeOwned, targetLabel, owned.size(), applied, existing, failed,
                phoneState, configuredTarget, effectiveTarget, configuredDelay, effectiveDelay,
                isolatedDisplayId, virtualDisplayUniqueId, isolatedDisplayPrivate,
                inputViewportStatus, virtualInTopologyStatus, PORT + " -> " + (routeTarget.isEmpty() ? "none" : routeTarget),
                mouseActualTarget, isolationStatus, cleanupStatus, inputMonitorProbe,
                cursorApiStatus, cursorMethods, cachedSharedEdges.size(), edgeTracker.summary(), thresholdDp));
        var recSnap = recoveryFsm.snapshot();
        var btnSnap = buttonObserver.snapshot();
        result.putInt("dragTransferMode", recSnap.mode().code);
        result.putBoolean("dragRecoveryEnabled", recSnap.mode() != EdgeSnapRecoveryStateMachine.Mode.OFF);
        result.putString("dragNativeTransferSupported", recSnap.nativeTransferCapability().name());
        result.putString("dragAntiSnapCapability", recSnap.antiSnapCapability().name());
        result.putString("dragContinuousDragStatus", recSnap.nativeContinuityCapability().name());
        result.putString("dragSlowFirstEdgeStatus", recSnap.slowFirstEdgeCapability().name());
        result.putString("dragExplicitTransferStatus", recSnap.explicitShellTransferCapability().name());
        result.putString("dragObservedCrossings", topologyRegistry.formatObservedCrossingsSummary());
        result.putString("dragDisplayDeskMap", deskResolver.formatDisplayDeskMap());
        result.putString("dragButtonObserverStatus", btnSnap.availability().name());
        result.putString("dragButtonState", btnSnap.buttonState().name());
        result.putString("dragPhysicalMouseDevice", btnSnap.physicalDeviceSummary());
        result.putLong("dragTopologyGeneration", topologyRegistry.generation());
        result.putString("dragVerifiedRoutes", topologyRegistry.formatRoutesSummary());
        result.putString("dragRecoveryState", recSnap.state().name());
        result.putString("dragRecoveryLastAbort", recSnap.abortReason());
        result.putString("dragLastVerifiedResult", edgeSnapDiag.latestManualTransferSummary());
        var pCfg = policyConfig;
        var indState = independentDisplayState;
        var rDec = lastRouteDecision != null
                ? lastRouteDecision
                : ResetRoutePolicy.select(pCfg, phonePointerSettingEnabled, phoneState, current, indState);
        result.putString("dragEffectiveRoute", rDec.routeKind().label);
        result.putBoolean("dragRouteVerified", rDec.routeVerified());
        result.putString("dragRouteFailure", rDec.failureReason());
        result.putString("dragIndependentStatus", rDec.independentState().status().label);
        result.putString("dragIndependentType", rDec.independentState().type().label);
        result.putInt("dragIndependentDisplayId", rDec.independentState().displayId());
        result.putBoolean("dragDev2BaselineForced", pCfg.forceDev2Baseline());
        result.putBoolean("dragRouteDeferred", routeChangeDeferred);
        result.putBoolean("dragPhoneWakeObserved", phoneScreenWakeObserved);
        result.putString("dragPhonePower", rDec.phonePowerState());
        result.putString("dragError", error);
    }

    void onPhonePointerEnabling() {
        phonePointerSettingEnabled = Boolean.TRUE;
        enforcePhonePointerMutualExclusion();
    }

    void setPhonePointerEnabled(Boolean enabled) {
        Boolean prev = phonePointerSettingEnabled;
        phonePointerSettingEnabled = enabled;
        if (Boolean.TRUE.equals(enabled)) {
            enforcePhonePointerMutualExclusion();
        }
        if ((prev == null && enabled != null) || (prev != null && !prev.equals(enabled))) {
            displayRecheck = true;
            lastIndependentAttemptTopoGen = Long.MIN_VALUE;
            if (!closed) {
                worker.execute(this::tick);
            }
        }
    }

    private void enforcePhonePointerMutualExclusion() {
        loadPreference();
        lastBlockedReason = ResetRoutePolicy.BlockedReason.PHONE_POINTER_ENABLED;
        boolean mustPersist = ResetRoutePolicy.shouldPersistDisabledOnPhonePointer(
                preferredEnabled, requested, Boolean.TRUE);
        if (mustPersist) {
            preferredEnabled = false;
            savePreferenceSafe(false, edgeThresholdDp, 0);
        }
        boolean hadActive = requested || session != null || routeOwned;
        requested = false;
        active = false;
        autoStartSuppressed = false;
        var currentSession = session;
        if (currentSession != null) {
            currentSession.cancelPendingReset("phone_pointer_enabled");
        }
        edgeTracker.onDragEnded();
        if (hadActive) {
            if (hasActiveNativeDrag() && session != null) {
                deferredTeardownForActiveDrag = true;
                tracker.appendNote("MUTUAL_EXCLUSION -> phone_pointer_on (teardown_deferred_until_drag_end)");
            } else {
                deferredTeardownForActiveDrag = false;
                stopInput();
                cleanupBackoffUntil = 0;
                lastSessionRestart = 0;
                tracker.appendNote("MUTUAL_EXCLUSION -> phone_pointer_on (disabled_and_persisted)");
            }
            if (!closed) {
                worker.execute(this::tick);
            }
        }
    }

    ResetRoutePolicy.PolicyConfig policyConfig() {
        return policyConfig;
    }

    void setForceDev2Baseline(boolean forced) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        var next = new ResetRoutePolicy.PolicyConfig(forced);
        policyConfig = next;
        saveResetPolicySafe(next);
        lastIndependentAttemptTopoGen = Long.MIN_VALUE;
        if (forced) {
            phoneScreenWakeObserved = false;
            lastKnownPhonePowerState = -1;
            phonePowerBeforeLastReset = "UNKNOWN";
            phonePowerAfterLastReset = "UNKNOWN";
            lastResetElapsedMs = -1L;
            phoneWakeTransitionAtMs = -1L;
            phoneWakeCorrelation = "NONE";
            phoneWakeCauseConfidence = "NONE";
        }
        if (hasActiveNativeDrag()) {
            routeChangeDeferred = true;
        } else {
            routeChangeDeferred = false;
            mode = Mode.EDGE_TRIGGERED;
            resetTarget = ResetTarget.EXTERNAL;
            lastSessionRestart = 0;
        }
        tracker.appendNote("DEV2_BASELINE_OVERRIDE -> forced=" + forced
                + (routeChangeDeferred ? " (deferred_until_drag_end)" : ""));
        worker.execute(this::tick);
    }

    /** Compatibility shim for AIDL transaction 32 (retired in DEV12 in favor of automatic routing). */
    void setLegacyResetExperiment(boolean enabled, boolean immediateOnDragStart, int targetCode) {
        // DEV12 retires manual trigger/target selectors; keep automatic routing safe.
        if (closed) throw new IllegalStateException("Window drag service is closed");
        tracker.appendNote("LEGACY_SHIM_IGNORED -> automatic_dev12_routing");
        worker.execute(this::tick);
    }

    boolean hasActiveNativeDrag() {
        return edgeSnapDiag.hasActiveNativeDrag(SystemClock.elapsedRealtime());
    }

    private void loadResetPolicy() {
        if (policyPreferenceLoaded) return;
        try {
            File dir = WirelessDisplaySetting.storageDirectory(packageName);
            if (policyPrefFile == null) {
                policyPrefFile = new AtomicFile(new File(dir, ResetRoutePolicy.PREF_FILENAME));
            }
            if (PointerLayoutStore.atomicFilePresent(policyPrefFile.getBaseFile())) {
                String raw = new String(policyPrefFile.readFully(), StandardCharsets.UTF_8);
                policyConfig = ResetRoutePolicy.parseConfig(raw);
            } else {
                File legacyFile = new File(dir, ResetRoutePolicy.LEGACY_PREF_FILENAME);
                if (PointerLayoutStore.atomicFilePresent(legacyFile)) {
                    String legacyRaw = new String(new AtomicFile(legacyFile).readFully(), StandardCharsets.UTF_8);
                    policyConfig = ResetRoutePolicy.migrateLegacyConfig(legacyRaw);
                    saveResetPolicySafe(policyConfig);
                } else {
                    policyConfig = ResetRoutePolicy.PolicyConfig.DEFAULT;
                }
            }
        } catch (Exception ex) {
            Log.w(TAG, "Unable to read reset route policy pref; using DEV12 automatic default", ex);
            policyConfig = ResetRoutePolicy.PolicyConfig.DEFAULT;
        }
        policyPreferenceLoaded = true;
    }

    private void saveResetPolicySafe(ResetRoutePolicy.PolicyConfig cfg) {
        try {
            if (policyPrefFile == null) {
                policyPrefFile = new AtomicFile(new File(
                        WirelessDisplaySetting.storageDirectory(packageName),
                        ResetRoutePolicy.PREF_FILENAME));
            }
            byte[] data = cfg.toJson().getBytes(StandardCharsets.UTF_8);
            var stream = policyPrefFile.startWrite();
            try {
                stream.write(data);
                policyPrefFile.finishWrite(stream);
            } catch (Exception ex) {
                policyPrefFile.failWrite(stream);
                throw ex;
            }
            policyPreferenceLoaded = true;
        } catch (Exception ex) {
            Log.w(TAG, "Unable to persist reset route policy preference", ex);
        }
    }

    void setRecoveryEnabled(boolean enabled) {
        setTransferMode(enabled
                ? EdgeSnapRecoveryStateMachine.Mode.OBSERVE_ONLY.code
                : EdgeSnapRecoveryStateMachine.Mode.OFF.code);
    }

    void setTransferMode(int modeCode) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        var next = EdgeSnapRecoveryStateMachine.Mode.fromCode(modeCode);
        recoveryEnabled = next != EdgeSnapRecoveryStateMachine.Mode.OFF;
        recoveryFsm.setMode(next);
        if (recoveryEnabled) {
            recoveryWorker.execute(() -> {
                buttonObserver.probe();
                syncButtonCapability();
                NativeTaskTransfer.refreshHierarchyCache(topologyRegistry, deskResolver);
            });
        }
        tracker.appendNote("DEV9_MODE -> " + next.label + " (independent of DEV2 reset; passive during drag)");
    }

    private void syncButtonCapability() {
        var avail = buttonObserver.snapshot().availability();
        var mapped = switch (avail) {
            case AVAILABLE -> EdgeSnapRecoveryStateMachine.CapabilityState.SUPPORTED_VERIFIED;
            case DEVICE_FOUND_EVENTS_DENIED -> EdgeSnapRecoveryStateMachine.CapabilityState.DEVICE_FOUND_EVENTS_DENIED;
            case PERMISSION_DENIED -> EdgeSnapRecoveryStateMachine.CapabilityState.PERMISSION_DENIED;
            case UNAVAILABLE -> EdgeSnapRecoveryStateMachine.CapabilityState.UNAVAILABLE;
            default -> EdgeSnapRecoveryStateMachine.CapabilityState.UNKNOWN;
        };
        recoveryFsm.setPhysicalButtonCapability(mapped);
    }

    private void maybeScheduleRecovery(long sessionId) {
        // DEV9 native-first rule: NEVER invoke moveTaskToDesk during an active physical drag!
        // Keep recovery strictly passive until a verified non-root first-edge mechanism exists.
        if (!recoveryEnabled || closed) return;
        edgeSnapDiag.syncFromRecoverySnapshot(recoveryFsm.snapshot());
    }

    private void syncRecoveryDisplaySet(List<MiracastPlatform.Screen> current) {
        var diff = topologyRegistry.updateWithDiff(
                current, recoveryFsm.sourceDisplayId(), recoveryFsm.intendedTargetDisplayId());
        if (diff.signatureChanged()) {
            deskResolver.invalidateAll();
            edgeSnapDiag.recalibrateClockDirect();
            edgeSnapDiag.recordTopologyChange(diff, SystemClock.elapsedRealtime());
            // Semantic check: benign/unrelated display changes do NOT cancel an active native drag!
            boolean invalidated = recoveryFsm.onSemanticTopologyChanged(diff);
            if (invalidated) {
                recoveryFsm.clearVerifiedRoutes();
            }
            if (!closed) {
                recoveryWorker.execute(() -> NativeTaskTransfer.refreshHierarchyCache(topologyRegistry, deskResolver));
            }
        }
    }

    private EdgeSnapDiagnostics.SessionConfigSnapshot captureSessionConfigSnapshot(int configuredDelayMs) {
        var rDec = lastRouteDecision;
        var pCfg = policyConfig;
        String effRoute = rDec != null
                ? rDec.routeKind().label
                : (boundRouteDisplayId == Display.DEFAULT_DISPLAY
                        ? ResetRoutePolicy.RouteKind.DISPLAY_0.label
                        : ResetRoutePolicy.RouteKind.DEV2_EXTERNAL.label);
        boolean nonDev2 = !ResetRoutePolicy.RouteKind.DEV2_EXTERNAL.label.equals(effRoute);
        int resetDispId = boundRouteDisplayId >= 0
                ? boundRouteDisplayId
                : (rDec != null ? rDec.displayId() : -1);
        String resetUid = (routeTarget != null && !routeTarget.isEmpty())
                ? routeTarget
                : (rDec != null && !rDec.uniqueId().isEmpty() ? rDec.uniqueId() : "UNKNOWN");
        boolean verified = routeOwned && !"UNKNOWN".equals(resetUid)
                && (rDec == null || rDec.routeVerified());
        String failReason = (rDec != null && !rDec.failureReason().isEmpty())
                ? rDec.failureReason()
                : (lastResetSkipReason.isEmpty() ? "NONE" : lastResetSkipReason);
        String phonePtrStr = phonePointerSettingEnabled == null ? "UNKNOWN"
                : (phonePointerSettingEnabled ? "ON" : "OFF");
        String phoneTopoStr = phoneInTopology == null ? "UNKNOWN"
                : (phoneInTopology ? "TRUE" : "FALSE");
        String phonePowerStr = lastKnownPhonePowerState >= 0
                ? LegacyResetExperiment.displayStateName(lastKnownPhonePowerState)
                : (rDec != null ? rDec.phonePowerState() : "UNKNOWN");
        int vMouseId = virtualMouseDeviceId;
        return new EdgeSnapDiagnostics.SessionConfigSnapshot(
                true,
                nonDev2 && !pCfg.forceDev2Baseline(),
                "edge",
                "edge",
                pCfg.forceDev2Baseline() ? ResetRoutePolicy.RouteKind.DEV2_EXTERNAL.label : "auto",
                effRoute,
                resetDispId,
                resetUid,
                verified,
                failReason,
                vMouseId,
                buttonObserver.primaryPhysicalDeviceId(),
                phonePtrStr,
                phoneTopoStr,
                phonePowerStr,
                topologyRegistry.generation(),
                -1,
                "UNKNOWN",
                edgeSnapDiag.clockEpochId(),
                EdgeSnapDiagnostics.MODULE_VERSION,
                "dev/multimonitor-1.2.1",
                vMouseId >= 0,
                routeOwned && routeTarget != null && !routeTarget.isEmpty(),
                configuredDelayMs);
    }

    String buildEdgeSnapDiagnosticReport(List<MiracastPlatform.Screen> current) {
        topologyRegistry.updateWithDiff(current, recoveryFsm.sourceDisplayId(), recoveryFsm.intendedTargetDisplayId());
        NativeTaskTransfer.refreshHierarchyCache(topologyRegistry, deskResolver);
        edgeSnapDiag.syncFromRecoverySnapshot(recoveryFsm.snapshot());
        if (buttonObserver.snapshot().availability() == PhysicalButtonStateObserver.Availability.UNKNOWN) {
            buttonObserver.probe();
            syncButtonCapability();
        }
        var pCfg = policyConfig;
        var ind = independentDisplayState;
        var dec = ResetRoutePolicy.select(pCfg, phonePointerSettingEnabled, phoneInTopology, current, ind);
        String phonePtrStr = phonePointerSettingEnabled == null ? "UNKNOWN"
                : (phonePointerSettingEnabled ? "ON" : "OFF");
        String phoneTopoStr = phoneInTopology == null ? "UNKNOWN"
                : (phoneInTopology ? "TRUE" : "FALSE");
        String failReason = dec.failureReason().isEmpty()
                ? (lastResetSkipReason.isEmpty() ? "NONE" : lastResetSkipReason)
                : dec.failureReason();
        String afterPower = "UNKNOWN".equals(phonePowerAfterLastReset)
                ? dec.phonePowerState()
                : phonePowerAfterLastReset;
        var indMeta = new EdgeSnapDiagnostics.Dev12IndependentMeta(
                dec.routeKind().label,
                dec.independentState().status().label,
                dec.independentState().type().label,
                dec.independentState().displayId(),
                dec.independentState().uniqueId(),
                dec.independentState().ownedByModule(),
                dec.independentState().inPointerTopology(),
                dec.independentState().associationVerified(),
                lastPhaseADiscoverySummary,
                pCfg.forceDev2Baseline());
        var d10 = new EdgeSnapDiagnostics.Dev10Meta(
                !dec.usesDev2External(),
                "edge",
                "edge",
                pCfg.forceDev2Baseline() ? ResetRoutePolicy.RouteKind.DEV2_EXTERNAL.label : "auto",
                dec.routeKind().label,
                dec.displayId(),
                dec.uniqueId().isEmpty() ? "UNKNOWN" : dec.uniqueId(),
                phonePtrStr,
                phoneTopoStr,
                dec.phonePowerState(),
                phoneScreenWakeObserved,
                dec.routeVerified(),
                failReason,
                virtualMouseDeviceId,
                buttonObserver.primaryPhysicalDeviceId(),
                "dev/multimonitor-1.2.1",
                virtualMouseDeviceId >= 0,
                routeOwned && routeTarget != null && !routeTarget.isEmpty(),
                phonePowerBeforeLastReset,
                afterPower,
                phoneWakeTransitionAtMs >= 0L,
                phoneWakeTransitionAtMs,
                phoneWakeCorrelation,
                phoneWakeCauseConfidence,
                topologyRegistry.formatHistoricalCrossingsSummary(),
                indMeta);
        return edgeSnapDiag.buildReport(
                topologyRegistry,
                deskResolver,
                recoveryFsm.snapshot(),
                buttonObserver,
                d10);
    }

    String probeNativeTransferCapabilities() {
        String report = NativeTaskTransfer.probeAntiSnapAndHandoffCapabilities(
                topologyRegistry, deskResolver, buttonObserver);
        syncButtonCapability();
        recoveryFsm.setExplicitShellTransferCapability(NativeTaskTransfer.exactTransferCap());
        recoveryFsm.setAntiSnapCapability(NativeTaskTransfer.antiSnapCap());
        recoveryFsm.setNativeTransferCapability(EdgeSnapRecoveryStateMachine.CapabilityState.SUPPORTED_VERIFIED);
        recoveryFsm.setNativeContinuityCapability(EdgeSnapRecoveryStateMachine.CapabilityState.SUPPORTED_VERIFIED);
        return report;
    }

    String probeDragHandoff(List<MiracastPlatform.Screen> current) {
        topologyRegistry.updateWithDiff(current, recoveryFsm.sourceDisplayId(), recoveryFsm.intendedTargetDisplayId());
        NativeTaskTransfer.refreshHierarchyCache(topologyRegistry, deskResolver);
        return probeNativeTransferCapabilities();
    }

    Bundle listTransferableTasks(List<MiracastPlatform.Screen> current) {
        topologyRegistry.updateWithDiff(current, recoveryFsm.sourceDisplayId(), recoveryFsm.intendedTargetDisplayId());
        return NativeTaskTransfer.listActiveTasksAndDesksBundle(topologyRegistry, deskResolver);
    }

    String testNativeTaskTransfer(int taskId, int targetDisplayId, String methodKey,
                                  List<MiracastPlatform.Screen> current) {
        return testExactDeskTransfer(taskId, targetDisplayId, -1, current);
    }

    String testExactDeskTransfer(int taskId, int targetDisplayId, int targetDeskId,
                                 List<MiracastPlatform.Screen> current) {
        topologyRegistry.updateWithDiff(current, recoveryFsm.sourceDisplayId(), recoveryFsm.intendedTargetDisplayId());
        return NativeTaskTransfer.executeMoveTaskToDesk(
                taskId, targetDisplayId, targetDeskId,
                topologyRegistry, deskResolver, edgeSnapDiag, recoveryFsm, true).report();
    }

    private boolean updatePhoneTopology(List<MiracastPlatform.Screen> current) {
        syncRecoveryDisplaySet(current);
        Boolean next = topologyProbe.inTopology(current, Display.DEFAULT_DISPLAY);
        Boolean prev = phoneInTopology;
        if (next == null) return false;
        phoneInTopology = next;
        if (!next.equals(prev)) {
            var currentSession = session;
            if (currentSession != null) {
                currentSession.cancelPendingReset("phone_topology_" + next);
            }
            boolean refreshed = false;
            if (mode.edgeTriggered) {
                refreshEdgeGeometry(current);
                refreshed = true;
            }
            tracker.appendNote("PHONE_TOPOLOGY -> " + next
                    + " (effectiveTarget=" + effectiveResetTarget(next, resetTarget).label
                    + ", effectiveDelay=" + effectiveResetDelayMs(next, resetTarget, resetDelayMs) + "ms)");
            Log.i(TAG, "Phone pointer topology changed: " + next);
            return refreshed;
        }
        return false;
    }

    private void refreshEdgeGeometry(List<MiracastPlatform.Screen> current) {
        var tiles = topologyTilesProbe.tiles(current);
        boolean includePhone = Boolean.TRUE.equals(phoneInTopology);
        cachedDexTiles = tiles;
        cachedSharedEdges = EdgeTriggerGeometry.sharedDexEdges(
                tiles, EdgeTriggerGeometry.EDGE_TOUCH_TOLERANCE_DP, includePhone);
        if (cursorReader == null) {
            int testId = tiles.stream().filter(t -> t.eligibleForEdge(includePhone))
                    .map(EdgeTriggerGeometry.DexTile::id).findFirst().orElse(Display.DEFAULT_DISPLAY);
            var reader = CursorPositionReader.probe(testId);
            cursorReader = reader;
            cursorApiStatus = reader.status();
            cursorMethods = reader.discoveredMethods();
            tracker.appendNote("CURSOR_API -> " + cursorApiStatus
                    + (cursorMethods.isEmpty() ? "" : " methods=[" + cursorMethods + "]"));
        }
    }

    private void observePhonePowerStatePassive(List<MiracastPlatform.Screen> current) {
        var d0 = LegacyResetExperiment.findPhysicalDisplay0(current);
        if (d0 == null) {
            lastKnownPhonePowerState = -1;
            return;
        }
        int prevState = lastKnownPhonePowerState;
        lastKnownPhonePowerState = d0.state();
        phonePowerAfterLastReset = LegacyResetExperiment.displayStateName(d0.state());
        if ((prevState == Display.STATE_OFF || prevState == Display.STATE_DOZE || prevState == Display.STATE_DOZE_SUSPEND)
                && d0.state() == Display.STATE_ON) {
            long wakeNow = SystemClock.elapsedRealtime();
            phoneScreenWakeObserved = true;
            phoneWakeTransitionAtMs = wakeNow;
            long sinceReset = lastResetElapsedMs > 0L ? (wakeNow - lastResetElapsedMs) : -1L;
            if (sinceReset >= 0L && sinceReset <= 3_000L) {
                phoneWakeCorrelation = "NEAR_RESET";
                phoneWakeCauseConfidence = "MEDIUM";
            } else if (sinceReset > 5_000L) {
                phoneWakeCorrelation = "UNRELATED_MANUAL_INTERACTION";
                phoneWakeCauseConfidence = "LOW";
            } else {
                phoneWakeCorrelation = "UNKNOWN";
                phoneWakeCauseConfidence = "LOW";
            }
            tracker.appendNote("PHONE_WAKE_OBSERVED -> d0 transitioned " + prevState
                    + " -> ON corr=" + phoneWakeCorrelation
                    + (sinceReset >= 0L ? " sinceResetMs=" + sinceReset : ""));
        } else if (!phoneScreenWakeObserved && d0.state() == Display.STATE_ON
                && "ON".equals(phonePowerBeforeLastReset)) {
            phoneWakeCorrelation = "ALREADY_AWAKE";
            phoneWakeCauseConfidence = "NONE";
        }
    }

    private void tick() {
        if (closed) return;
        try {
            loadJournal();
            loadPreference();
            loadResetPolicy();
            var current = screens.get();
            boolean edgesRefreshed = updatePhoneTopology(current);
            if (Boolean.TRUE.equals(phonePointerSettingEnabled)) {
                if (preferredEnabled || requested) {
                    enforcePhonePointerMutualExclusion();
                }
            }
            boolean available = supported() && dualDisplays(current);
            if (!requested) {
                if (deferredTeardownForActiveDrag && hasActiveNativeDrag()) {
                    return;
                }
                deferredTeardownForActiveDrag = false;
                if (pending || routeOwned || virtualDisplayOwned || isolatedDisplay != null || !owned.isEmpty()) {
                    long now = SystemClock.elapsedRealtime();
                    if (cleanupBackoffUntil == 0 || now >= cleanupBackoffUntil) {
                        cleanup();
                    }
                    return;
                }
                if (!available) {
                    autoStartSuppressed = false;
                    return;
                }
                if (preferredEnabled
                        && !pausedForPackageChange
                        && !autoStartSuppressed
                        && Boolean.FALSE.equals(phonePointerSettingEnabled)
                        && Boolean.FALSE.equals(phoneInTopology)) {
                    activateEdgeAssist();
                    requested = true;
                } else {
                    return;
                }
            }
            displayRecheck = false;
            if (!available || pausedForPackageChange) {
                if (!available) {
                    autoStartSuppressed = false;
                }
                requested = false;
                if (hasActiveNativeDrag() && session != null) {
                    deferredTeardownForActiveDrag = true;
                    active = false;
                } else {
                    cleanup();
                }
                return;
            }
            // DEV12 always uses edge-triggered reset (immediate reset retired).
            if (mode != Mode.EDGE_TRIGGERED && !hasActiveNativeDrag()) {
                mode = Mode.EDGE_TRIGGERED;
                lastScan = 0;
            }
            Mode activeMode = mode;
            if (activeMode.edgeTriggered && !edgesRefreshed) {
                refreshEdgeGeometry(current);
            }
            boolean hasResetTarget = false;
            if (activeMode.usesReset) {
                var pCfg = policyConfig;
                Boolean phonePtr = phonePointerSettingEnabled;
                long topoGen = topologyRegistry.generation();
                boolean needIndependent = !pCfg.forceDev2Baseline() && Boolean.TRUE.equals(phonePtr);

                // Validate or acquire Independent Reset Display ONLY when Phone Pointer is ON and no drag is active.
                if (needIndependent) {
                    if (independentDisplayState.usable()) {
                        boolean stillValid = verifyActiveIndependentStillValid(current, topoGen);
                        if (!stillValid) {
                            if (hasActiveNativeDrag()) {
                                routeChangeDeferred = true;
                            } else {
                                invalidateIndependentDisplay("topology_or_display_changed");
                            }
                        }
                    }
                    if (!independentDisplayState.usable() && lastIndependentAttemptTopoGen != topoGen) {
                        if (hasActiveNativeDrag()) {
                            routeChangeDeferred = true;
                        } else {
                            lastIndependentAttemptTopoGen = topoGen;
                            independentDisplayState = acquireAndVerifyIndependentResetDisplay(current, topoGen);
                            if (independentDisplayState.usable()) {
                                lastIndependentVerifiedTopoGen = topoGen;
                            }
                        }
                    }
                } else {
                    // Phone Pointer OFF, unknown, or developer DEV2 override: release dedicated virtual display when idle.
                    if (isolatedDisplay != null || virtualDisplayOwned || independentDisplayState.usable()) {
                        if (hasActiveNativeDrag()) {
                            routeChangeDeferred = true;
                        } else {
                            releaseIndependentAndResetState();
                        }
                    } else {
                        independentDisplayState = ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED;
                    }
                }

                var decision = ResetRoutePolicy.select(pCfg, phonePtr, phoneInTopology, current, independentDisplayState);
                lastRouteDecision = decision;

                if (decision.usesDisplay0() || decision.usesIndependentDisplay()) {
                    observePhonePowerStatePassive(current);
                } else {
                    lastKnownPhonePowerState = -1;
                }

                if (!decision.routeVerified() || decision.uniqueId().isEmpty()) {
                    if (session != null && !hasActiveNativeDrag()) {
                        stopInput();
                    }
                    if (routeOwned && !hasActiveNativeDrag()) {
                        inputAssociation(null);
                        routeOwned = false;
                        routeTarget = "";
                        save();
                    }
                    lastResetSkipReason = decision.failureReason().isEmpty()
                            ? "no_valid_reset_display"
                            : decision.failureReason();
                    tracker.appendNote("SKIP_RESET -> " + lastResetSkipReason);
                } else {
                    hasResetTarget = true;
                    String desiredUniqueId = decision.uniqueId();
                    ResetTarget desiredTarget = decision.usesDisplay0()
                            ? ResetTarget.PHONE
                            : (decision.usesIndependentDisplay() ? ResetTarget.ISOLATED_VIRTUAL : ResetTarget.EXTERNAL);

                    if (session != null && !desiredUniqueId.equals(routeTarget)) {
                        if (hasActiveNativeDrag()) {
                            // Never recreate, reassociate, or destroy reset mouse/display during an active WM Shell drag!
                            routeChangeDeferred = true;
                        } else {
                            routeChangeDeferred = false;
                            stopInput();
                            if (routeOwned) {
                                inputAssociation(null);
                                routeOwned = false;
                                routeTarget = "";
                                save();
                            }
                            if (!decision.usesIndependentDisplay() && (isolatedDisplay != null || virtualDisplayOwned)) {
                                releaseVirtualDisplay();
                                save();
                                resetIsolationDiagnostics("not_checked");
                            }
                            tracker.appendNote("REBIND_ROUTE -> " + decision.routeKind().label
                                    + " (" + routeTargetLabel(current, desiredUniqueId) + ")");
                        }
                    } else if (!hasActiveNativeDrag()) {
                        routeChangeDeferred = false;
                    }

                    if (session != null && !session.alive()) {
                        long now = SystemClock.elapsedRealtime();
                        boolean canRestart = session.aliveMouse()
                                && (lastSessionRestart == 0 || now - lastSessionRestart >= SESSION_RESTART_COOLDOWN_MS);
                        stopInput();
                        if (!canRestart) {
                            throw new IOException("Drag input helper exited");
                        }
                        lastSessionRestart = now;
                        Log.w(TAG, "Drag logcat watcher exited; restarting helper once");
                    }

                    if (session == null) {
                        if (activeMode.usesCompat) {
                            compatState();
                        }
                        if (!requested) { cleanup(); return; }
                        if (mode.usesReset) {
                            if (decision.usesIndependentDisplay()) {
                                boolean rebound = restartSessionOnVerifiedIndependent(current, decision.independentState());
                                if (!rebound) {
                                    // Independent display lost verification on restart -> fail closed to DEV2 fallback.
                                    invalidateIndependentDisplay("independent_rebind_failed");
                                    var fallback = ResetRoutePolicy.select(
                                            pCfg, phonePtr, phoneInTopology, current, independentDisplayState);
                                    lastRouteDecision = fallback;
                                    if (fallback.routeVerified() && !fallback.uniqueId().isEmpty()) {
                                        startInput(current, ResetTarget.EXTERNAL, fallback.uniqueId());
                                    }
                                }
                            } else {
                                startInput(current, desiredTarget, desiredUniqueId);
                            }
                        }
                    }
                }
            } else {
                if (session != null) {
                    stopInput();
                }
                if (routeOwned) {
                    inputAssociation(null);
                    routeOwned = false;
                    routeTarget = "";
                    save();
                }
                if (isolatedDisplay != null || virtualDisplayOwned) {
                    releaseVirtualDisplay();
                    save();
                    resetIsolationDiagnostics("not_checked");
                }
            }
            if (!requested) { cleanup(); return; }
            activeMode = mode;
            boolean hasExternalTarget = hasResetTarget;
            if (activeMode.usesCompat) {
                if (lastScan == 0 || SystemClock.elapsedRealtime() - lastScan >= RESCAN_MS) {
                    busy = true;
                    try {
                        applyCompat();
                    } finally {
                        busy = false;
                    }
                    if (!requested) { cleanup(); return; }
                    if (mode.usesCompat) {
                        lastScan = SystemClock.elapsedRealtime();
                    }
                }
            } else if (!owned.isEmpty() || applied != 0 || existing != 0 || failed != 0) {
                busy = true;
                try {
                    if (!owned.isEmpty()) {
                        restoreCompat();
                        save();
                    }
                    applied = 0;
                    existing = 0;
                    failed = 0;
                    attempted.clear();
                    lastScan = 0;
                } finally {
                    busy = false;
                }
            } else {
                busy = false;
            }
            activeMode = mode;
            boolean resetReady = !activeMode.usesReset || !hasExternalTarget || (session != null && session.alive());
            boolean compatReady = !activeMode.usesCompat || lastScan > 0;
            active = requested && resetReady && compatReady;
            if (active) {
                error = "";
                lastLoggedError = "";
            }
        } catch (IsolationFailedException iso) {
            autoStartSuppressed = true;
            failIsolation(iso.getMessage() == null ? iso.toString() : iso.getMessage());
        } catch (DragCancelledException cancelled) {
            requested = false;
            active = false;
            busy = false;
            pending = true;
            stopInput();
            try { cleanup(); } catch (Exception | LinkageError ex) { recordError(ex); }
        } catch (Exception | LinkageError ex) {
            boolean shouldReport = requested || !owned.isEmpty() || routeOwned || virtualDisplayOwned;
            autoStartSuppressed = true;
            requested = false;
            active = false;
            busy = false;
            pending = true;
            cleanupBackoffUntil = SystemClock.elapsedRealtime() + CLEANUP_RETRY_BACKOFF_MS;
            stopInput();
            if (shouldReport) {
                recordError(ex);
            }
        }
    }

    private static String displaySummary(List<MiracastPlatform.Screen> screens, Boolean phoneInTopology) {
        int wired = 0;
        int wifi = 0;
        if (screens != null) {
            for (MiracastPlatform.Screen s : screens) {
                if (!isRealExternalDisplay(s)) continue;
                if (s.type() == MiracastPlatform.TYPE_WIRED) wired++;
                else if (s.type() == MiracastPlatform.TYPE_WIFI) wifi++;
            }
        }
        int participating = participatingDisplayCount(screens, phoneInTopology);
        String phoneLabel = phoneInTopology == null ? "unknown" : Boolean.toString(phoneInTopology);
        return "participating=" + participating + ", wired=" + wired + ", wifi=" + wifi + ", phoneInTopo=" + phoneLabel;
    }

    private void recordError(Throwable ex) {
        String message = ex.toString();
        error = message;
        lastDragError = message;
        lastDragErrorAtMs = System.currentTimeMillis();
        if (!message.equals(lastLoggedError)) {
            lastLoggedError = message;
            Log.w(TAG, "Window drag assist: " + message);
        }
    }

    private static final class DragCancelledException extends IOException {
        DragCancelledException(String message) { super(message); }
    }

    private static final class IsolationFailedException extends IOException {
        IsolationFailedException(String message) { super(message); }
    }

    private void loadJournal() throws Exception {
        if (loaded) return;
        journal = new AtomicFile(new File(WirelessDisplaySetting.storageDirectory(packageName), "window-drag.json"));
        boolean exists = PointerLayoutStore.atomicFilePresent(journal.getBaseFile());
        try {
            var saved = new JSONObject(new String(journal.readFully(), StandardCharsets.UTF_8));
            if (saved.getInt("schema") != 1) throw new IOException("Unknown drag recovery journal");
            var pkgs = saved.getJSONArray("packages");
            if (pkgs.length() > LIMIT) throw new IOException("Drag recovery journal too large");
            var recovered = new LinkedHashSet<String>();
            for (int i = 0; i < pkgs.length(); i++) {
                String pkg = pkgs.getString(i);
                if (!DragCompatState.eligible(pkg) || !recovered.add(pkg)) throw new IOException("Invalid drag recovery package");
            }
            owned.addAll(recovered);
            routeOwned = saved.getBoolean("route");
            virtualDisplayOwned = saved.optBoolean("virtualDisplay", false);
            virtualDisplayUniqueId = saved.optString("virtualUniqueId", "");
            if (saved.has("mode") && !saved.isNull("mode")) {
                int savedMode = saved.getInt("mode");
                if (savedMode >= MODE_FULL && savedMode <= MODE_EDGE_TRIGGERED) {
                    mode = Mode.fromCode(savedMode);
                }
            }
            exists = true;
        } catch (java.io.FileNotFoundException missing) {
            if (exists || PointerLayoutStore.atomicFilePresent(journal.getBaseFile())) throw missing;
        }
        loaded = true;
        pending = requested || routeOwned || virtualDisplayOwned || !owned.isEmpty() || exists;
    }

    private void save() throws Exception {
        var root = new JSONObject();
        root.put("schema", 1);
        root.put("mode", Mode.EDGE_TRIGGERED.code);
        root.put("route", routeOwned);
        root.put("virtualDisplay", virtualDisplayOwned);
        if (!virtualDisplayUniqueId.isEmpty()) {
            root.put("virtualUniqueId", virtualDisplayUniqueId);
        }
        root.put("packages", new JSONArray(owned));
        var file = journal.startWrite();
        try {
            file.write(root.toString().getBytes(StandardCharsets.UTF_8));
            journal.finishWrite(file);
        } catch (Exception ex) {
            journal.failWrite(file);
            throw ex;
        }
        pending = true;
    }

    private static final Pattern PREF_SCHEMA_1 = Pattern.compile("\"schema\"\\s*:\\s*1(?=\\s*[,}])");
    private static final Pattern PREF_ENABLED_FALSE = Pattern.compile("\"enabled\"\\s*:\\s*false(?=\\s*[,}])");
    private static final Pattern PREF_EDGE_THRESHOLD = Pattern.compile("\"edgeThresholdDp\"\\s*:\\s*(\\d+)(?=\\s*[,}])");
    private static final Pattern PREF_RESET_DELAY = Pattern.compile("\"resetDelayMs\"\\s*:\\s*(\\d+)(?=\\s*[,}])");

    static boolean parsePreference(String raw) {
        if (raw == null || raw.trim().isEmpty()) return true;
        if (!PREF_SCHEMA_1.matcher(raw).find()) return true;
        return !PREF_ENABLED_FALSE.matcher(raw).find();
    }

    static int parseEdgeThresholdDp(String raw) {
        // Fixed to 2dp (DEV 13 tested baseline).
        return EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP;
    }

    static int parseResetDelayMs(String raw) {
        if (raw == null || raw.trim().isEmpty()) return 0;
        if (!PREF_SCHEMA_1.matcher(raw).find()) return 0;
        Matcher m = PREF_RESET_DELAY.matcher(raw);
        if (!m.find()) return 0;
        try {
            int val = Integer.parseInt(m.group(1));
            return validResetDelayMs(val) ? val : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static String formatPreference(boolean enabled) {
        return "{\"schema\":1,\"enabled\":" + enabled + "}";
    }

    static String formatPreference(boolean enabled, int thresholdDp) {
        return formatPreference(enabled);
    }

    static String formatPreferenceWithDelay(boolean enabled, int delayMs) {
        int safeDelay = validResetDelayMs(delayMs) ? delayMs : 0;
        return "{\"schema\":1,\"enabled\":" + enabled + ",\"resetDelayMs\":" + safeDelay + "}";
    }

    private void loadPreference() {
        if (preferenceLoaded) return;
        try {
            if (prefFile == null) {
                prefFile = new AtomicFile(new File(WirelessDisplaySetting.storageDirectory(packageName), "window-drag-pref.json"));
            }
            boolean exists = PointerLayoutStore.atomicFilePresent(prefFile.getBaseFile());
            if (!exists) {
                preferredEnabled = true;
                resetDelayMs = 0;
            } else {
                String raw = new String(prefFile.readFully(), StandardCharsets.UTF_8);
                preferredEnabled = parsePreference(raw);
                resetDelayMs = parseResetDelayMs(raw);
            }
        } catch (java.io.FileNotFoundException missing) {
            preferredEnabled = true;
            resetDelayMs = 0;
        } catch (Exception ex) {
            Log.w(TAG, "Unable to read window drag preference; defaulting ON", ex);
            preferredEnabled = true;
            resetDelayMs = 0;
        }
        edgeThresholdDp = EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP;
        edgeTracker.setThresholdDp(edgeThresholdDp);
        preferenceLoaded = true;
    }

    private void savePreferenceSafe(boolean enabled, int thresholdDp) {
        savePreferenceSafe(enabled, thresholdDp, resetDelayMs);
    }

    private void savePreferenceSafe(boolean enabled, int thresholdDp, int delayMs) {
        try {
            if (prefFile == null) {
                prefFile = new AtomicFile(new File(WirelessDisplaySetting.storageDirectory(packageName), "window-drag-pref.json"));
            }
            byte[] data = formatPreferenceWithDelay(enabled, delayMs).getBytes(StandardCharsets.UTF_8);
            var stream = prefFile.startWrite();
            try {
                stream.write(data);
                prefFile.finishWrite(stream);
            } catch (Exception ex) {
                prefFile.failWrite(stream);
                throw ex;
            }
            preferenceLoaded = true;
        } catch (Exception ex) {
            Log.w(TAG, "Unable to persist window drag preference", ex);
        }
    }

    private static DragCompatState compatState() throws Exception {
        return DragCompatState.parse(command(8, "/system/bin/dumpsys", "platform_compat"));
    }

    private void applyCompat() throws Exception {
        String user = command(4, "/system/bin/am", "get-current-user").trim();
        if (!user.matches("[0-9]{1,6}")) throw new IOException("Unable to determine Android user");
        var candidates = DragCompatState.packages(
                command(8, "/system/bin/pm", "list", "packages", "-3", "--user", user),
                command(8, "/system/bin/cmd", "package", "query-activities", "--components", "--user", user,
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER"),
                command(8, "/system/bin/pm", "list", "packages", "--user", user));
        if (candidates.isEmpty() || candidates.size() > LIMIT) throw new IOException("Invalid application list");
        var before = compatState();
        for (String pkg : candidates) {
            if (!requested || closed || !mode.usesCompat) break;
            if (displayRecheck) {
                displayRecheck = false;
                var currentScreens = screens.get();
                updatePhoneTopology(currentScreens);
                if (!hasMultipleParticipatingDisplays(currentScreens, phoneInTopology)) {
                    requested = false;
                    break;
                }
            }
            if (before.enabled(pkg)) continue;
            if (before.hasOverride(pkg) || !attempted.add(pkg)) continue; // Preserve all existing overrides, even false/ranged.
            if (owned.size() >= LIMIT) throw new IOException("Too many owned overrides");
            // Persist intent before each mutation so process death can be recovered.
            owned.add(pkg);
            try { save(); } catch (Exception ex) { owned.remove(pkg); throw ex; }
            try {
                command(5, "/system/bin/am", "compat", "enable", "--no-kill", DragCompatState.CHANGE, pkg);
            } catch (Exception ex) {
                // A failed command might still have applied an override. Keep the journal and verify below.
                Log.w(TAG, "Compat enable rejected for " + pkg, ex);
            }
        }
        var after = compatState();
        int ok = 0, misses = 0, available = 0;
        for (String pkg : candidates) {
            if (after.enabled(pkg)) { available++; if (owned.contains(pkg)) ok++; }
            else misses++;
        }
        applied = ok; existing = available - ok; failed = misses;
        // Retire attempted entries with no raw override (no mutation was applied).
        if (owned.removeIf(pkg -> !after.hasOverride(pkg))) save();
    }

    private void restoreCompat() throws Exception {
        if (owned.isEmpty()) return;
        var before = compatState();
        for (String pkg : List.copyOf(owned)) {
            if (closed) return;
            if (!before.isOwnedValue(pkg)) continue; // Do not overwrite an externally changed value.
            try {
                command(5, "/system/bin/am", "compat", "reset", "--no-kill", DragCompatState.CHANGE, pkg);
            } catch (Exception ex) { Log.w(TAG, "Compat restore rejected for " + pkg, ex); }
        }
        var after = compatState();
        owned.removeIf(pkg -> !after.isOwnedValue(pkg));
        save();
        if (!owned.isEmpty()) throw new IOException("Some Fluid Resizing overrides still need recovery: " + owned.size());
    }

    private void cleanup() throws Exception {
        busy = true;
        active = false;
        stopInput();
        try {
            if (routeOwned) {
                inputAssociation(null);
                routeOwned = false;
                routeTarget = "";
                save();
            }
            if (isolatedDisplay != null || virtualDisplayOwned) {
                releaseVirtualDisplay();
                save();
            }
            independentDisplayState = ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED;
            lastIndependentAttemptTopoGen = Long.MIN_VALUE;
            lastIndependentVerifiedTopoGen = Long.MIN_VALUE;
            routeChangeDeferred = false;
            resetIsolationDiagnostics("not_checked");
            if (!owned.isEmpty()) {
                restoreCompat();
            }
            journal.delete();
            if (PointerLayoutStore.atomicFilePresent(journal.getBaseFile())) {
                throw new IOException("Drag journal cleanup failed");
            }
            pending = false;
            attempted.clear();
            applied = 0;
            existing = 0;
            failed = 0;
            lastScan = 0;
            cleanupBackoffUntil = 0;
            lastSessionRestart = 0;
            error = "";
            lastLoggedError = "";
            cleanupStatus = "clean";
        } finally {
            busy = false;
        }
    }

    private void resetIsolationDiagnostics(String status) {
        isolatedDisplayId = -1;
        isolatedDisplayPrivate = false;
        inputViewportStatus = status;
        virtualInTopologyStatus = status;
        mouseActualTarget = status;
        isolationStatus = status;
    }

    private void releaseVirtualDisplay() {
        IsolatedResetDisplay old = isolatedDisplay;
        isolatedDisplay = null;
        isolatedDisplayId = -1;
        isolatedDisplayPrivate = false;
        virtualDisplayOwned = false;
        virtualDisplayUniqueId = "";
        if (old != null) {
            cleanupStatus = old.closeWithStatus();
        } else {
            cleanupStatus = "clean";
        }
    }

    private boolean verifyActiveIndependentStillValid(List<MiracastPlatform.Screen> current, long topoGen) {
        var ind = independentDisplayState;
        if (!ind.usable()) return false;
        if (ind.type() == ResetRoutePolicy.IndependentDisplayType.DEDICATED_VIRTUAL) {
            var vd = isolatedDisplay;
            if (vd == null || vd.isClosed() || vd.displayId() != ind.displayId()) {
                return false;
            }
        }
        if (topoGen != lastIndependentVerifiedTopoGen) {
            Boolean inTopo = topologyProbe.inTopology(current, ind.displayId());
            virtualInTopologyStatus = inTopo == null ? "unknown" : Boolean.toString(inTopo);
            if (!Boolean.FALSE.equals(inTopo)) {
                return false;
            }
            lastIndependentVerifiedTopoGen = topoGen;
        }
        return true;
    }

    private void invalidateIndependentDisplay(String reason) throws Exception {
        stopInput();
        if (routeOwned) {
            inputAssociation(null);
            routeOwned = false;
            routeTarget = "";
            save();
        }
        if (isolatedDisplay != null || virtualDisplayOwned) {
            releaseVirtualDisplay();
            save();
        }
        independentDisplayState = ResetRoutePolicy.IndependentDisplayState.unavailable(reason);
        lastIndependentVerifiedTopoGen = Long.MIN_VALUE;
        resetIsolationDiagnostics("invalidated:" + reason);
    }

    private void releaseIndependentAndResetState() throws Exception {
        stopInput();
        if (routeOwned) {
            inputAssociation(null);
            routeOwned = false;
            routeTarget = "";
            save();
        }
        if (isolatedDisplay != null || virtualDisplayOwned) {
            releaseVirtualDisplay();
            save();
        }
        independentDisplayState = ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED;
        lastIndependentAttemptTopoGen = Long.MIN_VALUE;
        lastIndependentVerifiedTopoGen = Long.MIN_VALUE;
        resetIsolationDiagnostics("not_checked");
    }

    private String safeReadCommand(int seconds, String... args) {
        try {
            return command(seconds, args);
        } catch (Exception ex) {
            return "";
        }
    }

    /**
     * Acquires and independently verifies an Independent Reset Display when Phone Pointer is ON:
     * Phase A (existing safe non-participating logical display) first, then Phase B (dedicated
     * 64x64 private {@code DexAdvanced Reset Display}). On any failure, cleans up deterministically
     * and returns an unavailable/unverified state so {@link ResetRoutePolicy} falls back safely to
     * the protected DEV2 external route without disabling Window Drag Assist or changing Phone Pointer.
     */
    private ResetRoutePolicy.IndependentDisplayState acquireAndVerifyIndependentResetDisplay(
            List<MiracastPlatform.Screen> current,
            long topoGen
    ) throws Exception {
        if (!requested || closed) throw new DragCancelledException("Drag helper cancelled");

        // Ensure any stale input session or virtual display is cleaned up before acquiring.
        stopInput();
        if (routeOwned) {
            inputAssociation(null);
            routeOwned = false;
            routeTarget = "";
            save();
        }
        if (isolatedDisplay != null || virtualDisplayOwned) {
            releaseVirtualDisplay();
            save();
        }

        // Phase A: Read-only discovery of existing non-participating logical displays (never hardcodes IDs).
        String dumpsysDisplay = safeReadCommand(5, "/system/bin/dumpsys", "display");
        String dumpsysInputPre = safeReadCommand(5, "/system/bin/dumpsys", "input");
        String dumpsysWindow = safeReadCommand(4, "/system/bin/dumpsys", "window", "displays");
        String dumpsysActivity = safeReadCommand(4, "/system/bin/dumpsys", "activity", "displays");

        var logicalDisplays = IndependentResetDisplayResolver.parseDumpsysDisplay(dumpsysDisplay);
        var windowMeta = IndependentResetDisplayResolver.parseWindowDisplays(dumpsysWindow, dumpsysActivity);
        var discovery = IndependentResetDisplayResolver.evaluateExistingDisplays(
                logicalDisplays, current, dumpsysInputPre, windowMeta, topologyProbe, packageName);
        lastPhaseADiscoverySummary = discovery.summary();
        tracker.appendNote("PHASE_A_DISCOVERY -> " + compactDetail(lastPhaseADiscoverySummary));

        if (discovery.hasCandidate()) {
            var cand = discovery.selected();
            var verifiedA = bindAndVerifyIndependentTarget(
                    current,
                    ResetRoutePolicy.IndependentDisplayType.EXISTING_LOGICAL,
                    cand.displayId(),
                    cand.uniqueId(),
                    false,
                    false,
                    "VIRTUAL".equalsIgnoreCase(cand.typeName()));
            if (verifiedA.usable()) {
                return verifiedA;
            }
            tracker.appendNote("PHASE_A_VERIFY_FAILED -> d" + cand.displayId() + " reason=" + verifiedA.failureReason());
            cleanupFailedIndependentAttempt();
        }

        // Phase B: Dedicated app/shell-owned minimal private VirtualDisplay ("DexAdvanced Reset Display").
        if (context == null) {
            isolationStatus = "UNAVAILABLE:context_unavailable";
            return ResetRoutePolicy.IndependentDisplayState.unavailable("context_unavailable");
        }
        virtualDisplayOwned = true;
        save();
        IsolatedResetDisplay created;
        try {
            created = new IsolatedResetDisplay(context);
        } catch (Exception | LinkageError ex) {
            virtualDisplayOwned = false;
            save();
            String reason = "virtual_display_create_failed:" + ex.getClass().getSimpleName()
                    + (ex.getMessage() != null ? ":" + compactDetail(ex.getMessage()) : "");
            isolationStatus = "UNAVAILABLE:" + reason;
            tracker.appendNote("PHASE_B_CREATE_FAILED -> " + reason);
            return ResetRoutePolicy.IndependentDisplayState.unavailable(reason);
        }
        isolatedDisplay = created;
        var meta = created.metadata();
        isolatedDisplayId = meta.displayId();
        isolatedDisplayPrivate = meta.isPrivate();
        virtualDisplayUniqueId = meta.uniqueId();
        save();
        tracker.appendNote("VDISP_CREATED -> id=" + meta.displayId() + " private=" + meta.isPrivate()
                + " virtual=" + meta.isVirtual() + " uniqueId=" + meta.uniqueId());

        var verifiedB = bindAndVerifyIndependentTarget(
                current,
                ResetRoutePolicy.IndependentDisplayType.DEDICATED_VIRTUAL,
                meta.displayId(),
                meta.uniqueId(),
                true,
                meta.isPrivate(),
                meta.isVirtual());
        if (verifiedB.usable()) {
            return verifiedB;
        }
        tracker.appendNote("PHASE_B_VERIFY_FAILED -> " + verifiedB.failureReason());
        cleanupFailedIndependentAttempt();
        return verifiedB;
    }

    private ResetRoutePolicy.IndependentDisplayState bindAndVerifyIndependentTarget(
            List<MiracastPlatform.Screen> current,
            ResetRoutePolicy.IndependentDisplayType type,
            int displayId,
            String uniqueId,
            boolean ownedVirtual,
            boolean isPrivate,
            boolean isVirtual
    ) throws Exception {
        if (displayId <= Display.DEFAULT_DISPLAY || uniqueId == null || uniqueId.isEmpty()) {
            isolationStatus = "UNVERIFIED:invalid_display_identity";
            return ResetRoutePolicy.IndependentDisplayState.unverified(
                    type, displayId, uniqueId, ownedVirtual, null, "invalid_display_identity");
        }
        if (ownedVirtual && (!isPrivate || !isVirtual)) {
            String reason = "virtual_display_not_private_virtual:private=" + isPrivate + ",virtual=" + isVirtual;
            isolationStatus = "UNVERIFIED:" + reason;
            return ResetRoutePolicy.IndependentDisplayState.unverified(
                    type, displayId, uniqueId, true, null, reason);
        }
        Boolean inTopo = topologyProbe.inTopology(current, displayId);
        virtualInTopologyStatus = inTopo == null ? "unknown" : Boolean.toString(inTopo);
        if (!Boolean.FALSE.equals(inTopo)) {
            String reason = "independent_display_in_topology:" + virtualInTopologyStatus;
            isolationStatus = "UNVERIFIED:" + reason;
            return ResetRoutePolicy.IndependentDisplayState.unverified(
                    type, displayId, uniqueId, ownedVirtual, inTopo, reason);
        }

        // Write-ahead journal before binding private uinput port to the independent display.
        routeOwned = true;
        routeTarget = uniqueId;
        boundRouteDisplayId = displayId;
        save();
        inputAssociation(uniqueId);
        tracker.appendNote("START_INPUT -> target=" + type.label + " (d" + displayId + ":" + routeTargetLabel(uniqueId) + ")");
        var started = new Session();
        session = started;
        try {
            started.start();
        } catch (Exception ex) {
            stopInput();
            String reason = "uinput_start_failed:" + ex.getClass().getSimpleName();
            isolationStatus = "UNVERIFIED:" + reason;
            return ResetRoutePolicy.IndependentDisplayState.unverified(
                    type, displayId, uniqueId, ownedVirtual, inTopo, reason);
        }

        IsolationVerdict verdict = new IsolationVerdict(false, "unverified");
        for (int attempt = 0; attempt < 6; attempt++) {
            if (!requested || closed) throw new DragCancelledException("Drag helper cancelled");
            String dump;
            try {
                dump = command(5, "/system/bin/dumpsys", "input");
            } catch (Exception ex) {
                verdict = new IsolationVerdict(false, "dumpsys_input_failed:" + ex.getClass().getSimpleName());
                break;
            }
            ViewportCheck viewport = parseInputViewport(dump, displayId, uniqueId);
            MouseBindingCheck binding = parseResetMouseBinding(dump, DEVICE, PORT);
            inputViewportStatus = viewport.found()
                    ? (viewport.active() ? "true:" + viewport.summary() : "inactive:" + viewport.summary())
                    : "false";
            mouseActualTarget = binding.found() ? binding.rawSummary() : "device_not_found";
            verdict = evaluateIndependentDisplay(
                    displayId, uniqueId, ownedVirtual, isPrivate, isVirtual, inTopo, viewport, binding);
            if (verdict.verified()) break;
            SystemClock.sleep(200);
        }
        if (!verdict.verified()) {
            isolationStatus = "UNVERIFIED:" + verdict.reason();
            return ResetRoutePolicy.IndependentDisplayState.unverified(
                    type, displayId, uniqueId, ownedVirtual, inTopo, verdict.reason());
        }
        isolationStatus = "VERIFIED";
        tracker.appendNote("INDEPENDENT_VERIFIED -> type=" + type.label + " d" + displayId + " viewport=" + inputViewportStatus);
        return ResetRoutePolicy.IndependentDisplayState.verified(type, displayId, uniqueId, ownedVirtual);
    }

    private boolean restartSessionOnVerifiedIndependent(
            List<MiracastPlatform.Screen> current,
            ResetRoutePolicy.IndependentDisplayState ind
    ) throws Exception {
        if (ind == null || !ind.usable()) return false;
        boolean ownedVirtual = ind.type() == ResetRoutePolicy.IndependentDisplayType.DEDICATED_VIRTUAL;
        if (ownedVirtual && (isolatedDisplay == null || isolatedDisplay.isClosed())) {
            return false;
        }
        var verified = bindAndVerifyIndependentTarget(
                current, ind.type(), ind.displayId(), ind.uniqueId(),
                ownedVirtual, ownedVirtual && isolatedDisplayPrivate, ownedVirtual);
        if (verified.usable()) {
            independentDisplayState = verified;
            return true;
        }
        cleanupFailedIndependentAttempt();
        return false;
    }

    private void cleanupFailedIndependentAttempt() {
        stopInput();
        try {
            if (routeOwned) {
                inputAssociation(null);
                routeOwned = false;
                routeTarget = "";
                save();
            }
        } catch (Exception | LinkageError ex) {
            Log.w(TAG, "Cleanup after failed independent route attempt", ex);
        }
        if (isolatedDisplay != null || virtualDisplayOwned) {
            releaseVirtualDisplay();
            try { save(); } catch (Exception | LinkageError ignored) {}
        }
    }

    private void failIsolation(String reason) {
        isolationStatus = "UNVERIFIED:" + reason;
        cleanupFailedIndependentAttempt();
        independentDisplayState = ResetRoutePolicy.IndependentDisplayState.unavailable(reason);
        Log.w(TAG, "Independent reset display fallback to DEV2: " + reason);
    }

    static ViewportCheck parseInputViewport(String dumpsysInput, int displayId, String uniqueId) {
        if (dumpsysInput == null || dumpsysInput.isEmpty()) return new ViewportCheck(false, false, "");
        String displayToken = "displayId=" + displayId;
        Pattern displayIdPattern = Pattern.compile("\\bdisplayId=" + displayId + "\\b");
        boolean inViewports = false;
        for (String raw : dumpsysInput.split("\\R")) {
            String trimmed = raw.trim();
            if (!inViewports) {
                if (trimmed.startsWith("Viewports:")) inViewports = true;
                continue;
            }
            if (!raw.startsWith(" ") && !raw.startsWith("\t") && !trimmed.isEmpty() && trimmed.endsWith(":")) {
                break;
            }
            if (!trimmed.contains("DisplayViewport")) continue;
            boolean uniqueMatch = uniqueId != null && !uniqueId.isEmpty() && trimmed.contains("uniqueId=" + uniqueId);
            boolean idMatch = displayId > Display.DEFAULT_DISPLAY && displayIdPattern.matcher(trimmed).find();
            if (uniqueMatch || idMatch) {
                boolean active = !trimmed.contains("isActive=false");
                return new ViewportCheck(true, active, compactDetail(trimmed));
            }
        }
        return new ViewportCheck(false, false, displayToken + "_missing");
    }

    static MouseBindingCheck parseResetMouseBinding(String dumpsysInput, String deviceName, String port) {
        if (dumpsysInput == null || dumpsysInput.isEmpty()) {
            return new MouseBindingCheck(false, "", "", -1, "", "empty_dump");
        }
        boolean inDevice = false;
        String assocPort = "";
        String assocUnique = "";
        int boundDisplayId = -1;
        String boundUnique = "";
        StringBuilder summary = new StringBuilder();
        Pattern displayIdPattern = Pattern.compile("\\bdisplayId\\s*[=:]\\s*(-?\\d+)");
        Pattern uniquePattern = Pattern.compile("uniqueId\\s*[=:]\\s*([^\\s,}]+)");
        for (String raw : dumpsysInput.split("\\R")) {
            String trimmed = raw.trim();
            if (trimmed.startsWith("Device ") && trimmed.contains(":")) {
                if (inDevice) break;
                if (trimmed.contains(deviceName)) {
                    inDevice = true;
                }
                continue;
            }
            if (!inDevice) continue;
            if (!raw.startsWith(" ") && !raw.startsWith("\t") && !trimmed.isEmpty()) break;
            if (trimmed.contains("Location:") && trimmed.contains(port)) {
                assocPort = port;
            }
            if (trimmed.contains("AssociatedDisplayPort") || trimmed.contains("mAssociatedDisplayPort")) {
                int idx = trimmed.indexOf('=');
                if (idx < 0) idx = trimmed.indexOf(':');
                if (idx >= 0) assocPort = trimmed.substring(idx + 1).trim();
            }
            if (trimmed.contains("AssociatedDisplayUniqueId") || trimmed.contains("mAssociatedDisplayUniqueId")) {
                int idx = trimmed.indexOf('=');
                if (idx < 0) idx = trimmed.indexOf(':');
                if (idx >= 0) assocUnique = trimmed.substring(idx + 1).trim();
            }
            if (trimmed.contains("Viewport") || trimmed.contains("AssociatedDisplay") || trimmed.contains("DisplayId")) {
                Matcher dm = displayIdPattern.matcher(trimmed);
                if (dm.find()) {
                    try { boundDisplayId = Integer.parseInt(dm.group(1)); } catch (NumberFormatException ignored) {}
                }
                Matcher um = uniquePattern.matcher(trimmed);
                if (um.find()) {
                    boundUnique = um.group(1).trim();
                }
                if (summary.length() > 0) summary.append(" | ");
                summary.append(trimmed);
            }
        }
        if (!inDevice) return new MouseBindingCheck(false, "", "", -1, "", "device_not_found");
        String out = summary.length() == 0 ? "found_no_viewport_info" : compactDetail(summary.toString());
        return new MouseBindingCheck(true, assocPort, assocUnique, boundDisplayId, boundUnique, out);
    }

    static IsolationVerdict evaluateIsolation(
            int displayId,
            String uniqueId,
            boolean isPrivate,
            boolean isVirtual,
            Boolean inTopology,
            ViewportCheck viewport,
            MouseBindingCheck binding
    ) {
        if (displayId <= Display.DEFAULT_DISPLAY || uniqueId == null || uniqueId.isEmpty()) {
            return new IsolationVerdict(false, "invalid_virtual_display_identity");
        }
        if (!isPrivate || !isVirtual) {
            return new IsolationVerdict(false, "virtual_display_not_private_virtual");
        }
        if (!Boolean.FALSE.equals(inTopology)) {
            return new IsolationVerdict(false, "virtual_display_in_topology:" + (inTopology == null ? "unknown" : inTopology));
        }
        if (viewport == null || !viewport.found()) {
            return new IsolationVerdict(false, "input_viewport_missing");
        }
        if (!viewport.active()) {
            return new IsolationVerdict(false, "input_viewport_inactive");
        }
        if (binding == null || !binding.found()) {
            return new IsolationVerdict(false, "reset_mouse_missing_in_input_reader");
        }
        if (!binding.matchesDisplay(displayId, uniqueId)) {
            return new IsolationVerdict(false, "reset_mouse_target_mismatch:" + binding.rawSummary());
        }
        return new IsolationVerdict(true, "ok");
    }

    static IsolationVerdict evaluateIndependentDisplay(
            int displayId,
            String uniqueId,
            boolean ownedVirtual,
            boolean isPrivate,
            boolean isVirtual,
            Boolean inTopology,
            ViewportCheck viewport,
            MouseBindingCheck binding
    ) {
        if (ownedVirtual) {
            return evaluateIsolation(displayId, uniqueId, isPrivate, isVirtual, inTopology, viewport, binding);
        }
        if (displayId <= Display.DEFAULT_DISPLAY || uniqueId == null || uniqueId.isEmpty()) {
            return new IsolationVerdict(false, "invalid_independent_display_identity");
        }
        if (!Boolean.FALSE.equals(inTopology)) {
            return new IsolationVerdict(false, "independent_display_in_topology:" + (inTopology == null ? "unknown" : inTopology));
        }
        if (viewport == null || !viewport.found()) {
            return new IsolationVerdict(false, "input_viewport_missing");
        }
        if (!viewport.active()) {
            return new IsolationVerdict(false, "input_viewport_inactive");
        }
        if (binding == null || !binding.found()) {
            return new IsolationVerdict(false, "reset_mouse_missing_in_input_reader");
        }
        if (!binding.matchesDisplay(displayId, uniqueId)) {
            return new IsolationVerdict(false, "reset_mouse_target_mismatch:" + binding.rawSummary());
        }
        return new IsolationVerdict(true, "ok");
    }

    private void startInput(List<MiracastPlatform.Screen> current, ResetTarget target, String targetUniqueId) throws Exception {
        if (!requested || closed) throw new DragCancelledException("Drag helper cancelled");
        boolean display0Allowed = !policyConfig.forceDev2Baseline()
                && target == ResetTarget.PHONE
                && Boolean.FALSE.equals(phonePointerSettingEnabled)
                && Boolean.FALSE.equals(phoneInTopology)
                && targetUniqueId != null && targetUniqueId.startsWith("local:");
        boolean externalAllowed = target == ResetTarget.EXTERNAL
                && targetUniqueId != null && !targetUniqueId.isEmpty()
                && !isDefaultDisplayUniqueId(current, targetUniqueId);
        if (!display0Allowed && !externalAllowed) {
            if (routeOwned) {
                inputAssociation(null);
                routeOwned = false;
                routeTarget = "";
                save();
            }
            lastResetSkipReason = target == ResetTarget.PHONE ? "display0_ineligible" : "invalid_or_phone_target";
            tracker.appendNote("SKIP_RESET -> " + lastResetSkipReason);
            return;
        }
        // Write-ahead journal before binding the private port to the selected display.
        routeOwned = true;
        routeTarget = targetUniqueId;
        boundRouteDisplayId = LegacyResetExperiment.findDisplayIdByUniqueId(current, targetUniqueId);
        save();
        inputAssociation(targetUniqueId);
        tracker.appendNote("START_INPUT -> target=" + target.label + " (" + routeTargetLabel(current, targetUniqueId) + ")"
                + (display0Allowed ? " [DEV11_DISPLAY_0]" : " [DEV2_EXTERNAL]"));
        var started = new Session();
        session = started;
        try {
            started.start();
        } catch (Exception ex) {
            stopInput();
            throw ex;
        }
    }

    private void stopInput() {
        active = false;
        virtualMouseDeviceId = -1;
        boundRouteDisplayId = -1;
        var old = session;
        session = null;
        if (old != null) old.close();
    }

    private static void inputAssociation(String display) throws Exception {
        var manager = Class.forName("android.os.ServiceManager");
        var binder = (IBinder) manager.getMethod("getService", String.class).invoke(null, "input");
        if (binder == null) throw new IOException("Input service unavailable");
        var api = Class.forName("android.hardware.input.IInputManager");
        Object input = Class.forName(api.getName() + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
        if (display == null) api.getMethod("removeUniqueIdAssociationByPort", String.class).invoke(input, PORT);
        else api.getMethod("addUniqueIdAssociationByPort", String.class, String.class).invoke(input, PORT, display);
    }

    private static String probeInputMonitor() {
        Object monitor = null;
        String source = "";
        try {
            try {
                Class<?> global = Class.forName("android.hardware.input.InputManagerGlobal");
                Object instance = global.getMethod("getInstance").invoke(null);
                monitor = global.getMethod("monitorGestureInput", String.class, int.class)
                        .invoke(instance, "dexadvanced-drag-probe", Display.DEFAULT_DISPLAY);
                source = "InputManagerGlobal";
            } catch (ClassNotFoundException | NoSuchMethodException fallback) {
                Class<?> im = Class.forName("android.hardware.input.InputManager");
                Object instance = im.getMethod("getInstance").invoke(null);
                monitor = im.getMethod("monitorGestureInput", String.class, int.class)
                        .invoke(instance, "dexadvanced-drag-probe", Display.DEFAULT_DISPLAY);
                source = "InputManager";
            }
            if (monitor == null) return "unavailable:null_monitor(" + source + ")";
            Object channel = monitor.getClass().getMethod("getInputChannel").invoke(monitor);
            return (channel != null ? "ok:" : "no_channel:") + source;
        } catch (Throwable ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            String msg = cause.getClass().getSimpleName();
            if (cause.getMessage() != null && !cause.getMessage().isEmpty()) {
                msg += ":" + compactDetail(cause.getMessage());
            }
            return "unavailable:" + msg;
        } finally {
            if (monitor != null) {
                try {
                    monitor.getClass().getMethod("dispose").invoke(monitor);
                } catch (Throwable ignored) {}
            }
        }
    }

    private final class Session implements AutoCloseable {
        private final Object ioLock = new Object();
        private final Object pendingLock = new Object();
        private final AtomicBoolean resetPending = new AtomicBoolean(false);
        private final ScheduledExecutorService resetScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dex-drag-reset"); t.setDaemon(true); return t;
        });
        private final ScheduledExecutorService edgePollScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dex-drag-edge"); t.setDaemon(true); return t;
        });
        private final ScheduledExecutorService observerScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dex-snap-observer"); t.setDaemon(true); return t;
        });
        private ScheduledFuture<?> pendingFuture;
        private ScheduledFuture<?> edgePollFuture;
        private ScheduledFuture<?> observerFuture;
        private volatile DragEvent activeEdgeEvent;
        private volatile long pendingEdgeEnterWallMs;
        private volatile long postResetUntilMs;
        private volatile boolean postResetPhase;
        private volatile int lastObservedPointerDisplay = -1;
        private volatile java.lang.Process mouse, logcat;
        private volatile OutputStreamWriter commands;
        private volatile boolean stopped;
        void start() throws Exception {
            mouse = new ProcessBuilder("/system/bin/uinput", "-").redirectErrorStream(true)
                    .redirectOutput(new File("/dev/null")).start();
            if (stopped || !requested || !mode.usesReset) {
                destroyProcess(mouse);
                throw new DragCancelledException("Drag helper cancelled");
            }
            synchronized (ioLock) {
                commands = new OutputStreamWriter(mouse.getOutputStream(), StandardCharsets.UTF_8);
                commands.write(REGISTER + "\n"); commands.flush();
            }
            long deadline = SystemClock.elapsedRealtime() + 4000;
            while (!registered() && SystemClock.elapsedRealtime() < deadline && aliveMouse() && requested && !stopped && mode.usesReset) {
                SystemClock.sleep(100);
            }
            if (stopped || !requested || !mode.usesReset) throw new DragCancelledException("Drag helper cancelled");
            if (!registered() || !aliveMouse()) throw new IOException("Virtual drag-reset mouse was not registered");
            inputMonitorProbe = probeInputMonitor();
            tracker.appendNote("INPUT_MONITOR_PROBE -> " + inputMonitorProbe);
            long startedAt = System.currentTimeMillis();
            logcat = new ProcessBuilder("/system/bin/logcat", "-T", "1", "-v", "epoch", "-s", "PointerChoreographer:I")
                    .redirectErrorStream(true).start();
            if (stopped || !requested || !mode.usesReset) {
                destroyProcess(logcat);
                throw new DragCancelledException("Drag helper cancelled");
            }
            edgeSnapDiag.startLogCollector();
            var thread = new Thread(() -> watch(startedAt), "dex-drag-events");
            thread.setDaemon(true); thread.start();
        }
        private boolean registered() {
            for (int id : InputDevice.getDeviceIds()) {
                var device = InputDevice.getDevice(id);
                if (device != null && DEVICE.equals(device.getName()) && device.getVendorId() == 6353 && device.getProductId() == 57005) {
                    virtualMouseDeviceId = id;
                    return true;
                }
            }
            return false;
        }
        private void watch(long startedAt) {
            try (var reader = new BufferedReader(new InputStreamReader(logcat.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (!stopped && requested && mode.usesReset && (line = reader.readLine()) != null) {
                    DragEvent event = classifyDragEvent(line, startedAt, System.currentTimeMillis());
                    if (event.type() == DragEventType.NONE && !event.ignoredStart()) continue;
                    long now = SystemClock.elapsedRealtime();
                    Mode currentMode = mode;
                    boolean injects = currentMode.injectsReset;
                    if (event.type() == DragEventType.END || event.type() == DragEventType.CANCEL) {
                        cancelPendingReset("drag_" + event.type().name().toLowerCase(Locale.ROOT));
                        edgeSnapDiag.record(EdgeSnapDiagnostics.EventType.POINTER_CHOREOGRAPHER_DRAG_END, now, now,
                                -1, -1, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1,
                                event.type().name() + " | " + event.detail());
                        recoveryFsm.onPointerLockReleased(edgeSnapDiag.currentSessionId());
                        stopEdgePolling();
                        enterPostResetObservation(now);
                        tracker.evaluate(event, now, false, false);
                        Log.i(TAG, "Drag event " + event.type() + " -> IDLE | " + event.detail());
                        continue;
                    }
                    if (currentMode.edgeTriggered) {
                        if (event.type() == DragEventType.START) {
                            int delayMs = effectiveResetDelayMs(phoneInTopology, resetTarget, resetDelayMs);
                            // Never reset on notifyWindowDragStarted in edge-triggered mode; track cursor only.
                            tracker.appendNote("DRAG_START at=" + System.currentTimeMillis() + " delayMs=" + delayMs + " | " + event.detail());
                            long sid = edgeSnapDiag.beginDragSession(now, "delayMs=" + delayMs + " | " + event.detail(),
                                    topologyRegistry.formatInlineSummary(), captureSessionConfigSnapshot(delayMs));
                            lastObservedPointerDisplay = -1;
                            recoveryFsm.onDragSessionStart(sid, now, topologyRegistry.generation());
                            startPostResetObserver(false, 0L);
                            startEdgePolling(event, now);
                        } else {
                            tracker.evaluate(event, now, false, false);
                        }
                        continue;
                    }
                    DragDecision decision = tracker.evaluate(event, now, injects, resetPending.get());
                    if (decision == DragDecision.INJECT_RESET) {
                        int delayMs = effectiveResetDelayMs(phoneInTopology, resetTarget, resetDelayMs);
                        if (delayMs <= 0) {
                            writeReset(event, now, 0);
                        } else {
                            scheduleReset(event, now, delayMs);
                        }
                    } else if (decision != DragDecision.NO_ACTION) {
                        Log.i(TAG, "Drag event " + event.type() + " -> " + decision + " | " + event.detail());
                    }
                }
            } catch (Exception ex) { if (!stopped && requested && mode.usesReset) Log.w(TAG, "Drag event reader stopped", ex); }
            finally { close(); }
        }
        private void startEdgePolling(DragEvent event, long nowMs) {
            activeEdgeEvent = event;
            pendingEdgeEnterWallMs = 0L;
            lastEdgeActivityMs = nowMs;
            edgeTracker.onDragStarted();
            synchronized (pendingLock) {
                if (stopped || !requested || !mode.edgeTriggered) return;
                if (edgePollFuture != null && !edgePollFuture.isDone()) return;
                try {
                    edgePollFuture = edgePollScheduler.scheduleWithFixedDelay(
                            this::pollEdgeOnce, 0L, EDGE_POLL_MS, TimeUnit.MILLISECONDS);
                } catch (RuntimeException ex) {
                    tracker.appendNote("EDGE_POLL_REJECTED -> " + ex.getClass().getSimpleName());
                }
            }
        }
        private void stopEdgePolling() {
            activeEdgeEvent = null;
            pendingEdgeEnterWallMs = 0L;
            edgeTracker.onDragEnded();
            ScheduledFuture<?> old;
            synchronized (pendingLock) {
                old = edgePollFuture;
                edgePollFuture = null;
            }
            if (old != null) old.cancel(false);
        }
        private void enterPostResetObservation(long nowMs) {
            long until = nowMs + EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS;
            startPostResetObserver(true, until);
        }
        private void startPostResetObserver(boolean postReset, long untilMs) {
            postResetPhase = postReset;
            postResetUntilMs = postReset ? untilMs : 0L;
            synchronized (pendingLock) {
                if (stopped || !requested) return;
                if (observerFuture != null && !observerFuture.isDone()) return;
                try {
                    observerFuture = observerScheduler.scheduleWithFixedDelay(
                            this::observePostResetTick, 0L, EDGE_POLL_MS, TimeUnit.MILLISECONDS);
                } catch (RuntimeException ignored) {
                    // Best-effort read-only observation only.
                }
            }
        }
        private void stopPostResetObserver() {
            postResetPhase = false;
            postResetUntilMs = 0L;
            ScheduledFuture<?> old;
            synchronized (pendingLock) {
                old = observerFuture;
                observerFuture = null;
            }
            if (old != null) old.cancel(false);
        }
        /** Strictly read-only observer tick — NEVER accesses uinput, resetScheduler, or edgeTracker. */
        private void observePostResetTick() {
            if (stopped || !requested) {
                stopPostResetObserver();
                return;
            }
            long now = SystemClock.elapsedRealtime();
            CursorPositionReader reader = cursorReader;
            if (reader != null && reader.available()) {
                var tiles = cachedDexTiles;
                boolean includePhone = Boolean.TRUE.equals(phoneInTopology);
                for (var tile : tiles) {
                    if (!tile.eligibleForEdge(includePhone)) continue;
                    var pos = reader.read(tile.id());
                    if (pos == null) continue;
                    float dpX = tile.toDpX(pos.x(), tile.logicalWidth());
                    float dpY = tile.toDpY(pos.y(), tile.logicalHeight());
                    edgeSnapDiag.observePointerDisplay(now, tile.id(), pos.x(), pos.y(), dpX, dpY, postResetPhase);
                    int prevDisp = lastObservedPointerDisplay;
                    lastObservedPointerDisplay = tile.id();
                    if (prevDisp >= Display.DEFAULT_DISPLAY && prevDisp != tile.id()) {
                        long sid = edgeSnapDiag.currentSessionId();
                        topologyRegistry.recordObservedPointerCrossing(prevDisp, tile.id());
                        recoveryFsm.onPointerDisplayChanged(sid, prevDisp, tile.id(), now);
                    }
                }
            }
            if (postResetPhase && postResetUntilMs > 0L && now >= postResetUntilMs) {
                edgeSnapDiag.finishPostResetObservation(now, EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS);
                stopPostResetObserver();
            }
        }
        private void recordEdgeArmed(EdgeTriggerGeometry.EdgeEvalResult result, long enterWallMs,
                                     long nowElapsedMs, float rawX, float rawY, float dpX, float dpY) {
            var edge = result.edge();
            pendingEdgeEnterWallMs = enterWallMs;
            lastEdgeFromId = edge.fromId();
            lastEdgeToId = edge.toId();
            lastEdgeEnterAtMs = enterWallMs;
            lastEdgeElapsedMs = -1L;
            lastEdgeCancelAtMs = 0L;
            lastEdgeCancelReason = "";
            lastEdgeDelayMs = result.delayMs();
            tracker.appendNote("EDGE_ARM edge=" + edge.key()
                    + " from=d" + edge.fromId() + " to=d" + edge.toId()
                    + " delayMs=" + result.delayMs() + " enterAt=" + enterWallMs);
            edgeSnapDiag.record(EdgeSnapDiagnostics.EventType.SHARED_EDGE_APPROACH, nowElapsedMs, nowElapsedMs,
                    edge.fromId(), edge.toId(), rawX, rawY, dpX, dpY, -1,
                    "edge=" + edge.key() + " delayMs=" + result.delayMs());
            recoveryFsm.onSharedEdgeApproach(edgeSnapDiag.currentSessionId(), edge.fromId(), edge.toId());
        }
        private void recordEdgeCancelled(EdgeTriggerGeometry.EdgeEvalResult result, long cancelWallMs) {
            var edge = result.edge();
            long enterWallMs = pendingEdgeEnterWallMs > 0L ? pendingEdgeEnterWallMs : lastEdgeEnterAtMs;
            pendingEdgeEnterWallMs = 0L;
            lastEdgeFromId = edge.fromId();
            lastEdgeToId = edge.toId();
            lastEdgeEnterAtMs = enterWallMs;
            lastEdgeElapsedMs = result.elapsedMs();
            lastEdgeCancelAtMs = cancelWallMs;
            lastEdgeCancelReason = result.reason();
            lastEdgeDelayMs = result.delayMs();
            tracker.appendNote("EDGE_CANCEL edge=" + edge.key()
                    + " from=d" + edge.fromId() + " to=d" + edge.toId()
                    + " delayMs=" + result.delayMs() + " elapsedMs=" + result.elapsedMs()
                    + " cancelAt=" + cancelWallMs + " reason=" + result.reason());
        }
        private void fireEdgeTrigger(EdgeTriggerGeometry.EdgeEvalResult result, long nowElapsedMs,
                                     long enterWallMs, boolean physical,
                                     float rawX, float rawY, float dpX, float dpY) {
            var triggered = result.edge();
            pendingEdgeEnterWallMs = 0L;
            lastEdgeFromId = triggered.fromId();
            lastEdgeToId = triggered.toId();
            lastEdgeEnterAtMs = enterWallMs;
            lastEdgeElapsedMs = result.elapsedMs();
            lastEdgeCancelAtMs = 0L;
            lastEdgeCancelReason = "";
            lastEdgeDelayMs = result.delayMs();
            lastEdgeActivityMs = nowElapsedMs;
            if (result.delayMs() == 0) {
                edgeSnapDiag.record(EdgeSnapDiagnostics.EventType.SHARED_EDGE_APPROACH, nowElapsedMs, nowElapsedMs,
                        triggered.fromId(), triggered.toId(), rawX, rawY, dpX, dpY, -1,
                        "edge=" + triggered.key() + " delayMs=0");
                recoveryFsm.onSharedEdgeApproach(edgeSnapDiag.currentSessionId(), triggered.fromId(), triggered.toId());
            }
            var ev = activeEdgeEvent;
            if (!ResetRoutePolicy.canAttemptWindowDragReset(
                    phonePointerSettingEnabled, phoneInTopology, routeOwned, routeTarget, boundRouteDisplayId)) {
                lastResetSkipReason = Boolean.TRUE.equals(phonePointerSettingEnabled)
                        ? "phone_pointer_enabled"
                        : (phonePointerSettingEnabled == null ? "phone_pointer_state_unknown"
                        : (!Boolean.FALSE.equals(phoneInTopology) ? "phone_in_pointer_topology" : "display0_route_unverified"));
                tracker.appendNote("EDGE_SKIP -> " + lastResetSkipReason + " (" + triggered.key()
                        + " from=d" + triggered.fromId() + " to=d" + triggered.toId() + ")");
                edgeSnapDiag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, nowElapsedMs, nowElapsedMs,
                        triggered.fromId(), triggered.toId(), rawX, rawY, dpX, dpY, -1,
                        "skipped=" + lastResetSkipReason);
                return;
            }
            String detail = "edge=" + triggered.key()
                    + " from=d" + triggered.fromId() + " to=d" + triggered.toId()
                    + " delayMs=" + result.delayMs() + " actualMs=" + result.elapsedMs()
                    + " enterAt=" + enterWallMs
                    + (physical ? " (physical)" : " (logical)");
            tracker.appendNote("EDGE_TRIGGER -> " + detail);
            writeReset(ev != null ? new DragEvent(ev.type(), ev.timestampMs(), detail, false)
                    : new DragEvent(DragEventType.START, enterWallMs, detail, false), nowElapsedMs, result.delayMs());
        }
        private void pollEdgeOnce() {
            long now = SystemClock.elapsedRealtime();
            if (stopped || !requested || !mode.edgeTriggered || !edgeTracker.isDragActive()
                    || !Boolean.FALSE.equals(phonePointerSettingEnabled)
                    || !Boolean.FALSE.equals(phoneInTopology)) {
                cancelPendingReset("stopped_or_inactive");
                stopEdgePolling();
                return;
            }
            if (now - lastEdgeActivityMs > EDGE_IDLE_STOP_MS) {
                cancelPendingReset("idle_timeout");
                tracker.appendNote("EDGE_TRACK_STOP -> idle_timeout");
                stopEdgePolling();
                return;
            }
            CursorPositionReader reader = cursorReader;
            if (reader == null || !reader.available()) return;
            var tiles = cachedDexTiles;
            var edges = cachedSharedEdges;
            if (tiles.isEmpty() || edges.isEmpty()) {
                cancelPendingReset("no_shared_edges");
                return;
            }
            boolean includePhone = Boolean.TRUE.equals(phoneInTopology);
            var pending = edgeTracker.pendingEdge();
            if (pending != null) {
                EdgeTriggerGeometry.DexTile pendingTile = null;
                for (var tile : tiles) {
                    if (tile.id() == pending.fromId() && tile.eligibleForEdge(includePhone)) {
                        pendingTile = tile;
                        break;
                    }
                }
                if (pendingTile == null) {
                    var cancelled = edgeTracker.cancelPending(now, "display_removed");
                    if (cancelled != null) recordEdgeCancelled(cancelled, System.currentTimeMillis());
                    return;
                }
                var pos = reader.read(pendingTile.id());
                if (pos == null) {
                    var cancelled = edgeTracker.cancelPending(now, "left_edge_zone");
                    if (cancelled != null) recordEdgeCancelled(cancelled, System.currentTimeMillis());
                    return;
                }
                float dpX = pendingTile.toDpX(pos.x(), pendingTile.logicalWidth());
                float dpY = pendingTile.toDpY(pos.y(), pendingTile.logicalHeight());
                var result = edgeTracker.evaluatePending(pendingTile.id(), dpX, dpY, now);
                if (result.action() == EdgeTriggerGeometry.EdgeEvalAction.CANCELLED) {
                    recordEdgeCancelled(result, System.currentTimeMillis());
                } else if (result.action() == EdgeTriggerGeometry.EdgeEvalAction.TRIGGERED) {
                    long enterWall = pendingEdgeEnterWallMs > 0L ? pendingEdgeEnterWallMs : System.currentTimeMillis();
                    fireEdgeTrigger(result, now, enterWall, reader.physical(), pos.x(), pos.y(), dpX, dpY);
                }
                return;
            }
            int delayMs = effectiveResetDelayMs(phoneInTopology, resetTarget, resetDelayMs);
            for (var tile : tiles) {
                if (!tile.eligibleForEdge(includePhone)) continue;
                var pos = reader.read(tile.id());
                if (pos == null) continue;
                float dpX = tile.toDpX(pos.x(), tile.logicalWidth());
                float dpY = tile.toDpY(pos.y(), tile.logicalHeight());
                var result = edgeTracker.evaluateSampleWithDelay(tile.id(), dpX, dpY, edges, now, delayMs);
                if (result.action() == EdgeTriggerGeometry.EdgeEvalAction.ARMED) {
                    lastEdgeActivityMs = now;
                    recordEdgeArmed(result, System.currentTimeMillis(), now, pos.x(), pos.y(), dpX, dpY);
                    return;
                }
                if (result.action() == EdgeTriggerGeometry.EdgeEvalAction.TRIGGERED) {
                    fireEdgeTrigger(result, now, System.currentTimeMillis(), reader.physical(), pos.x(), pos.y(), dpX, dpY);
                    return;
                }
            }
        }
        private void scheduleReset(DragEvent event, long scheduledAtMs, int delayMs) {
            synchronized (pendingLock) {
                if (stopped || !requested || !mode.injectsReset) return;
                if (!resetPending.compareAndSet(false, true)) return;
                tracker.onPendingScheduled(delayMs, event);
                try {
                    pendingFuture = resetScheduler.schedule(() -> {
                        try {
                            if (stopped || !requested || !mode.injectsReset) {
                                tracker.onPendingCancelled("stopped_or_mode");
                                return;
                            }
                            writeReset(event, SystemClock.elapsedRealtime(), delayMs);
                        } finally {
                            synchronized (pendingLock) {
                                pendingFuture = null;
                                resetPending.set(false);
                            }
                        }
                    }, delayMs, TimeUnit.MILLISECONDS);
                } catch (RuntimeException ex) {
                    pendingFuture = null;
                    resetPending.set(false);
                    tracker.onPendingCancelled("scheduler_rejected");
                }
            }
        }
        private void writeReset(DragEvent event, long elapsedMs, int delayMs) {
            if (stopped || !requested || !mode.injectsReset) return;
            int resetFrom = mode.edgeTriggered ? lastEdgeFromId : -1;
            int resetTo = mode.edgeTriggered ? lastEdgeToId : -1;
            if (!ResetRoutePolicy.canAttemptWindowDragReset(
                    phonePointerSettingEnabled, phoneInTopology, routeOwned, routeTarget, boundRouteDisplayId)) {
                lastResetSkipReason = Boolean.TRUE.equals(phonePointerSettingEnabled)
                        ? "phone_pointer_enabled"
                        : (phonePointerSettingEnabled == null ? "phone_pointer_state_unknown"
                        : (!Boolean.FALSE.equals(phoneInTopology) ? "phone_in_pointer_topology" : "display0_route_unverified"));
                tracker.appendNote("SKIP_RESET -> " + lastResetSkipReason);
                edgeSnapDiag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, elapsedMs, elapsedMs,
                        resetFrom, resetTo, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1,
                        "skipped=" + lastResetSkipReason);
                return;
            }
            try {
                boolean written = false;
                synchronized (ioLock) {
                    var stream = commands;
                    if (stream == null || stopped || !requested || !mode.injectsReset
                            || !ResetRoutePolicy.canAttemptWindowDragReset(
                                    phonePointerSettingEnabled, phoneInTopology, routeOwned, routeTarget, boundRouteDisplayId)) {
                        return;
                    }
                    stream.write(RESET);
                    stream.flush();
                    written = true;
                }
                if (written) {
                    lastResetElapsedMs = elapsedMs;
                    int phoneStateNow = lastKnownPhonePowerState;
                    if (phoneStateNow >= 0) {
                        phonePowerBeforeLastReset = LegacyResetExperiment.displayStateName(phoneStateNow);
                    }
                    tracker.commitReset(elapsedMs, event, delayMs);
                    edgeSnapDiag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, elapsedMs, elapsedMs,
                            resetFrom, resetTo, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1,
                            "result=ok delayMs=" + delayMs + " | " + event.detail());
                    recoveryFsm.onDev2ResetObserved(edgeSnapDiag.currentSessionId(), resetFrom, resetTo, elapsedMs);
                    Log.i(TAG, "Drag event " + event.type() + " -> RESET (delay=" + delayMs + "ms) | " + event.detail());
                }
            } catch (Exception ex) {
                if (!stopped && requested && mode.injectsReset) {
                    lastResetFailure = ex.toString();
                    lastResetFailureAtMs = System.currentTimeMillis();
                    tracker.recordResetFailure(ex);
                    edgeSnapDiag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, elapsedMs, elapsedMs,
                            resetFrom, resetTo, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1,
                            "result=fail error=" + ex.getClass().getSimpleName());
                    Log.w(TAG, "Virtual drag reset write failed", ex);
                }
                close();
            }
        }
        void cancelPendingReset(String reason) {
            ScheduledFuture<?> old;
            boolean hadPending;
            synchronized (pendingLock) {
                old = pendingFuture;
                pendingFuture = null;
                hadPending = resetPending.getAndSet(false);
            }
            if (old != null) old.cancel(false);
            var cancelledEdge = edgeTracker.cancelPending(SystemClock.elapsedRealtime(), reason);
            if (cancelledEdge != null) {
                recordEdgeCancelled(cancelledEdge, System.currentTimeMillis());
                Log.i(TAG, "Cancelled pending edge trigger: " + reason);
            }
            if (hadPending) {
                tracker.onPendingCancelled(reason);
                Log.i(TAG, "Cancelled pending drag reset: " + reason);
            }
        }
        boolean aliveMouse() { return mouse != null && mouse.isAlive() && !stopped; }
        boolean alive() { return aliveMouse() && logcat != null && logcat.isAlive(); }
        @Override public void close() {
            stopped = true;
            cancelPendingReset("session_closed");
            stopEdgePolling();
            stopPostResetObserver();
            edgeSnapDiag.stopLogCollector();
            resetScheduler.shutdownNow();
            edgePollScheduler.shutdownNow();
            observerScheduler.shutdownNow();
            tracker.onSessionStopped();
            // Stop log reader and child device before closing stdin; never inject any button events.
            destroyProcess(logcat);
            destroyProcess(mouse);
            synchronized (ioLock) {
                var stream = commands;
                commands = null;
                if (stream != null) try { stream.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static void destroyProcess(java.lang.Process process) {
        if (process == null) return;
        process.destroy();
        if (process.isAlive()) process.destroyForcibly();
    }

    static boolean isDragStart(String line, long startedAt) {
        return classifyDragEvent(line, startedAt, System.currentTimeMillis()).type() == DragEventType.START;
    }

    static DragEvent classifyDragEvent(String line, long startedAtMs, long nowMs) {
        if (line == null || !line.contains("PointerChoreographer")) return DragEvent.NONE;
        String trimmed = line.trim();
        int sep = trimmed.indexOf(' ');
        if (sep <= 0) return DragEvent.NONE;
        long time;
        try {
            time = (long) (Double.parseDouble(trimmed.substring(0, sep)) * 1000);
        } catch (RuntimeException ex) {
            return DragEvent.NONE;
        }
        if (time < startedAtMs || time < nowMs - 5_000L) return DragEvent.NONE;
        int tagIdx = trimmed.indexOf("PointerChoreographer");
        int colonIdx = trimmed.indexOf(':', tagIdx);
        String detail = compactDetail(colonIdx >= 0 ? trimmed.substring(colonIdx + 1) : trimmed.substring(tagIdx));
        String lower = detail.toLowerCase(Locale.ROOT);
        if (lower.contains("action_cancel")) {
            return new DragEvent(DragEventType.CANCEL, time, detail, false, true);
        }
        if (lower.contains("notifywindowdragcancel")
                || lower.contains("notifywindowdragabort")
                || ((lower.contains("windowdrag") || lower.contains("window drag"))
                        && lower.matches(".*\\b(cancel|canceled|cancelled|abort|aborted)\\b.*"))) {
            return new DragEvent(DragEventType.CANCEL, time, detail, false, false);
        }
        if (lower.contains("notifywindowdragend")
                || lower.contains("notifywindowdragfinish")
                || lower.contains("notifywindowdragstop")
                || ((lower.contains("windowdrag") || lower.contains("window drag"))
                        && lower.matches(".*\\b(end|ended|finish|finished|stop|stopped)\\b.*"))) {
            return new DragEvent(DragEventType.END, time, detail, false, false);
        }
        if (lower.contains("notifywindowdragstarted")) {
            if (isRejectedStart(lower)) {
                return new DragEvent(DragEventType.NONE, time, detail, true, false);
            }
            return new DragEvent(DragEventType.START, time, detail, false, false);
        }
        return DragEvent.NONE;
    }

    private static boolean isRejectedStart(String lower) {
        return lower.contains("isstarting=false") || lower.contains("started=false")
                || lower.contains("start=false") || lower.contains("ignored")
                || lower.contains("ignore") || lower.contains("skip")
                || lower.contains("failed") || lower.contains("error")
                || lower.contains("no-op");
    }

    private static String compactDetail(String raw) {
        String collapsed = raw.trim().replaceAll("\\s+", " ");
        return collapsed.length() <= MAX_EVENT_DETAIL ? collapsed : collapsed.substring(0, MAX_EVENT_DETAIL - 1) + "…";
    }

    record DragDiagnostics(
            String state,
            long startEvents,
            long endEvents,
            long cancelEvents,
            long actionCancelEvents,
            long choreographerFinished,
            long resets,
            long resetFailures,
            long suppressed,
            long ignored,
            long pendingCancelled,
            boolean endSignalSeen,
            long lastGapMs,
            String recentEvents
    ) {
        String format(
                Mode mode,
                boolean routeOwned,
                String routeTargetLabel,
                int ownedCompatCount,
                int applied,
                int existing,
                int failed,
                Boolean phoneInTopology,
                ResetTarget configuredTarget,
                ResetTarget effectiveTarget,
                int configuredDelayMs,
                int effectiveDelayMs,
                int virtualDisplayId,
                String virtualUniqueId,
                boolean virtualPrivate,
                String inputViewport,
                String virtualInTopology,
                String mouseAssociation,
                String mouseActualTarget,
                String isolationStatus,
                String cleanupStatus,
                String inputMonitorProbe,
                String cursorApi,
                String cursorMethods,
                int sharedEdgeCount,
                String edgeSummary
        ) {
            return format(mode, routeOwned, routeTargetLabel, ownedCompatCount, applied, existing, failed,
                    phoneInTopology, configuredTarget, effectiveTarget, configuredDelayMs, effectiveDelayMs,
                    virtualDisplayId, virtualUniqueId, virtualPrivate, inputViewport, virtualInTopology,
                    mouseAssociation, mouseActualTarget, isolationStatus, cleanupStatus, inputMonitorProbe,
                    cursorApi, cursorMethods, sharedEdgeCount, edgeSummary, EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP);
        }

        String format(
                Mode mode,
                boolean routeOwned,
                String routeTargetLabel,
                int ownedCompatCount,
                int applied,
                int existing,
                int failed,
                Boolean phoneInTopology,
                ResetTarget configuredTarget,
                ResetTarget effectiveTarget,
                int configuredDelayMs,
                int effectiveDelayMs,
                int virtualDisplayId,
                String virtualUniqueId,
                boolean virtualPrivate,
                String inputViewport,
                String virtualInTopology,
                String mouseAssociation,
                String mouseActualTarget,
                String isolationStatus,
                String cleanupStatus,
                String inputMonitorProbe,
                String cursorApi,
                String cursorMethods,
                int sharedEdgeCount,
                String edgeSummary,
                int edgeThresholdDp
        ) {
            String phoneLabel = phoneInTopology == null ? "unknown" : Boolean.toString(phoneInTopology);
            String lockStatus = choreographerFinished > 0 ? "choreographer_finished_observed" : "unverified_uid2000";
            var out = new StringBuilder();
            out.append("mode=").append(mode.label)
                    .append(" state=").append(state)
                    .append(" routeOwned=").append(routeOwned)
                    .append(" route=").append(routeTargetLabel)
                    .append(" ownedCompat=").append(ownedCompatCount)
                    .append(" (a=").append(applied)
                    .append(",e=").append(existing)
                    .append(",f=").append(failed).append(')')
                    .append('\n')
                    .append("phoneInTopology=").append(phoneLabel)
                    .append(" target=").append(configuredTarget.label)
                    .append(" effectiveTarget=").append(effectiveTarget.label)
                    .append(" delayMs=").append(configuredDelayMs)
                    .append(" effectiveDelayMs=").append(effectiveDelayMs)
                    .append(" debounceMs=").append(RESET_DEBOUNCE_MS)
                    .append(" edgeThresholdDp=").append(edgeThresholdDp)
                    .append(" sharedDexEdges=").append(sharedEdgeCount)
                    .append('\n')
                    .append("cursorApi=").append(cursorApi)
                    .append('\n');
            if (!cursorMethods.isEmpty()) {
                out.append("cursorMethods=").append(cursorMethods).append('\n');
            }
            out.append(edgeSummary)
                    .append('\n')
                    .append("virtualDisplayId=").append(virtualDisplayId)
                    .append(" virtualPrivate=").append(virtualPrivate)
                    .append(" virtualInTopology=").append(virtualInTopology)
                    .append('\n')
                    .append("virtualUniqueId=").append(virtualUniqueId.isEmpty() ? "none" : virtualUniqueId)
                    .append('\n')
                    .append("inputViewport=").append(inputViewport)
                    .append('\n')
                    .append("mouseAssociation=").append(mouseAssociation)
                    .append('\n')
                    .append("mouseActualTarget=").append(mouseActualTarget)
                    .append('\n')
                    .append("isolation=").append(isolationStatus)
                    .append(" cleanupStatus=").append(cleanupStatus)
                    .append('\n')
                    .append("nativeLockReleased=").append(lockStatus)
                    .append(" buttonReleaseObserved=unavailable(no MONITOR_INPUT)")
                    .append('\n')
                    .append("inputMonitorProbe=").append(inputMonitorProbe)
                    .append('\n')
                    .append("starts=").append(startEvents)
                    .append(" resets=").append(resets)
                    .append(" resetFailures=").append(resetFailures)
                    .append(" suppressed=").append(suppressed)
                    .append(" ignored=").append(ignored)
                    .append(" pendingCancelled=").append(pendingCancelled)
                    .append(" ends=").append(endEvents)
                    .append(" cancels=").append(cancelEvents)
                    .append(" actionCancel=").append(actionCancelEvents)
                    .append(" choreographerFinished=").append(choreographerFinished)
                    .append(" endSignalSeen=").append(endSignalSeen);
            if (lastGapMs >= 0) out.append(" lastGapMs=").append(lastGapMs);
            if (!recentEvents.isEmpty()) {
                out.append('\n').append(recentEvents);
            }
            return out.toString();
        }
    }

    static final class DragEventTracker {
        enum State { IDLE, ACTIVE }

        private State state = State.IDLE;
        private boolean hasReset;
        private boolean observedEndOrCancel;
        private long lastResetMs;
        private long lastStartMs = Long.MIN_VALUE;
        private long lastGapMs = -1L;
        private long startEvents;
        private long endEvents;
        private long cancelEvents;
        private long actionCancelEvents;
        private long choreographerFinished;
        private long resets;
        private long resetFailures;
        private long suppressed;
        private long ignored;
        private long pendingCancelled;
        private final Deque<String> recent = new ArrayDeque<>();

        synchronized void resetForNewRun() {
            state = State.IDLE;
            hasReset = false;
            observedEndOrCancel = false;
            lastResetMs = 0L;
            lastStartMs = Long.MIN_VALUE;
            lastGapMs = -1L;
            startEvents = 0L;
            endEvents = 0L;
            cancelEvents = 0L;
            actionCancelEvents = 0L;
            choreographerFinished = 0L;
            resets = 0L;
            resetFailures = 0L;
            suppressed = 0L;
            ignored = 0L;
            pendingCancelled = 0L;
            recent.clear();
        }

        synchronized void onModeChanged(Mode next) {
            state = State.IDLE;
            lastStartMs = Long.MIN_VALUE;
            appendLine("MODE -> " + next.label);
        }

        synchronized void onSessionStopped() {
            state = State.IDLE;
        }

        synchronized void appendNote(String note) {
            appendLine(note);
        }

        synchronized void onPendingScheduled(int delayMs, DragEvent event) {
            appendLine("START -> SCHEDULED (delay=" + delayMs + "ms) | " + event.detail());
        }

        synchronized void onPendingCancelled(String reason) {
            pendingCancelled++;
            appendLine("PENDING_CANCELLED -> " + reason);
        }

        synchronized DragDecision evaluate(DragEvent event, long elapsedMs) {
            return evaluate(event, elapsedMs, true, false);
        }

        synchronized DragDecision evaluate(DragEvent event, long elapsedMs, boolean injectsReset, boolean pendingReset) {
            if (event == null) return DragDecision.NO_ACTION;
            if (event.type() == DragEventType.NONE) {
                if (event.ignoredStart()) {
                    ignored++;
                    appendLine("IGNORED | " + event.detail());
                    return DragDecision.IGNORED;
                }
                return DragDecision.NO_ACTION;
            }
            if (event.type() == DragEventType.END) {
                observedEndOrCancel = true;
                endEvents++;
                choreographerFinished++;
                state = State.IDLE;
                appendLine("CHOREOGRAPHER_FINISHED (not button release) | " + event.detail());
                return DragDecision.NO_ACTION;
            }
            if (event.type() == DragEventType.CANCEL) {
                observedEndOrCancel = true;
                cancelEvents++;
                if (event.actionCancel()) {
                    actionCancelEvents++;
                    appendLine("ACTION_CANCEL -> IDLE | " + event.detail());
                } else {
                    appendLine("CANCEL -> IDLE | " + event.detail());
                }
                state = State.IDLE;
                return DragDecision.NO_ACTION;
            }
            startEvents++;
            long gap = lastStartMs == Long.MIN_VALUE ? -1L : Math.max(0L, elapsedMs - lastStartMs);
            lastGapMs = gap;
            lastStartMs = elapsedMs;
            String gapTag = gap >= 0 ? " (+" + gap + "ms)" : "";
            if (!injectsReset) {
                appendLine("START" + gapTag + " -> ROUTE_ONLY_NO_RESET | " + event.detail());
                return DragDecision.NO_ACTION;
            }
            if (pendingReset) {
                suppressed++;
                appendLine("START" + gapTag + " -> SUPPRESSED_PENDING | " + event.detail());
                return DragDecision.SUPPRESSED_PENDING;
            }
            if (hasReset && elapsedMs - lastResetMs < RESET_DEBOUNCE_MS) {
                suppressed++;
                appendLine("START" + gapTag + " -> SUPPRESSED_DEBOUNCE | " + event.detail());
                return DragDecision.SUPPRESSED_DEBOUNCE;
            }
            if (state == State.ACTIVE && observedEndOrCancel) {
                suppressed++;
                appendLine("START" + gapTag + " -> SUPPRESSED_ACTIVE | " + event.detail());
                return DragDecision.SUPPRESSED_ACTIVE;
            }
            return DragDecision.INJECT_RESET;
        }

        synchronized void commitReset(long elapsedMs, DragEvent event) {
            commitReset(elapsedMs, event, 0);
        }

        synchronized void commitReset(long elapsedMs, DragEvent event, int delayMs) {
            long gap = lastGapMs;
            String gapTag = gap >= 0 ? " (+" + gap + "ms)" : "";
            String delayTag = delayMs > 0 ? " delay=" + delayMs + "ms" : "";
            String modeNote = observedEndOrCancel ? "RESET" : "RESET_NO_END_SIGNAL";
            hasReset = true;
            lastResetMs = elapsedMs;
            resets++;
            state = State.ACTIVE;
            appendLine("START" + gapTag + " -> " + modeNote + delayTag + " | " + event.detail());
        }

        synchronized void recordResetFailure(Throwable ex) {
            resetFailures++;
            appendLine("RESET_FAILED -> " + compactDetail(ex == null ? "unknown" : ex.toString()));
        }

        synchronized DragDiagnostics snapshot() {
            return new DragDiagnostics(
                    state.name(),
                    startEvents,
                    endEvents,
                    cancelEvents,
                    actionCancelEvents,
                    choreographerFinished,
                    resets,
                    resetFailures,
                    suppressed,
                    ignored,
                    pendingCancelled,
                    observedEndOrCancel,
                    lastGapMs,
                    String.join("\n", recent));
        }

        private void appendLine(String line) {
            if (recent.size() >= MAX_RECENT_EVENTS) recent.removeFirst();
            recent.addLast(line);
        }
    }

    private static String command(int seconds, String... args) throws Exception {
        var argv = new ArrayList<>(List.of("/system/bin/timeout", "-k", "2", Integer.toString(seconds)));
        argv.addAll(List.of(args));
        var process = new ProcessBuilder(argv).redirectErrorStream(true).start();
        try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line; var output = new StringBuilder();
            while ((line = reader.readLine()) != null) {
                if (output.length() + line.length() > 4_000_000) throw new IOException("Shell response too large");
                output.append(line).append('\n');
            }
            if (process.waitFor() != 0) throw new IOException("Shell command failed: " + args[0]);
            return output.toString();
        } finally { destroyProcess(process); }
    }

    void destroy() {
        requested = false;
        closed = true;
        recoveryEnabled = false;
        recoveryFsm.onShizukuDisconnected();
        stopInput();
        recoveryWorker.shutdownNow();
        worker.shutdownNow(); // The persisted journal is restored on the next bind if killed before clean shutdown.
        try { inputAssociation(null); } catch (Exception | LinkageError ex) { Log.w(TAG, "Drag route cleanup deferred", ex); }
        releaseVirtualDisplay();
        independentDisplayState = ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED;
        lastIndependentAttemptTopoGen = Long.MIN_VALUE;
        lastIndependentVerifiedTopoGen = Long.MIN_VALUE;
    }
}
