package com.nhb.sda;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Input-only activity detector for Adaptive refresh rate under Shizuku UID 2000.
 * Strictly detects mouse, keyboard, and touch input; ignores compositor FPS, video playback,
 * game category, animations, PowerManager non-input wakes, and hardware sensors.
 */
final class InputActivityMonitor {
    enum Backend {
        NONE,
        EVDEV_STREAM,
        GESTURE_CHANNEL,
        BINDER_INPUT_DUMP
    }

    interface Listener {
        void onUserActivity(String source);
        void onMotionChanged(boolean highMotionOrGame);
    }

    private static final Pattern POINTER_POSITION = Pattern.compile(
            "(?i)(?:PointerController|Mouse|Cursor)[\\s\\S]{0,160}?(?:Position|Location)\\s*:\\s*\\(([^)]+)\\)|mLastEventTime\\s*[:=]\\s*([0-9]+)|lastEventTime\\s*[:=]\\s*([0-9]+)");
    private static final Pattern INPUT_EVENT_MARKER = Pattern.compile(
            "(?m)^\\s*(?:Motion|Key)Event\\b[^\\n]*?\\b(?:eventTime|seq|id)=([^,\\s)]+)");
    private static final Pattern TOUCH_OR_BUTTON_DOWN = Pattern.compile(
            "(?i)TouchState[^\\n]*?(?:down=true|pointers=[1-9])|ButtonState:\\s*0x[0-9a-fA-F]*[1-9a-fA-F][0-9a-fA-F]*");
    private static final Pattern EVDEV_ADD_DEVICE = Pattern.compile(
            "(?m)^add device [0-9]+:\\s*(/dev/input/event[0-9]+)\\s*$");
    private static final Pattern EVDEV_NAME = Pattern.compile(
            "(?i)^\\s*name:\\s*\"([^\"]*)\"");
    private static final Pattern EVDEV_KEY_OR_REL_LINE = Pattern.compile(
            "(?i)^\\s*(?:REL|KEY)\\s*\\(000[12]\\):");
    private static final Pattern EVDEV_ABS_LINE = Pattern.compile(
            "(?i)^\\s*ABS\\s*\\(0003\\):");
    private static final Pattern NON_HID_NAME = Pattern.compile(
            "(?i)(sensor|accel|gyro|prox|light|hall|magnet|compass|baro|therm|sar|grip|jack|headset|charger|battery|uinput-fpc|fingerprint|flip|lid)");

    private final Context context;
    private final Handler handler;
    private final Listener listener;
    private volatile boolean running;
    private volatile Backend backend = Backend.NONE;
    private Process evdevProcess;
    private Thread evdevThread;
    private Object gestureChannel;
    private Object gestureReceiver;
    private String lastInputSignature = "";
    private long lastActivityElapsedMs = -1;
    private volatile boolean wakeBoosted;
    private final long activeWindowIdleMs = AdaptivePacingController.DEFAULT_IDLE_DELAY_MS;

    private final Runnable sampleRunnable = this::sampleState;

    InputActivityMonitor(Context context, Handler handler, Listener listener) {
        this.context = context;
        this.handler = handler;
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        lastInputSignature = "";
        lastActivityElapsedMs = -1;
        wakeBoosted = false;

        if (tryStartGestureChannel()) {
            backend = Backend.GESTURE_CHANNEL;
        } else if (tryStartEvdevStream()) {
            backend = Backend.EVDEV_STREAM;
        } else {
            backend = Backend.BINDER_INPUT_DUMP;
            scheduleSample(350L);
        }
    }

    void onExternalActivity(String source) {
        if (!running) return;
        lastActivityElapsedMs = SystemClock.elapsedRealtime();
        handler.post(() -> {
            if (running) listener.onUserActivity(source);
        });
    }

    void stop() {
        running = false;
        handler.removeCallbacks(sampleRunnable);
        stopGestureChannel();
        stopEvdevStream();
        backend = Backend.NONE;
        wakeBoosted = false;
    }

    Backend backend() {
        return backend;
    }

    boolean highMotionActive() {
        return false;
    }

    void setPowerSavingActive(boolean saving) {
        if (!running) return;
        if (wakeBoosted == saving) return;
        wakeBoosted = saving;
        // Event-driven evdev/gesture channels wake immediately with zero polling.
        if (backend == Backend.BINDER_INPUT_DUMP) {
            handler.removeCallbacks(sampleRunnable);
            handler.postDelayed(sampleRunnable, saving ? 160L : 400L);
        }
    }

    private void scheduleSample(long delayMs) {
        if (!running) return;
        handler.removeCallbacks(sampleRunnable);
        handler.postDelayed(sampleRunnable, delayMs);
    }

