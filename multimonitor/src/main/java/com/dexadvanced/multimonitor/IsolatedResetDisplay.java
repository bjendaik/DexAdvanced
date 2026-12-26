package com.dexadvanced.multimonitor;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Display;

import com.dexadvanced.shizuku.ShellVirtualDisplays;

/** Manages the single 64x64 private VirtualDisplay used exclusively as an independent reset-mouse destination. */
@TargetApi(34)
final class IsolatedResetDisplay implements AutoCloseable {
    static final String NAME = "DexAdvanced Reset Display";
    static final String LEGACY_NAME = "DexAdvanced Drag Reset Display";
    static final int WIDTH = 64;
    static final int HEIGHT = 64;
    static final int DPI = 160;
    private static final int VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;

    record Metadata(int displayId, String uniqueId, boolean isPrivate, boolean isVirtual,
                    int layerStack, int state, int width, int height) {}

    private final VirtualDisplay display;
    private final ImageReader reader;
    private final HandlerThread thread;
    private final Metadata metadata;
    private boolean closed;

    @SuppressLint("WrongConstant")
    IsolatedResetDisplay(Context context) throws Exception {
        if (context == null) throw new IllegalStateException("Context unavailable for isolated VirtualDisplay");
        thread = new HandlerThread("dex-drag-vdisp");
        thread.setDaemon(true);
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(src -> {
            Image image = null;
            try {
                image = src.acquireLatestImage();
            } catch (RuntimeException ignored) {
            } finally {
                if (image != null) {
                    try { image.close(); } catch (RuntimeException ignored) {}
                }
            }
        }, handler);
        VirtualDisplay created = null;
        try {
            // Private (no PUBLIC, no AUTO_MIRROR, no PRESENTATION, no SYSTEM_DECORATIONS).
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
                    | VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL;
            VirtualDisplayConfig config = new VirtualDisplayConfig.Builder(NAME, WIDTH, HEIGHT, DPI)
                    .setFlags(flags)
                    .setSurface(reader.getSurface())
                    .build();
            created = ShellVirtualDisplays.create(context, config);
            display = created;
            metadata = awaitMetadata(created.getDisplay().getDisplayId());
        } catch (Exception | LinkageError ex) {
            if (created != null) {
                try { created.release(); } catch (RuntimeException ignored) {}
            }
            closeReaderAndThread();
            throw ex;
        }
    }

    Metadata metadata() {
        return metadata;
    }

    int displayId() {
        return metadata.displayId();
    }

    String uniqueId() {
        return metadata.uniqueId();
    }

    boolean isClosed() {
        return closed;
    }

    private static Metadata awaitMetadata(int displayId) throws Exception {
        Class<?> globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object global = globalClass.getMethod("getInstance").invoke(null);
        long deadline = SystemClock.elapsedRealtime() + 1_500L;
        Metadata last = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            Object info = globalClass.getMethod("getDisplayInfo", int.class).invoke(global, displayId);
            if (info != null) {
                String uniqueId = strField(info, "uniqueId");
                int flags = intField(info, "flags");
                int type = intField(info, "type");
                int layerStack = intField(info, "layerStack");
                int state = intField(info, "state");
                int width = intField(info, "logicalWidth");
                int height = intField(info, "logicalHeight");
                boolean isPrivate = (flags & Display.FLAG_PRIVATE) != 0;
                boolean isVirtual = type == MiracastPlatform.TYPE_VIRTUAL;
                last = new Metadata(displayId, uniqueId, isPrivate, isVirtual, layerStack, state, width, height);
                if (!uniqueId.isEmpty() && state == Display.STATE_ON && layerStack >= 0) {
                    return last;
                }
            }
            SystemClock.sleep(50);
        }
        if (last != null) return last;
        return new Metadata(displayId, "", false, false, -1, Display.STATE_UNKNOWN, 0, 0);
    }

    private static String strField(Object obj, String name) {
        try {
            Object value = obj.getClass().getField(name).get(obj);
            return value instanceof String s ? s : "";
        } catch (ReflectiveOperationException ignored) {
            return "";
        }
    }

    private static int intField(Object obj, String name) {
        try {
            return obj.getClass().getField(name).getInt(obj);
        } catch (ReflectiveOperationException ignored) {
            return -1;
        }
    }

    String closeWithStatus() {
        if (closed) return "clean";
        closed = true;
        StringBuilder errs = new StringBuilder();
        try {
            display.release();
        } catch (RuntimeException ex) {
            errs.append("display:").append(ex.getClass().getSimpleName());
        }
        String tail = closeReaderAndThread();
        if (!tail.isEmpty()) {
            if (errs.length() > 0) errs.append(',');
            errs.append(tail);
        }
        return errs.length() == 0 ? "clean" : "partial:" + errs;
    }

    private String closeReaderAndThread() {
        StringBuilder errs = new StringBuilder();
        try {
            reader.setOnImageAvailableListener(null, null);
        } catch (RuntimeException ex) {
            errs.append("listener:").append(ex.getClass().getSimpleName());
        }
        try {
            reader.close();
        } catch (RuntimeException ex) {
            if (errs.length() > 0) errs.append(',');
            errs.append("reader:").append(ex.getClass().getSimpleName());
        }
        try {
            thread.quitSafely();
        } catch (RuntimeException ex) {
            if (errs.length() > 0) errs.append(',');
            errs.append("thread:").append(ex.getClass().getSimpleName());
        }
        return errs.toString();
    }

    @Override public void close() {
        closeWithStatus();
    }
}
