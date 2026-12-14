package dev.dexweb;

import android.annotation.TargetApi;
import android.os.IBinder;
import android.view.Display;

import com.dexadvanced.shizuku.WiredDisplayRecovery;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Set;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@TargetApi(34) // Only used by the Android 14+ DeX Web components.
final class NativeDex implements AutoCloseable {
    static final class WirelessDisplayBusyException extends IllegalStateException { }
    private static final int RTSP_PORT = 7236;
    private static final int MODE_WIRELESS_DEX = 2;
    private static final String CRLF = "\r\n";
    // WFD codec capability masks used by interoperable Samsung 1080p receivers.
    private static final String VIDEO_MODES = "40 00 01 10 0001bdeb 1fffffff 00003fff 10 0000 001f 11 0780 0438";
    private final AtomicInteger sequence = new AtomicInteger(1);
    private final Object rtspWrites = new Object();
    private volatile String playUri;
    private volatile String playSession;
    private long lastIdrRequest;
    private final String receiverName;
    private final String receiverAddress;
    private final InetAddress localhost = InetAddress.getByName("127.0.0.1");
    private final Class<?> displayService = Class.forName("android.hardware.display.IDisplayManager");
    private final Object manager;
    private DatagramSocket rtp;
    private DatagramSocket rtcp;
    private Socket rtsp;
    private volatile boolean played;
    private volatile boolean closed;
    private volatile Exception rtspError;
    private boolean requested;
    private boolean closeStarted;
    private boolean verifiedDisplay;
    private WiredDisplayRecovery.Target wiredForRecovery;

    NativeDex() throws Exception {
        byte[] identity = new byte[5];
        new SecureRandom().nextBytes(identity);
        receiverName = "DeX Web " + HexFormat.of().formatHex(identity);
        receiverAddress = "02:" + HexFormat.ofDelimiter(":").formatHex(identity);
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        IBinder display = (IBinder) serviceManager.getMethod("getService", String.class).invoke(null, "display");
        Class<?> stub = Class.forName("android.hardware.display.IDisplayManager$Stub");
        manager = stub.getMethod("asInterface", IBinder.class).invoke(null, display);
    }

    PlatformDisplays.Info activate(PlatformDisplays displays, Wire.Guard allowed) throws Exception {
        requireIdle();
        Set<Integer> previous = displays.list().stream().map(PlatformDisplays.Info::id).collect(Collectors.toSet());
        try (ServerSocket probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress(localhost, RTSP_PORT));
        }
        if (!allowed.active()) throw new IOException("Đã hủy khởi tạo Wireless DeX.");
        rtp = new DatagramSocket(new InetSocketAddress(localhost, 0));
        rtp.setReceiveBufferSize(1024 * 1024);
        rtp.setSoTimeout(125);
        rtcp = drainUdp();

        Class<?> builderType = Class.forName("android.hardware.display.SemWifiDisplayConfig$Builder");
        Object builder = builderType.getConstructor().newInstance();
        builderType.getMethod("setApConnection", String.class, String.class, String.class, String.class)
                .invoke(builder, localhost.getHostAddress(), Integer.toString(RTSP_PORT), receiverName, receiverAddress);
        builderType.getMethod("setMode", int.class).invoke(builder, MODE_WIRELESS_DEX);
        Object config = builderType.getMethod("build").invoke(builder);
        Class<?> callback = Class.forName("android.hardware.display.IWifiDisplayConnectionCallback");
        Method connect = displayService.getMethod("connectWifiDisplayWithConfig", config.getClass(), callback);
        if (!allowed.active()) throw new IOException("Đã hủy khởi tạo Wireless DeX.");
        requireIdle();
        requested = true;
        connect.invoke(manager, config, null);

