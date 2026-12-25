package com.dexadvanced.multimonitor;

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

/** DEV-only Samsung cross-display drag workaround; all system changes are owned and journaled. */
final class WindowDragAssist {
    static final int MODE_FULL = 0;
    static final int MODE_COMPAT_ONLY = 1;
    static final int MODE_RESET_ONLY = 2;
    static final int MODE_ROUTE_ONLY = 3;
    static final int TARGET_PHONE = 0;
    static final int TARGET_UNASSOCIATED = 1;
    static final int TARGET_EXTERNAL = 2;
    static final int TARGET_AUTO = 3;
    static final long RESET_DEBOUNCE_MS = 100L;
    private static final int MAX_RECENT_EVENTS = 14;
    private static final int MAX_EVENT_DETAIL = 140;

    private static final String TAG = "DeXWindowDrag";
    private static final String PORT = "dexadvanced-window-drag-reset";
    private static final String DEVICE = "DexAdvanced Drag Reset";
    private static final long RESCAN_MS = 60_000;
    private static final long CLEANUP_RETRY_BACKOFF_MS = 5_000;
    private static final long SESSION_RESTART_COOLDOWN_MS = 60_000;
    private static final int LIMIT = 2048;
    private static final String REGISTER = "{\"id\":1,\"command\":\"register\",\"name\":\"" + DEVICE +
            "\",\"vid\":6353,\"pid\":57005,\"bus\":\"usb\",\"port\":\"" + PORT +
            "\",\"configuration\":[{\"type\":100,\"data\":[1,2]},{\"type\":101,\"data\":[272,273,274]},{\"type\":102,\"data\":[0,1]}]}";
    private static final String RESET = "{\"id\":1,\"command\":\"updateTimeBase\"}\n" +
            "{\"id\":1,\"command\":\"inject\",\"events\":[2,0,1,0,0,0]}\n";

    enum Mode {
        FULL(MODE_FULL, true, true, true, "full"),
        COMPAT_ONLY(MODE_COMPAT_ONLY, true, false, false, "compat_only"),
        RESET_ONLY(MODE_RESET_ONLY, false, true, true, "reset_only"),
        ROUTE_ONLY(MODE_ROUTE_ONLY, false, true, false, "route_only");

        final int code;
        final boolean usesCompat;
        final boolean usesReset;
        final boolean injectsReset;
        final String label;

        Mode(int code, boolean usesCompat, boolean usesReset, boolean injectsReset, String label) {
            this.code = code;
            this.usesCompat = usesCompat;
            this.usesReset = usesReset;
            this.injectsReset = injectsReset;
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
        AUTO(TARGET_AUTO, "auto");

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
        if (configured == null || configured == ResetTarget.AUTO) {
            // AUTO preserves Display 0 when phone pointer flow is OFF and avoids Display 0 when ON.
            return Boolean.FALSE.equals(phoneInTopology) ? ResetTarget.PHONE : ResetTarget.UNASSOCIATED;
        }
        // Explicit user choice is always honored for accurate on-device isolation.
        return configured;
    }

