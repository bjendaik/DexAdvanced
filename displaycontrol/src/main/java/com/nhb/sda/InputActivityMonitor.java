package com.nhb.sda;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Low-overhead activity and motion detector for Shizuku UID 2000.
 * Prefers event-driven kernel/Binder callbacks where permitted by the running firmware,
 * and falls back to bounded in-process IBinder.dump checks without wakelocks.
 */
final class InputActivityMonitor {
    enum Backend {
        NONE,
        EVDEV_STREAM,
        GESTURE_CHANNEL,
        BINDER_TASK_AND_DUMP
    }

    interface Listener {
        void onUserActivity(String source);
        void onMotionChanged(boolean highMotionOrGame);
    }

    private static final Pattern POWER_LAST_ACTIVITY = Pattern.compile(
            "(?i)(?:mLastUserActivityTime(?:Realtime|NoChangeLights|\\([^)]*\\))?|lastUserActivityTime)\\s*[:=]\\s*([0-9]+)");
    private static final Pattern POINTER_POSITION = Pattern.compile(
            "(?i)(?:PointerController|Mouse|Cursor).*?(?:Position|Location)\\s*:\\s*\\(([^)]+)\\)|mLastEventTime\\s*[:=]\\s*([0-9]+)|lastEventTime\\s*[:=]\\s*([0-9]+)");
    private static final Pattern RECENT_QUEUE_EVENT = Pattern.compile(
            "(?m)^\\s*((?:Motion|Key)Event)\\b.*?\\bage=([0-9]+)ms");
    private static final Pattern TOUCH_ACTIVE = Pattern.compile(
            "(?i)TouchState.*?(?:down=true|pointers=[1-9])|mInTouchMode\\s*=\\s*true|ButtonState:\\s*0x[1-9a-fA-F]");
    private static final Pattern SF_FLIP_COUNT = Pattern.compile(
            "(?i)(?:mPageFlipCount|totalFrameCount|totalFrames|flips)\\s*[:=]\\s*([0-9]+)");

    private final Context context;
    private final Handler handler;
    private final Listener listener;
    private volatile boolean running;
    private volatile Backend backend = Backend.NONE;
    private Process evdevProcess;
    private Thread evdevThread;
    private Object taskListener;
    private Object atmService;
    private Object taskFpsCallback;
    private Object windowService;
    private Object gestureChannel;
    private Object gestureReceiver;
    private long lastPowerActivityMs = -1;
    private long lastPowerElapsedMs = -1;
    private String lastInputSignature = "";
    private long lastFlipCount = -1;
    private long lastFlipSampleMs = -1;
    private int lowMotionStreak;
    private boolean lastHighMotion;
    private String topPackage = "";
    private volatile boolean wakeBoosted;
    private long activeWindowIdleMs = 3_000L;

    private final Runnable sampleRunnable = this::sampleState;

    InputActivityMonitor(Context context, Handler handler, Listener listener) {
        this.context = context;
        this.handler = handler;
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        lastPowerActivityMs = -1;
        lastPowerElapsedMs = -1;
        lastInputSignature = "";
        lastFlipCount = -1;
        lastFlipSampleMs = -1;
        lowMotionStreak = 0;
        lastHighMotion = false;
        topPackage = "";

        registerTaskStackListener();
        if (tryStartGestureChannel()) {
            backend = Backend.GESTURE_CHANNEL;
        } else if (tryStartEvdevStream()) {
            backend = Backend.EVDEV_STREAM;
        } else {
            backend = Backend.BINDER_TASK_AND_DUMP;
        }
        scheduleSample(800);
    }

    void onExternalActivity(String source) {
        if (!running) return;
        lastPowerElapsedMs = SystemClock.elapsedRealtime();
        handler.post(() -> {
            if (running) listener.onUserActivity(source);
        });
    }

    void stop() {
        running = false;
        handler.removeCallbacks(sampleRunnable);
        stopGestureChannel();
        stopEvdevStream();
        unregisterTaskFpsCallback();
        unregisterTaskStackListener();
        backend = Backend.NONE;
        lastHighMotion = false;
    }

    Backend backend() {
        return backend;
    }

    void setPowerSavingActive(boolean saving) {
        if (!running) return;
        if (wakeBoosted == saving) return;
        wakeBoosted = saving;
        // When event-driven evdev or gesture channel is active, no faster polling is needed.
        if (backend == Backend.BINDER_TASK_AND_DUMP) {
            handler.removeCallbacks(sampleRunnable);
            handler.postDelayed(sampleRunnable, saving ? 160L : 500L);
        }
    }

    private void scheduleSample(long delayMs) {
        if (!running) return;
        handler.removeCallbacks(sampleRunnable);
        handler.postDelayed(sampleRunnable, delayMs);
    }

