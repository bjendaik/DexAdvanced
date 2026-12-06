package com.nhb.sda;

import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

final class QualcommModeController {
    private static final String AIDL_DESCRIPTOR = "vendor.qti.hardware.display.config.IDisplayConfig";
    private static final String[] HIDL_PACKAGES = {
            "vendor.qti.hardware.display.config",
            "vendor.display.config"
    };
    private static final String[] HIDL_VERSIONS = {
            "2.0", "1.15", "1.14", "1.13", "1.12", "1.11", "1.10",
            "1.9", "1.8", "1.7", "1.6", "1.5", "1.4", "1.3", "1.2", "1.1", "1.0"
    };
    // Stable Qualcomm AIDL & HIDL @1.0 IDisplayConfig method ordinals.
    private static final int CONNECTED = 1, COUNT = 4, ACTIVE = 5, SET = 6, ATTRIBUTES = 7;
    private static final int AIDL_EXTERNAL = 2;
    private static final int HIDL_EXTERNAL_PRIMARY = 1, HIDL_EXTERNAL_ALT = 2;

    enum Transport {
        NONE,
        AIDL,
        HIDL
    }

    record ProbeResult(
            boolean aidlAvailable,
            boolean hidlAvailable,
            String hidlVersion,
            Transport activeTransport,
            boolean externalConnected,
            int externalDisplayType,
            String detail
    ) {
        boolean anyAvailable() {
            return aidlAvailable || hidlAvailable;
        }
    }

    record Timing(int index, ModeSpec mode) {}

    private interface Backend {
        Transport transport();
        String version();
        int displayType();
        boolean connected() throws Exception;
        int active() throws Exception;
        int count() throws Exception;
        Timing timing(int index) throws Exception;
        void setActive(int index) throws Exception;
    }

    private final Backend backend;

    private QualcommModeController(Backend backend) {
        this.backend = backend;
    }

    Transport transport() { return backend.transport(); }
    String backendVersion() { return backend.version(); }

    static QualcommModeController open() throws Exception {
        AidlBackend aidl = tryOpenAidl();
        if (aidl != null) return new QualcommModeController(aidl);
        HidlBackend hidl = tryOpenHidl();
        if (hidl != null) return new QualcommModeController(hidl);
        throw new IllegalStateException("Không tìm thấy giao diện Qualcomm IDisplayConfig (AIDL/HIDL)");
    }

    static ProbeResult probe() {
        AidlBackend aidl = null;
        HidlBackend hidl = null;
        try { aidl = tryOpenAidl(); } catch (Throwable ignored) {}
        try { hidl = tryOpenHidl(); } catch (Throwable ignored) {}
        Transport active = aidl != null ? Transport.AIDL : (hidl != null ? Transport.HIDL : Transport.NONE);
        boolean extConnected = false;
        int extType = -1;
        String detail = "";
        Backend chosen = aidl != null ? aidl : hidl;
        if (chosen != null) {
            try {
                extConnected = chosen.connected();
                extType = chosen.displayType();
                detail = chosen.transport().name() + " " + chosen.version() + " (dpy=" + extType + ")";
            } catch (Throwable e) {
                detail = chosen.transport().name() + " lỗi truy vấn: " + e.getMessage();
            }
        }
        return new ProbeResult(
                aidl != null,
                hidl != null,
                hidl != null ? hidl.version() : "",
                active,
                extConnected,
                extType,
                detail
        );
    }

    private static AidlBackend tryOpenAidl() {
        try {
            IBinder binder = (IBinder) HiddenApi.call(null, "android.os.ServiceManager", "checkService",
                    new Class<?>[]{String.class}, AIDL_DESCRIPTOR + "/default");
            if (binder == null || !AIDL_DESCRIPTOR.equals(binder.getInterfaceDescriptor())) {
                return null;
            }
            return new AidlBackend(binder);
        } catch (Throwable e) {
            return null;
        }
    }