    static String resolveTargetUniqueId(List<MiracastPlatform.Screen> current, ResetTarget target) {
        if (target == ResetTarget.UNASSOCIATED) return "";
        if (target == ResetTarget.PHONE || target == ResetTarget.AUTO) {
            return current.stream()
                    .filter(s -> s.id() == Display.DEFAULT_DISPLAY)
                    .map(MiracastPlatform.Screen::uniqueId)
                    .filter(s -> s != null && s.startsWith("local:"))
                    .findFirst()
                    .orElse("");
        }
        // Prefer a wired independent external display; otherwise any eligible external display.
        var wired = current.stream()
                .filter(s -> s.id() > Display.DEFAULT_DISPLAY
                        && s.state() == Display.STATE_ON
                        && (s.flags() & Display.FLAG_PRIVATE) == 0
                        && s.layerStack() >= 0
                        && s.type() == MiracastPlatform.TYPE_WIRED
                        && s.uniqueId() != null && !s.uniqueId().isEmpty())
                .map(MiracastPlatform.Screen::uniqueId)
                .findFirst();
        if (wired.isPresent()) return wired.get();
        return current.stream()
                .filter(s -> s.id() > Display.DEFAULT_DISPLAY
                        && s.state() == Display.STATE_ON
                        && (s.flags() & Display.FLAG_PRIVATE) == 0
                        && s.layerStack() >= 0
                        && (s.type() == MiracastPlatform.TYPE_WIRED || s.type() == MiracastPlatform.TYPE_WIFI)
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

    static boolean validResetDelayMs(int delayMs) {
        return delayMs == 0 || delayMs == 30 || delayMs == 60 || delayMs == 100;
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

    record DragEvent(DragEventType type, long timestampMs, String detail, boolean ignoredStart) {
        static final DragEvent NONE = new DragEvent(DragEventType.NONE, 0L, "", false);
    }

    interface Screens { List<MiracastPlatform.Screen> get() throws Exception; }
    interface PhoneTopology { Boolean inTopology(List<MiracastPlatform.Screen> screens); }

    private final String packageName;
    private final Screens screens;
    private final PhoneTopology phoneTopology;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dex-window-drag"); t.setDaemon(true); return t;
    });
    private final Set<String> owned = new LinkedHashSet<>();
    private final Set<String> attempted = new LinkedHashSet<>();
    private final DragEventTracker tracker = new DragEventTracker();
    private AtomicFile journal;
    private boolean loaded;
    private boolean routeOwned;
    private volatile String routeTarget = "";
    private volatile Mode mode = Mode.FULL;
    private volatile ResetTarget resetTarget = ResetTarget.AUTO;
    private volatile int resetDelayMs;
    private volatile Boolean phoneInTopology;
    private volatile String inputMonitorProbe = "not_checked";
    private volatile boolean requested, busy, pending = true, active, closed, displayRecheck;
    private volatile int applied, existing, failed;
    private volatile String error = "";
    private volatile Session session;
    private long lastScan;
    private long cleanupBackoffUntil;
    private long lastSessionRestart;
    private String lastLoggedError = "";

    WindowDragAssist(String packageName, Screens screens) {
        this(packageName, screens, s -> null);
    }

    WindowDragAssist(String packageName, Screens screens, PhoneTopology phoneTopology) {
        this.packageName = packageName;
        this.screens = screens;
        this.phoneTopology = phoneTopology;
        worker.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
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

    void setEnabled(boolean enabled) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        if (enabled && (!supported() || (pending && !requested))) {
            throw new IllegalStateException("Window drag is unsupported or recovery is pending");
        }
        boolean changed = requested != enabled;
        requested = enabled;
        if (enabled && changed) {
            error = "";
            lastLoggedError = "";
            busy = true;
            pending = true;
            cleanupBackoffUntil = 0;
            lastSessionRestart = 0;
            lastScan = 0;
            tracker.resetForNewRun();
        }
        if (!enabled) {
            stopInput();
            cleanupBackoffUntil = 0;
            lastSessionRestart = 0;
            if (pending && !changed) {
                error = "";
                lastLoggedError = "";
            }
        }
        if (changed || (!enabled && pending)) {
            worker.execute(this::tick);
        }
    }

    void setMode(int modeCode) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        Mode next = Mode.fromCode(modeCode);
        Mode prev = mode;
        mode = next;
        if (prev == next) return;
        error = "";
        lastLoggedError = "";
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
            throw new IllegalArgumentException("Invalid reset delay (allowed: 0, 30, 60, 100): " + delayMs);
        }
        int prev = resetDelayMs;
        resetDelayMs = delayMs;
        if (prev != delayMs) {
            var currentSession = session;
            if (currentSession != null) {
                currentSession.cancelPendingReset("delay_changed");
            }
            tracker.appendNote("DELAY -> " + delayMs + "ms");
        }
    }

