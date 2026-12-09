package com.dexadvanced.multimonitor;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;

import com.dexadvanced.shizuku.WiredDisplayRecovery;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

public final class MultiMonitorService extends IMultiMonitor.Stub {
    private static final long ATTEMPT_MS = 35_000;
    private static final long SCAN_MS = 20_000;
    private static final long ENABLE_MS = 8_000;
    private static final long RESTORE_DELAY_MS = 3000;
    private static final long RESTORE_MS = 90_000;
    private static final int REPORT_SECTION_LIMIT = 24_000;
    private final int ownerUid;
    private final String packageName;
    private final Handler worker;
    private final DisplayManager displayManager;
    private final Runnable pointerSync = this::syncPointerLayout;
    private final DisplayManager.DisplayListener pointerDisplays = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { schedulePointerSync(); }
        @Override public void onDisplayChanged(int id) { schedulePointerSync(); }
        @Override public void onDisplayRemoved(int id) { schedulePointerSync(); }
    };
    private final Runnable poll = this::observeAttempt;
    private final Runnable endScan = this::finishDiscovery;
    private final Runnable scanProgress = this::observeDiscovery;
    private final Runnable waitForEnabled = this::observeEnable;
    private final Runnable restoreSetting = this::tryRestore;
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private final ReceiverDiscovery discovery = new ReceiverDiscovery();
    private MiracastPlatform platform;
    private String phase = "idle";
    private String details = "";
    private Attempt attempt;
    private String connectTarget;
    private ReceiverHistory receiverHistory;
    private PointerLayoutStore pointerLayoutStore;
    private boolean historyWriteFailed;
    private boolean scanning;
    private long scanStartedAt;
    private long scanEndsAt;
    private WirelessDisplaySetting wirelessSetting;
    private boolean restoreFailed;
    private long enableDeadline;
    private long lastConnectMillis;
    private Set<String> wiredBeforeEnable = Set.of();
    private boolean pointerListenerRegistered;
    private String pointerSyncError = "";
    private MiracastPlatform.Screen refreshedWirelessDisplay;
    private int pointerRetries;
    private String restoredPointerMembership = "";

    private static final class Attempt {
        final String address;
        final long deadline = SystemClock.elapsedRealtime() + ATTEMPT_MS;
        final Set<String> wired;
        final Set<String> baseline;
        boolean acknowledged;
        boolean hadWired;
        long wiredMissingSince = -1;
        MiracastPlatform.Screen verified;
        WiredDisplayRecovery.Target wiredForRecovery;

        Attempt(String address, List<MiracastPlatform.Screen> screens) {
            this.address = address;
            wired = screens.stream().filter(MiracastPlatform.Screen::wired)
                    .map(MiracastPlatform.Screen::uniqueId).collect(Collectors.toSet());
            hadWired = !wired.isEmpty();
            baseline = screens.stream().map(MiracastPlatform.Screen::uniqueId).collect(Collectors.toSet());
        }
    }

    public MultiMonitorService(Context context) {
        ownerUid = context.getApplicationInfo().uid;
        packageName = context.getPackageName();
        displayManager = context.getSystemService(DisplayManager.class);
        HandlerThread thread = new HandlerThread("dex-miracast");
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(this::startPointerSync);
        worker.postDelayed(restoreSetting, RESTORE_DELAY_MS);
    }

    @Override public synchronized Bundle snapshot() {
        return asShell(() -> {
            MiracastPlatform controller = platform();
            var screens = controller.screens();
            Bundle result = new Bundle();
            result.putString("pointerSyncError", pointerSyncError);
            if (!pointerListenerRegistered) schedulePointerSync();
            if (!screens.isEmpty()) {
                try {
                    result.putBundle("pointerLayout", PointerLayout.read(controller, screens));
                } catch (Exception | LinkageError error) {
                    result.putString("pointerLayoutError", error.toString());
                }
            }
            result.putString("phase", phase);
            result.putString("details", details);
            result.putBoolean("scanning", scanning);
            result.putLong("scanStartedAt", scanStartedAt);
            result.putLong("scanEndsAt", scanEndsAt);
            result.putBoolean("preparing", enableDeadline != 0);
            boolean hasRecovery = false;
            try {
                hasRecovery = setting().hasBackup();
            } catch (Exception error) {
                result.putString("recoveryError", error.toString());
            }
            result.putBoolean("pending", connectTarget != null || attempt != null && attempt.verified == null);
            result.putBoolean("historyWriteFailed", historyWriteFailed);
            try {
                var status = controller.status();
                result.putInt("feature", status.feature());
                result.putInt("activeState", status.activeState());
                result.putBoolean("wirelessDisplayBusy", !idle(status));
                result.putString("activeName", status.active() == null ? "" : status.active().name());
                result.putBoolean("canRetryRestore", restoreFailed && hasRecovery && idle(status)
                        && status.scan() == 0 && screens.stream().noneMatch(screen -> screen.type() == MiracastPlatform.TYPE_WIFI));
                boolean owned = attempt != null && sameIdentity(ownedScreen(attempt, status, screens), attempt.verified);
                result.putParcelableArrayList("receivers", receiverRows(discovery.results(), status, owned));
                try {
                    result.putParcelableArrayList("savedReceivers", receiverRows(history().read(status), status, owned));
                } catch (Exception error) {
                    result.putBoolean("historyUnavailable", true);
                }
            } catch (Exception | LinkageError error) {
                result.putString("statusError", error.toString());
                result.putParcelableArrayList("receivers", receiverRows(discovery.results(), null, false));
                if (receiverHistory != null) {
                    result.putParcelableArrayList("savedReceivers", receiverRows(receiverHistory.cached(), null, false));
                }
            }
            return result;
        });
    }

    @Override public synchronized void scan() {
        asShell(() -> {
            var status = platform().status();
            requireIdleRequest(status);
            stopOwnScan();
            discovery.beginRound(status);
            beginDiscovery(status);
            return null;
        });
    }

    private void requireIdleRequest(MiracastPlatform.Status status) {
        if (!idle(status) || attempt != null || connectTarget != null || enableDeadline != 0) {
            throw new IllegalStateException("Wireless Display is busy");
        }
    }

    private void beginDiscovery(MiracastPlatform.Status status) throws Exception {
        if (status.feature() == MiracastPlatform.WFD_ON) {
            startScan();
            return;
        }
        if (status.feature() != MiracastPlatform.WFD_OFF || status.scan() != 0 || hasLogicalWireless()) {
            throw new IllegalStateException("Wireless Display cannot be enabled for this scan");
        }
        wiredBeforeEnable = wiredIds();
        if (wiredBeforeEnable.contains(null) || wiredBeforeEnable.contains("")) {
            throw new IllegalStateException("Wired display identity unavailable");
        }
        try {
            setting().enable();
        } catch (Exception error) {
            scheduleRestore();
            throw error;
        }
        enableDeadline = SystemClock.elapsedRealtime() + ENABLE_MS;
        event("enabling", "Requested wifi_display_on=1; waiting for feature state 3");
        worker.removeCallbacks(restoreSetting);
        worker.postDelayed(restoreSetting, RESTORE_MS);
        worker.post(waitForEnabled);
    }

    @Override public synchronized void restoreWirelessDisplay() {
        asShell(() -> {
            if (attempt != null || connectTarget != null || enableDeadline != 0) throw new IllegalStateException("Wireless Display is busy");
            stopOwnScan();
            if (!restoreIfIdle()) throw new IllegalStateException("Wireless Display is still in use");
            return null;
        });
    }

    private void startScan() throws Exception {
        if (!scanning) platform().scan();
        scanning = true;
        scanStartedAt = SystemClock.elapsedRealtime();
        scanEndsAt = scanStartedAt + SCAN_MS;
        worker.removeCallbacks(endScan);
        worker.removeCallbacks(scanProgress);
        worker.postDelayed(endScan, SCAN_MS);
        worker.postDelayed(scanProgress, connectTarget != null ? 0 : 750);
        event("scan", "Wi-Fi Display");
    }

    private synchronized void observeEnable() {
        if (enableDeadline == 0) return;
        try {
            var status = platform().status();
            if (!wiredIds().containsAll(wiredBeforeEnable)) {
                enableDeadline = 0;
                event("wiredLost", "Wired display disappeared while preparing Wireless Display");
            } else if (!idle(status)) {
                enableDeadline = 0;
                event("failed", "Another Wireless Display session started");
            } else if (status.feature() == MiracastPlatform.WFD_ON) {
                enableDeadline = 0;
                startScan();
                return;
            } else if (SystemClock.elapsedRealtime() < enableDeadline) {
                worker.postDelayed(waitForEnabled, 350);
                return;
            } else {
                enableDeadline = 0;
                event("enableTimeout", "Wireless Display did not reach state 3 (state " + status.feature() + ")");
            }
        } catch (Exception | LinkageError error) {
            enableDeadline = 0;
            event("failed", error.toString());
        }
        connectTarget = null;
        scheduleRestore();
    }

    private synchronized void observeDiscovery() {
        if (!scanning || attempt != null) return;
        try {
            var controller = platform();
            var status = controller.status();
            discovery.observe(status);
            if (connectTarget != null) {
                if (!idle(status)) {
                    finish("failed", "Another Wireless Display session started");
                    return;
                }
                var receiver = status.connectableReceiver(connectTarget);
                if (receiver != null) {
                    connectDiscovered(controller, receiver, status);
                    return;
                }
            }
        } catch (Exception | LinkageError error) {
            if (connectTarget != null) {
                finish("failed", error.toString());
                return;
            }
            log("Wi-Fi Display scan: " + error);
        }
        if (scanning) worker.postDelayed(scanProgress, 500);
    }

    private synchronized void finishDiscovery() {
        if (connectTarget != null) {
            finish("receiverNotFound", "Receiver was not available during discovery");
        } else {
            try {
                var status = platform().status();
                if (status.discoveryActive()) discovery.observe(status);
                else discovery.dropStaleResults(status);
            } catch (Exception | LinkageError error) {
                log("Final Wi-Fi Display scan: " + error);
            }
            finishScan();
        }
    }

    private synchronized void tryRestore() {
        if (attempt != null || connectTarget != null || enableDeadline != 0) return;
        try {
            if (scanning || !restoreIfIdle()) worker.postDelayed(restoreSetting, RESTORE_MS);
        } catch (Exception | LinkageError error) {
            restoreFailed = true;
            log("Wireless Display restore: " + error);
        }
    }

    private boolean restoreIfIdle() throws Exception {
        if (!setting().hasBackup()) {
            restoreFailed = false;
            return true;
        }
        var status = platform().status();
        if (!idle(status) || status.scan() != 0 || hasLogicalWireless()) return false;
        setting().restore();
        restoreFailed = false;
        log("Finished Wireless Display setting recovery");
        return true;
    }

    private void scheduleRestore() {
        if (wirelessSetting == null || !wirelessSetting.hasBackup()) return;
        worker.removeCallbacks(restoreSetting);
        worker.postDelayed(restoreSetting, RESTORE_DELAY_MS);
    }

    private static boolean idle(MiracastPlatform.Status status) {
        return status.activeState() == MiracastPlatform.WFD_IDLE && status.active() == null;
    }

    private boolean hasLogicalWireless() throws Exception {
        return platform().screens().stream().anyMatch(screen -> screen.type() == MiracastPlatform.TYPE_WIFI);
    }

    private Set<String> wiredIds() throws Exception {
        return platform().screens().stream().filter(MiracastPlatform.Screen::wired)
                .map(MiracastPlatform.Screen::uniqueId).collect(Collectors.toSet());
    }

    private WirelessDisplaySetting setting() throws Exception {
        if (wirelessSetting == null) wirelessSetting = new WirelessDisplaySetting(packageName);
        return wirelessSetting;
    }

    @Override public synchronized void connect(String address) {
        asShell(() -> {
            String target = MiracastPlatform.receiverKey(address);
            if (target.isEmpty()) throw new IllegalArgumentException("Invalid Wi-Fi Direct address");
            var controller = platform();
            var status = controller.status();
            requireIdleRequest(status);
            var receiver = status.connectableReceiver(target);
            if (receiver != null) {
                connectDiscovered(controller, receiver, status);
            } else {
                if (scanning && !status.discoveryActive()) stopOwnScan();
                connectTarget = target;
                try {
                    beginDiscovery(status);
                } catch (Exception | LinkageError error) {
                    connectTarget = null;
                    throw error;
                }
            }
            return null;
        });
    }

    private void connectDiscovered(MiracastPlatform controller, MiracastPlatform.Receiver receiver,
                                   MiracastPlatform.Status status) throws Exception {
        String address = receiver.key();
        Attempt request = new Attempt(address, controller.screens());
        if (request.wired.contains(null) || request.wired.contains("")) {
            throw new IllegalStateException("Wired display identity unavailable");
        }
        discovery.remember(receiver);
        // Samsung suspends discovery when P2P negotiation starts.
        worker.removeCallbacks(endScan);
        worker.removeCallbacks(scanProgress);
        scanStartedAt = 0;
        scanEndsAt = 0;
        connectTarget = null;
        attempt = request;
        lastConnectMillis = System.currentTimeMillis();
        event("connecting", "Wi-Fi Direct, Samsung Wireless DeX mode, ownScan=" + scanning
                + ", scanState=" + status.scan() + ", wired=" + request.wired);
        try {
            controller.connect(address, () -> worker.post(() -> acknowledge(request)),
                    code -> worker.post(() -> reject(request, code)));
        } catch (Exception | LinkageError error) {
            finish("failed", error.toString());
            throw error;
        }
        worker.post(poll);
    }

    private ReceiverHistory history() throws Exception {
        if (receiverHistory == null) receiverHistory = new ReceiverHistory(packageName);
        return receiverHistory;
    }

    private PointerLayoutStore pointerLayouts() throws Exception {
        if (pointerLayoutStore == null) pointerLayoutStore = new PointerLayoutStore(packageName);
        return pointerLayoutStore;
    }

    private void savePointerLayout() {
        try {
            PointerLayout.remember(platform(), pointerLayouts());
        } catch (Exception | LinkageError error) {
            log("Save pointer layout: " + error);
        }
    }

    @Override public synchronized void removeSavedReceiver(String address) {
        asShell(() -> {
            String target = MiracastPlatform.receiverKey(address);
            if (target.isEmpty()) throw new IllegalArgumentException("Invalid Wi-Fi Direct address");
            if (target.equals(connectTarget) || attempt != null && attempt.verified == null && target.equals(attempt.address)) {
                throw new IllegalStateException("Connection is still being verified");
            }
            history().remove(target, platform().status());
            historyWriteFailed = false;
            return null;
        });
    }

    @Override public synchronized void applyPointerLayout(String revision, int movedDisplayId, float x, float y) {
        asShell(() -> {
            if (movedDisplayId < 0) throw new IllegalArgumentException("Invalid display ID");
            PointerLayout.apply(platform(), revision, movedDisplayId, x, y, null);
            savePointerLayout();
            pointerSyncError = "";
            log("Verified pointer topology after moving display #" + movedDisplayId);
            return null;
        });
    }

    private synchronized void startPointerSync() {
        if (displayManager != null) {
            try {
                displayManager.registerDisplayListener(pointerDisplays, worker);
                pointerListenerRegistered = true;
            } catch (RuntimeException error) {
                log("Display listener unavailable: " + error);
            }
        }
        schedulePointerSync();
    }

    private synchronized void schedulePointerSync() {
        pointerRetries = 8;
        if (!worker.hasCallbacks(pointerSync)) worker.postDelayed(pointerSync, 450);
    }

    private synchronized void syncPointerLayout() {
        if (attempt != null && attempt.verified == null) return;
        boolean waitingForWireless = false;
        try {
            var controller = platform();
            var status = controller.status();
            var screens = controller.screens();
            var active = WirelessOwnership.findActive(status, screens.stream()
                    .filter(screen -> screen.state() == android.view.Display.STATE_ON)
                    .collect(Collectors.toList()), Set.of(), true);
            if (status.activeState() == MiracastPlatform.WFD_IDLE) refreshedWirelessDisplay = null;
            boolean refreshAfterConnect = active != null && !sameIdentity(active, refreshedWirelessDisplay);
            waitingForWireless = refreshAfterConnect || active == null && (status.active() != null
                    || screens.stream().anyMatch(screen -> screen.type() == MiracastPlatform.TYPE_WIFI));
            if (PointerLayout.apply(controller, "", PointerLayout.REFRESH, 0f, 0f,
                    refreshAfterConnect ? active.id() : null)) {
                if (refreshAfterConnect) {
                    refreshedWirelessDisplay = active;
                    waitingForWireless = false;
                    log("Verified pointer refresh after connecting display #" + active.id());
                } else {
                    log("Synchronized pointer displays");
                }
            }
            if (!waitingForWireless) {
                waitingForWireless = true;
                var restored = PointerLayout.restoreSaved(controller, pointerLayouts(), restoredPointerMembership);
                restoredPointerMembership = restored.membership();
                if (restored.changed()) log("Restored saved display positions");
                waitingForWireless = false;
            }
            pointerSyncError = "";
        } catch (Exception | LinkageError error) {
            String message = error.toString();
            if (!pointerSyncError.equals(message)) log("Pointer topology sync: " + message);
            pointerSyncError = message;
        }
        if (waitingForWireless && pointerRetries > 0) {
            pointerRetries--;
            worker.postDelayed(pointerSync, 750);
        }
    }

    @Override public synchronized void disconnect(String address) {
        asShell(() -> {
            var controller = platform();
            var screen = ownedScreen(attempt, controller.status(), controller.screens());
            if (attempt == null || !attempt.address.equalsIgnoreCase(address) || !sameIdentity(screen, attempt.verified)) {
                throw new IllegalStateException("Ownership of the current Wireless Display cannot be verified");
            }
            savePointerLayout();
            var wired = WiredDisplayRecovery.capture();
            controller.disconnect();
            finish("disconnecting", "Requested disconnect for " + screen.uniqueId());
            recoverWiredDisplay(wired);
            return null;
        });
    }

    @Override public String report() {
        return report(true);
    }

    @Override public String connectionBaseline() {
        return report(false);
    }

    private String report(boolean includeSystemDumps) {
        return asShell(() -> {
            StringBuilder report = new StringBuilder();
            report.append("DeX Advanced Multi Monitor\n")
                    .append(java.time.Instant.now()).append(" | UID=").append(Process.myUid()).append('\n')
                    .append("Fingerprint: ").append(android.os.Build.FINGERPRINT).append('\n');
            long connectionMillis;
            synchronized (this) {
                connectionMillis = lastConnectMillis;
                for (String event : events) report.append(event).append('\n');
                var controller = platform();
                try {
                    report.append("wifi_display_on=").append(setting().readValue())
                            .append(" recovery=").append(setting().hasBackup()).append('\n');
                } catch (Exception error) {
                    report.append(error).append('\n');
                }
                try {
                    report.append("\nLogical displays / active layer stack\n");
                    for (var screen : controller.screens()) report.append(screen).append('\n');
                    var status = controller.status();
                    report.append("\nWifiDisplayStatus: feature=").append(status.feature())
                            .append(" scan=").append(status.scan()).append(" activeState=").append(status.activeState())
                            .append(" active=").append(status.active()).append('\n');
                    for (var receiver : status.receivers()) {
                        if (receiver.available()) report.append(receiver).append('\n');
                    }
                } catch (Exception | LinkageError error) {
                    report.append(error).append('\n');
                }
                try {
                    Object topology = controller.readTopology();
                    report.append("\nAndroid pointer topology\n").append(topology).append('\n');
                    report.append("Geometry managed by Android: ")
                            .append(controller.systemManagesPointerGeometry()).append('\n');
                } catch (Exception | LinkageError error) {
                    report.append("Pointer topology: ").append(error).append('\n');
                }
                report.append("\nRuntime methods (presence only)\n").append(controller.capabilities());
            }
            if (!includeSystemDumps) return report.toString();
            appendConnectionDiagnostic(report, connectionMillis);
            appendDump(report, "display");
            appendDump(report, "desktopmode");
            appendDump(report, "SurfaceFlinger", "--display-id");
            appendDump(report, "SurfaceFlinger");
            appendDump(report, "window", "displays");
            appendDump(report, "activity", "activities");
            return report.toString();
        });
    }

    @Override public synchronized void destroy() {
        int caller = Binder.getCallingUid();
        if (Process.myUid() != 2000 || (caller != ownerUid && caller != 2000)) {
            throw new SecurityException("Unexpected user service shutdown caller");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            if (pointerListenerRegistered) displayManager.unregisterDisplayListener(pointerDisplays);
            stopOwnScan();
            if (attempt == null) restoreIfIdle();
        } catch (Exception | LinkageError error) {
            log(error.toString());
        } finally {
            Binder.restoreCallingIdentity(identity);
            worker.removeCallbacksAndMessages(null);
            worker.getLooper().quitSafely();
            Process.killProcess(Process.myPid());
        }
    }

    private synchronized void acknowledge(Attempt request) {
        if (attempt != request) return;
        request.acknowledged = true;
        log("Samsung connection callback acknowledged the request");
    }

    private synchronized void reject(Attempt request, int reason) {
        if (attempt == request && request.verified == null) finish("failed", "Samsung callback reason " + reason);
    }

    private synchronized void observeAttempt() {
        Attempt request = attempt;
        if (request == null) return;
        try {
            var controller = platform();
            var screens = controller.screens();
            var status = controller.status();
            long now = SystemClock.elapsedRealtime();
            if (screens.stream().anyMatch(MiracastPlatform.Screen::wired)) {
                request.hadWired = true;
                request.wiredMissingSince = -1;
            } else if (request.hadWired && request.wiredMissingSince < 0) {
                request.wiredMissingSince = now;
            }

            var current = ownedScreen(request, status, screens);
            if (request.verified == null) {
                if (current != null) {
                    request.verified = current;
                    request.wiredForRecovery = WiredDisplayRecovery.capture();
                    finishScan();
                    try {
                        history().remember(status.active(), status);
                        historyWriteFailed = false;
                    } catch (Exception error) {
                        historyWriteFailed = true;
                        log("Save Miracast receiver: " + error);
                    }
                    event("connected", current.toString());
                    schedulePointerSync();
                } else if (now >= request.deadline) {
                    finish(request.wiredMissingSince >= 0 ? "wiredLost" : "timeout",
                            "No verified Wireless Display. No global disconnect was requested.");
                }
            } else if (!sameIdentity(current, request.verified)) {
                finish("ended", "Wireless Display changed or disconnected");
                if (idle(status)) recoverWiredDisplay(request.wiredForRecovery);
            }

            if (attempt == request && request.verified != null && sameIdentity(current, request.verified)
                    && request.wiredMissingSince >= 0 && now - request.wiredMissingSince >= 1500) {
                var latestScreens = controller.screens();
                if (latestScreens.stream().noneMatch(MiracastPlatform.Screen::wired)
                        && sameIdentity(ownedScreen(request, controller.status(), latestScreens), request.verified)) {
                    controller.disconnect();
                    finish("wiredDisconnected", "Wired display removed; requested disconnect of app-owned Miracast");
                }
            }
        } catch (Exception | LinkageError error) {
            finish("failed", error.toString());
        }
        if (attempt != null) {
            worker.postDelayed(poll, attempt.verified == null || attempt.wiredMissingSince >= 0 ? 750 : 2000);
        }
    }

    private static MiracastPlatform.Screen ownedScreen(Attempt request, MiracastPlatform.Status status,
                                                       List<MiracastPlatform.Screen> screens) {
        if (request == null) return null;
        return WirelessOwnership.match(request.address, request.acknowledged, request.baseline, status, screens);
    }

    private static boolean sameIdentity(MiracastPlatform.Screen current, MiracastPlatform.Screen original) {
        return current != null && original != null && current.id() == original.id()
                && current.uniqueId().equals(original.uniqueId());
    }

    private void recoverWiredDisplay(WiredDisplayRecovery.Target target) {
        WiredDisplayRecovery.afterWirelessEnds(target, message -> worker.post(() -> {
            synchronized (this) {
                log(message);
            }
        }));
    }

    private synchronized void finishScan() {
        try {
            stopOwnScan();
        } catch (Exception | LinkageError error) {
            log("Wireless Display scan cleanup: " + error);
        }
    }

    private void stopOwnScan() throws Exception {
        worker.removeCallbacks(endScan);
        worker.removeCallbacks(scanProgress);
        scanStartedAt = 0;
        scanEndsAt = 0;
        if (!scanning) return;
        scanning = false;
        platform().stopScan();
    }

    private MiracastPlatform platform() throws Exception {
        if (platform == null) platform = new MiracastPlatform();
        return platform;
    }

    private void finish(String state, String message) {
        worker.removeCallbacks(poll);
        if (attempt != null && attempt.verified != null) restoredPointerMembership = "";
        attempt = null;
        connectTarget = null;
        finishScan();
        event(state, message);
        schedulePointerSync();
        scheduleRestore();
    }

    private void event(String state, String message) {
        phase = state;
        details = message;
        log(state + " | " + message);
    }

    private void log(String message) {
        if (events.size() == 24) events.removeFirst();
        events.addLast(java.time.Instant.now() + " | " + message);
    }

    private <T> T asShell(Callable<T> call) {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != ownerUid) {
            throw new SecurityException("Expected app caller and Shizuku shell UID 2000");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            return call.call();
        } catch (Exception | LinkageError error) {
            synchronized (this) { log(error.toString()); }
            throw new IllegalStateException(error.toString());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private ArrayList<Bundle> receiverRows(Map<String, MiracastPlatform.Receiver> receivers,
                                           MiracastPlatform.Status status, boolean owned) {
        String activeAddress = status == null || status.active() == null ? null : status.active().address();
        var rows = new ArrayList<Bundle>();
        for (var entry : receivers.entrySet()) {
            String address = entry.getKey();
            boolean selected = attempt != null && address.equalsIgnoreCase(attempt.address);
            var row = new Bundle();
            row.putString("address", address);
            row.putString("name", entry.getValue().name());
            row.putBoolean("connecting", address.equals(connectTarget) || selected && attempt.verified == null);
            row.putBoolean("canDisconnect", selected && owned);
            row.putBoolean("disconnecting", "disconnecting".equals(phase) && address.equalsIgnoreCase(activeAddress));
            rows.add(row);
        }
        return rows;
    }

    private static void appendConnectionDiagnostic(StringBuilder output, long connectionMillis) {
        if (connectionMillis == 0) return;
        output.append("\nWi-Fi Direct connection diagnostics\n");
        var failure = java.util.regex.Pattern.compile(
                "^\\s*(\\d+)(?:\\.\\d+)?\\s+.*Failed to initiate connection to Wifi display: .*reason=(\\d+)");
        var group = java.util.regex.Pattern.compile(
                "^\\s*(\\d+)(?:\\.\\d+)?\\s+.*Aborting connection to Wifi display because the current P2P group");
        var timeout = java.util.regex.Pattern.compile(
                "^\\s*(\\d+)(?:\\.\\d+)?\\s+.*Timed out waiting for Wifi display (RTSP )?connection");
        try {
            var process = new ProcessBuilder("/system/bin/timeout", "4", "/system/bin/logcat",
                    "-d", "-v", "epoch", "-t", "2500", "WifiDisplayController:V", "*:S")
                    .redirectErrorStream(true).start();
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int matches = 0;
                while ((line = reader.readLine()) != null) {
                    var failed = failure.matcher(line);
                    var mismatch = group.matcher(line);
                    var expired = timeout.matcher(line);
                    if (matches >= 10) continue;
                    if (failed.find() && Long.parseLong(failed.group(1)) >= connectionMillis / 1000) {
                        output.append("Wi-Fi P2P connect initiation rejected (reason ")
                                .append(failed.group(2)).append(")\n");
                        matches++;
                    } else if (mismatch.find() && Long.parseLong(mismatch.group(1)) >= connectionMillis / 1000) {
                        output.append("The Wi-Fi P2P group did not contain the selected display\n");
                        matches++;
                    } else if (expired.find() && Long.parseLong(expired.group(1)) >= connectionMillis / 1000) {
                        output.append(expired.group(2) == null ? "Wi-Fi Direct connection timed out\n"
                                : "Miracast RTSP connection timed out\n");
                        matches++;
                    }
                }
                int exit = process.waitFor();
                if (exit != 0) output.append("Filtered logcat exited with ").append(exit).append('\n');
                else if (matches == 0) output.append("No matching controller entries in the recent log buffer\n");
            } finally {
                process.destroy();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            output.append(error).append('\n');
        }
    }

    private static void appendDump(StringBuilder output, String... args) {
        // dumpsys enforces a per-service deadline. Drain stdout even when the report reaches its cap.
        output.append("\n$ dumpsys ").append(String.join(" ", args)).append('\n');
        String[] command = new String[args.length + 5];
        command[0] = "/system/bin/timeout";
        command[1] = "7";
        command[2] = "/system/bin/dumpsys";
        command[3] = "-t";
        command[4] = "5";
        System.arraycopy(args, 0, command, 5, args.length);
        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            try (InputStream input = process.getInputStream()) {
                var text = new java.io.ByteArrayOutputStream();
                var buffer = new byte[4096];
                boolean truncated = false;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    int count = Math.min(read, REPORT_SECTION_LIMIT - text.size());
                    text.write(buffer, 0, count);
                    truncated |= count < read;
                }
                output.append(text.toString(StandardCharsets.UTF_8.name()));
                if (truncated) output.append("\n[Section truncated at ").append(REPORT_SECTION_LIMIT).append(" bytes]\n");
                output.append("\n[exit ").append(process.waitFor()).append("]\n");
            } finally {
                process.destroy();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            output.append(error).append('\n');
        } catch (Exception error) {
            output.append(error).append('\n');
        }
    }
}
