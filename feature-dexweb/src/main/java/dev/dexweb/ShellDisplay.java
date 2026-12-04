package dev.dexweb;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.Process;
import android.view.Display;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

public final class ShellDisplay extends IShellDisplay.Stub {
    private final Context context;
    private final int ownerUid;
    private volatile PlatformDisplays displays;
    private Session session;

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

    @Override public synchronized Bundle start(ParcelFileDescriptor output, IBinder lifetime, int virtualWidth) {
        try {
            return asShell(() -> open(output, lifetime, virtualWidth));
        } catch (RuntimeException error) {
            try { output.close(); } catch (Exception ignored) { }
            throw error;
        }
    }

    private Bundle open(ParcelFileDescriptor output, IBinder lifetime, int virtualWidth) throws Exception {
        if (session != null) throw new IllegalStateException("Phiên cũ vẫn đang đóng.");
        if (!initiallyUnlocked()) throw new IllegalStateException("Điện thoại cần được mở khóa.");
        NativeDex nativeDex = null;
        VirtualCapture virtual = null;
        try {
            Wire.Guard allowed = () -> unlocked() && pipeOpen(output);
            PlatformDisplays.Info source;
            if (virtualWidth != 0) {
                virtual = new VirtualCapture(context, VirtualResolution.fromWidth(virtualWidth));
                source = virtual.awaitDisplay(displays, allowed);
            } else {
                nativeDex = new NativeDex();
                source = nativeDex.activate(displays, allowed);
            }
            if (!unlocked() || !pipeOpen(output)) throw new IllegalStateException("Phiên đã bị hủy.");
            Rect region = new Rect(0, 0, source.width(), source.height());
            DisplayInput input = new DisplayInput(source, region, source.width(), source.height());
            Session opened = new Session(source, nativeDex, virtual, input, output, lifetime);
            lifetime.linkToDeath(opened.death, 0);
            session = opened;
            opened.thread.start();
            Bundle response = new Bundle();
            response.putString("displayLabel", source.label());
            if (virtual != null) response.putString("encoder", virtual.encoderName());
            return response;
        } catch (Exception | LinkageError error) {
            try {
                if (virtual != null) virtual.close();
                if (nativeDex != null) nativeDex.close();
            } catch (Exception cleanup) {
                throw new IllegalStateException(describe(error) + "\nDọn phiên display: " + describe(cleanup), error);
            }
            throw new IllegalStateException(describe(error), error);
        }
    }

    @Override public synchronized void input(Bundle event) {
        asShell(() -> {
            if (session != null && session.active()) session.input.accept(event);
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
            if (session != null && session.active()) session.requestKeyframe();
            return null;
        });
    }

    @Override public synchronized void stop() {
        asShell(() -> {
            if (session != null) session.stop();
            return null;
        });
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
            return unlocked();
        } catch (IllegalStateException error) {
            if (!String.valueOf(error.getMessage()).contains("ApplicationSharedMemory not initialized")) throw error;
            Thread.sleep(150);
            return unlocked();
        }
    }

    private boolean unlocked() {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        return context.getSystemService(PowerManager.class).isInteractive()
                && !keyguard.isDeviceLocked() && !keyguard.isKeyguardLocked();
    }

    static String describe(Throwable error) {
        while (error instanceof InvocationTargetException && error.getCause() != null) error = error.getCause();
        return error.getClass().getSimpleName() + ": " + error.getMessage();
    }

    private final class Session {
        final PlatformDisplays.Info source;
        final NativeDex nativeDex;
        final VirtualCapture virtual;
        final DisplayInput input;
        final ParcelFileDescriptor output;
        final IBinder lifetime;
        final IBinder.DeathRecipient death = this::stop;
        final Thread thread;
        volatile boolean stopped;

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
            if (!unlocked()) throw new IllegalStateException("Điện thoại tắt màn hình hoặc đang khóa.");
            PlatformDisplays.Info current = displays.get(source.id());
            if (!source.sameTarget(current) || current.state() != Display.STATE_ON) {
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
                        virtual.drain(stream, this::active);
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
                        android.util.Log.e("DeXWeb", "Display cleanup", e);
                    }
                    lifetime.unlinkToDeath(death, 0);
                    if (session == this) session = null;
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
