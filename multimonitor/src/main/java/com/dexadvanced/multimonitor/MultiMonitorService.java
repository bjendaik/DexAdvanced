package com.dexadvanced.multimonitor;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import com.dexadvanced.shizuku.WiredDisplayRecovery;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

public final class MultiMonitorService extends IMultiMonitor.Stub {
    private static final int SHELL_UID = 2000;
    private static final int FIRST_APP_UID = 10_000;
    private static final int USER_UID_RANGE = 100_000;
    private static final long ATTEMPT_MS = 35_000;
    private static final long SCAN_MS = 20_000;
    private static final long WIFI_ENABLE_MS = 12_000;
    private static final long ENABLE_MS = 8_000;
    private static final long RESTORE_DELAY_MS = 3000;
    private static final long RESTORE_MS = 90_000;
    private static final long HDCP_STABLE_MS = 3_000;
    private static final long HDCP_MAX_MS = ATTEMPT_MS + HDCP_STABLE_MS + 2_000;
    private static final long TOPOLOGY_STABLE_MS = 600;
    private final Context appContext;
    private volatile int ownerUid;
    private final String packageName;
    private final Handler worker;
    private final DisplayManager displayManager;
    private final WifiManager wifiManager;
    private final WindowDragAssist windowDrag;
    private final Runnable pointerSync = this::syncPointerLayout;
    private final DisplayManager.DisplayListener pointerDisplays = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { if (id != windowDrag.isolatedDisplayId()) { windowDrag.displaysChanged(); schedulePointerReconnect(id); } }
        @Override public void onDisplayChanged(int id) { if (id != windowDrag.isolatedDisplayId()) { windowDrag.displaysChanged(); schedulePointerSync(); } }
        @Override public void onDisplayRemoved(int id) { if (id != windowDrag.isolatedDisplayId()) { windowDrag.displaysChanged(); schedulePointerSync(); } }
    };
    private final Runnable poll = this::observeAttempt;
    private final Runnable endScan = this::finishDiscovery;
    private final Runnable scanProgress = this::observeDiscovery;
    private final Runnable waitForEnabled = this::observeEnable;
    private final Runnable restoreSetting = this::tryRestore;
    private final Runnable restoreHdcp = this::tryRestoreHdcp;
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
    private WfdHdcpConfig wfdHdcpConfig;
    private boolean restoreFailed;
    private boolean hdcpRestoreFailed;
    private String hdcpRecoveryError = "";
    private String hdcpState = "idle";
    private long enableDeadline;
    private Set<String> wiredBeforeEnable = Set.of();
    private boolean pointerListenerRegistered;
    private ContentObserver flowPointerObserver;
    private boolean flowPointerObserverRegistered;
    private String flowPointerError = "";
    private String lastFlowPointerError = "";
    private long lastFlowPointerErrorAtMs;
    private String lastFlowPointerOperation = "";
    private String pointerSyncError = "";
    private String pointerRecoveryDetail = "";
    private MiracastPlatform.Screen refreshedWirelessDisplay;
    private MiracastPlatform.Screen packageDisconnecting;
    private boolean preparingPackageChange;
    private int pointerRetries;
    private String restoredPointerMembership = "";
    private String lastObservedTopologySig = "";
    private String syncedTopologySig = "";
    private String lastObservedTopologyRev = "";
    private long topologyChangedAt;
    private final Set<Integer> connectedPointerDisplays = new java.util.HashSet<>();

    private static final class Attempt {
        final String address;
        final long deadline = SystemClock.elapsedRealtime() + ATTEMPT_MS;
        final Set<String> wired;
        final Set<String> baseline;
        final WiredDisplayPresence wiredPresence = new WiredDisplayPresence();
        boolean acknowledged;
        boolean hadWired;
        boolean hdcpModified;
        long hdcpRestoreAt;
        long hdcpRestoreDeadline;
        MiracastPlatform.Screen verified;
        WiredDisplayRecovery.Target wiredForRecovery;

        Attempt(String address, List<MiracastPlatform.Screen> screens) {
            this.address = address;
            wired = wiredIds(screens);
            hadWired = !wired.isEmpty();
            baseline = screens.stream().map(MiracastPlatform.Screen::uniqueId).collect(Collectors.toSet());
        }
    }

    public MultiMonitorService(Context context) {
        appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        packageName = resolvePackageName(context);
        ownerUid = resolveConstructorUid(context, packageName);
        displayManager = context.getSystemService(DisplayManager.class);
        wifiManager = context.getSystemService(WifiManager.class);
        HandlerThread thread = new HandlerThread("dex-miracast");
        thread.start();
        worker = new Handler(thread.getLooper());
        flowPointerObserver = new ContentObserver(worker) {
            @Override public void onChange(boolean selfChange) {
                onFlowPointerSettingChanged();
            }
        };
        windowDrag = new WindowDragAssist(
                appContext,
                packageName,
                () -> new MiracastPlatform().screens(),
                (screens, displayId) -> {
                    try {
                        return PointerLayout.displayInTopology(PointerLayout.Backend.of(new MiracastPlatform()), screens, displayId);
                    } catch (Exception | LinkageError ex) {
                        return null;
                    }
                },
                screens -> {
                    try {
                        var snap = PointerLayout.readTopologySnapshot(PointerLayout.Backend.of(new MiracastPlatform()), screens);
                        var byId = screens.stream().collect(Collectors.toMap(MiracastPlatform.Screen::id, s -> s, (a, b) -> a));
                        var out = new java.util.ArrayList<EdgeTriggerGeometry.DexTile>();
                        for (var tile : snap.tiles()) {
                            var screen = byId.get(tile.id());
                            if (screen == null || screen.virtual()) continue;
                            out.add(new EdgeTriggerGeometry.DexTile(
                                    tile.id(), tile.x(), tile.y(), tile.width(), tile.height(),
                                    screen.width(), screen.height(), screen.type()));
                        }
                        return out;
                    } catch (Exception | LinkageError ex) {
                        return java.util.List.of();
                    }
                });
        try {
            int initialFlow = FlowPointerSetting.read(appContext);
            windowDrag.setPhonePointerEnabled(initialFlow == 0 ? Boolean.FALSE : (initialFlow == 1 ? Boolean.TRUE : null));
        } catch (Exception | LinkageError ignored) {
            windowDrag.setPhonePointerEnabled(null);
        }
        worker.post(this::startPointerSync);
        worker.postDelayed(restoreSetting, RESTORE_DELAY_MS);
    }

    @Override public synchronized Bundle snapshot() {
        return asShell(() -> {
            MiracastPlatform controller = platform();
            var screens = controller.screens();
            Bundle result = new Bundle();
            if (!flowPointerObserverRegistered) registerFlowPointerObserver();
            int flowPointerState = -1;
            try {
                flowPointerState = FlowPointerSetting.read(appContext);
                flowPointerError = "";
                if (flowPointerState == 0 || flowPointerState == 1) {
                    windowDrag.setPhonePointerEnabled(flowPointerState == 1);
                } else {
                    windowDrag.setPhonePointerEnabled(null);
                }
            } catch (Exception | LinkageError error) {
                flowPointerError = error.toString();
                lastFlowPointerError = flowPointerError;
                lastFlowPointerErrorAtMs = System.currentTimeMillis();
                lastFlowPointerOperation = "read";
                windowDrag.setPhonePointerEnabled(null);
            }
            windowDrag.snapshot(result, screens);
            result.putString("flowPointerKey", FlowPointerSetting.KEY);
            result.putInt("flowPointerState", flowPointerState);
            result.putString("flowPointerError", flowPointerError);
            result.putString("lastFlowPointerError", lastFlowPointerError);
            result.putLong("lastFlowPointerErrorAtMs", lastFlowPointerErrorAtMs);
            result.putString("lastFlowPointerOperation", lastFlowPointerOperation);
            result.putString("pointerSyncError", pointerSyncError);
            if (!pointerListenerRegistered) schedulePointerSync();
            if (!screens.isEmpty()) {
                try {
                    Bundle layoutBundle = PointerLayout.read(controller, screens);
                    result.putBundle("pointerLayout", layoutBundle);
                    String currentSig = PointerLayout.topologySignature(controller, screens);
                    String currentRev = layoutBundle.getString("revision", "");
                    if (!currentSig.isEmpty() && (!currentSig.equals(lastObservedTopologySig)
                            || !currentSig.equals(syncedTopologySig))) {
                        observeTopologySignature(currentSig, SystemClock.elapsedRealtime());
                    } else if (!currentRev.isEmpty() && !currentRev.equals(lastObservedTopologyRev)
                            && !currentSig.isEmpty() && currentSig.equals(syncedTopologySig)) {
                        lastObservedTopologyRev = currentRev;
                        schedulePointerSync();
                    }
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
            boolean hasHdcpRecovery = false;
            try {
                hasHdcpRecovery = hdcpConfig().hasBackup();
            } catch (Exception error) {
                hdcpRecoveryError = error.toString();
                hdcpState = "pending_recovery";
            }
            result.putBoolean("hasHdcpRecovery", hasHdcpRecovery);
            result.putString("hdcpRecoveryError", hdcpRecoveryError);
            result.putString("hdcpState", hdcpState);
            result.putBoolean("hdcpRestoreFailed", hdcpRestoreFailed);
            boolean hasPointerRecovery = false;
            try {
                var ownership = pointerLayouts().ownership();
                hasPointerRecovery = ownership != null;
            } catch (Exception error) {
                result.putString("pointerRecoveryError", error.toString());
            }
            result.putBoolean("hasPointerRecovery", hasPointerRecovery);
            result.putString("pointerRecoveryDetail", pointerRecoveryDetail);
            result.putBoolean("pending", connectTarget != null || attempt != null && attempt.verified == null);
            result.putBoolean("ownsWirelessWork", scanning || attempt != null || connectTarget != null
                    || enableDeadline != 0 || hasRecovery || hasHdcpRecovery
                    || result.containsKey("recoveryError") || !hdcpRecoveryError.isEmpty());
            result.putBoolean("historyWriteFailed", historyWriteFailed);
            try {
                var status = controller.status();
                int wifiState = wifiState();
                result.putInt("feature", status.feature());
                result.putBoolean("canSearch", status.canSearch(wifiState));
                result.putBoolean("searchNeedsWifi", WifiRadio.needsEnable(wifiState));
                result.putInt("activeState", status.activeState());
                result.putBoolean("wirelessDisplayBusy", !idle(status));
                result.putString("activeName", status.active() == null ? "" : status.active().name());
                boolean canRetryWifi = restoreFailed && hasRecovery && idle(status)
                        && status.scan() == 0 && screens.stream().noneMatch(screen -> screen.type() == MiracastPlatform.TYPE_WIFI);
                boolean canRetryHdcp = hasHdcpRecovery && attempt == null && connectTarget == null;
                result.putBoolean("canRetryRestore", canRetryWifi || canRetryHdcp);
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
            int wifiState = wifiState();
            if (!status.canSearch(wifiState)) throw new IllegalStateException("Wireless Display cannot scan");
            stopOwnScan();
            discovery.beginRound(status);
            if (WifiRadio.needsEnable(wifiState)) {
                checkReadyToEnable(status);
                if (wifiState != WifiManager.WIFI_STATE_ENABLING) {
                    try {
                        WifiRadio.enable();
                    } catch (Exception error) {
                        event("wifiEnableFailed", error.toString());
                        return null;
                    }
                }
                waitForDiscovery("enablingWifi", "Waiting for Wi-Fi and Wireless Display", WIFI_ENABLE_MS);
            } else {
                beginDiscovery(status);
            }
            return null;
        });
    }

    private int wifiState() {
        try {
            return wifiManager == null ? WifiManager.WIFI_STATE_UNKNOWN : wifiManager.getWifiState();
        } catch (RuntimeException error) {
            return WifiManager.WIFI_STATE_UNKNOWN;
        }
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
        if (status.feature() != MiracastPlatform.WFD_OFF) {
            throw new IllegalStateException("Wireless Display cannot be enabled for this scan");
        }
        checkReadyToEnable(status);
        try {
            setting().enable();
        } catch (Exception error) {
            scheduleRestore();
            throw error;
        }
        waitForDiscovery("enabling", "Requested wifi_display_on=1; waiting for feature state 3", ENABLE_MS);
    }

    private void checkReadyToEnable(MiracastPlatform.Status status) throws Exception {
        if (status.scan() != 0 || hasLogicalWireless()) {
            throw new IllegalStateException("Wireless Display is still in use");
        }
        wiredBeforeEnable = wiredIds();
        if (wiredBeforeEnable.contains(null) || wiredBeforeEnable.contains("")) {
            throw new IllegalStateException("Wired display identity unavailable");
        }
    }

    private void waitForDiscovery(String phase, String message, long timeoutMs) {
        enableDeadline = SystemClock.elapsedRealtime() + timeoutMs;
        event(phase, message);
        worker.removeCallbacks(restoreSetting);
        worker.postDelayed(restoreSetting, RESTORE_MS);
        worker.post(waitForEnabled);
    }

    @Override public synchronized void restoreWirelessDisplay() {
        asShell(() -> {
            if (attempt != null || connectTarget != null || enableDeadline != 0) throw new IllegalStateException("Wireless Display is busy");
            stopOwnScan();
            if (hdcpConfig().hasBackup()) {
                restoreHdcpNow("manual_retry");
                if (hdcpConfig().hasBackup()) {
                    throw new IllegalStateException("Could not restore WFD HDCP config: " + hdcpRecoveryError);
                }
            }
            if (!restoreIfIdle()) throw new IllegalStateException("Wireless Display is still in use");
            return null;
        });
    }

    @Override public synchronized boolean prepareForPackageChange(boolean wirelessPending, boolean removing) {
        return asShell(() -> {
            preparingPackageChange = true;
            windowDrag.stopForPackageChange();
            if (!windowDrag.quiescent()) return false;
            worker.removeCallbacks(pointerSync);
            recoverPointerLayout();
            boolean hasHdcp = hdcpConfig().hasBackup();
            if (!scanning && attempt == null && connectTarget == null && enableDeadline == 0
                    && packageDisconnecting == null && !setting().hasBackup() && !hasHdcp) {
                return true;
            }
            var controller = platform();
            if (attempt != null) {
                var status = controller.status();
                var screen = ownedScreen(attempt, status, controller.screens());
                if (attempt.verified != null && sameIdentity(screen, attempt.verified)) {
                    disconnectOwned(controller, screen, false);
                    packageDisconnecting = screen;
                } else if (attempt.verified == null && status.active() != null
                        && attempt.address.equalsIgnoreCase(status.active().address())) {
                    controller.disconnect();
                    restoreHdcpNow("package_change");
                    return false;
                } else {
                    finish("ended", "Owned wireless session ended");
                }
            }
            enableDeadline = 0;
            connectTarget = null;
            worker.removeCallbacks(waitForEnabled);
            stopOwnScan();
            restoreHdcpNow("package_change");
            if (hdcpConfig().hasBackup()) {
                throw new IllegalStateException("Restore the temporary WFD HDCP config before updating: " + hdcpRecoveryError);
            }
            if (packageDisconnecting != null) {
                if (controller.screens().stream().anyMatch(screen -> sameIdentity(screen, packageDisconnecting))) {
                    return false;
                }
                packageDisconnecting = null;
            }
            if (restoreIfIdle()) return true;
            if (!scanning && attempt == null && connectTarget == null && enableDeadline == 0
                    && packageDisconnecting == null && setting().hasBackup()) {
                throw new IllegalStateException("Disconnect the active Wireless Display before restoring wifi_display_on");
            }
            return false;
        });
    }

    @Override public synchronized void resumeAfterPackageChange() {
        asShell(() -> {
            preparingPackageChange = false;
            windowDrag.resumeAfterPackageChange();
            schedulePointerSync();
            return null;
        });
    }

    @Override public synchronized void setWindowDragEnabled(boolean enabled) {
        asShell(() -> {
            if (enabled) {
                try {
                    int flowState = FlowPointerSetting.read(appContext);
                    windowDrag.setPhonePointerEnabled(flowState == 0 ? Boolean.FALSE : (flowState == 1 ? Boolean.TRUE : null));
                    if (flowState == 1) {
                        throw new IllegalStateException("Disable Phone Pointer before enabling window drag assistance");
                    }
                    if (flowState != 0) {
                        throw new IllegalStateException("Phone Pointer state is unknown");
                    }
                } catch (IllegalStateException ex) {
                    throw ex;
                } catch (Exception | LinkageError error) {
                    windowDrag.setPhonePointerEnabled(null);
                    throw new IllegalStateException("Phone Pointer state is unknown", error);
                }
                if (preparingPackageChange || !windowDrag.canEnable(platform().screens())) {
                    throw new IllegalStateException("Connect two external displays with Phone Pointer OFF before enabling window drag");
                }
            }
            windowDrag.setEnabled(enabled);
            return null;
        });
    }

    @Override public synchronized void setWindowDragMode(int mode) {
        asShell(() -> {
            windowDrag.setMode(mode);
            return null;
        });
    }

    @Override public synchronized void setWindowDragResetDelay(int delayMs) {
        asShell(() -> {
            windowDrag.setResetDelay(delayMs);
            return null;
        });
    }

    @Override public synchronized void setWindowDragResetTarget(int target) {
        asShell(() -> {
            windowDrag.setResetTarget(target);
            return null;
        });
    }

    @Override public synchronized void setWindowDragEdgeThresholdDp(int thresholdDp) {
        asShell(() -> {
            windowDrag.setEdgeThresholdDp(thresholdDp);
            return null;
        });
    }

    @Override public synchronized void setFlowPointerToDeviceScreen(boolean enabled) {
        asShell(() -> {
            try {
                if (enabled) {
                    // Enforce strict mutual exclusion BEFORE enabling Phone Pointer topology.
                    windowDrag.onPhonePointerEnabling();
                }
                FlowPointerSetting.write(appContext, enabled);
                flowPointerError = "";
                onFlowPointerSettingChanged();
                return null;
            } catch (Exception | LinkageError error) {
                flowPointerError = error.toString();
                lastFlowPointerError = flowPointerError;
                lastFlowPointerErrorAtMs = System.currentTimeMillis();
                lastFlowPointerOperation = "write";
                throw error;
            }
        });
    }

    @Override public String probeSamsungDragApis() {
        return asShell(() -> "Retired in DEV12");
    }

    @Override public String collectEdgeSnapDiagnostic() {
        return asShell(() -> windowDrag.buildEdgeSnapDiagnosticReport(platform().screens()));
    }

    @Override public String probeNativeTransfer() {
        return asShell(() -> windowDrag.probeNativeTransferCapabilities());
    }

    @Override public Bundle listActiveTasks() {
        return asShell(() -> windowDrag.listTransferableTasks(platform().screens()));
    }

    @Override public String testNativeTransfer(int taskId, int targetDisplayId, String methodKey) {
        return asShell(() -> windowDrag.testNativeTaskTransfer(taskId, targetDisplayId, methodKey, platform().screens()));
    }

    @Override public void setEdgeSnapRecoveryEnabled(boolean enabled) {
        asShell(() -> {
            windowDrag.setRecoveryEnabled(enabled);
            return null;
        });
    }

    @Override public void setNativeTransferMode(int modeCode) {
        asShell(() -> {
            windowDrag.setTransferMode(modeCode);
            return null;
        });
    }

    @Override public String probeDragHandoff() {
        return asShell(() -> windowDrag.probeDragHandoff(platform().screens()));
    }

    @Override public String testExactDeskTransfer(int taskId, int targetDisplayId, int targetDeskId) {
        return asShell(() -> windowDrag.testExactDeskTransfer(taskId, targetDisplayId, targetDeskId, platform().screens()));
    }

    @Override public void setLegacyResetExperiment(boolean enabled, boolean immediateOnDragStart, int targetCode) {
        asShell(() -> {
            windowDrag.setLegacyResetExperiment(enabled, immediateOnDragStart, targetCode);
            return null;
        });
    }

    @Override public void setForceDev2Baseline(boolean enabled) {
        asShell(() -> {
            windowDrag.setForceDev2Baseline(enabled);
            return null;
        });
    }

    @Override public synchronized void restorePointerLayout() {
        asShell(() -> {
            recoverPointerLayout();
            return null;
        });
    }

    private void recoverPointerLayout() throws Exception {
        var layouts = pointerLayouts();
        var ownership = layouts.ownership();
        if (ownership == null) return;
        // Keep the saved profile, but do not create a new journal after cleanup.
        // The next explicit edit can re-enable normal profile restoration on reconnect.
        layouts.pauseRestore();
        worker.removeCallbacks(pointerSync);
        try {
            var result = PointerLayout.recoverOwned(platform(), ownership);
            pointerRecoveryDetail = result.state() + ": " + result.detail();
            log(pointerRecoveryDetail);
            if (!result.complete()) throw new IllegalStateException(pointerRecoveryDetail);
            layouts.saveOwnership(null);
            restoredPointerMembership = "";
            lastObservedTopologySig = "";
            syncedTopologySig = "";
            lastObservedTopologyRev = "";
            topologyChangedAt = 0;
            connectedPointerDisplays.clear();
        } catch (Exception | LinkageError error) {
            pointerRecoveryDetail = error.getMessage() == null ? error.toString() : error.getMessage();
            throw error;
        }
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
            boolean waitingForWifi = "enablingWifi".equals(phase);
            int radio = waitingForWifi ? wifiState() : WifiManager.WIFI_STATE_UNKNOWN;
            if (!wiredIds().containsAll(wiredBeforeEnable)) {
                enableDeadline = 0;
                event("wiredLost", "Wired display disappeared while preparing Wireless Display");
            } else if (!idle(status)) {
                enableDeadline = 0;
                event("failed", "Another Wireless Display session started");
            } else if (waitingForWifi && !WifiRadio.needsEnable(radio) && status.canDiscover()) {
                enableDeadline = 0;
                beginDiscovery(status);
                return;
            } else if (!waitingForWifi && status.feature() == MiracastPlatform.WFD_ON) {
                enableDeadline = 0;
                startScan();
                return;
            } else if (SystemClock.elapsedRealtime() < enableDeadline) {
                worker.postDelayed(waitForEnabled, 350);
                return;
            } else {
                enableDeadline = 0;
                if (waitingForWifi && radio != WifiManager.WIFI_STATE_ENABLED) {
                    event("wifiEnableTimeout", "Android did not report Wi-Fi enabled");
                } else {
                    event("enableTimeout", "Wireless Display did not become ready (state " + status.feature() + ")");
                }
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
        if (attempt == null && connectTarget == null) {
            restoreHdcpNow("auto_recovery");
        } else if (attempt != null && attempt.hdcpRestoreDeadline > 0
                && SystemClock.elapsedRealtime() >= attempt.hdcpRestoreDeadline) {
            restoreHdcpNow("deadline_recovery");
        }
        if (hdcpRestoreFailed) {
            worker.removeCallbacks(restoreSetting);
            worker.postDelayed(restoreSetting, 5_000);
        }
        if (attempt != null || connectTarget != null || enableDeadline != 0) return;
        try {
            if (scanning || !restoreIfIdle()) worker.postDelayed(restoreSetting, RESTORE_MS);
        } catch (Exception | LinkageError error) {
            restoreFailed = true;
            log("Wireless Display restore: " + error);
        }
    }

    private synchronized void tryRestoreHdcp() {
        if (attempt != null && attempt.verified == null
                && (attempt.hdcpRestoreDeadline == 0 || SystemClock.elapsedRealtime() < attempt.hdcpRestoreDeadline)) {
            return;
        }
        if (attempt != null) attempt.hdcpRestoreAt = 0;
        restoreHdcpNow("session_stable");
    }

    private boolean hasHdcpBackupSafe() {
        try {
            return hdcpConfig().hasBackup();
        } catch (Exception | LinkageError error) {
            return true;
        }
    }

    private void prepareHdcpForConnect(Attempt request) throws Exception {
        var config = hdcpConfig();
        if (config.hasBackup()) {
            restoreHdcpNow("before_connect");
            if (config.hasBackup()) {
                throw new IllegalStateException("Previous WFD HDCP config recovery is pending: " + hdcpRecoveryError);
            }
        }
        try {
            var outcome = config.applyTemporaryHdcpOff();
            if (outcome == WfdHdcpConfig.ApplyResult.APPLIED) {
                request.hdcpModified = true;
                request.hdcpRestoreDeadline = SystemClock.elapsedRealtime() + HDCP_MAX_MS;
                hdcpState = "applied";
                log("WFD HDCP config: temporarily set hdcp off");
            } else {
                request.hdcpModified = false;
                hdcpState = "already_off";
                log("WFD HDCP config: hdcp off already configured externally");
            }
            hdcpRestoreFailed = false;
            hdcpRecoveryError = "";
        } catch (Exception | LinkageError error) {
            hdcpState = hasHdcpBackupSafe() ? "pending_recovery" : "error";
            hdcpRestoreFailed = hasHdcpBackupSafe();
            hdcpRecoveryError = error.toString();
            restoreHdcpNow("apply_failed");
            event("failed", "WFD HDCP config: " + error);
            throw error;
        }
    }

    private void restoreHdcpNow(String reason) {
        worker.removeCallbacks(restoreHdcp);
        try {
            var config = hdcpConfig();
            if (!config.hasBackup()) {
                hdcpRestoreFailed = false;
                return;
            }
            var outcome = config.restore();
            hdcpRestoreFailed = false;
            hdcpRecoveryError = "";
            hdcpState = switch (outcome) {
                case RESTORED -> "restored";
                case ALREADY_ORIGINAL -> "already_original";
                case EXTERNAL_MODIFIED_PRESERVED -> "preserved_external";
                case NO_JOURNAL -> "idle";
            };
            log("WFD HDCP config (" + reason + "): " + hdcpState);
        } catch (Exception | LinkageError error) {
            hdcpRestoreFailed = true;
            hdcpRecoveryError = error.toString();
            hdcpState = "pending_recovery";
            log("WFD HDCP restore failed (" + reason + "): " + hdcpRecoveryError);
            worker.removeCallbacks(restoreSetting);
            worker.postDelayed(restoreSetting, 5_000);
        }
    }

    private boolean restoreIfIdle() throws Exception {
        if (!setting().hasBackup()) {
            restoreFailed = false;
            return true;
        }
        if ("1".equals(setting().readValue())) {
            var status = platform().status();
            if (!idle(status) || status.scan() != 0 || hasLogicalWireless()) return false;
        }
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
        return wiredIds(platform().screens());
    }

    private static Set<String> wiredIds(List<MiracastPlatform.Screen> screens) {
        return screens.stream().filter(MiracastPlatform.Screen::wired)
                .map(MiracastPlatform.Screen::uniqueId).collect(Collectors.toSet());
    }

    private WirelessDisplaySetting setting() throws Exception {
        if (wirelessSetting == null) wirelessSetting = new WirelessDisplaySetting(packageName);
        return wirelessSetting;
    }

    private WfdHdcpConfig hdcpConfig() throws Exception {
        if (wfdHdcpConfig == null) wfdHdcpConfig = new WfdHdcpConfig(packageName);
        return wfdHdcpConfig;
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
        prepareHdcpForConnect(request);
        discovery.remember(receiver);
        // Samsung suspends discovery when P2P negotiation starts.
        worker.removeCallbacks(endScan);
        worker.removeCallbacks(scanProgress);
        scanStartedAt = 0;
        scanEndsAt = 0;
        connectTarget = null;
        attempt = request;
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
            var controller = platform();
            PointerLayout.apply(controller, revision, movedDisplayId, x, y, null, pointerLayouts());
            pointerLayouts().resumeRestore();
            preparingPackageChange = false;
            connectedPointerDisplays.clear();
            savePointerLayout();
            try {
                var afterScreens = controller.screens();
                String sig = PointerLayout.topologySignature(controller, afterScreens);
                if (!sig.isEmpty()) {
                    lastObservedTopologySig = sig;
                    syncedTopologySig = sig;
                    topologyChangedAt = 0;
                }
                lastObservedTopologyRev = PointerLayout.read(controller, afterScreens).getString("revision", "");
            } catch (Exception | LinkageError ignored) {
                // Next sync will refresh signature if topology read failed right after commit.
            }
            pointerSyncError = "";
            pointerRecoveryDetail = "";
            log("Verified pointer topology after moving display #" + movedDisplayId);
            return null;
        });
    }

    private synchronized void observeTopologySignature(String currentSig, long now) {
        if (preparingPackageChange || currentSig.isEmpty()) return;
        if (!currentSig.equals(lastObservedTopologySig)) {
            lastObservedTopologySig = currentSig;
            topologyChangedAt = now;
            restoredPointerMembership = "";
            worker.removeCallbacks(pointerSync);
            pointerRetries = 8;
            worker.postDelayed(pointerSync, TOPOLOGY_STABLE_MS);
        } else if (!currentSig.equals(syncedTopologySig) && !worker.hasCallbacks(pointerSync)) {
            long remaining = topologyChangedAt > 0
                    ? Math.max(0L, TOPOLOGY_STABLE_MS - (now - topologyChangedAt))
                    : 0L;
            worker.postDelayed(pointerSync, remaining);
        }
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
        registerFlowPointerObserver();
        try {
            int state = FlowPointerSetting.read(appContext);
            windowDrag.setPhonePointerEnabled(state == 0 ? Boolean.FALSE : (state == 1 ? Boolean.TRUE : null));
        } catch (Exception | LinkageError ignored) {
            windowDrag.setPhonePointerEnabled(null);
        }
        schedulePointerSync();
    }

    private synchronized void registerFlowPointerObserver() {
        if (flowPointerObserverRegistered || appContext == null || flowPointerObserver == null) return;
        try {
            appContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(FlowPointerSetting.KEY), false, flowPointerObserver);
            flowPointerObserverRegistered = true;
        } catch (RuntimeException error) {
            flowPointerError = error.toString();
            lastFlowPointerError = flowPointerError;
            lastFlowPointerErrorAtMs = System.currentTimeMillis();
            lastFlowPointerOperation = "observer";
            log("Flow pointer observer unavailable: " + error);
        }
    }

    private synchronized void onFlowPointerSettingChanged() {
        if (preparingPackageChange) return;
        try {
            int state = FlowPointerSetting.read(appContext);
            windowDrag.setPhonePointerEnabled(state == 0 ? Boolean.FALSE : (state == 1 ? Boolean.TRUE : null));
        } catch (Exception | LinkageError ignored) {
            windowDrag.setPhonePointerEnabled(null);
        }
        windowDrag.displaysChanged();
        worker.postDelayed(() -> {
            if (!preparingPackageChange) windowDrag.displaysChanged();
        }, 500L);
        schedulePointerSync();
    }

    private synchronized void schedulePointerSync() {
        if (preparingPackageChange) return;
        pointerRetries = 8;
        if (!worker.hasCallbacks(pointerSync)) worker.postDelayed(pointerSync, 450);
    }

    private synchronized void schedulePointerReconnect(int displayId) {
        if (preparingPackageChange) return;
        connectedPointerDisplays.add(displayId);
        schedulePointerSync();
    }

    private synchronized void syncPointerLayout() {
        if (preparingPackageChange || attempt != null && attempt.verified == null) return;
        if (windowDrag.hasActiveNativeDrag()) {
            worker.removeCallbacks(pointerSync);
            worker.postDelayed(pointerSync, 500L);
            return;
        }
        boolean waitingForWireless = false;
        try {
            var controller = platform();
            var status = controller.status();
            var screens = controller.screens();
            long now = SystemClock.elapsedRealtime();
            boolean stableSameTopology = false;
            if (!screens.isEmpty()) {
                try {
                    String currentSig = PointerLayout.topologySignature(controller, screens);
                    if (!currentSig.isEmpty()) {
                        if (!currentSig.equals(lastObservedTopologySig)) {
                            observeTopologySignature(currentSig, now);
                            return;
                        }
                        if (topologyChangedAt > 0 && now - topologyChangedAt < TOPOLOGY_STABLE_MS) {
                            long waitMs = Math.max(100L, TOPOLOGY_STABLE_MS - (now - topologyChangedAt));
                            worker.removeCallbacks(pointerSync);
                            worker.postDelayed(pointerSync, waitMs);
                            return;
                        }
                        stableSameTopology = !syncedTopologySig.isEmpty() && syncedTopologySig.equals(currentSig);
                        if (!syncedTopologySig.isEmpty() && !syncedTopologySig.equals(currentSig)) {
                            log("Pointer topology settled: " + syncedTopologySig + " -> " + currentSig);
                        }
                        topologyChangedAt = 0;
                    }
                } catch (UnsupportedOperationException unavailable) {
                    // Older firmware without DisplayTopology.
                }
            }
            var active = WirelessOwnership.findActive(status, screens.stream()
                    .filter(screen -> screen.state() == android.view.Display.STATE_ON)
                    .collect(Collectors.toList()), Set.of(), true);
            if (status.activeState() == MiracastPlatform.WFD_IDLE) refreshedWirelessDisplay = null;
            boolean refreshAfterConnect = active != null && !sameIdentity(active, refreshedWirelessDisplay);
            waitingForWireless = refreshAfterConnect || active == null && (status.active() != null
                    || screens.stream().anyMatch(screen -> screen.type() == MiracastPlatform.TYPE_WIFI));
            if (PointerLayout.apply(controller, "", PointerLayout.REFRESH, 0f, 0f,
                    refreshAfterConnect ? active.id() : null, null)) {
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
                var layouts = pointerLayouts();
                var ownership = layouts.ownership();
                if (stableSameTopology && connectedPointerDisplays.isEmpty() && !layouts.isRestorePaused()) {
                    if (PointerLayout.syncExternalEdit(controller, layouts, ownership)) {
                        log("Synced external pointer layout edit from Samsung Settings");
                    }
                } else if (PointerLayout.canRestoreProfile(ownership, layouts.isRestorePaused())) {
                    var restored = PointerLayout.restoreSaved(controller, layouts, restoredPointerMembership, ownership,
                            connectedPointerDisplays);
                    restoredPointerMembership = restored.membership();
                    connectedPointerDisplays.retainAll(screens.stream().map(MiracastPlatform.Screen::id).collect(Collectors.toSet()));
                    if (!restoredPointerMembership.isEmpty()) connectedPointerDisplays.clear();
                    if (restored.changed()) log("Restored saved display positions");
                } else {
                    connectedPointerDisplays.clear();
                }
                try {
                    var afterScreens = controller.screens();
                    String afterSig = PointerLayout.topologySignature(controller, afterScreens);
                    if (!afterSig.isEmpty()) {
                        lastObservedTopologySig = afterSig;
                        syncedTopologySig = afterSig;
                        lastObservedTopologyRev = PointerLayout.read(controller, afterScreens).getString("revision", "");
                    }
                } catch (UnsupportedOperationException unavailable) {
                    // Older firmware without DisplayTopology.
                }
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
            disconnectOwned(controller, screen, true);
            return null;
        });
    }

    private void disconnectOwned(MiracastPlatform controller, MiracastPlatform.Screen screen, boolean rememberLayout) throws Exception {
        if (rememberLayout) savePointerLayout();
        var wired = WiredDisplayRecovery.capture();
        controller.disconnect();
        finish("disconnecting", "Requested disconnect for " + screen.uniqueId());
        recoverWiredDisplay(wired);
    }

    @Override public synchronized void destroy() {
        verifyCaller(true);
        long identity = Binder.clearCallingIdentity();
        try {
            windowDrag.destroy();
            if (pointerListenerRegistered) displayManager.unregisterDisplayListener(pointerDisplays);
            if (flowPointerObserverRegistered && appContext != null && flowPointerObserver != null) {
                appContext.getContentResolver().unregisterContentObserver(flowPointerObserver);
                flowPointerObserverRegistered = false;
            }
            stopOwnScan();
            restoreHdcpNow("service_destroy");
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
            var activeWired = wiredIds(screens);
            request.hadWired |= !activeWired.isEmpty();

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
                    if (request.hdcpModified || hasHdcpBackupSafe()) {
                        long remainingCap = request.hdcpRestoreDeadline > 0
                                ? Math.max(0L, request.hdcpRestoreDeadline - now)
                                : HDCP_STABLE_MS;
                        long delay = Math.min(HDCP_STABLE_MS, remainingCap);
                        request.hdcpRestoreAt = now + delay;
                        worker.removeCallbacks(restoreHdcp);
                        worker.postDelayed(restoreHdcp, delay);
                    }
                    event("connected", current.toString());
                    schedulePointerSync();
                } else if (now >= request.deadline) {
                    finish(request.hadWired && activeWired.isEmpty() ? "wiredLost" : "timeout",
                            "No verified Wireless Display. No global disconnect was requested.");
                }
            } else if (!sameIdentity(current, request.verified)) {
                finish("ended", "Wireless Display changed or disconnected");
                if (idle(status)) recoverWiredDisplay(request.wiredForRecovery);
            } else if (request.hdcpRestoreAt > 0 && now >= request.hdcpRestoreAt && hasHdcpBackupSafe()) {
                request.hdcpRestoreAt = 0;
                restoreHdcpNow("session_stable");
            }

            if (attempt == request && request.hdcpRestoreDeadline > 0
                    && now >= request.hdcpRestoreDeadline && hasHdcpBackupSafe()) {
                request.hdcpRestoreAt = 0;
                restoreHdcpNow("deadline");
            }

            // Start watching for cable removal only after the Wi-Fi display is verified.
            if (attempt == request && sameIdentity(current, request.verified)
                    && request.wiredPresence.confirmDetach(activeWired, now,
                        WiredDisplayRecovery::connectedPhysicalDisplayIds)) {
                var latestScreens = controller.screens();
                if (request.wiredPresence.confirmDetach(wiredIds(latestScreens), SystemClock.elapsedRealtime(),
                        WiredDisplayRecovery::connectedPhysicalDisplayIds)
                        && sameIdentity(ownedScreen(request, controller.status(), latestScreens), request.verified)) {
                    controller.disconnect();
                    finish("wiredDisconnected", "Confirmed physical wired display removal; disconnected app-owned Miracast");
                }
            }
        } catch (Exception | LinkageError error) {
            finish("failed", error.toString());
        }
        if (attempt != null) {
            boolean waitingFast = attempt.verified == null
                    || attempt.hdcpRestoreAt > 0
                    || attempt.wiredPresence.awaitingDetachConfirmation();
            worker.postDelayed(poll, waitingFast ? 750 : 2000);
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
        WiredDisplayRecovery.afterWirelessEnds(target, this::log);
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
        platform().stopScan();
        scanning = false;
    }

    private MiracastPlatform platform() throws Exception {
        if (platform == null) platform = new MiracastPlatform();
        return platform;
    }

    private void finish(String state, String message) {
        worker.removeCallbacks(poll);
        worker.removeCallbacks(restoreHdcp);
        if (attempt != null && attempt.verified != null) restoredPointerMembership = "";
        attempt = null;
        connectTarget = null;
        finishScan();
        restoreHdcpNow("session_" + state);
        event(state, message);
        schedulePointerSync();
        scheduleRestore();
        windowDrag.displaysChanged();
    }

    private void event(String state, String message) {
        phase = state;
        details = message;
        log(state);
    }

    private void log(String message) {
        Log.d("DeXMultiMonitor", message);
    }

    private <T> T asShell(Callable<T> call) {
        verifyCaller(false);
        long identity = Binder.clearCallingIdentity();
        try {
            return call.call();
        } catch (Exception | LinkageError error) {
            log(error.toString());
            throw new IllegalStateException(error.toString());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void verifyCaller(boolean allowShellCaller) {
        int myUid = Process.myUid();
        int callingUid = Binder.getCallingUid();
        CallerDecision decision = verifyCaller(myUid, callingUid, packageName, ownerUid, allowShellCaller,
                new PackageLookup() {
                    @Override public int packageUid(String pkg) { return queryPackageUid(appContext, pkg); }
                    @Override public String[] packagesForUid(int uid) { return queryPackagesForUid(appContext, uid); }
                });
        if (!decision.allowed()) {
            log("Security rejection: " + decision.reason());
            throw new SecurityException(decision.reason());
        }
        if (decision.resolvedUid() >= FIRST_APP_UID) {
            ownerUid = decision.resolvedUid();
        }
    }

    record CallerDecision(boolean allowed, int resolvedUid, String reason) {}

    interface PackageLookup {
        int packageUid(String pkg);
        String[] packagesForUid(int uid);
    }

    static CallerDecision verifyCaller(
            int myUid,
            int callingUid,
            String packageName,
            int constructorUid,
            boolean allowShellCaller,
            PackageLookup lookup
    ) {
        int liveUid = -1;
        String[] callerPackages = null;
        if (lookup != null) {
            if (packageName != null && !packageName.isEmpty()) liveUid = lookup.packageUid(packageName);
            if (callingUid > 0) callerPackages = lookup.packagesForUid(callingUid);
        }
        String diag = "myUid=" + myUid + ", callingUid=" + callingUid
                + ", ownerUid=" + constructorUid + ", pmUid=" + liveUid
                + ", packageName=" + packageName
                + ", callerPackages=" + (callerPackages == null ? "null" : Arrays.toString(callerPackages));
        if (myUid != SHELL_UID) {
            return new CallerDecision(false, constructorUid,
                    "Expected app caller and Shizuku shell UID 2000 (" + diag + ")");
        }
        if (allowShellCaller && callingUid == SHELL_UID) {
            return new CallerDecision(true, liveUid >= FIRST_APP_UID ? liveUid : constructorUid, "");
        }
        if (packageName == null || packageName.isEmpty()
                || "android".equals(packageName) || "com.android.shell".equals(packageName)) {
            return new CallerDecision(false, constructorUid,
                    "Expected app package context for MultiMonitor (" + diag + ")");
        }
        if (callingUid < FIRST_APP_UID || callingUid == SHELL_UID) {
            return new CallerDecision(false, constructorUid,
                    "Expected app caller and Shizuku shell UID 2000 (" + diag + ")");
        }
        boolean matchedPackage = callerPackages != null && Arrays.asList(callerPackages).contains(packageName);
        if (liveUid >= FIRST_APP_UID) {
            boolean sameUid = callingUid == liveUid;
            boolean secondaryUserSameApp = (callingUid % USER_UID_RANGE) == (liveUid % USER_UID_RANGE) && matchedPackage;
            if (sameUid || secondaryUserSameApp) {
                return new CallerDecision(true, callingUid, "");
            }
            return new CallerDecision(false, liveUid,
                    "Expected app caller and Shizuku shell UID 2000 (" + diag + ")");
        }
        if (matchedPackage) {
            return new CallerDecision(true, callingUid, "");
        }
        if (callerPackages == null && constructorUid >= FIRST_APP_UID && callingUid == constructorUid) {
            return new CallerDecision(true, constructorUid, "");
        }
        return new CallerDecision(false, constructorUid,
                "Expected app caller and Shizuku shell UID 2000 (" + diag + ")");
    }

    private static String resolvePackageName(Context context) {
        String pkg = context.getPackageName();
        ApplicationInfo info = context.getApplicationInfo();
        String infoPkg = info == null ? null : info.packageName;
        if (pkg != null && !pkg.isEmpty() && !"android".equals(pkg) && !"com.android.shell".equals(pkg)) {
            return pkg;
        }
        if (infoPkg != null && !infoPkg.isEmpty() && !"android".equals(infoPkg) && !"com.android.shell".equals(infoPkg)) {
            return infoPkg;
        }
        return pkg != null ? pkg : "";
    }

    private static int resolveConstructorUid(Context context, String packageName) {
        ApplicationInfo info = context.getApplicationInfo();
        int uid = info != null ? info.uid : -1;
        int pmUid = queryPackageUid(context, packageName);
        return pmUid >= FIRST_APP_UID ? pmUid : uid;
    }

    private static int queryPackageUid(Context context, String packageName) {
        if (context == null || packageName == null || packageName.isEmpty()) return -1;
        PackageManager pm = context.getPackageManager();
        if (pm == null) return -1;
        try {
            return pm.getPackageUid(packageName, 0);
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            return -1;
        }
    }

    private static String[] queryPackagesForUid(Context context, int uid) {
        if (context == null || uid <= 0) return null;
        PackageManager pm = context.getPackageManager();
        if (pm == null) return null;
        try {
            return pm.getPackagesForUid(uid);
        } catch (RuntimeException error) {
            return null;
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
}