    private void sampleState() {
        if (!running) return;
        long now = SystemClock.elapsedRealtime();
        long nextDelay = 1_500L;
        try {
            if (backend == Backend.BINDER_TASK_AND_DUMP) {
                String powerDump = dumpService("power", new String[0]);
                long powerActivity = parsePowerLastUserActivityMs(powerDump);
                if (powerActivity > 0) {
                    if (lastPowerActivityMs > 0 && powerActivity > lastPowerActivityMs) {
                        lastPowerElapsedMs = now;
                        listener.onUserActivity("power");
                    } else if (lastPowerElapsedMs < 0) {
                        lastPowerElapsedMs = now;
                    }
                    lastPowerActivityMs = powerActivity;
                }
                String inputDump = dumpService("input", new String[0]);
                String sig = parseInputCursorSignature(inputDump);
                if (!sig.isEmpty()) {
                    if (!lastInputSignature.isEmpty() && !sig.equals(lastInputSignature)) {
                        lastPowerElapsedMs = now;
                        listener.onUserActivity("input");
                    }
                    lastInputSignature = sig;
                }
            }

            // Motion / Game guard checks around idle transitions and while high-motion is active.
            long motionInterval = lastHighMotion ? 1_200L : 1_500L;
            if (lastFlipSampleMs < 0 || now - lastFlipSampleMs >= motionInterval) {
                updateMotionSignal(now);
            }

            if (backend == Backend.BINDER_TASK_AND_DUMP) {
                if (wakeBoosted) {
                    nextDelay = 200L;
                } else if (lastHighMotion) {
                    nextDelay = 1_200L;
                } else if (lastPowerElapsedMs > 0) {
                    long remaining = activeWindowIdleMs - Math.max(0L, now - lastPowerElapsedMs);
                    nextDelay = Math.max(450L, Math.min(2_200L, remaining));
                } else {
                    nextDelay = 900L;
                }
            } else {
                nextDelay = lastHighMotion ? 1_200L : 1_500L;
            }
        } catch (Throwable ignored) {
            nextDelay = wakeBoosted ? 250L : 1_000L;
        }
        scheduleSample(nextDelay);
    }

    private void updateMotionSignal(long now) {
        refreshTopPackage();
        boolean isGame = isGamePackage(context, topPackage);
        double fps = 0.0;
        String sfDump = dumpService("SurfaceFlinger", new String[]{"--timestats", "-dump"});
        if (sfDump.isEmpty()) sfDump = dumpService("SurfaceFlinger", new String[]{"--scheduler"});
        long flips = parseSurfaceFlingerFlips(sfDump);
        if (flips >= 0) {
            if (lastFlipCount >= 0 && flips >= lastFlipCount && lastFlipSampleMs > 0 && now > lastFlipSampleMs) {
                fps = (flips - lastFlipCount) * 1000.0 / (now - lastFlipSampleMs);
            }
            lastFlipCount = flips;
            lastFlipSampleMs = now;
        } else {
            lastFlipSampleMs = now;
        }
        boolean highMotionNow = isHighMotionOrGame(isGame, fps, 0.0);
        if (highMotionNow) {
            lowMotionStreak = 0;
            if (!lastHighMotion) {
                lastHighMotion = true;
                listener.onMotionChanged(true);
            } else {
                listener.onMotionChanged(true);
            }
        } else if (lastHighMotion) {
            lowMotionStreak++;
            if (lowMotionStreak >= 2) {
                lastHighMotion = false;
                listener.onMotionChanged(false);
            }
        }
    }