        long connectUntil = afterSeconds(7);
        while (rtsp == null && System.nanoTime() < connectUntil && allowed.active()) {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(localhost, RTSP_PORT), 300);
                socket.setSoTimeout(35_000);
                socket.setTcpNoDelay(true);
                rtsp = socket;
            } catch (IOException e) {
                socket.close();
                Thread.sleep(120);
            }
        }
        if (rtsp == null) throw new IOException("Firmware không mở Wireless DeX RTSP trên 127.0.0.1.");
        Thread transport = new Thread(this::negotiate, "dex-wfd-rtsp");
        transport.setDaemon(true);
        transport.start();

        long readyUntil = afterSeconds(16);
        while (System.nanoTime() < readyUntil && allowed.active()) {
            if (rtspError != null) throw new IOException("RTSP Wireless DeX: " + rtspError.getMessage(), rtspError);
            if (played && owns(status())) {
                for (PlatformDisplays.Info candidate : displays.list()) {
                    if (!previous.contains(candidate.id()) && candidate.selectable()
                            && candidate.layerStack() > 0 && candidate.state() == Display.STATE_ON
                            && candidate.name().equals(receiverName)) {
                        verifiedDisplay = true;
                        wiredForRecovery = WiredDisplayRecovery.capture();
                        return candidate;
                    }
                }
            }
            Thread.sleep(100);
        }
        throw new IOException("Chưa tìm thấy display Wireless DeX đúng tên/địa chỉ phiên sau RTSP PLAY=" + played);
    }

    private DatagramSocket drainUdp() throws Exception {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress(localhost, 0));
        Thread worker = new Thread(() -> {
            byte[] buffer = new byte[8192];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                while (!closed) {
                    packet.setLength(buffer.length);
                    socket.receive(packet);
                }
            } catch (IOException ignored) {
                // Closing the session closes the UDP socket.
            }
        }, "dex-wfd-udp");
        worker.setDaemon(true);
        worker.start();
        return socket;
    }

    private record Message(String headline, Map<String, String> headers, String body) {
        String header(String key) { return headers.getOrDefault(key, ""); }
        boolean replyTo(int seq) { return seq > 0 && header("cseq").equals(Integer.toString(seq)); }
        boolean ok() { return headline.startsWith("RTSP/1.0 200 "); }
    }

    private void negotiate() {
        int setup = 0, play = 0;
        boolean sentOptions = false;
        String presentation = "rtsp://127.0.0.1/wfd1.0/streamid=0";
        try {
            DataInputStream input = new DataInputStream(new BufferedInputStream(rtsp.getInputStream()));
            OutputStream output = rtsp.getOutputStream();
            while (!closed) {
                Message msg = read(input);
                String cseq = msg.header("cseq");
                if (!cseq.matches("[0-9]{1,10}")) throw new IOException("CSeq RTSP invalid.");
                if (msg.headline.startsWith("OPTIONS ")) {
                    reply(output, cseq, "Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER" + CRLF, "");
                    if (!sentOptions) {
                        send(output, "OPTIONS * RTSP/1.0" + CRLF + "CSeq: " + sequence.getAndIncrement() + CRLF
                                + "Require: org.wfa.wfd1.0" + CRLF + CRLF);
                        sentOptions = true;
                    }
                } else if (msg.headline.startsWith("GET_PARAMETER ")) {
                    String capabilities = msg.body.contains("wfd_video_formats") ? String.join(CRLF,
                            "wfd_client_rtp_ports: RTP/AVP/UDP;unicast " + rtp.getLocalPort() + " 0 mode=play",
                            "wfd_audio_codecs: LPCM 00000003 00, AAC 0000000f 00", "wfd_video_formats: " + VIDEO_MODES,
                            "wfd_content_protection: none", "wfd_uibc_capability: none", "") : "";
                    reply(output, cseq, "", capabilities);
                } else if (msg.headline.startsWith("SET_PARAMETER ")) {
                    boolean start = false;
                    for (String line : msg.body.split("\\r?\\n")) {
                        if (line.startsWith("wfd_presentation_URL:")) {
                            String value = line.substring("wfd_presentation_URL:".length()).strip().split("\\s+", 2)[0];
                            if (!value.matches("rtsp://127\\.0\\.0\\.1(?::7236)?/[a-zA-Z0-9_./=~-]+")) {
                                throw new IOException("Wireless DeX trả về URI ngoài loopback hoặc sai định dạng.");
                            }
                            presentation = value;
                        }
                        if (line.strip().equals("wfd_trigger_method: SETUP")) start = true;
                    }
                    reply(output, cseq, "", "");
                    if (start && setup == 0) {
                        setup = sequence.getAndIncrement();
                        send(output, "SETUP " + presentation + " RTSP/1.0" + CRLF + "CSeq: " + setup + CRLF
                                + "Transport: RTP/AVP/UDP;unicast;client_port=" + rtp.getLocalPort() + "-"
                                + rtcp.getLocalPort() + CRLF + CRLF);
                    }
                } else if (msg.replyTo(setup)) {
                    String session = msg.header("session").split(";", 2)[0].strip();
                    if (!msg.ok() || !session.matches("[a-zA-Z0-9._-]{1,128}")) throw new IOException("SETUP Wireless DeX bị từ chối.");
                    play = sequence.getAndIncrement();
                    playUri = presentation;
                    playSession = session;
                    send(output, "PLAY " + presentation + " RTSP/1.0" + CRLF + "CSeq: " + play + CRLF
                            + "Session: " + session + CRLF + CRLF);
                } else if (msg.replyTo(play)) {
                    if (!msg.ok()) throw new IOException("PLAY Wireless DeX bị từ chối.");
                    played = true;
                } else if (msg.headline.startsWith("TEARDOWN ")) {
                    reply(output, cseq, "", "");
                    throw new EOFException("Samsung đã kết thúc Wireless DeX.");
                }
            }
        } catch (Exception e) {
            if (!closed) rtspError = e;
        }
    }

    private static Message read(DataInputStream in) throws Exception {
        String headline = line(in);
        Map<String, String> headers = new HashMap<>();
        for (int count = 0; count < 48; count++) {
            String header = line(in);
            if (header.isEmpty()) {
                String declared = headers.getOrDefault("content-length", "0");
                if (!declared.matches("[0-9]{1,5}")) throw new IOException("Content-Length RTSP invalid.");
                int length = Integer.parseInt(declared);
                if (length > 8192) throw new IOException("RTSP body too large.");
                byte[] body = new byte[length];
                in.readFully(body);
                return new Message(headline, headers, new String(body, StandardCharsets.US_ASCII));
            }
            int split = header.indexOf(':');
            if (split <= 0 || headers.putIfAbsent(header.substring(0, split).toLowerCase(Locale.ROOT),
                    header.substring(split + 1).strip()) != null) throw new IOException("RTSP header invalid.");
        }
        throw new IOException("Too many RTSP headers.");
    }

    private static String line(DataInputStream in) throws Exception {
        StringBuilder result = new StringBuilder();
        while (result.length() < 2048) {
            int ch = in.readUnsignedByte();
            if (ch == '\r' && in.readUnsignedByte() == '\n') return result.toString();
            if (ch < 32 || ch >= 127) throw new IOException("Invalid RTSP line.");
            result.append((char) ch);
        }
        throw new IOException("RTSP line too long.");
    }

    private void reply(OutputStream out, String cseq, String headers, String body) throws IOException {
        String content = body.isEmpty() ? "" : "Content-Type: text/parameters" + CRLF
                + "Content-Length: " + body.length() + CRLF;
        send(out, "RTSP/1.0 200 OK" + CRLF + "CSeq: " + cseq + CRLF + headers + content + CRLF + body);
    }

    private void send(OutputStream out, String value) throws IOException {
        synchronized (rtspWrites) {
            out.write(value.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    void requestKeyframe() throws IOException {
        synchronized (rtspWrites) {
            long now = System.nanoTime();
            if (!played || closed || now - lastIdrRequest < 1_000_000_000L) return;
            lastIdrRequest = now;
            String body = "wfd_idr_request" + CRLF;
            send(rtsp.getOutputStream(), "SET_PARAMETER " + playUri + " RTSP/1.0" + CRLF
                    + "CSeq: " + sequence.getAndIncrement() + CRLF + "Session: " + playSession + CRLF
                    + "Content-Type: text/parameters" + CRLF + "Content-Length: " + body.length()
                    + CRLF + CRLF + body);
        }
    }

    void drain(DataOutputStream out, int width, int height, int fps, Wire.Guard guard) throws Exception {
        VideoStream video = new VideoStream(out, width, height, fps, guard);
        RtpAvc demux = new RtpAvc(video::sample);
        byte[] buffer = new byte[8192];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        long start = System.nanoTime(), lastStats = start;
        long packets = 0, transportPackets = 0, transportBytes = 0;
        long reportBytes = 0, reportFrames = 0, lastCheck = 0, lastFrame = 0;
        requestKeyframe();
        while (!closed) {
            long now = System.nanoTime();
            if (now - lastCheck >= 40_000_000L) {
                if (!guard.active()) return;
                lastCheck = now;
            }
            if (lastFrame == 0 && now - start >= 15_000_000_000L
                    || lastFrame != 0 && now - lastFrame >= 20_000_000_000L) {
                throw new IOException("Wireless DeX không có thêm khung H.264: UDP=" + packets
                        + ", RTP/TS=" + transportPackets + ", video PID=" + demux.videoPid()
                        + ", access unit=" + video.units + ", IDR=" + video.keyframes);
            }
            try {
                packet.setLength(buffer.length);
                rtp.receive(packet);
                packets++;
                long framesBefore = video.frames;
                if (demux.receive(buffer, packet.getLength())) {
                    transportPackets++;
                    transportBytes += packet.getLength();
                }
                if (framesBefore != video.frames) lastFrame = System.nanoTime();
            } catch (SocketTimeoutException ignored) {
                // Recheck display, lock state, and stream timeout while waiting.
            }
            now = System.nanoTime();
            if (now - lastStats >= 2_000_000_000L) {
                if (!guard.active()) return;
                double elapsed = (now - lastStats) / 1_000_000_000.0;
                String metrics = String.format(Locale.ROOT,
                        "%.1f FPS · %.2f Mbps RTP · UDP=%d · TS=%d · PID=%d · mất %d gói RTP",
                        (video.frames - reportFrames) / elapsed, (transportBytes - reportBytes) * 8 / elapsed / 1_000_000,
                        packets, transportPackets, demux.videoPid(), demux.missed());
                Wire.send(out, Wire.STATS, metrics.getBytes(StandardCharsets.UTF_8));
                reportBytes = transportBytes;
                reportFrames = video.frames;
                lastStats = now;
                if (video.waitingForKey || now - lastFrame >= 3_000_000_000L) requestKeyframe();
            }
        }
    }

    private static final class VideoStream {
        private final AvcMp4 mux;
        private final DataOutputStream output;
        private final Wire.Guard guard;
        private boolean waitingForKey = true;
        private long frames;
        private long units;
        private long keyframes;

        VideoStream(DataOutputStream output, int width, int height, int fps, Wire.Guard guard) {
            this.output = output;
            this.guard = guard;
            mux = new AvcMp4(width, height, fps);
        }

        void sample(byte[] data, long pts, boolean afterLoss) throws Exception {
            units++;
            var nals = AvcMp4.nalUnits(data);
            for (byte[] nal : nals) mux.parameter(nal);
            boolean key = nals.stream().anyMatch(nal -> (nal[0] & 31) == 5);
            if (key) keyframes++;
            if (afterLoss) waitingForKey = true;
            if ((waitingForKey && !key) || !guard.active()) return;
            if (!key && nals.stream().noneMatch(nal -> (nal[0] & 31) == 1)) return;
            byte[] sample = mux.sample(nals, key, pts);
            byte[] init = mux.takeInit();
            if (init != null) {
                Wire.send(output, Wire.CONFIG, mux.codec().getBytes(StandardCharsets.US_ASCII));
                Wire.send(output, Wire.CONFIG, init);
            }
            if (sample != null) {
                waitingForKey = false;
                frames++;
                Wire.send(output, key ? Wire.KEYFRAME : Wire.VIDEO, sample);
            }
        }
    }

    private Object status() throws Exception {
        Object status = displayService.getMethod("getWifiDisplayStatus").invoke(manager);
        if (status == null) throw new IllegalStateException("Firmware không trả về WifiDisplayStatus.");
        return status;
    }

    private void requireIdle() throws Exception {
        if (isWirelessDisplayBusy(status())) throw new WirelessDisplayBusyException();
    }

    static boolean isWirelessDisplayBusy(Object status) throws Exception {
        if (status == null) throw new IllegalStateException("WifiDisplayStatus unavailable");
        return (int) status.getClass().getMethod("getActiveDisplayState").invoke(status) != 0
                || status.getClass().getMethod("getActiveDisplay").invoke(status) != null;
    }

    private boolean owns(Object status) throws Exception {
        Object peer = status.getClass().getMethod("getActiveDisplay").invoke(status);
        return peer != null && receiverAddress.equalsIgnoreCase(
                (String) peer.getClass().getMethod("getDeviceAddress").invoke(peer));
    }

    void checkActive() throws IOException {
        if (rtspError != null) throw new IOException("RTSP Wireless DeX: " + rtspError.getMessage());
    }

    private static long afterSeconds(int seconds) {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    @Override public synchronized void close() throws Exception {
        if (closeStarted) return;
        closeStarted = true;
        var wired = verifiedDisplay ? WiredDisplayRecovery.capture() : null;
        boolean ended = false;
        try {
            if (requested) {
                Object status = status();
                if (owns(status)) {
                    displayService.getMethod("disconnectWifiDisplay").invoke(manager);
                    ended = true;
                } else {
                    ended = !isWirelessDisplayBusy(status);
                }
            }
        } finally {
            closed = true;
            if (rtp != null) rtp.close();
            if (rtcp != null) rtcp.close();
            if (rtsp != null) rtsp.close();
            if (verifiedDisplay && ended) {
                WiredDisplayRecovery.afterWirelessEnds(wired != null ? wired : wiredForRecovery,
                        message -> android.util.Log.i("DeXWeb", message));
            }
        }
    }
}
