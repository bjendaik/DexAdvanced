package dev.dexweb;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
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
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;

public final class DexService extends Service implements LanServer.Desktop {
    private static final int NOTIFICATION_ID = 0x445857;
    private static final String CHANNEL_ID = "dex_web_session";
    private static final long IDLE_TIMEOUT_MS = 60_000;
    private static final String IDLE_STOP_REASON = "Đã tự dừng sau 60 giây không có trình duyệt kết nối.";
    static final String DIRECT_ACCESS = "directAccess";
    static final String VIRTUAL_WIDTH = "virtualWidth";
    static final String NETWORK = "network";
    static final String AUDIO_CONSENT = "audioConsent";
    static final String STOP = "dev.dexweb.STOP";
    static volatile DexService current;
    static volatile String lastFailure = "";
    private static final Set<Runnable> observers = new CopyOnWriteArraySet<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final IBinder lifetime = new Binder();
    private final Object resources = new Object();
    private final IBinder.DeathRecipient disconnected = () -> failCapture("Shizuku UserService đã ngắt.");
    private volatile boolean live = true;
    private volatile LanServer server;
    private volatile ParcelFileDescriptor reader;
    private volatile IShellDisplay shell;
    private volatile String descriptor = "Đang mở display.";
    private volatile String audioStatus = "";
    private PlaybackAudio playbackAudio;
    private PowerManager.WakeLock wakeLock;
    private final Runnable stopIdle = () -> {
        LanServer active = server;
        if (live && active != null && active.closeIfIdle(IDLE_TIMEOUT_MS)) {
            if (lastFailure.isEmpty()) lastFailure = IDLE_STOP_REASON;
            finish(IDLE_STOP_REASON);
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
            finish("Người dùng dừng phiên.");
            return START_NOT_STICKY;
        }
        if (current == this) return START_NOT_STICKY;
        current = this;
        lastFailure = "";
        notifyObservers();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL_ID, "DeX Web", NotificationManager.IMPORTANCE_LOW));
        Intent audioConsent = startSessionForeground(intent.getParcelableExtra(AUDIO_CONSENT, Intent.class));
        String address = intent.getStringExtra(NETWORK);
        if (address == null) {
            finish("Thiếu cấu hình phiên.");
        } else if (!DexWeb.isPhoneUnlocked(this)) {
            failCapture("Mở khóa điện thoại trước khi bắt đầu phiên DeX Web.");
        } else {
            int virtualWidth = intent.getIntExtra(VIRTUAL_WIDTH, 0);
            boolean directAccess = intent.getBooleanExtra(DIRECT_ACCESS, false);
            try {
                acquireWakeLock();
                new Thread(() -> run(address, virtualWidth, directAccess, audioConsent), "dex-web-session").start();
            } catch (RuntimeException error) {
                failCapture(ShellDisplay.describe(error));
            }
        }
        return START_NOT_STICKY;
    }

    private Intent startSessionForeground(Intent audioConsent) {
        int displayType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        Notification opening = notification("Đang mở display phụ…");
        if (audioConsent != null) {
            try {
                startForeground(NOTIFICATION_ID, opening, displayType | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                return audioConsent;
            } catch (SecurityException error) {
                audioStatus = "Android chưa cấp quyền thu âm thanh media.";
                Journal.add(ShellDisplay.describe(error));
            }
        }
        startForeground(NOTIFICATION_ID, opening, displayType);
        return null;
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

    private Notification notification(String text) {
        Intent panel = DexWeb.panelIntent(this);
        PendingIntent open = panel == null ? null : PendingIntent.getActivity(this, NOTIFICATION_ID, panel,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, DexService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.dexweb_ic_session)
                .setContentTitle("DeX Web").setContentText(text).setContentIntent(open).setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(new Notification.Action.Builder(null, "Dừng server", stop).build()).build();
    }

    private void run(String address, int virtualWidth, boolean directAccess, Intent audioConsent) {
        boolean useVirtual = virtualWidth != 0;
        IShellDisplay access = ShellAccess.ready();
        boolean linked = false;
        boolean started = false;
        try {
            if (access == null) throw new IllegalStateException("Shizuku chưa sẵn sàng.");
            NetworkChoice network = NetworkChoice.available().stream()
                    .filter(item -> item.authority().equals(address)).findFirst()
                    .orElseThrow(() -> new SocketException("Địa chỉ đã chọn không còn trên điện thoại."));
            synchronized (resources) {
                if (!canShare()) return;
                server = new LanServer(network, getAssets(), this, directAccess, new PhoneFileStorage(this),
                        getSharedPreferences(DexWeb.PREFERENCES, MODE_PRIVATE));
                main.postDelayed(stopIdle, IDLE_TIMEOUT_MS);
                Journal.add("HTTP lắng nghe tại " + network.url() + " · đang khởi tạo display.");
                getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(network.url()));
            }
            if (audioConsent != null) startAudio(audioConsent);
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
                String mode = useVirtual ? "virtual display " + VirtualResolution.fromWidth(virtualWidth) + " · 30 FPS" : "Samsung Wireless DeX";
                Journal.add("Khởi động " + mode + " · " + Build.MODEL + " · Android "
                        + Build.VERSION.RELEASE + " · " + Build.DISPLAY);
                opened = access.start(output, lifetime, virtualWidth);
                started = true;
            }
            String detail = opened.getString("displayLabel", "");
            if (useVirtual) {
                descriptor = "Đang mở phiên virtual display";
                Journal.add(descriptor + " · H.264 " + opened.getString("encoder", "") + " · " + detail);
            } else {
                descriptor = "Đang mở phiên Wireless DeX";
                Journal.add("Wireless DeX RTSP PLAY · H.264 RTP/MPEG-TS · " + detail);
            }
            notifyObservers();
            readFrames(pipe[0], Objects.requireNonNull(server));
            if (live) failCapture("Luồng video đã kết thúc.");
        } catch (EOFException e) {
            if (live) failCapture("Shizuku UserService đã đóng luồng video.");
        } catch (Exception e) {
            if (live) failCapture(ShellDisplay.describe(e));
        } finally {
            if (started) {
                try { access.stop(); } catch (Exception ignored) { }
            }
            if (linked) access.asBinder().unlinkToDeath(disconnected, 0);
        }
    }

    private void startAudio(Intent consent) {
        synchronized (resources) {
            if (!live || server == null) return;
            LanServer destination = server;
            try {
                playbackAudio = new PlaybackAudio(this, consent, destination::audio, () -> {
                    destination.setAudioActive(false);
                    audioStatus = "Âm thanh trình duyệt đã dừng.";
                    notifyObservers();
                });
                audioStatus = "Âm thanh media đã bật.";
                destination.setAudioActive(true);
                playbackAudio.start();
            } catch (RuntimeException error) {
                closeAudio();
                destination.setAudioActive(false);
                audioStatus = "Android chưa thu được âm thanh media.";
                Journal.add(ShellDisplay.describe(error));
            }
        }
    }

    private void closeAudio() {
        if (playbackAudio != null) playbackAudio.close();
        playbackAudio = null;
    }

    private void readFrames(ParcelFileDescriptor pipe, LanServer destination) throws Exception {
        String codec = null;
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
                            descriptor = "Phiên DeX đang chạy";
                            destination.config(codec, packet);
                            notifyObservers();
                        }
                    }
                    case Wire.VIDEO, Wire.KEYFRAME -> destination.video(packet, kind == Wire.KEYFRAME);
                    case Wire.STATS -> {
                        long now = System.nanoTime();
                        if (now - lastLogged >= TimeUnit.SECONDS.toNanos(8)) {
                            Journal.add(new String(packet, StandardCharsets.UTF_8));
                            lastLogged = now;
                        }
                    }
                    case Wire.ERROR -> throw new IllegalStateException(new String(packet, StandardCharsets.UTF_8));
                    default -> throw new IllegalStateException("Loại gói video không hợp lệ.");
                }
            }
        }
    }

    private void failCapture(String reason) {
        LanServer active;
        synchronized (resources) {
            if (!live || !lastFailure.isEmpty()) return;
            lastFailure = reason;
            descriptor = "Phiên DeX đã dừng. " + reason;
            Journal.add(reason);
            active = server;
            closeAudio();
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
        closeAudio();
        releaseWakeLock();
        if (server != null) server.close();
        if (reader != null) {
            try { reader.close(); } catch (Exception ignored) { }
        }
    }

    @Override public void onDestroy() {
        synchronized (resources) {
            live = false;
            closeResources();
        }
        if (current == this) current = null;
        notifyObservers();
        main.removeCallbacksAndMessages(null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    LanServer server() { return server; }
    @Override public String descriptor() {
        return audioStatus.isEmpty() ? descriptor : descriptor + "\n" + audioStatus;
    }

    @Override public boolean canShare() {
        return live;
    }

    @Override public boolean canAuthorize() {
        return live && DexWeb.isPhoneUnlocked(this);
    }

    @Override public void controllerChanged(boolean connected) {
        main.removeCallbacks(stopIdle);
        if (!connected && live) main.postDelayed(stopIdle, IDLE_TIMEOUT_MS);
        notifyObservers();
    }

    @Override public void input(Bundle event) {
        try {
            IShellDisplay access = shell;
            if (access != null && lastFailure.isEmpty() && canShare()) access.input(event);
        } catch (Exception e) {
            failCapture("Đã dừng sau lỗi input: " + ShellDisplay.describe(e));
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