    private void sampleState() {
        if (!running || backend != Backend.BINDER_INPUT_DUMP) return;
        long now = SystemClock.elapsedRealtime();
        long nextDelay;
        try {
            String inputDump = dumpService("input", new String[0]);
            String sig = parseInputCursorSignature(inputDump);
            boolean activeHold = isTouchOrButtonActive(inputDump);
            if (activeHold) {
                lastActivityElapsedMs = now;
                listener.onUserActivity("input.hold");
            } else if (!sig.isEmpty()) {
                if (!lastInputSignature.isEmpty() && !sig.equals(lastInputSignature)) {
                    lastActivityElapsedMs = now;
                    listener.onUserActivity("input");
                }
                lastInputSignature = sig;
            }

            if (wakeBoosted) {
                nextDelay = 180L;
            } else if (lastActivityElapsedMs > 0) {
                long remaining = activeWindowIdleMs - Math.max(0L, now - lastActivityElapsedMs);
                nextDelay = Math.max(300L, Math.min(700L, remaining));
            } else {
                nextDelay = 500L;
            }
        } catch (Throwable ignored) {
            nextDelay = wakeBoosted ? 220L : 600L;
        }
        scheduleSample(nextDelay);
    }

    private boolean tryStartGestureChannel() {
        try {
            Object wm = HiddenApi.service("window", "android.view.IWindowManager");
            Method monitor = wm.getClass().getMethod("monitorGestureInput", String.class, int.class);
            Object channel = monitor.invoke(wm, "dexadvanced-adaptive", 0);
            if (channel == null) return false;
            Class<?> receiverBase = Class.forName("android.view.InputEventReceiver");
            if (receiverBase == null) return false;
            Method dispose = channel.getClass().getMethod("dispose");
            dispose.invoke(channel);
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void stopGestureChannel() {
        if (gestureReceiver != null) {
            try { gestureReceiver.getClass().getMethod("dispose").invoke(gestureReceiver); }
            catch (Throwable ignored) {}
            gestureReceiver = null;
        }
        if (gestureChannel != null) {
            try { gestureChannel.getClass().getMethod("dispose").invoke(gestureChannel); }
            catch (Throwable ignored) {}
            gestureChannel = null;
        }
    }

    private boolean tryStartEvdevStream() {
        java.util.List<String> hidNodes = probeReadableHidEvdevNodes();
        if (hidNodes.isEmpty()) return false;
        try {
            var cmd = new java.util.ArrayList<String>();
            cmd.add("/system/bin/getevent");
            cmd.add("-q");
            cmd.addAll(hidNodes);
            Process proc = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start();
            evdevProcess = proc;
            evdevThread = new Thread(() -> readEvdevLoop(proc), "dex-input-evdev");
            evdevThread.setDaemon(true);
            evdevThread.start();
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static java.util.List<String> probeReadableHidEvdevNodes() {
        Process probe = null;
        try {
            probe = new ProcessBuilder("/system/bin/getevent", "-p")
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder(4096);
            try (var in = new BufferedReader(new InputStreamReader(probe.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[2048];
                int n;
                while (sb.length() < 32768 && (n = in.read(buf)) > 0) sb.append(buf, 0, n);
            }
            probe.waitFor(500, TimeUnit.MILLISECONDS);
            java.util.List<String> candidates = parseHidEvdevNodes(sb.toString());
            java.util.List<String> readable = new java.util.ArrayList<>();
            for (String path : candidates) {
                File f = new File(path);
                if (f.canRead()) readable.add(path);
            }
            return readable;
        } catch (Exception ignored) {
            return java.util.List.of();
        } finally {
            if (probe != null) probe.destroyForcibly();
        }
    }

    static java.util.List<String> parseHidEvdevNodes(String geteventP) {
        if (geteventP == null || geteventP.isEmpty()) return java.util.List.of();
        var nodes = new java.util.ArrayList<String>();
        String current = null;
        boolean excludedByName = false;
        boolean hasPointerOrKey = false;
        boolean inAbs = false;
        boolean hasMultitouch = false;
        for (String line : geteventP.split("\\r?\\n")) {
            Matcher add = EVDEV_ADD_DEVICE.matcher(line);
            if (add.matches()) {
                if (current != null && !excludedByName && (hasPointerOrKey || hasMultitouch)) {
                    nodes.add(current);
                }
                current = add.group(1);
                excludedByName = false;
                hasPointerOrKey = false;
                inAbs = false;
                hasMultitouch = false;
                continue;
            }
            if (current == null) continue;
            Matcher nameMatch = EVDEV_NAME.matcher(line);
            if (nameMatch.find()) {
                String devName = nameMatch.group(1);
                if (devName != null && NON_HID_NAME.matcher(devName).find()) {
                    excludedByName = true;
                }
                continue;
            }
            if (EVDEV_KEY_OR_REL_LINE.matcher(line).find()) {
                hasPointerOrKey = true;
                inAbs = false;
            } else if (EVDEV_ABS_LINE.matcher(line).find()) {
                inAbs = true;
                if (line.contains("0035")) hasMultitouch = true;
            } else if (inAbs) {
                if (line.trim().startsWith("0035") || line.contains("ABS_MT_POSITION_X")) {
                    hasMultitouch = true;
                } else if (!line.startsWith("    ") && !line.startsWith("\t")
                        && !line.trim().matches("^[0-9a-fA-F]{4}\\b.*")) {
                    inAbs = false;
                }
            }
        }
        if (current != null && !excludedByName && (hasPointerOrKey || hasMultitouch)) {
            nodes.add(current);
        }
        return nodes;
    }

    private void readEvdevLoop(Process proc) {
        try (var reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            long lastNotify = 0;
            while (running && (line = reader.readLine()) != null) {
                if (!isRelevantEvdevLine(line)) continue;
                long now = SystemClock.elapsedRealtime();
                if (now - lastNotify >= 40L) {
                    lastNotify = now;
                    handler.post(() -> {
                        if (running) listener.onUserActivity("evdev");
                    });
                }
            }
        } catch (Exception ignored) {
            // Stream ended or permission denied.
        } finally {
            if (running && backend == Backend.EVDEV_STREAM) {
                backend = Backend.BINDER_INPUT_DUMP;
                handler.post(() -> scheduleSample(200L));
            }
        }
    }

    private void stopEvdevStream() {
        Process proc = evdevProcess;
        evdevProcess = null;
        if (proc != null) {
            try { proc.destroyForcibly(); } catch (Exception ignored) {}
        }
        Thread thread = evdevThread;
        evdevThread = null;
        if (thread != null) thread.interrupt();
    }

    /** In-process IBinder.dump without forking /system/bin/dumpsys. */
    private static String dumpService(String serviceName, String[] args) {
        ParcelFileDescriptor[] pipe = null;
        try {
            IBinder binder = (IBinder) HiddenApi.call(null, "android.os.ServiceManager", "checkService",
                    new Class<?>[]{String.class}, serviceName);
            if (binder == null) return "";
            pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor readSide = pipe[0];
            ParcelFileDescriptor writeSide = pipe[1];
            StringBuilder sb = new StringBuilder(4096);
            Thread reader = new Thread(() -> {
                try (var in = new BufferedReader(new InputStreamReader(
                        new ParcelFileDescriptor.AutoCloseInputStream(readSide), StandardCharsets.UTF_8))) {
                    char[] buf = new char[2048];
                    int n;
                    while (sb.length() < 16384 && (n = in.read(buf)) > 0) {
                        sb.append(buf, 0, n);
                    }
                } catch (Exception ignored) {}
            }, "dex-dump-reader");
            reader.setDaemon(true);
            reader.start();
            try {
                binder.dump(writeSide.getFileDescriptor(), args);
            } finally {
                writeSide.close();
            }
            reader.join(TimeUnit.MILLISECONDS.toMillis(300));
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (pipe != null) {
                try { pipe[0].close(); } catch (Exception ignored) {}
                try { pipe[1].close(); } catch (Exception ignored) {}
            }
        }
    }

    static boolean isTouchOrButtonActive(String inputDump) {
        if (inputDump == null || inputDump.isEmpty()) return false;
        return TOUCH_OR_BUTTON_DOWN.matcher(inputDump).find();
    }

    static String parseInputCursorSignature(String inputDump) {
        if (inputDump == null || inputDump.isEmpty()) return "";
        StringBuilder sig = new StringBuilder();
        Matcher pos = POINTER_POSITION.matcher(inputDump);
        while (pos.find()) {
            if (pos.group(1) != null) sig.append(";pos=").append(pos.group(1).trim());
            String evt = pos.group(2) != null ? pos.group(2) : pos.group(3);
            if (evt != null) sig.append(";evt=").append(evt.trim());
        }
        Matcher ev = INPUT_EVENT_MARKER.matcher(inputDump);
        String latestEv = "";
        while (ev.find()) {
            latestEv = ev.group(1).trim();
        }
        if (!latestEv.isEmpty()) {
            sig.append(";last=").append(latestEv.toLowerCase(Locale.ROOT));
        }
        return sig.toString();
    }

    static boolean isRelevantEvdevLine(String line) {
        if (line == null || line.isEmpty()) return false;
        // evdev "getevent -q" lines: /dev/input/event3: <type> <code> <value>
        // Strictly accept EV_KEY (0001), EV_REL (0002), EV_ABS (0003). Ignore EV_SYN (0000), EV_MSC (0004), EV_SW (0005).
        int colon = line.indexOf(':');
        String payload = colon >= 0 ? line.substring(colon + 1).trim() : line.trim();
        return payload.startsWith("0001 ") || payload.startsWith("0002 ") || payload.startsWith("0003 ");
    }
}
