package dev.dexweb;

import android.content.Context;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

public final class ShellDisplay extends IShellDisplay.Stub {
    static final String WIRELESS_DISPLAY_BUSY = "wirelessDisplayBusy";
    private final Context context;
    private final int ownerUid;
    private volatile PlatformDisplays displays;
    private Session session;
    private boolean cleanupFailed;

    public ShellDisplay(Context context) {
        if (!DexWeb.isSupported()) throw new UnsupportedOperationException("DeX Web requires Android 14.");
        this.context = context;
        ownerUid = context.getApplicationInfo().uid;
    }

    private <T> T asShell(Callable<T> operation) {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != ownerUid) {
            throw new SecurityException("DeX Web yêu cầu Shizuku chạy bằng shell (UID 2000).");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            if (displays == null) initializeDisplays();
            return operation.call();
        } catch (Exception e) {
            throw new IllegalStateException(describe(e));
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private synchronized void initializeDisplays() throws Exception {
        if (displays == null) displays = new PlatformDisplays();
    }

    @Override public synchronized Bundle start(ParcelFileDescriptor output, IBinder lifetime, int virtualWidth,
                                               int virtualHeight, int virtualDpi) {
        try {
            return asShell(() -> open(output, lifetime, virtualWidth, virtualHeight, virtualDpi));
        } catch (RuntimeException error) {
            try { output.close(); } catch (Exception ignored) { }
            throw error;
        }
    }

    private Bundle open(ParcelFileDescriptor output, IBinder lifetime, int virtualWidth, int virtualHeight, int virtualDpi) throws Exception {
        if (session != null || cleanupFailed) throw new IllegalStateException("Phiên cũ vẫn đang đóng.");
        if (!initiallyUnlocked()) throw new IllegalStateException("Điện thoại cần được mở khóa.");
        NativeDex nativeDex = null;
        VirtualCapture virtual = null;
        try {
            Wire.Guard allowed = () -> pipeOpen(output);
            PlatformDisplays.Info source;
            if (virtualWidth != 0 || virtualHeight != 0) {
                virtual = new VirtualCapture(context, VirtualPreset.requireSupported(virtualWidth, virtualHeight, virtualDpi));
                source = virtual.awaitDisplay(displays, allowed);
            } else {
                nativeDex = new NativeDex();
                source = nativeDex.activate(displays, allowed);
            }
            if (!pipeOpen(output)) throw new IllegalStateException("Phiên đã bị hủy.");
            Rect region = new Rect(0, 0, source.width(), source.height());
            DisplayInput input = new DisplayInput(source, region, source.width(), source.height());
            Session opened = new Session(source, nativeDex, virtual, input, output, lifetime);
            lifetime.linkToDeath(opened.death, 0);
            session = opened;
            opened.thread.start();
            Bundle response = new Bundle();
            response.putString("displayLabel", source.label());
            response.putInt("displayId", source.id());
            response.putString("displayName", source.name());
            if (virtual != null) response.putString("encoder", virtual.encoderName());
            return response;
        } catch (Exception | LinkageError error) {
            try {
                if (virtual != null) virtual.close();
                if (nativeDex != null) nativeDex.close();
            } catch (Exception cleanup) {
                cleanupFailed = true;
                throw new IllegalStateException(describe(error) + "\nDọn phiên display: " + describe(cleanup), error);
            }
            if (error instanceof NativeDex.WirelessDisplayBusyException) {
                output.close();
                Bundle response = new Bundle();
                response.putBoolean(WIRELESS_DISPLAY_BUSY, true);
                return response;
            }
            throw new IllegalStateException(describe(error), error);
        }
    }

    @Override public synchronized void input(Bundle event) {
        asShell(() -> {
            if (session != null && session.pendingResize == null && session.active()) session.input.accept(event);
            return null;
        });
    }

    @Override public synchronized void releaseInput() {
        asShell(() -> {
            if (session != null) session.releaseInput();
            return null;
        });
    }

    @Override public synchronized void requestKeyframe() {
        asShell(() -> {
            if (session != null && session.pendingResize == null && session.active()) session.requestKeyframe();
            return null;
        });
    }

    @Override public synchronized void stop() {
        asShell(() -> {
            if (session != null) session.stop();
            return null;
        });
    }

    @Override public boolean awaitStopped() {
        return asShell(() -> {
            final Session stopping;
            synchronized (this) { stopping = session; }
            if (stopping != null) stopping.thread.join(5_000);
            synchronized (this) { return session == null && !cleanupFailed; }
        });
    }

    @Override public synchronized boolean resizeVirtual(int width, int height, int dpi) {
        return asShell(() -> {
            if (session == null || session.virtual == null || session.pendingResize != null || !session.active()) return false;
            session.pendingResize = VirtualPreset.requireSupported(width, height, dpi);
            return true;
        });
    }

    @Override public boolean wirelessDisplayBusy() {
        return asShell(() -> displays.wirelessDisplayBusy());
    }

    @Override public synchronized void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != ownerUid && caller != 2000 && caller != 0) throw new SecurityException("Caller");
        if (session != null) session.stop();
        Process.killProcess(Process.myPid());
    }

    private static boolean pipeOpen(ParcelFileDescriptor pipe) throws Exception {
        StructPollfd state = new StructPollfd();
        state.fd = pipe.getFileDescriptor();
        state.events = (short) OsConstants.POLLOUT;
        Os.poll(new StructPollfd[]{state}, 0);
        int closed = OsConstants.POLLHUP | OsConstants.POLLERR | OsConstants.POLLNVAL;
        return (state.revents & closed) == 0;
    }

    private static String describeDisplay(PlatformDisplays.Info info) {
        return info == null ? "không còn DisplayInfo" : info.label() + " · state=" + info.state()
                + " · rotation=" + info.rotation() + " · layerStack=" + info.layerStack();
    }

    private boolean initiallyUnlocked() throws InterruptedException {
        try {
            return DexWeb.isPhoneUnlocked(context);
        } catch (IllegalStateException error) {
            if (!String.valueOf(error.getMessage()).contains("ApplicationSharedMemory not initialized")) throw error;
            Thread.sleep(150);
            return DexWeb.isPhoneUnlocked(context);
        }
    }

    static String describe(Throwable error) {
        while (error instanceof InvocationTargetException && error.getCause() != null) error = error.getCause();
        return error.getClass().getSimpleName() + ": " + error.getMessage();
    }

    private final class Session {
        PlatformDisplays.Info source;
        final NativeDex nativeDex;
        final VirtualCapture virtual;
        final DisplayInput input;
        final ParcelFileDescriptor output;
        final IBinder lifetime;
        final IBinder.DeathRecipient death = this::stop;
        final Thread thread;
        volatile boolean stopped;
        volatile VirtualPreset pendingResize;

        Session(PlatformDisplays.Info source, NativeDex nativeDex, VirtualCapture virtual, DisplayInput input,
                ParcelFileDescriptor output, IBinder lifetime) {
            this.source = source;
            this.nativeDex = nativeDex;
            this.virtual = virtual;
            this.input = input;
            this.output = output;
            this.lifetime = lifetime;
            thread = new Thread(this::drain, "h264-capture");
        }

        boolean active() throws Exception {
            if (stopped) return false;
            if (nativeDex != null) nativeDex.checkActive();
            PlatformDisplays.Info current = displays.get(source.id());
            if (!source.sameTarget(current)) {
                throw new IllegalStateException("Display đích đã đổi. Trước: " + describeDisplay(source)
                        + ". Hiện tại: " + describeDisplay(current));
            }
            return true;
        }

        void requestKeyframe() throws Exception {
            if (virtual != null) virtual.requestKeyframe();
            else nativeDex.requestKeyframe();
        }

        void drain() {
            try (DataOutputStream stream = new DataOutputStream(new BufferedOutputStream(
                    new ParcelFileDescriptor.AutoCloseOutputStream(output)))) {
                try {
                    if (virtual != null) {
                        drainVirtual(stream);
                    } else {
                        int fps = Math.max(15, Math.round(source.hz()));
                        nativeDex.drain(stream, source.width(), source.height(), fps, this::active);
                    }
                } catch (Exception e) {
                    if (!stopped) Wire.send(stream, Wire.ERROR, describe(e).getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
                // Closing the phone service or losing its Binder closes the pipe.
            } finally {
                synchronized (ShellDisplay.this) {
                    releaseInput();
                    try {
                        if (virtual != null) virtual.close();
                        else nativeDex.close();
                    } catch (Exception e) {
                        cleanupFailed = true;
                        android.util.Log.e("DeXWeb", "Display cleanup", e);
                    }
                    lifetime.unlinkToDeath(death, 0);
                    if (session == this) session = null;
                }
            }
        }

        private void drainVirtual(DataOutputStream stream) throws Exception {
            while (!stopped) {
                virtual.drain(stream, () -> pendingResize == null && active());
                VirtualPreset next = pendingResize;
                if (stopped || next == null) return;
                String failure = null;
                synchronized (ShellDisplay.this) {
                    if (stopped || !pipeOpen(output)) return;
                    releaseInput();
                    try {
                        source = virtual.resize(next, displays, source, () -> !stopped && pipeOpen(output));
                        input.resize(source);
                    } catch (VirtualCapture.ResizeRecoveryFailed error) {
                        throw error;
                    } catch (Exception | LinkageError error) {
                        failure = describe(error);
                    } finally {
                        pendingResize = null;
                    }
                }
                if (failure == null) {
                    Wire.send(stream, Wire.RESIZED, ByteBuffer.allocate(12).putInt(next.width()).putInt(next.height()).putInt(next.dpi()).array());
                } else {
                    Wire.send(stream, Wire.RESIZE_FAILED, failure.getBytes(StandardCharsets.UTF_8));
                }
            }
        }

        void releaseInput() {
            try {
                if (source.sameTarget(displays.get(source.id()))) input.release();
            } catch (Exception ignored) { }
        }

        void stop() {
            synchronized (ShellDisplay.this) {
                releaseInput();
                stopped = true;
                try { output.close(); } catch (Exception ignored) { }
            }
        }
    }
}