    void setResetTarget(int targetCode) {
        if (closed) throw new IllegalStateException("Window drag service is closed");
        ResetTarget next = ResetTarget.fromCode(targetCode);
        ResetTarget prev = resetTarget;
        resetTarget = next;
        if (prev != next) {
            var currentSession = session;
            if (currentSession != null) {
                currentSession.cancelPendingReset("target_" + next.label);
            }
            tracker.appendNote("TARGET -> " + next.label);
            if (requested) {
                busy = true;
                worker.execute(this::tick);
            }
        }
    }

    void displaysChanged() {
        if (!requested || closed) return;
        displayRecheck = true;
        worker.execute(this::tick);
    }

    boolean quiescent() { return !requested && !pending && !busy && session == null; }

    void snapshot(Bundle result, List<MiracastPlatform.Screen> current) {
        Mode currentMode = mode;
        Boolean phoneState = phoneInTopology;
        ResetTarget configuredTarget = resetTarget;
        ResetTarget effectiveTarget = effectiveResetTarget(phoneState, configuredTarget);
        int configuredDelay = resetDelayMs;
        int effectiveDelay = currentMode.injectsReset ? effectiveResetDelayMs(phoneState, configuredTarget, configuredDelay) : 0;
        String targetLabel = routeTargetLabel(current, routeTarget);
        DragDiagnostics diag = tracker.snapshot();
        result.putBoolean("dragSupported", supported());
        result.putBoolean("dragAvailable", supported() && dualDisplays(current));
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
        result.putInt("dragPhoneInTopology", phoneState == null ? -1 : (phoneState ? 1 : 0));
        result.putString("dragInputMonitorProbe", inputMonitorProbe);
        result.putInt("dragApplied", applied);
        result.putInt("dragExisting", existing);
        result.putInt("dragFailed", failed);
        result.putLong("dragResets", diag.resets());
        result.putString("dragState", diag.state());
        result.putLong("dragStartEvents", diag.startEvents());
        result.putLong("dragEndEvents", diag.endEvents());
        result.putLong("dragCancelEvents", diag.cancelEvents());
        result.putLong("dragSuppressed", diag.suppressed());
        result.putLong("dragIgnored", diag.ignored());
        result.putLong("dragPendingCancelled", diag.pendingCancelled());
        result.putBoolean("dragEndSignalSeen", diag.endSignalSeen());
        result.putLong("dragLastGapMs", diag.lastGapMs());
        result.putString("dragDiagnostics", diag.format(
                currentMode, routeOwned, targetLabel, owned.size(), applied, existing, failed,
                phoneState, configuredTarget, effectiveTarget, configuredDelay, effectiveDelay, inputMonitorProbe));
        result.putString("dragError", error);
    }

    private void updatePhoneTopology(List<MiracastPlatform.Screen> current) {
        Boolean next = phoneTopology.inTopology(current);
        Boolean prev = phoneInTopology;
        if (next == null) return;
        phoneInTopology = next;
        if (!next.equals(prev)) {
            var currentSession = session;
            if (currentSession != null) {
                currentSession.cancelPendingReset("phone_topology_" + next);
            }
            tracker.appendNote("PHONE_TOPOLOGY -> " + next
                    + " (effectiveTarget=" + effectiveResetTarget(next, resetTarget).label
                    + ", effectiveDelay=" + effectiveResetDelayMs(next, resetTarget, resetDelayMs) + "ms)");
            Log.i(TAG, "Phone pointer topology changed: " + next);
        }
    }