    private static HidlBackend tryOpenHidl() {
        try {
            Class<?> hwBinderClass = Class.forName("android.os.HwBinder");
            Method getService = hwBinderClass.getMethod("getService", String.class, String.class, boolean.class);
            for (String pkg : HIDL_PACKAGES) {
                for (String ver : HIDL_VERSIONS) {
                    String fqName = pkg + "@" + ver + "::IDisplayConfig";
                    Object binder;
                    try {
                        binder = getService.invoke(null, fqName, "default", false);
                    } catch (Throwable e) {
                        continue;
                    }
                    if (binder != null) {
                        HidlBackend candidate = new HidlBackend(binder, pkg, ver);
                        candidate.detectExternalType();
                        return candidate;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    boolean connected() throws Exception {
        return backend.connected();
    }

    int active() throws Exception {
        return backend.active();
    }

    List<Timing> timings() throws Exception {
        int count = backend.count();
        if (count <= 0 || count > 256) throw new IllegalStateException("Danh sách mode Qualcomm ngoài phạm vi");
        List<Timing> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++) result.add(backend.timing(index));
        return result;
    }

    ModeSpec currentTiming() throws Exception {
        if (!connected()) return null;
        int before = active();
        if (before < 0 || before >= 256) return null;
        Timing sample = backend.timing(before);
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

    void reconnectTo(ModeSpec desired, String expectedSignature) throws Exception {
        if (!SamsungHighRefresh.available()) {
            throw new IllegalStateException("Thiết bị không hỗ trợ Samsung High Refresh API để kích hoạt reconnect Qualcomm");
        }
        // Leave standard timings up briefly so the next transition can produce a real reconnect.
        boolean enabledAgain = false;
        try {
            SamsungHighRefresh.set(false);
            SystemClock.sleep(5000);
            reconnectAfterStandardTiming(desired, expectedSignature);
            enabledAgain = true;
        } finally {
            if (!enabledAgain) SamsungHighRefresh.set(true);
        }
    }

    void applyDirect(ModeSpec desired) throws Exception {
        if (!connected()) throw new IllegalStateException("Chưa có màn hình ngoài trên Qualcomm DisplayConfig");
        int before = active();
        List<Timing> available = timings();
        Timing target = uniqueMatch(available, desired);
        if (target == null) {
            throw new IllegalStateException("Qualcomm DisplayConfig không có timing khớp " + desired.encode());
        }
        if (before == target.index()) return;
        backend.setActive(target.index());
        SystemClock.sleep(250);
        int verify = active();
        if (verify != target.index()) {
            try { backend.setActive(before); } catch (Exception ignored) {}
            throw new IllegalStateException("Qualcomm DisplayConfig không giữ được mode " + desired.encode());
        }
    }

    private void reconnectAfterStandardTiming(ModeSpec desired, String expectedSignature) throws Exception {
        var ready = new CountDownLatch(1);
        var watcher = new FutureTask<Boolean>(() -> awaitReconnect(desired, expectedSignature, 2600, ready));
        Thread thread = new Thread(watcher, "qualcomm-display-reconnect");
        thread.setDaemon(true);
        thread.start();
        try {
            if (!ready.await(150, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Luồng theo dõi kết nối Qualcomm chưa sẵn sàng");
            }
            SamsungHighRefresh.set(true);
            if (!watcher.get(2800, TimeUnit.MILLISECONDS)) {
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
                        backend.setActive(timing.index());
                    }
                    return true;
                }
            }
            previous = present;
            LockSupport.parkNanos(previous ? 4_000_000 : 700_000);
        }
        return false;
    }

    private static ModeSpec validateAndBuildMode(int period, int width, int height) {
        if (period < 1_000_000 || period > 100_000_000 || width < 320 || height < 200
                || width > 16384 || height > 16384) {
            throw new IllegalStateException("Thông số mode Qualcomm không hợp lệ");
        }
        return new ModeSpec(width, height, 1e9f / period);
    }

    private static final class AidlBackend implements Backend {
        private final IBinder binder;

        AidlBackend(IBinder binder) { this.binder = binder; }

        @Override public Transport transport() { return Transport.AIDL; }
        @Override public String version() { return "AIDL"; }
        @Override public int displayType() { return AIDL_EXTERNAL; }

        @Override public boolean connected() throws Exception {
            int result = scalar(CONNECTED, AIDL_EXTERNAL);
            if (result != 0 && result != 1) throw new IllegalStateException("Trạng thái Qualcomm không hợp lệ");
            return result == 1;
        }

        @Override public int active() throws Exception { return scalar(ACTIVE, AIDL_EXTERNAL); }
        @Override public int count() throws Exception { return scalar(COUNT, AIDL_EXTERNAL); }

        @Override public Timing timing(int index) throws Exception {
            try (var exchange = new Exchange()) {
                exchange.call(ATTRIBUTES, index, AIDL_EXTERNAL);
                var reply = exchange.reply;
                if (reply.readInt() != 1) throw new IllegalStateException("Thiếu dữ liệu mode Qualcomm");
                int start = reply.dataPosition();
                int length = reply.readInt();
                if (length < 16 || length > reply.dataSize() - start) {
                    throw new IllegalStateException("Cấu trúc mode Qualcomm không hợp lệ");
                }
                int period = reply.readInt(), width = reply.readInt(), height = reply.readInt();
                return new Timing(index, validateAndBuildMode(period, width, height));
            }
        }

        @Override public void setActive(int index) throws Exception {
            try (var call = new Exchange()) { call.call(SET, AIDL_EXTERNAL, index); }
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
                request.writeInterfaceToken(AIDL_DESCRIPTOR);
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

    private static final class HidlBackend implements Backend {
        private final Object binder;
        private final String pkg;
        private final String ver;
        private String ifaceToken;
        private final Class<?> hwParcelClass;
        private final Constructor<?> hwParcelCtor;
        private final Method writeInterfaceToken;
        private final Method writeInt32;
        private final Method verifySuccess;
        private final Method readInt32;
        private final Method readBool;
        private final Method readBuffer;
        private final Method release;
        private final Method transact;
        private final Method blobInt32;
        private int externalType = HIDL_EXTERNAL_PRIMARY;

        HidlBackend(Object binder, String pkg, String ver) throws Exception {
            this.binder = binder;
            this.pkg = pkg;
            this.ver = ver;
            this.ifaceToken = pkg + "@1.0::IDisplayConfig";
            this.hwParcelClass = Class.forName("android.os.HwParcel");
            this.hwParcelCtor = hwParcelClass.getConstructor();
            this.writeInterfaceToken = hwParcelClass.getMethod("writeInterfaceToken", String.class);
            this.writeInt32 = hwParcelClass.getMethod("writeInt32", int.class);
            this.verifySuccess = hwParcelClass.getMethod("verifySuccess");
            this.readInt32 = hwParcelClass.getMethod("readInt32");
            this.readBool = hwParcelClass.getMethod("readBool");
            this.readBuffer = hwParcelClass.getMethod("readBuffer", long.class);
            this.release = hwParcelClass.getMethod("release");
            Class<?> hwBinderIf = Class.forName("android.os.IHwBinder");
            this.transact = hwBinderIf.getMethod("transact", int.class, hwParcelClass, hwParcelClass, int.class);
            Class<?> hwBlobClass = Class.forName("android.os.HwBlob");
            this.blobInt32 = hwBlobClass.getMethod("getInt32", long.class);
        }

        void detectExternalType() {
            String[] tokens = { pkg + "@1.0::IDisplayConfig", pkg + "@" + ver + "::IDisplayConfig" };
            for (String token : tokens) {
                ifaceToken = token;
                try {
                    if (queryConnected(HIDL_EXTERNAL_PRIMARY)) {
                        externalType = HIDL_EXTERNAL_PRIMARY;
                        return;
                    }
                    if (queryConnected(HIDL_EXTERNAL_ALT)) {
                        externalType = HIDL_EXTERNAL_ALT;
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
            ifaceToken = pkg + "@1.0::IDisplayConfig";
            externalType = HIDL_EXTERNAL_PRIMARY;
        }

        @Override public Transport transport() { return Transport.HIDL; }
        @Override public String version() { return "HIDL@" + ver + " (" + pkg + ")"; }
        @Override public int displayType() { return externalType; }

        @Override public boolean connected() throws Exception {
            if (queryConnected(externalType)) return true;
            int alt = externalType == HIDL_EXTERNAL_PRIMARY ? HIDL_EXTERNAL_ALT : HIDL_EXTERNAL_PRIMARY;
            if (queryConnected(alt)) {
                externalType = alt;
                return true;
            }
            return false;
        }

        private boolean queryConnected(int dpy) throws Exception {
            Object req = hwParcelCtor.newInstance();
            Object rep = hwParcelCtor.newInstance();
            try {
                writeInterfaceToken.invoke(req, ifaceToken);
                writeInt32.invoke(req, dpy);
                transact.invoke(binder, CONNECTED, req, rep, 0);
                verifySuccess.invoke(rep);
                int err = (int) readInt32.invoke(rep);
                if (err != 0) return false;
                return (boolean) readBool.invoke(rep);
            } finally {
                safeRelease(req);
                safeRelease(rep);
            }
        }

        @Override public int active() throws Exception { return scalarInt(ACTIVE); }
        @Override public int count() throws Exception { return scalarInt(COUNT); }

        @Override public Timing timing(int index) throws Exception {
            Object req = hwParcelCtor.newInstance();
            Object rep = hwParcelCtor.newInstance();
            try {
                writeInterfaceToken.invoke(req, ifaceToken);
                writeInt32.invoke(req, index);
                writeInt32.invoke(req, externalType);
                transact.invoke(binder, ATTRIBUTES, req, rep, 0);
                verifySuccess.invoke(rep);
                int err = (int) readInt32.invoke(rep);
                if (err != 0) throw new IllegalStateException("Qualcomm HIDL lỗi attributes: " + err);
                Object blob = readBuffer.invoke(rep, 24L);
                int period = (int) blobInt32.invoke(blob, 0L);
                int width = (int) blobInt32.invoke(blob, 4L);
                int height = (int) blobInt32.invoke(blob, 8L);
                return new Timing(index, validateAndBuildMode(period, width, height));
            } finally {
                safeRelease(req);
                safeRelease(rep);
            }
        }

        @Override public void setActive(int index) throws Exception {
            Object req = hwParcelCtor.newInstance();
            Object rep = hwParcelCtor.newInstance();
            try {
                writeInterfaceToken.invoke(req, ifaceToken);
                writeInt32.invoke(req, externalType);
                writeInt32.invoke(req, index);
                transact.invoke(binder, SET, req, rep, 0);
                verifySuccess.invoke(rep);
                int err = (int) readInt32.invoke(rep);
                if (err != 0) throw new IllegalStateException("Qualcomm HIDL từ chối setActiveConfig: " + err);
            } finally {
                safeRelease(req);
                safeRelease(rep);
            }
        }

        private int scalarInt(int code) throws Exception {
            Object req = hwParcelCtor.newInstance();
            Object rep = hwParcelCtor.newInstance();
            try {
                writeInterfaceToken.invoke(req, ifaceToken);
                writeInt32.invoke(req, externalType);
                transact.invoke(binder, code, req, rep, 0);
                verifySuccess.invoke(rep);
                int err = (int) readInt32.invoke(rep);
                if (err != 0) throw new IllegalStateException("Qualcomm HIDL trả mã lỗi " + err);
                return (int) readInt32.invoke(rep);
            } finally {
                safeRelease(req);
                safeRelease(rep);
            }
        }

        private void safeRelease(Object parcel) {
            try { release.invoke(parcel); } catch (Throwable ignored) {}
        }
    }
}
