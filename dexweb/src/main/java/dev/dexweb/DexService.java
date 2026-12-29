package dev.dexweb;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;

import com.dexadvanced.notifications.ActivityNotifications;
import com.dexadvanced.notifications.ActivityNotifications.Slot;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class DexService extends Service implements LanServer.Desktop {
    private static final int NOTIFICATION_ID = 0x445857;
    private static final long IDLE_TIMEOUT_MS = 60_000;
    static final String DIRECT_ACCESS = "directAccess";
    static final String VIRTUAL_WIDTH = "virtualWidth";
    static final String VIRTUAL_HEIGHT = "virtualHeight";
    static final String VIRTUAL_DPI = "virtualDpi";
    static final String NETWORK = "network";
    static final String STOP = "dev.dexweb.STOP";
    static volatile DexService current;
    private static volatile DexService stoppingCapture;
    static volatile String lastFailure = "";
    static volatile DexWeb.SessionFailure lastSessionFailure = DexWeb.SessionFailure.NONE;
    static volatile boolean wirelessDisplayBusy;
    private static final Set<Runnable> observers = new CopyOnWriteArraySet<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final IBinder lifetime = new Binder();
    private final Object resources = new Object();
    private final IBinder.DeathRecipient disconnected = () ->
            failCapture(DexWeb.SessionFailure.SHIZUKU_DISCONNECTED, getString(R.string.web_shizuku_disconnected));
    private volatile boolean live = true;
    private volatile LanServer server;
    private volatile ParcelFileDescriptor reader;
    private volatile IShellDisplay shell;
    private volatile Thread captureWorker;
    private volatile boolean captureCleanupFailed;
    private volatile String descriptor = "";
    private volatile boolean videoReady;
    private volatile VirtualPreset virtualPreset;
    private volatile InternalDisplay internalDisplay;
    record InternalDisplay(int id, String name) {}
    private record ResizeRequest(VirtualPreset preset, boolean savePreset) {}
    private record StreamRate(float framesPerSecond, long sampledAt) {}
    private final AtomicReference<ResizeRequest> virtualResize = new AtomicReference<>();
    private volatile StreamRate virtualRate;
    private PowerManager.WakeLock wakeLock;
    private final Runnable stopIdle = () -> {
        LanServer active = server;
        if (live && active != null && !active.directAccessEnabled() && active.closeIfIdle(IDLE_TIMEOUT_MS)) {
            String reason = getString(R.string.web_idle_stop);
            if (lastFailure.isEmpty()) lastFailure = reason;
            finish(reason);
        }
    };

    static void addObserver(Runnable observer) { observers.add(observer); }

    static void removeObserver(Runnable observer) { observers.remove(observer); }

    private static void notifyObservers() {
        for (Runnable observer : observers) observer.run();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (!DexWeb.isSupported()) { stopSelf(); return START_NOT_STICKY; }
        if (intent == null || STOP.equals(intent.getAction())) {
            finish(getString(R.string.web_stop_requested));
            return START_NOT_STICKY;
        }
        if (current == this) return START_NOT_STICKY;
        if (com.dexadvanced.sdk.CoreServices.packageChange().isPreparingFor("dexweb") || stoppingCapture != null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        descriptor = getString(R.string.web_open_display);
        current = this;
        lastFailure = "";
        lastSessionFailure = DexWeb.SessionFailure.NONE;
        wirelessDisplayBusy = false;
        notifyObservers();
        ActivityNotifications.start(this, Slot.WEB, notification(getString(R.string.web_open_display)), 0);
        String address = intent.getStringExtra(NETWORK);
        if (address == null) {
            finish(getString(R.string.web_no_config));
        } else if (!DexWeb.isPhoneUnlocked(this)) {
            failCapture(DexWeb.SessionFailure.PHONE_LOCKED, getString(R.string.web_unlock_required));
        } else {
            int virtualWidth = intent.getIntExtra(VIRTUAL_WIDTH, 0);
            int virtualHeight = intent.getIntExtra(VIRTUAL_HEIGHT, 0);
            int virtualDpi = intent.getIntExtra(VIRTUAL_DPI, VirtualPreset.DEFAULT_DPI);
            boolean directAccess = intent.getBooleanExtra(DIRECT_ACCESS, false);
            try {
                acquireWakeLock();
                captureWorker = new Thread(
                        () -> run(address, virtualWidth, virtualHeight, virtualDpi, directAccess), "dex-web-session");
                stoppingCapture = this;
                captureWorker.start();
            } catch (RuntimeException error) {
                if (stoppingCapture == this) stoppingCapture = null;
                failCapture(DexWeb.SessionFailure.START, ShellDisplay.describe(error));
            }
        }
        return START_NOT_STICKY;
    }

    @SuppressLint("WakelockTimeout") // The user controls session duration. Every stop and capture failure releases the lock.
    private void acquireWakeLock() {
        wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DeXWeb:Session");
        wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private ActivityNotifications.Entry notification(String text) {
        Intent panel = DexWeb.panelIntent(this);
        PendingIntent open = panel == null ? null : PendingIntent.getActivity(this, NOTIFICATION_ID, panel,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, DexService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new ActivityNotifications.Entry("DeX Web", text, open,
                new Notification.Action.Builder(null, getString(R.string.web_stop), stop).build());
    }

    private void run(String address, int virtualWidth, int virtualHeight, int virtualDpi, boolean directAccess) {
        boolean useVirtual = virtualWidth != 0 || virtualHeight != 0;
        IShellDisplay access = ShellAccess.ready();
        boolean linked = false;
        boolean started = false;
        String claim = useVirtual ? com.dexadvanced.sdk.ResourceCatalog.DISPLAY_VIRTUAL_DEXWEB
                : com.dexadvanced.sdk.ResourceCatalog.DISPLAY_WIRELESS_MIRACAST;
        var manager = com.dexadvanced.sdk.CoreServices.resources();
        boolean acquired = false;
        try {
            String conflict = manager.acquire("dexweb", java.util.Set.of(claim));
            if (conflict != null) throw new IllegalStateException(conflict);
            acquired = true;
            if (useVirtual) virtualPreset = VirtualPreset.requireSupported(virtualWidth, virtualHeight, virtualDpi);
            if (access == null) throw new IllegalStateException(getString(R.string.web_shizuku_not_ready));
            NetworkChoice network = NetworkChoice.available().stream()
                    .filter(item -> item.authority().equals(address)).findFirst()
                    .orElseThrow(() -> new SocketException(getString(R.string.web_address_lost)));
            synchronized (resources) {
                if (!canShare()) return;
                server = new LanServer(network, this, this, directAccess, new PhoneFileStorage(this),
                        getSharedPreferences(DexWeb.PREFERENCES, MODE_PRIVATE));
                main.post(this::syncIdleTimer);
                Journal.add("HTTP lắng nghe tại " + network.url() + " · đang khởi tạo display.");
                ActivityNotifications.update(this, Slot.WEB, notification(network.url()));
            }
            notifyObservers();
            access.asBinder().linkToDeath(disconnected, 0);
            linked = true;
            shell = access;

            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
            Bundle opened;
            try (ParcelFileDescriptor output = pipe[1]) {
                synchronized (resources) {
                    if (!live) {
                        pipe[0].close();
                        return;
                    }
                    reader = pipe[0];
                }
                String mode = useVirtual ? "virtual display " + virtualWidth + " × " + virtualHeight + " · 30 FPS"
                        : "Samsung Wireless DeX";
                Journal.add("Khởi động " + mode + " · " + Build.MODEL + " · Android "
                        + Build.VERSION.RELEASE + " · " + Build.DISPLAY);
                opened = access.start(output, lifetime, virtualWidth, virtualHeight, virtualDpi);
                if (opened.getBoolean(ShellDisplay.WIRELESS_DISPLAY_BUSY)) {
                    String reason = getString(R.string.web_wireless_display_busy);
                    synchronized (resources) {
                        if (!live || !lastFailure.isEmpty()) return;
                        lastFailure = reason;
                        lastSessionFailure = DexWeb.SessionFailure.WIRELESS_BUSY;
                        wirelessDisplayBusy = true;
                    }
                    finish(reason);
                    return;
                }
                started = true;
            }
            String detail = opened.getString("displayLabel", "");
            if (useVirtual) {
                descriptor = getString(R.string.web_open_virtual);
                Journal.add(descriptor + " · H.264 " + opened.getString("encoder", "") + " · " + detail);
            } else {
                internalDisplay = new InternalDisplay(opened.getInt("displayId", -1),
                        opened.getString("displayName", ""));
                descriptor = getString(R.string.web_open_wireless);
                Journal.add("Wireless DeX RTSP PLAY · H.264 RTP/MPEG-TS · " + detail);
            }
            notifyObservers();
            readFrames(pipe[0], Objects.requireNonNull(server));
            if (live) failCapture(DexWeb.SessionFailure.VIDEO, getString(R.string.web_video_ended));
        } catch (EOFException e) {
            if (live) {
                com.dexadvanced.shizuku.DiagnosticLog.record(this, "dexweb", "capture.ended", e);
                failCapture(started ? DexWeb.SessionFailure.VIDEO : DexWeb.SessionFailure.START,
                        getString(R.string.web_video_service_ended));
            }
        } catch (Exception e) {
            if (live) {
                com.dexadvanced.shizuku.DiagnosticLog.record(this, "dexweb", "capture.session", e);
                failCapture(started ? DexWeb.SessionFailure.VIDEO : DexWeb.SessionFailure.START,
                        getString(R.string.web_video_service_ended));
            }
        } finally {
            if (linked) {
                try {
                    if (started) access.stop();
                    captureCleanupFailed = !access.awaitStopped();
                }
                catch (Exception error) {
                    captureCleanupFailed = access.asBinder().isBinderAlive();
                    if (captureCleanupFailed) com.dexadvanced.shizuku.DiagnosticLog.record(this, "dexweb", "capture.cleanup", error);
                }
            }
            if (linked) access.asBinder().unlinkToDeath(disconnected, 0);
            if (acquired && !captureCleanupFailed) manager.releaseSpecific("dexweb", java.util.Set.of(claim));
            if (!captureCleanupFailed && stoppingCapture == this) stoppingCapture = null;
        }
    }

    public static void prepareForPackageChange() throws Exception {
        DexService running = current;
        DexService active = stoppingCapture != null ? stoppingCapture : current;
        if (active == null) return;
        active.finish(active.getString(R.string.web_stop_requested));
        Thread worker = active.captureWorker;
        if (worker != null) {
            var access = active.shell;
            if (access != null && access.asBinder().isBinderAlive()) access.stop();
            worker.join(8_000);
            if (worker.isAlive()) throw new IllegalStateException("DeX Web is still closing the capture session");
        }
        if (active.captureCleanupFailed) {
            var access = active.shell;
            if (access != null && access.asBinder().isBinderAlive()) {
                access.stop();
                if (!access.awaitStopped()) throw new IllegalStateException("DeX Web could not restore its display");
            }
            active.captureCleanupFailed = false;
            if (stoppingCapture == active) stoppingCapture = null;
        }
        com.dexadvanced.sdk.CoreServices.resources().release("dexweb");
        if (running != null && !running.destroyed.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new IllegalStateException("DeX Web service is still running");
        }
    }

    private void readFrames(ParcelFileDescriptor pipe, LanServer destination) throws Exception {
        String codec = null;
        VirtualPreset resized = null;
        long lastLogged = 0;
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(new ParcelFileDescriptor.AutoCloseInputStream(pipe)))) {
            while (canShare()) {
                int kind = input.readUnsignedByte();
                int length = input.readInt();
                if (length <= 0 || length > Wire.MAX_PACKET) throw new IllegalStateException("Gói video không hợp lệ.");
                byte[] packet = new byte[length];
                input.readFully(packet);
                if (!canShare()) break;
                switch (kind) {
                    case Wire.CONFIG -> {
                        if (codec == null) {
                            codec = new String(packet, StandardCharsets.US_ASCII);
                            if (!codec.matches("avc1\\.[0-9A-F]{6}")) throw new IllegalStateException("Codec invalid.");
                            Journal.add("Đã nhận cấu hình H.264 " + codec);
                        } else {
                            descriptor = getString(R.string.web_running);
                            videoReady = true;
                            destination.config(codec, packet);
                            notifyObservers();
                        }
                    }
                    case Wire.VIDEO, Wire.KEYFRAME -> destination.video(packet, kind == Wire.KEYFRAME, false);
                    case Wire.TIMED_VIDEO, Wire.TIMED_KEYFRAME -> {
                        if (packet.length <= Wire.TIMING_BYTES) throw new IllegalStateException("Invalid timed frame.");
                        destination.video(packet, kind == Wire.TIMED_KEYFRAME, true);
                        if (resized != null && kind == Wire.TIMED_KEYFRAME) {
                            virtualPreset = resized;
                            ResizeRequest request = virtualResize.get();
                            if (request != null && request.savePreset() && request.preset().equals(resized)) {
                                VirtualDisplaySettings.savePreset(getSharedPreferences(DexWeb.PREFERENCES, MODE_PRIVATE), resized);
                            }
                            resized = null;
                            virtualResize.set(null);
                            destination.virtualStateChanged(getString(R.string.web_resize_applied));
                            notifyObservers();
                        }
                    }
                    case Wire.RESIZED -> {
                        if (length != 12) throw new IllegalStateException("Invalid virtual display configuration.");
                        var dimensions = ByteBuffer.wrap(packet);
                        resized = VirtualPreset.requireSupported(dimensions.getInt(), dimensions.getInt(), dimensions.getInt());
                        codec = null;
                    }
                    case Wire.RESIZE_FAILED -> {
                        Journal.add(new String(packet, StandardCharsets.UTF_8));
                        virtualResize.set(null);
                        destination.virtualStateChanged(getString(R.string.web_resize_unavailable));
                    }
                    case Wire.STATS -> {
                        long now = System.nanoTime();
                        boolean log = now - lastLogged >= TimeUnit.SECONDS.toNanos(8);
                        if (log || virtualPreset != null) {
                            String stats = new String(packet, StandardCharsets.UTF_8);
                            if (virtualPreset != null) updateVirtualRate(stats);
                            if (log) {
                                Journal.add(stats);
                                lastLogged = now;
                            }
                        }
                    }
                    case Wire.ERROR -> throw new IllegalStateException(new String(packet, StandardCharsets.UTF_8));
                    default -> throw new IllegalStateException("Loại gói video không hợp lệ.");
                }
            }
        }
    }

    private void failCapture(DexWeb.SessionFailure failure, String reason) {
        LanServer active;
        synchronized (resources) {
            if (!live || !lastFailure.isEmpty()) return;
            lastFailure = reason;
            lastSessionFailure = failure;
            descriptor = getString(R.string.web_stopped_reason, reason);
            Journal.add(reason);
            active = server;
            releaseWakeLock();
            if (reader != null) {
                try { reader.close(); } catch (Exception ignored) { }
            }
        }
        if (active != null && canShare()) {
            active.captureFailed();
            notifyObservers();
            main.postDelayed(() -> finish("Đã đóng trang trạng thái."), 90_000);
        } else {
            finish("Đã đóng server sau lỗi khởi tạo.");
        }
    }

    void finish(String reason) {
        synchronized (resources) {
            if (!live) return;
            live = false;
            Journal.add(reason);
            closeResources();
        }
        main.removeCallbacks(stopIdle);
        notifyObservers();
        stopSelf();
    }

    private void closeResources() {
        releaseWakeLock();
        if (server != null) server.close();
        if (reader != null) {
            try { reader.close(); } catch (Exception ignored) { }
        }
    }

    private final java.util.concurrent.CountDownLatch destroyed = new java.util.concurrent.CountDownLatch(1);

    @Override public void onDestroy() {
        synchronized (resources) {
            live = false;
            closeResources();
        }
        if (current == this) current = null;
        notifyObservers();
        main.removeCallbacksAndMessages(null);
        ActivityNotifications.stop(this, Slot.WEB);
        super.onDestroy();
        destroyed.countDown();
    }

    LanServer server() { return server; }
    InternalDisplay internalDisplay() { return live ? internalDisplay : null; }
    boolean streaming() { return videoReady && live && lastFailure.isEmpty(); }
    @Override public String descriptor() { return descriptor; }

    @Override public boolean canShare() {
        return live;
    }

    @Override public boolean canAuthorize() {
        return live && DexWeb.isPhoneUnlocked(this);
    }

    void setDirectAccess(boolean enabled) {
        synchronized (resources) {
            if (!live || server == null) return;
            server.setDirectAccess(enabled);
        }
        main.post(this::syncIdleTimer);
        notifyObservers();
    }

    private void syncIdleTimer() {
        main.removeCallbacks(stopIdle);
        LanServer active = server;
        if (active != null && DirectAccessPolicy.shouldScheduleIdleStop(
                live, active.directAccessEnabled(), active.hasController())) {
            main.postDelayed(stopIdle, IDLE_TIMEOUT_MS);
        }
    }

    @Override public void controllerChanged(boolean connected) {
        main.post(this::syncIdleTimer);
        notifyObservers();
    }

    @Override public void filesChanged() {
        notifyObservers();
    }

    VirtualPreset virtualPreset() { return virtualPreset; }

    @Override public VirtualResolution virtualResolution() {
        VirtualPreset preset = virtualPreset;
        return preset == null ? null : preset.resolution();
    }

    @Override public boolean resizingVirtual() { return virtualResize.get() != null; }

    private void updateVirtualRate(String stats) {
        int end = stats.indexOf(" FPS ·");
        if (end < 1) return;
        try {
            float fps = Float.parseFloat(stats.substring(0, end));
            if (Float.isFinite(fps) && fps >= 0) virtualRate = new StreamRate(fps, android.os.SystemClock.elapsedRealtime());
        } catch (NumberFormatException ignored) { }
    }

    float virtualFps() {
        StreamRate rate = virtualRate;
        return streaming() && rate != null && android.os.SystemClock.elapsedRealtime() - rate.sampledAt() < 4500
                ? rate.framesPerSecond() : Float.NaN;
    }

    @Override public boolean resizeVirtual(VirtualResolution size) {
        VirtualPreset current = virtualPreset;
        return current != null && resizeVirtual(current.withResolution(size), false);
    }

    boolean resizeVirtual(VirtualPreset preset, boolean savePreset) {
        IShellDisplay access = shell;
        VirtualPreset current = virtualPreset;
        if (!live || access == null || current == null || current.equals(preset) || !lastFailure.isEmpty()) return false;
        var request = new ResizeRequest(preset, savePreset);
        if (!virtualResize.compareAndSet(null, request)) return false;
        if (savePreset && virtualPreset.dpi() != preset.dpi()) {
            virtualResize.compareAndSet(request, null);
            return false;
        }
        boolean accepted = false;
        try {
            accepted = access.resizeVirtual(preset.width(), preset.height(), preset.dpi());
            if (accepted && savePreset) {
                LanServer active = server;
                if (active != null) active.virtualStateChanged("");
            }
            return accepted;
        } catch (Exception error) {
            Journal.add("Virtual display resize: " + ShellDisplay.describe(error));
            return false;
        } finally {
            if (!accepted) virtualResize.compareAndSet(request, null);
        }
    }

    @Override public void input(Bundle event) {
        try {
            IShellDisplay access = shell;
            if (access != null && !resizingVirtual() && lastFailure.isEmpty() && canShare()) access.input(event);
        } catch (Exception e) {
            failCapture(DexWeb.SessionFailure.INPUT, "Đã dừng sau lỗi input: " + ShellDisplay.describe(e));
        }
    }

    @Override public void releaseInput() {
        try {
            IShellDisplay access = shell;
            if (access != null) access.releaseInput();
        } catch (Exception e) {
            Journal.add("Nhả input: " + ShellDisplay.describe(e));
        }
    }

    @Override public void keyframe() {
        new Thread(() -> {
            try {
                IShellDisplay access = shell;
                if (access != null && live) access.requestKeyframe();
            } catch (Exception e) {
                Journal.add("Yêu cầu keyframe: " + ShellDisplay.describe(e));
            }
        }, "dex-keyframe").start();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
