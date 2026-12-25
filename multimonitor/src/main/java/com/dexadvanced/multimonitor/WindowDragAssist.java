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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** DEV-only Samsung cross-display drag workaround; all system changes are owned and journaled. */
final class WindowDragAssist {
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

    interface Screens { List<MiracastPlatform.Screen> get() throws Exception; }
    private final String packageName;
    private final Screens screens;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dex-window-drag"); t.setDaemon(true); return t;
    });
    private final Set<String> owned = new LinkedHashSet<>();
    private final Set<String> attempted = new LinkedHashSet<>();
    private AtomicFile journal;
    private boolean loaded;
    private boolean routeOwned;
    private volatile boolean requested, busy, pending = true, active, closed, displayRecheck;
    private volatile int applied, existing, failed;
    private volatile long resets;
    private volatile String error = "";
    private volatile Session session;
    private long lastScan;
    private long cleanupBackoffUntil;
    private long lastSessionRestart;
    private String lastLoggedError = "";

    WindowDragAssist(String packageName, Screens screens) {
        this.packageName = packageName;
        this.screens = screens;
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

    void displaysChanged() {
        if (!requested || closed) return;
        displayRecheck = true;
        worker.execute(this::tick);
    }

    boolean quiescent() { return !requested && !pending && !busy && session == null; }

    void snapshot(Bundle result, List<MiracastPlatform.Screen> current) {
        result.putBoolean("dragSupported", supported());
        result.putBoolean("dragAvailable", supported() && dualDisplays(current));
        result.putBoolean("dragEnabled", requested);
        result.putBoolean("dragActive", active);
        result.putBoolean("dragBusy", busy);
        result.putBoolean("dragPending", pending);
        result.putInt("dragApplied", applied);
        result.putInt("dragExisting", existing);
        result.putInt("dragFailed", failed);
        result.putLong("dragResets", resets);
        result.putString("dragError", error);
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
                compatState();
                if (!requested) { cleanup(); return; }
                startInput(current);
            }
            if (!requested) { cleanup(); return; }
            if (lastScan == 0 || SystemClock.elapsedRealtime() - lastScan >= RESCAN_MS) {
                busy = true;
                try {
                    applyCompat();
                } finally {
                    busy = false;
                }
                if (!requested) { cleanup(); return; }
                lastScan = SystemClock.elapsedRealtime();
            }
            active = requested && session != null && session.alive();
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
            if (!requested || closed) break;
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

    private void cleanup() throws Exception {
        busy = true;
        active = false;
        stopInput();
        try {
            if (routeOwned) {
                inputAssociation(null);
                routeOwned = false;
                save();
            }
            if (!owned.isEmpty()) {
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
            journal.delete();
            if (PointerLayoutStore.atomicFilePresent(journal.getBaseFile())) {
                throw new IOException("Drag journal cleanup failed");
            }
            pending = false;
            attempted.clear();
            lastScan = 0;
            cleanupBackoffUntil = 0;
            lastSessionRestart = 0;
            error = "";
            lastLoggedError = "";
        } finally {
            busy = false;
        }
    }

    private void startInput(List<MiracastPlatform.Screen> current) throws Exception {
        String phone = current.stream().filter(s -> s.id() == Display.DEFAULT_DISPLAY)
                .map(MiracastPlatform.Screen::uniqueId).filter(s -> s != null && s.startsWith("local:"))
                .findFirst().orElseThrow(() -> new IOException("Internal display identity is unavailable"));
        if (!requested || closed) throw new DragCancelledException("Drag helper cancelled");
        // Named, private port derived from the actual phone display; no hard-coded Binder transaction/display ID.
        routeOwned = true;
        save();
        inputAssociation(phone);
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

    private final class Session implements AutoCloseable {
        private final Object ioLock = new Object();
        private volatile java.lang.Process mouse, logcat;
        private volatile OutputStreamWriter commands;
        private volatile boolean stopped;
        private long lastReset;
        void start() throws Exception {
            mouse = new ProcessBuilder("/system/bin/uinput", "-").redirectErrorStream(true)
                    .redirectOutput(new File("/dev/null")).start();
            if (stopped || !requested) { destroyProcess(mouse); throw new DragCancelledException("Drag helper cancelled"); }
            synchronized (ioLock) {
                commands = new OutputStreamWriter(mouse.getOutputStream(), StandardCharsets.UTF_8);
                commands.write(REGISTER + "\n"); commands.flush();
            }
            long deadline = SystemClock.elapsedRealtime() + 4000;
            while (!registered() && SystemClock.elapsedRealtime() < deadline && aliveMouse() && requested && !stopped) {
                SystemClock.sleep(100);
            }
            if (stopped || !requested) throw new DragCancelledException("Drag helper cancelled");
            if (!registered() || !aliveMouse()) throw new IOException("Virtual drag-reset mouse was not registered");
            long startedAt = System.currentTimeMillis();
            logcat = new ProcessBuilder("/system/bin/logcat", "-T", "1", "-v", "epoch", "-s", "PointerChoreographer:I")
                    .redirectErrorStream(true).start();
            if (stopped || !requested) { destroyProcess(logcat); throw new DragCancelledException("Drag helper cancelled"); }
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
                while (!stopped && requested && (line = reader.readLine()) != null) {
                    if (!isDragStart(line, startedAt)) continue;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastReset < 100 || stopped || !requested) continue;
                    synchronized (ioLock) {
                        var stream = commands;
                        if (stream == null || stopped || !requested) break;
                        stream.write(RESET);
                        stream.flush();
                    }
                    lastReset = now;
                    resets++;
                }
            } catch (Exception ex) { if (!stopped && requested) Log.w(TAG, "Drag event reader stopped", ex); }
            finally { close(); }
        }
        boolean aliveMouse() { return mouse != null && mouse.isAlive() && !stopped; }
        boolean alive() { return aliveMouse() && logcat != null && logcat.isAlive(); }
        @Override public void close() {
            stopped = true;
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
        if (line == null || !line.contains("PointerChoreographer") || !line.contains("notifyWindowDragStarted")) return false;
        try {
            String stamp = line.trim().split("\\s+", 2)[0];
            long time = (long)(Double.parseDouble(stamp) * 1000);
            return time >= startedAt && time >= System.currentTimeMillis() - 5000;
        } catch (RuntimeException ex) { return false; }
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