    private void tick() {
        if (closed) return;
        try {
            loadJournal();
            if (!requested) {
                if (pending || routeOwned || !owned.isEmpty()) {
                    long now = SystemClock.elapsedRealtime();
                    if (cleanupBackoffUntil == 0 || now >= cleanupBackoffUntil) {
                        cleanup();
                    }
                }
                return;
            }
            displayRecheck = false;
            var current = screens.get();
            if (!supported() || !dualDisplays(current)) {
                requested = false;
                cleanup();
                return;
            }
            updatePhoneTopology(current);
            Mode activeMode = mode;
            if (activeMode.usesReset) {
                ResetTarget desiredTarget = effectiveResetTarget(phoneInTopology, resetTarget);
                String desiredUniqueId = resolveTargetUniqueId(current, desiredTarget);
                if (desiredTarget != ResetTarget.UNASSOCIATED && desiredUniqueId.isEmpty()) {
                    throw new IOException("Target display identity is unavailable for " + desiredTarget.label);
                }
                if (session != null && !desiredUniqueId.equals(routeTarget)) {
                    stopInput();
                    if (routeOwned) {
                        inputAssociation(null);
                        routeOwned = false;
                        routeTarget = "";
                        save();
                    }
                    tracker.appendNote("REBIND_ROUTE -> " + desiredTarget.label + " (" + routeTargetLabel(current, desiredUniqueId) + ")");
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
                        startInput(desiredTarget, desiredUniqueId);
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
            }
            if (!requested) { cleanup(); return; }
            activeMode = mode;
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
            boolean resetReady = !activeMode.usesReset || (session != null && session.alive());
            boolean compatReady = !activeMode.usesCompat || lastScan > 0;
            active = requested && resetReady && compatReady;
            error = "";
            lastLoggedError = "";
        } catch (DragCancelledException cancelled) {
            requested = false;
            active = false;
            busy = false;
            pending = true;
            stopInput();
            try { cleanup(); } catch (Exception | LinkageError ex) { recordError(ex); }
        } catch (Exception | LinkageError ex) {
            boolean shouldReport = requested || !owned.isEmpty() || routeOwned;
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

    private void recordError(Throwable ex) {
        String message = ex.toString();
        error = message;
        if (!message.equals(lastLoggedError)) {
            lastLoggedError = message;
            Log.w(TAG, "Window drag assist: " + message);
        }
    }

    private static final class DragCancelledException extends IOException {
        DragCancelledException(String message) { super(message); }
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
            if (saved.has("mode") && !saved.isNull("mode")) {
                int savedMode = saved.getInt("mode");
                if (savedMode >= MODE_FULL && savedMode <= MODE_ROUTE_ONLY) {
                    mode = Mode.fromCode(savedMode);
                }
            }
            exists = true;
        } catch (java.io.FileNotFoundException missing) {
            if (exists || PointerLayoutStore.atomicFilePresent(journal.getBaseFile())) throw missing;
        }
        loaded = true;
        pending = requested || routeOwned || !owned.isEmpty() || exists;
    }

    private void save() throws Exception {
        var root = new JSONObject();
        root.put("schema", 1);
        root.put("mode", mode.code);
        root.put("route", routeOwned);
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
                if (!dualDisplays(screens.get())) {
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
        } finally {
            busy = false;
        }
    }

    private void startInput(ResetTarget target, String targetUniqueId) throws Exception {
        if (!requested || closed) throw new DragCancelledException("Drag helper cancelled");
        if (target == ResetTarget.UNASSOCIATED) {
            if (routeOwned) {
                inputAssociation(null);
                routeOwned = false;
                routeTarget = "";
                save();
            }
        } else {
            if (targetUniqueId == null || targetUniqueId.isEmpty()) {
                throw new IOException("Target display identity is unavailable for " + target.label);
            }
            // Write-ahead journal before binding the private port to the selected display.
            routeOwned = true;
            routeTarget = targetUniqueId;
            save();
            inputAssociation(targetUniqueId);
        }
        tracker.appendNote("START_INPUT -> target=" + target.label + " (" + routeTargetLabel(targetUniqueId) + ")");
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
        private ScheduledFuture<?> pendingFuture;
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
            var thread = new Thread(() -> watch(startedAt), "dex-drag-events");
            thread.setDaemon(true); thread.start();
        }
        private boolean registered() {
            for (int id : InputDevice.getDeviceIds()) {
                var device = InputDevice.getDevice(id);
                if (device != null && DEVICE.equals(device.getName()) && device.getVendorId() == 6353 && device.getProductId() == 57005) return true;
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
                    }
                    DragDecision decision = tracker.evaluate(event, now, injects, resetPending.get());
                    if (decision == DragDecision.INJECT_RESET) {
                        int delayMs = effectiveResetDelayMs(phoneInTopology, resetTarget, resetDelayMs);
                        if (delayMs <= 0) {
                            writeReset(event, now, 0);
                        } else {
                            scheduleReset(event, now, delayMs);
                        }
                    } else if (decision != DragDecision.NO_ACTION || event.type() == DragEventType.END || event.type() == DragEventType.CANCEL) {
                        Log.i(TAG, "Drag event " + event.type() + " -> " + decision + " | " + event.detail());
                    }
                }
            } catch (Exception ex) { if (!stopped && requested && mode.usesReset) Log.w(TAG, "Drag event reader stopped", ex); }
            finally { close(); }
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
            try {
                boolean written = false;
                synchronized (ioLock) {
                    var stream = commands;
                    if (stream == null || stopped || !requested || !mode.injectsReset) return;
                    stream.write(RESET);
                    stream.flush();
                    written = true;
                }
                if (written) {
                    tracker.commitReset(elapsedMs, event, delayMs);
                    Log.i(TAG, "Drag event " + event.type() + " -> RESET (delay=" + delayMs + "ms) | " + event.detail());
                }
            } catch (Exception ex) {
                if (!stopped && requested && mode.injectsReset) {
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
            resetScheduler.shutdownNow();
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
        if (lower.contains("notifywindowdragcancel")
                || lower.contains("notifywindowdragabort")
                || (lower.contains("windowdrag") && lower.matches(".*\\b(cancel|canceled|cancelled|abort|aborted)\\b.*"))) {
            return new DragEvent(DragEventType.CANCEL, time, detail, false);
        }
        if (lower.contains("notifywindowdragend")
                || lower.contains("notifywindowdragfinish")
                || lower.contains("notifywindowdragstop")
                || (lower.contains("windowdrag") && lower.matches(".*\\b(end|ended|finish|finished|stop|stopped)\\b.*"))) {
            return new DragEvent(DragEventType.END, time, detail, false);
        }
        if (lower.contains("notifywindowdragstarted")) {
            if (isRejectedStart(lower)) {
                return new DragEvent(DragEventType.NONE, time, detail, true);
            }
            return new DragEvent(DragEventType.START, time, detail, false);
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
            long resets,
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
                String inputMonitorProbe
        ) {
            String phoneLabel = phoneInTopology == null ? "unknown" : Boolean.toString(phoneInTopology);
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
                    .append('\n')
                    .append("inputMonitorProbe=").append(inputMonitorProbe)
                    .append('\n')
                    .append("starts=").append(startEvents)
                    .append(" resets=").append(resets)
                    .append(" suppressed=").append(suppressed)
                    .append(" ignored=").append(ignored)
                    .append(" pendingCancelled=").append(pendingCancelled)
                    .append(" ends=").append(endEvents)
                    .append(" cancels=").append(cancelEvents)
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
        private long resets;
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
            resets = 0L;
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
                state = State.IDLE;
                appendLine("END -> IDLE | " + event.detail());
                return DragDecision.NO_ACTION;
            }
            if (event.type() == DragEventType.CANCEL) {
                observedEndOrCancel = true;
                cancelEvents++;
                state = State.IDLE;
                appendLine("CANCEL -> IDLE | " + event.detail());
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

        synchronized DragDiagnostics snapshot() {
            return new DragDiagnostics(
                    state.name(),
                    startEvents,
                    endEvents,
                    cancelEvents,
                    resets,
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
        stopInput();
        worker.shutdownNow(); // The persisted journal is restored on the next bind if killed before clean shutdown.
        try { inputAssociation(null); } catch (Exception | LinkageError ex) { Log.w(TAG, "Drag route cleanup deferred", ex); }
    }
}