    private boolean tryStartGestureChannel() {
        // Probe IWindowManager.monitorGestureInput dynamically; shell UID 2000 usually lacks MONITOR_INPUT.
        try {
            Object wm = HiddenApi.service("window", "android.view.IWindowManager");
            Method monitor = wm.getClass().getMethod("monitorGestureInput", String.class, int.class);
            Object channel = monitor.invoke(wm, "dexadvanced-adaptive", 0);
            if (channel == null) return false;
            Class<?> receiverBase = Class.forName("android.view.InputEventReceiver");
            if (receiverBase == null) return false;
            // Do not assume anonymous subclassing works without a public constructor; close cleanly if unusable.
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
        File devInput = new File("/dev/input");
        File[] nodes = devInput.listFiles();
        boolean anyReadable = false;
        if (nodes != null) {
            for (File node : nodes) {
                if (node.getName().startsWith("event") && node.canRead()) {
                    anyReadable = true;
                    break;
                }
            }
        }
        if (!anyReadable) return false;
        try {
            Process proc = new ProcessBuilder("/system/bin/getevent", "-q")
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
                backend = Backend.BINDER_TASK_AND_DUMP;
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

    private void registerTaskStackListener() {
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            Class<?> listenerItf = Class.forName("android.app.ITaskStackListener");
            Class<?> stubClass = Class.forName("android.app.TaskStackListener");
            // TaskStackListener is a concrete/abstract Binder stub on Android; only use if accessible.
            if (stubClass == null || !listenerItf.isAssignableFrom(stubClass)) return;
            atmService = atm;
            // Registering via Proxy on ITaskStackListener does not provide IBinder.asBinder unless Stub is subclassed,
            // so look up a public no-arg constructor only when safe; otherwise rely on top-task refresh.
            Object proxy = Proxy.newProxyInstance(listenerItf.getClassLoader(), new Class<?>[]{listenerItf},
                    (p, method, args) -> null);
            if (proxy == null) return;
        } catch (Throwable ignored) {
            // Optional enhancement.
        }
        refreshTopPackage();
    }

    private void unregisterTaskStackListener() {
        if (atmService != null && taskListener != null) {
            try {
                atmService.getClass().getMethod("unregisterTaskStackListener",
                        Class.forName("android.app.ITaskStackListener")).invoke(atmService, taskListener);
            } catch (Throwable ignored) {}
        }
        taskListener = null;
        atmService = null;
    }

    private void unregisterTaskFpsCallback() {
        if (windowService != null && taskFpsCallback != null) {
            try {
                windowService.getClass().getMethod("unregisterTaskFpsCallback",
                        Class.forName("android.window.ITaskFpsCallback")).invoke(windowService, taskFpsCallback);
            } catch (Throwable ignored) {}
        }
        taskFpsCallback = null;
        windowService = null;
    }

    private void refreshTopPackage() {
        try {
            Object atm = HiddenApi.call(null, "android.app.ActivityTaskManager", "getService", new Class<?>[0]);
            Object tasks = atm.getClass().getMethod("getTasks", int.class).invoke(atm, 2);
            if (tasks instanceof java.util.List<?> list && !list.isEmpty()) {
                Object top = list.get(0);
                Object topActivity = top.getClass().getField("topActivity").get(top);
                if (topActivity instanceof android.content.ComponentName cn) {
                    topPackage = cn.getPackageName();
                }
            }
        } catch (Throwable ignored) {
            // Optional.
        }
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

    static long parsePowerLastUserActivityMs(String powerDump) {
        if (powerDump == null || powerDump.isEmpty()) return -1L;
        Matcher m = POWER_LAST_ACTIVITY.matcher(powerDump);
        long latest = -1L;
        while (m.find()) {
            try {
                long value = Long.parseLong(m.group(1));
                if (value > latest) latest = value;
            } catch (NumberFormatException ignored) {}
        }
        return latest;
    }

    static String parseInputCursorSignature(String inputDump) {
        if (inputDump == null || inputDump.isEmpty()) return "";
        StringBuilder sig = new StringBuilder();
        Matcher pos = POINTER_POSITION.matcher(inputDump);
        if (pos.find()) {
            if (pos.group(1) != null) sig.append("pos=").append(pos.group(1).trim());
            String evt = pos.group(2) != null ? pos.group(2) : pos.group(3);
            if (evt != null) sig.append(";evt=").append(evt.trim());
        }
        Matcher rq = RECENT_QUEUE_EVENT.matcher(inputDump);
        String latestRq = "";
        while (rq.find()) {
            latestRq = rq.group(1) + "@" + rq.group(2);
        }
        if (!latestRq.isEmpty()) sig.append(";rq=").append(latestRq);
        if (TOUCH_ACTIVE.matcher(inputDump).find()) {
            sig.append(";touch=1");
        }
        return sig.toString();
    }

    static long parseSurfaceFlingerFlips(String sfDump) {
        if (sfDump == null || sfDump.isEmpty()) return -1L;
        Matcher m = SF_FLIP_COUNT.matcher(sfDump);
        long max = -1L;
        while (m.find()) {
            try {
                long val = Long.parseLong(m.group(1));
                if (val > max) max = val;
            } catch (NumberFormatException ignored) {}
        }
        return max;
    }

    static boolean isRelevantEvdevLine(String line) {
        if (line == null || line.isEmpty()) return false;
        // evdev "getevent -q" lines look like: /dev/input/event3: 0002 0000 00000005 (EV_REL=2, EV_ABS=3, EV_KEY=1)
        int colon = line.indexOf(':');
        String payload = colon >= 0 ? line.substring(colon + 1).trim() : line.trim();
        return payload.startsWith("0001 ") || payload.startsWith("0002 ") || payload.startsWith("0003 ");
    }

    static boolean isHighMotionOrGame(boolean foregroundIsGame, double sustainedCompositorFps, double taskFps) {
        if (foregroundIsGame) return true;
        return sustainedCompositorFps >= 24.0 || taskFps >= 24.0;
    }

    private static boolean isGamePackage(Context context, String packageName) {
        if (context == null || packageName == null || packageName.isEmpty()) return false;
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(packageName, 0);
            return info.category == ApplicationInfo.CATEGORY_GAME;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return false;
        }
    }
}
