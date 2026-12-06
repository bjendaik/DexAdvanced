package com.nhb.sda;

import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class QualcommModeController {
    private static final String DESCRIPTOR = "vendor.qti.hardware.display.config.IDisplayConfig";
    // Stable Qualcomm AIDL ordering documented in HzUnlock's DisplayConfig and its SM-S928U research.
    // Before any write, verify the service descriptor and cross-check its read-only mode data.
    private static final int CONNECTED = 1, COUNT = 4, ACTIVE = 5, SET = 6, ATTRIBUTES = 7;
    private static final int EXTERNAL = 2;
    private final IBinder binder;

    record Timing(int index, ModeSpec mode) {}

    private QualcommModeController(IBinder binder) { this.binder = binder; }

    static QualcommModeController open() throws Exception {
        IBinder binder = (IBinder) HiddenApi.call(null, "android.os.ServiceManager", "checkService",
                new Class<?>[]{String.class}, DESCRIPTOR + "/default");
        if (binder == null || !DESCRIPTOR.equals(binder.getInterfaceDescriptor())) {
            throw new IllegalStateException("Không tìm thấy giao diện Qualcomm IDisplayConfig");
        }
        return new QualcommModeController(binder);
    }

    boolean connected() throws Exception {
        int result = scalar(CONNECTED, EXTERNAL);
        if (result != 0 && result != 1) throw new IllegalStateException("Trạng thái Qualcomm không hợp lệ");
        return result == 1;
    }

    int active() throws Exception { return scalar(ACTIVE, EXTERNAL); }

    List<Timing> timings() throws Exception {
        int count = scalar(COUNT, EXTERNAL);
        if (count <= 0 || count > 256) throw new IllegalStateException("Danh sách mode Qualcomm ngoài phạm vi");
        List<Timing> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++) result.add(timing(index));
        return result;
    }

    private Timing timing(int index) throws Exception {
        try (var exchange = new Exchange()) {
            exchange.call(ATTRIBUTES, index, EXTERNAL);
            var reply = exchange.reply;
            if (reply.readInt() != 1) throw new IllegalStateException("Thiếu dữ liệu mode Qualcomm");
            int start = reply.dataPosition();
            int length = reply.readInt();
            if (length < 16 || length > reply.dataSize() - start) {
                throw new IllegalStateException("Cấu trúc mode Qualcomm không hợp lệ");
            }
            int period = reply.readInt(), width = reply.readInt(), height = reply.readInt();
            if (period < 1_000_000 || period > 100_000_000 || width < 320 || height < 200
                    || width > 16384 || height > 16384) {
                throw new IllegalStateException("Thông số mode Qualcomm không hợp lệ");
            }
            return new Timing(index, new ModeSpec(width, height, 1e9f / period));
        }
    }

    ModeSpec currentTiming() throws Exception {
        if (!connected()) return null;
        int before = active();
        if (before < 0 || before >= 256) return null;
        Timing sample = timing(before);
        return connected() && active() == before ? sample.mode() : null;
    }

    static Timing uniqueMatch(List<Timing> timings, ModeSpec mode) {
        Timing match = null;
        for (Timing candidate : timings) {
            if (!mode.near(candidate.mode())) continue;
            if (match != null) return null;
            match = candidate;
        }
        return match;
    }

    static String signature(List<Timing> timings) {
        return timings.stream().map(t -> t.mode().encode()).sorted(Comparator.naturalOrder())
                .collect(java.util.stream.Collectors.joining(";"));
    }

    static Timing resolveMatchingTiming(List<Timing> current, ModeSpec desired, String expectedSignature) {
        if (desired == null || expectedSignature == null || expectedSignature.isEmpty()) return null;
        if (!signature(current).equals(expectedSignature)) return null;
        return uniqueMatch(current, desired);
    }

    /**
     * Switches timing directly via IDisplayConfig SET while the display stays connected (single modeset flash).
     * Returns false if the link is down or the expected timing set does not match cleanly.
     */
    boolean setDirect(ModeSpec desired, String expectedSignature) throws Exception {
        if (!connected()) return false;
        Timing timing = resolveMatchingTiming(timings(), desired, expectedSignature);
        if (timing == null) return false;
        if (active() != timing.index()) {
            try (var call = new Exchange()) { call.call(SET, EXTERNAL, timing.index()); }
        }
        return true;
    }

    void reconnectTo(ModeSpec desired, String expectedSignature) throws Exception {
        // Drop to standard timings briefly only when a direct SET did not propagate cleanly.
        boolean enabledAgain = false;
        try {
            SamsungHighRefresh.set(false);
            awaitStandardSettle(expectedSignature, 2800);
            reconnectAfterStandardTiming(desired, expectedSignature);
            enabledAgain = true;
        } finally {
            if (!enabledAgain) SamsungHighRefresh.set(true);
        }
    }

    private void awaitStandardSettle(String expectedSignature, long timeoutMs) {
        long start = SystemClock.elapsedRealtime();
        long end = start + timeoutMs;
        boolean sawDisconnect = false;
        while (SystemClock.elapsedRealtime() < end && !Thread.currentThread().isInterrupted()) {
            try {
                boolean present = connected();
                if (!present) {
                    sawDisconnect = true;
                } else {
                    boolean changed = !signature(timings()).equals(expectedSignature);
                    long elapsed = SystemClock.elapsedRealtime() - start;
                    if ((sawDisconnect && changed) || (changed && elapsed >= 900) || (sawDisconnect && elapsed >= 1500)) {
                        SystemClock.sleep(250);
                        return;
                    }
                }
            } catch (Exception ignored) {
                sawDisconnect = true;
            }
            SystemClock.sleep(80);
        }
    }

    private void reconnectAfterStandardTiming(ModeSpec desired, String expectedSignature) throws Exception {
        var ready = new CountDownLatch(1);
        var watcher = new FutureTask<Boolean>(() -> awaitReconnect(desired, expectedSignature, 3800, ready));
        Thread thread = new Thread(watcher, "qualcomm-display-reconnect");
        thread.setDaemon(true);
        thread.start();
        try {
            if (!ready.await(150, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Luồng theo dõi kết nối Qualcomm chưa sẵn sàng");
            }
            SamsungHighRefresh.set(true);
            if (!watcher.get(4000, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Không bắt được lần kết nối lại phù hợp");
            }
        } finally {
            thread.interrupt();
        }
    }

    boolean awaitReconnect(ModeSpec desired, String expectedSignature, long timeoutMs,
                           CountDownLatch ready) throws Exception {
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        boolean previous = connected();
        ready.countDown();
        while (SystemClock.elapsedRealtime() < end && !Thread.currentThread().isInterrupted()) {
            boolean present = connected();
            if (present && !previous) {
                List<Timing> current = timings();
                Timing timing = uniqueMatch(current, desired);
                if (timing != null && signature(current).equals(expectedSignature)
                        && !Thread.currentThread().isInterrupted() && SystemClock.elapsedRealtime() < end) {
                    if (active() != timing.index()) {
                        try (var call = new Exchange()) { call.call(SET, EXTERNAL, timing.index()); }
                    }
                    return true;
                }
            }
            previous = present;
            java.util.concurrent.locks.LockSupport.parkNanos(previous ? 4_000_000 : 700_000);
        }
        return false;
    }

    private int scalar(int code, int... args) throws Exception {
        try (var exchange = new Exchange()) {
            exchange.call(code, args);
            if (exchange.reply.dataAvail() < 4) throw new IllegalStateException("Thiếu kết quả Qualcomm");
            return exchange.reply.readInt();
        }
    }

    private final class Exchange implements AutoCloseable {
        final Parcel request = Parcel.obtain();
        final Parcel reply = Parcel.obtain();

        void call(int code, int... args) throws Exception {
            request.writeInterfaceToken(DESCRIPTOR);
            for (int arg : args) request.writeInt(arg);
            if (!binder.transact(code, request, reply, 0)) {
                throw new IllegalStateException("Qualcomm từ chối lệnh " + code);
            }
            reply.readException();
        }

        @Override public void close() {
            request.recycle();
            reply.recycle();
        }
    }
}
