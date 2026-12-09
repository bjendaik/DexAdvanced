package dev.dexweb;

import android.annotation.TargetApi;
import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.view.Display;

import java.io.DataOutputStream;

@TargetApi(34) // Only used by the Android 14+ DeX Web components.
final class VirtualCapture implements AutoCloseable {
    static final int FPS = 30;
    private static final int DPI = 240;
    private static final int BASE_BITRATE = 6_000_000;
    private static final int QHD_PIXELS = 2560 * 1440;
    private static final int SUPPORTS_TOUCH = 1 << 6;
    private static final int DESTROY_CONTENT = 1 << 8;
    private static final int SYSTEM_DECORATIONS = 1 << 9;
    private static final int TRUSTED = 1 << 10;
    private static final int OWN_FOCUS = 1 << 14;
    private static final int KEEP_PHONE_FOCUS = 1 << 16;

    private VirtualResolution resolution;
    private AvcEncoder encoder;
    private final VirtualDisplay display;

    @SuppressLint("WrongConstant")
    VirtualCapture(Context context, VirtualResolution resolution) throws Exception {
        this.resolution = resolution;
        DisplayManager manager = context.createPackageContext("com.android.shell", 0).getSystemService(DisplayManager.class);
        int width = resolution.width();
        int height = resolution.height();
        encoder = newEncoder(resolution);
        try {
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT
                    | SYSTEM_DECORATIONS | TRUSTED | OWN_FOCUS | KEEP_PHONE_FOCUS;
            var config = new VirtualDisplayConfig.Builder("DeX Web desktop", width, height, DPI)
                    .setFlags(flags).setRequestedRefreshRate(FPS).setSurface(encoder.surface()).build();
            display = manager.createVirtualDisplay(config);
            if (display == null) throw new IllegalStateException("DisplayManager từ chối virtual display.");
        } catch (Exception | LinkageError e) {
            encoder.close();
            throw e;
        }
    }

    PlatformDisplays.Info awaitDisplay(PlatformDisplays displays, Wire.Guard allowed) throws Exception {
        return awaitDisplay(displays, allowed, resolution, null);
    }

    private static AvcEncoder newEncoder(VirtualResolution resolution) throws Exception {
        int bitrate = Math.max(BASE_BITRATE, (int) ((long) resolution.width() * resolution.height() * BASE_BITRATE / QHD_PIXELS));
        return new AvcEncoder(resolution.width(), resolution.height(), FPS, bitrate);
    }

    private PlatformDisplays.Info awaitDisplay(PlatformDisplays displays, Wire.Guard allowed, VirtualResolution size,
                                                PlatformDisplays.Info previous) throws Exception {
        int id = display.getDisplay().getDisplayId();
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (System.nanoTime() < deadline && allowed.active()) {
            PlatformDisplays.Info info = displays.get(id);
            if (info != null && info.selectable() && info.layerStack() > 0 && info.state() == Display.STATE_ON
                    && info.width() == size.width() && info.height() == size.height()) {
                if (previous != null && (info.id() != previous.id() || info.type() != previous.type()
                        || info.layerStack() != previous.layerStack() || info.rotation() != previous.rotation()
                        || !info.uniqueId().equals(previous.uniqueId()))) {
                    throw new IllegalStateException("Virtual display identity changed.");
                }
                return info;
            }
            Thread.sleep(75);
        }
        throw new IllegalStateException("Virtual display #" + id + " chưa hoạt động ở 30 FPS.");
    }

    PlatformDisplays.Info resize(VirtualResolution size, PlatformDisplays displays, PlatformDisplays.Info previous,
                                 Wire.Guard allowed) throws Exception {
        AvcEncoder replacement = newEncoder(size);
        PlatformDisplays.Info updated;
        try {
            display.resize(size.width(), size.height(), DPI);
            display.setSurface(replacement.surface());
            updated = awaitDisplay(displays, allowed, size, previous);
        } catch (Exception | LinkageError error) {
            try {
                display.resize(resolution.width(), resolution.height(), DPI);
                display.setSurface(encoder.surface());
                awaitDisplay(displays, allowed, resolution, previous);
                encoder.requestKeyframe();
            } catch (Exception | LinkageError recovery) {
                throw new ResizeRecoveryFailed(error, recovery);
            } finally {
                closeEncoder(replacement);
            }
            throw new IllegalStateException(ShellDisplay.describe(error), error);
        }
        AvcEncoder prior = encoder;
        encoder = replacement;
        resolution = size;
        closeEncoder(prior);
        return updated;
    }

    static final class ResizeRecoveryFailed extends Exception {
        ResizeRecoveryFailed(Throwable change, Throwable recovery) {
            super(ShellDisplay.describe(change) + " · Restore: " + ShellDisplay.describe(recovery), change);
        }
    }

    private static void closeEncoder(AvcEncoder encoder) {
        try { encoder.close(); }
        catch (RuntimeException error) { android.util.Log.e("DeXWeb", "Encoder cleanup", error); }
    }

    void drain(DataOutputStream out, Wire.Guard allowed) throws Exception {
        encoder.drain(out, allowed);
    }

    void requestKeyframe() { encoder.requestKeyframe(); }
    String encoderName() { return encoder.name(); }

    @Override public void close() {
        try { display.release(); }
        finally { encoder.close(); }
    }
}
