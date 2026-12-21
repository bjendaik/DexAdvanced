package com.nhb.sda;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Input-only activity detector for Adaptive refresh rate under Shizuku UID 2000.
 * Strictly detects mouse, keyboard, and touch input across all displays (internal + external DeX);
 * ignores compositor FPS, video playback, game category, animations, PowerManager wakes, and sensors.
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

    private static final int MAX_EVDEV_PROBE_BYTES = 512 * 1024;
    private static final int MAX_INPUT_DUMP_RAW_BYTES = 4 * 1024 * 1024;
    private static final int MAX_FILTERED_DUMP_BYTES = 32 * 1024;
    private static final long INPUT_DUMP_JOIN_MS = 1500L;

    private static final Pattern POINTER_POSITION = Pattern.compile(
            "(?i)(?:PointerController|Mouse|Cursor|Pointer)[\\s\\S]{0,160}?(?:Position|Location)\\s*:\\s*\\(([^)]+)\\)|mLastEventTime\\s*[:=]\\s*([0-9]+)|lastEventTime\\s*[:=]\\s*([0-9]+)|(?:mLastKeyTime|mLastMotionTime|mLastDownTime|lastDownTime)\\s*[:=]\\s*([0-9]+)");
    private static final Pattern STANDALONE_POSITION = Pattern.compile(
            "(?im)^\\s*(?:Position|Location|mPointerPosition|PointerPosition)\\s*[:=]\\s*(?:\\(([^)]+)\\)|([^\\s,;]+\\s*,\\s*[^\\s,;]+))");
    private static final Pattern POINTER_SECTION_HEADER = Pattern.compile(
            "(?i)(?:PointerChoreographer|PointerController|Pointer Controller|MousePointerControllers|TouchpadPointerController|CursorController)");
    private static final Pattern QUEUE_SECTION_HEADER = Pattern.compile(
            "(?i)\\b(?:RecentQueue|InboundQueue|OutboundQueue|WaitQueue|TouchStates?)\\s*:");
    private static final Pattern INPUT_EVENT_LINE = Pattern.compile(
            "(?im)^\\s*(?:Motion|Key)Event\\b[^\\n]*");
    private static final Pattern EVENT_FIELD = Pattern.compile(
            "(?i)\\b(eventTime|downTime|seq|id|action|displayId|source|keyCode|scanCode|buttonState|rawX|rawY|x|y)=([^,\\s)]+)");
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
    private HandlerThread pollThread;
    private Handler pollHandler;
    private volatile String lastInputSignature = "";
    private volatile long lastActivityElapsedMs = -1;
    private volatile boolean wakeBoosted;
    private volatile int lastDumpBytes;
    private volatile int lastSigLength;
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
        lastDumpBytes = 0;
        lastSigLength = 0;

        if (tryStartEvdevStream()) {
            backend = Backend.EVDEV_STREAM;
        } else {
            startBinderDumpPoller(200L);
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
        stopBinderDumpPoller();
        stopEvdevStream();
        backend = Backend.NONE;
        wakeBoosted = false;
    }

    Backend backend() {
        return backend;
    }

    int lastDumpBytes() {
        return lastDumpBytes;
    }

    int lastSigLength() {
        return lastSigLength;
    }

    boolean highMotionActive() {
        return false;
    }

    void setPowerSavingActive(boolean saving) {
        if (!running) return;
        if (wakeBoosted == saving) return;
        wakeBoosted = saving;
        // Event-driven evdev wakes immediately with zero polling.
        Handler ph = pollHandler;
        if (backend == Backend.BINDER_INPUT_DUMP && ph != null) {
            ph.removeCallbacks(sampleRunnable);
            ph.postDelayed(sampleRunnable, saving ? 150L : 350L);
        }
    }

    private void startBinderDumpPoller(long initialDelayMs) {
        backend = Backend.BINDER_INPUT_DUMP;
        if (pollThread == null) {
            HandlerThread t = new HandlerThread("dex-input-poll");
            t.start();
            pollThread = t;
            pollHandler = new Handler(t.getLooper());
        }
        scheduleSample(initialDelayMs);
    }

    private void stopBinderDumpPoller() {
        Handler ph = pollHandler;
        pollHandler = null;
        if (ph != null) {
            ph.removeCallbacks(sampleRunnable);
        }
        HandlerThread pt = pollThread;
        pollThread = null;
        if (pt != null) {
            pt.quitSafely();
        }
    }

    private void scheduleSample(long delayMs) {
        Handler ph = pollHandler;
        if (!running || ph == null) return;
        ph.removeCallbacks(sampleRunnable);
        ph.postDelayed(sampleRunnable, delayMs);
    }

    private void sampleState() {
        if (!running || backend != Backend.BINDER_INPUT_DUMP) return;
        long now = SystemClock.elapsedRealtime();
        long nextDelay;
        try {
            DumpResult dump = dumpInputFiltered();
            lastDumpBytes = dump.rawBytes;
            String inputDump = dump.filteredText;
            String sig = parseInputCursorSignature(inputDump);
            lastSigLength = sig.length();
            boolean activeHold = isTouchOrButtonActive(inputDump);
            if (activeHold) {
                lastActivityElapsedMs = now;
                if (!sig.isEmpty()) lastInputSignature = sig;
                notifyActivityOnMain("input.hold");
            } else if (!sig.isEmpty()) {
                String prev = lastInputSignature;
                if (!prev.isEmpty() && !sig.equals(prev)) {
                    lastActivityElapsedMs = now;
                    notifyActivityOnMain("input");
                }
                lastInputSignature = sig;
            }

            if (wakeBoosted) {
                nextDelay = 150L;
            } else if (lastActivityElapsedMs > 0) {
                long remaining = activeWindowIdleMs - Math.max(0L, now - lastActivityElapsedMs);
                nextDelay = Math.max(280L, Math.min(600L, remaining));
            } else {
                nextDelay = 450L;
            }
        } catch (Throwable ignored) {
            nextDelay = wakeBoosted ? 200L : 500L;
        }
        scheduleSample(nextDelay);
    }

    private void notifyActivityOnMain(String source) {
        handler.post(() -> {
            if (running) listener.onUserActivity(source);
        });
    }

    private boolean tryStartEvdevStream() {
        List<String> hidNodes = probeReadableHidEvdevNodes();
        if (hidNodes.isEmpty()) return false;
        try {
            var cmd = new ArrayList<String>();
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

    private static List<String> probeReadableHidEvdevNodes() {
        Process probe = null;
        try {
            probe = new ProcessBuilder("/system/bin/getevent", "-p")
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder(8192);
            try (var in = new BufferedReader(new InputStreamReader(probe.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                while (sb.length() < MAX_EVDEV_PROBE_BYTES && (n = in.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                }
            }
            probe.waitFor(800, TimeUnit.MILLISECONDS);
            List<String> candidates = parseHidEvdevNodes(sb.toString());
            List<String> readable = new ArrayList<>();
            for (String path : candidates) {
                File f = new File(path);
                if (f.canRead()) readable.add(path);
            }
            return readable;
        } catch (Exception ignored) {
            return List.of();
        } finally {
            if (probe != null) probe.destroyForcibly();
        }
    }

    static List<String> parseHidEvdevNodes(String geteventP) {
        if (geteventP == null || geteventP.isEmpty()) return List.of();
        var nodes = new ArrayList<String>();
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
                    notifyActivityOnMain("evdev");
                }
            }
        } catch (Exception ignored) {
            // Stream ended or permission denied.
        } finally {
            if (running && backend == Backend.EVDEV_STREAM) {
                handler.post(() -> {
                    if (running && backend == Backend.EVDEV_STREAM) {
                        startBinderDumpPoller(200L);
                    }
                });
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

    static final class DumpResult {
        final String filteredText;
        final int rawBytes;

        DumpResult(String filteredText, int rawBytes) {
            this.filteredText = filteredText;
            this.rawBytes = rawBytes;
        }
    }

    /**
     * Streams the entire IBinder.dump("input") output without truncating at 16 KB,
     * keeping only pointer/queue/event lines so large EventHub descriptors never cut off
     * PointerChoreographer, InputDispatcher, RecentQueue, or TouchStates on Android 14–17.
     */
    private static DumpResult dumpInputFiltered() {
        ParcelFileDescriptor[] pipe = null;
        try {
            IBinder binder = (IBinder) HiddenApi.call(null, "android.os.ServiceManager", "checkService",
                    new Class<?>[]{String.class}, "input");
            if (binder == null) return new DumpResult("", 0);
            pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor readSide = pipe[0];
            ParcelFileDescriptor writeSide = pipe[1];
            final StringBuilder filtered = new StringBuilder(8192);
            final int[] rawCount = {0};
            Thread reader = new Thread(() -> {
                try (var in = new BufferedReader(new InputStreamReader(
                        new ParcelFileDescriptor.AutoCloseInputStream(readSide), StandardCharsets.UTF_8), 8192)) {
                    filterInputDumpStream(in, filtered, rawCount);
                } catch (Exception ignored) {}
            }, "dex-dump-reader");
            reader.setDaemon(true);
            reader.start();
            try {
                binder.dump(writeSide.getFileDescriptor(), new String[0]);
            } finally {
                writeSide.close();
            }
            reader.join(INPUT_DUMP_JOIN_MS);
            return new DumpResult(filtered.toString(), rawCount[0]);
        } catch (Throwable ignored) {
            return new DumpResult("", 0);
        } finally {
            if (pipe != null) {
                try { pipe[0].close(); } catch (Exception ignored) {}
                try { pipe[1].close(); } catch (Exception ignored) {}
            }
        }
    }

    static void filterInputDumpStream(BufferedReader in, StringBuilder out, int[] rawBytesOut) throws Exception {
        String line;
        int keepWindow = 0;
        int raw = 0;
        while (raw < MAX_INPUT_DUMP_RAW_BYTES && (line = in.readLine()) != null) {
            raw += line.length() + 1;
            boolean headerMatch = isInterestingSectionHeader(line);
            if (headerMatch) {
                keepWindow = 14;
            }
            boolean directMatch = headerMatch || isInterestingInputLine(line);
            if (directMatch || keepWindow > 0) {
                if (out.length() + line.length() + 1 <= MAX_FILTERED_DUMP_BYTES) {
                    out.append(line).append('\n');
                }
                if (!headerMatch && keepWindow > 0) {
                    keepWindow--;
                }
            }
        }
        if (rawBytesOut != null && rawBytesOut.length > 0) {
            rawBytesOut[0] = raw;
        }
    }

    private static boolean isInterestingSectionHeader(String line) {
        if (line.isEmpty()) return false;
        return line.contains("PointerChoreographer")
                || line.contains("PointerController")
                || line.contains("Pointer Controller")
                || line.contains("MousePointerControllers")
                || line.contains("TouchpadPointerController")
                || line.contains("CursorController")
                || line.contains("RecentQueue")
                || line.contains("InboundQueue")
                || line.contains("OutboundQueue")
                || line.contains("WaitQueue")
                || line.contains("TouchStates")
                || line.contains("TouchState");
    }

    private static boolean isInterestingInputLine(String line) {
        if (line.isEmpty()) return false;
        return line.contains("Position:")
                || line.contains("Location:")
                || line.contains("PointerPosition")
                || line.contains("mPointerPosition")
                || line.contains("LastEventTime")
                || line.contains("lastEventTime")
                || line.contains("LastKeyTime")
                || line.contains("LastMotionTime")
                || line.contains("LastDownTime")
                || line.contains("lastDownTime")
                || line.contains("MotionEvent")
                || line.contains("KeyEvent")
                || line.contains("ButtonState")
                || line.contains("eventTime=")
                || line.contains("down=true")
                || line.contains("pointers=")
                || (line.contains("displayId=") && line.contains("Pointer"));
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
            String evt = pos.group(2) != null ? pos.group(2)
                    : (pos.group(3) != null ? pos.group(3) : pos.group(4));
            if (evt != null) sig.append(";evt=").append(evt.trim());
        }

        // Capture PointerChoreographer / MousePointerControllers Position lines regardless of header distance.
        boolean inPointerSection = false;
        String currentDisplay = "";
        int standaloneCount = 0;
        for (String line : inputDump.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (POINTER_SECTION_HEADER.matcher(line).find()) {
                inPointerSection = true;
                currentDisplay = "";
                continue;
            }
            if (QUEUE_SECTION_HEADER.matcher(line).find()) {
                inPointerSection = false;
                currentDisplay = "";
                continue;
            }
            if (inPointerSection) {
                if (trimmed.isEmpty()) {
                    continue;
                }
                int dispIdx = trimmed.toLowerCase(Locale.ROOT).indexOf("displayid");
                if (dispIdx >= 0) {
                    currentDisplay = trimmed.replaceAll("[^0-9]", "");
                }
                Matcher sp = STANDALONE_POSITION.matcher(line);
                if (sp.find() && standaloneCount < 8) {
                    String coords = sp.group(1) != null ? sp.group(1) : sp.group(2);
                    if (coords != null) {
                        sig.append(";p");
                        if (!currentDisplay.isEmpty()) sig.append(currentDisplay);
                        sig.append('=').append(coords.trim());
                        standaloneCount++;
                    }
                }
            }
        }

        Matcher evLine = INPUT_EVENT_LINE.matcher(inputDump);
        String latestEv = "";
        while (evLine.find()) {
            String entry = extractStableEventMarker(evLine.group());
            if (!entry.isEmpty()) {
                latestEv = entry;
            }
        }
        if (!latestEv.isEmpty()) {
            sig.append(";last=").append(latestEv.toLowerCase(Locale.ROOT));
        }
        return sig.toString();
    }

    private static String extractStableEventMarker(String eventLine) {
        StringBuilder out = new StringBuilder();
        Matcher f = EVENT_FIELD.matcher(eventLine);
        while (f.find()) {
            String key = f.group(1).toLowerCase(Locale.ROOT);
            String val = f.group(2).trim();
            if (out.length() > 0) out.append(',');
            out.append(key).append('=').append(val);
        }
        return out.toString();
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
