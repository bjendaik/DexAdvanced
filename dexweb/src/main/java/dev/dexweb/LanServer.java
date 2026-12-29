package dev.dexweb;

import android.annotation.TargetApi;
import android.content.SharedPreferences;
import android.content.Context;
import android.os.Bundle;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

@TargetApi(34) // Only used by the Android 14+ DeX Web components.
final class LanServer implements AutoCloseable {
    interface Desktop {
        boolean canShare();
        boolean canAuthorize();
        void controllerChanged(boolean connected);
        void filesChanged();
        void input(Bundle event);
        void releaseInput();
        void keyframe();
        String descriptor();
        VirtualResolution virtualResolution();
        boolean resizingVirtual();
        boolean resizeVirtual(VirtualResolution size);
    }

    record Request(String code, String address, long deadline) {}
    record Device(String id, String address) {}
    private record Permission(String token, Device device, boolean remembered) {}
    private record Message(int opcode, byte[] data, boolean clockReply) {
        Message(int opcode, byte[] data) { this(opcode, data, false); }
    }
    private static final int MAX_TEXT = 2048;
    private static final int MAX_QUEUE_BYTES = 8 * 1024 * 1024;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final Map<String, String> ASSETS = Map.of("/", "index.html", "/style.css", "style.css",
            "/screen.js", "screen.js", "/files.js", "files.js", "/locale.js", "locale.js");
    private static final Map<String, String> TYPES = Map.of("/", "text/html; charset=utf-8", "/style.css", "text/css; charset=utf-8",
            "/screen.js", "text/javascript; charset=utf-8", "/files.js", "text/javascript; charset=utf-8",
            "/locale.js", "text/javascript; charset=utf-8");

    private final Context context;
    private final NetworkChoice network;
    private final Desktop desktop;
    private final SharedPreferences preferences;
    private final String trustedKey;
    private final FileTransfers files;
    private volatile String fileStatus = "";
    private final Map<String, byte[]> assets = new HashMap<>();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Set<Peer> peers = ConcurrentHashMap.newKeySet();
    private final Semaphore connections = new Semaphore(16);
    private final ServerSocket listener = new ServerSocket();
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Permission> allowed = new HashMap<>();
    private Peer controller;
    private long uncontrolledSince = now();
    private Peer waiting;
    private Request pending;
    private long nextPair;
    private volatile boolean closed;
    private String codec;
    private byte[] init;
    private volatile boolean captureFailed;
    private volatile boolean directAccess;
    private final Set<String> revokedAddresses = new HashSet<>();
    private final Set<String> revokedFromDirectAccess = new HashSet<>();

    LanServer(NetworkChoice network, Context context, Desktop desktop, boolean directAccess,
              FileTransfers.Storage storage, SharedPreferences preferences) throws IOException {
        this.network = network;
        this.context = context;
        this.desktop = desktop;
        this.preferences = preferences;
        trustedKey = "paired_browsers/" + network.authority();
        restorePermissions();
        this.directAccess = directAccess;
        files = new FileTransfers(storage);
        try {
            for (var asset : ASSETS.entrySet()) {
                try (var stream = context.getAssets().open("dexweb/" + asset.getValue())) { assets.put(asset.getKey(), stream.readAllBytes()); }
            }
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(network.address(), NetworkChoice.PORT), 16);
        } catch (IOException e) {
            listener.close();
            throw e;
        }
        new Thread(this::accept, "dex-web-http").start();
    }

    private byte[] asset(String path) {
        byte[] data = assets.get(path);
        if ("/".equals(path) && !"vi".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage())) {
            return new String(data, StandardCharsets.UTF_8).replace("<html lang=\"vi\">", "<html lang=\"en\">")
                    .getBytes(StandardCharsets.UTF_8);
        }
        return data;
    }

    private void accept() {
        while (!closed) {
            try {
                Socket socket = listener.accept();
                if (!network.accepts(socket.getInetAddress()) || !connections.tryAcquire()) {
                    socket.close();
                    continue;
                }
                sockets.add(socket);
                if (closed) {
                    sockets.remove(socket);
                    connections.release();
                    socket.close();
                    return;
                }
                new Thread(() -> serve(socket), "dex-web-peer").start();
            } catch (IOException e) {
                if (!closed) Journal.add("HTTP accept: " + e.getMessage());
                return;
            }
        }
    }

    private void serve(Socket socket) {
        Peer peer = null;
        try (socket) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            String[] request = readLine(input, 1024, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)).split(" ");
            if (request.length != 3 || !request[2].equals("HTTP/1.1")) {
                http(output, "400 Bad Request", null, null);
                return;
            }
            Map<String, String> headers = headers(input);
            if (!network.authority().equals(headers.get("host")) || headers.containsKey("transfer-encoding")) {
                http(output, "403 Forbidden", null, null);
                return;
            }
            String path = request[1];
            if (path.startsWith("/files/")) {
                serveFile(socket, input, output, request[0], path, headers);
                return;
            }
            if (!request[0].equals("GET") || !noBody(headers)) {
                http(output, "400 Bad Request", null, null);
                return;
            }
            if (path.equals("/control")) {
                String key = headers.get("sec-websocket-key");
                if (!origin().equals(headers.get("origin"))
                        || !"websocket".equalsIgnoreCase(headers.get("upgrade"))
                        || !hasToken(headers.get("connection"), "upgrade")
                        || !"13".equals(headers.get("sec-websocket-version")) || !validKey(key)) {
                    http(output, "403 Forbidden", null, null);
                    return;
                }
                byte[] digest = MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
                output.writeBytes("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + Base64.encodeToString(digest, Base64.NO_WRAP) + "\r\n\r\n");
                output.flush();
                socket.setSoTimeout(15_000);
                peer = new Peer(socket, input, output);
                peers.add(peer);
                peer.run();
            } else if (assets.containsKey(path)) {
                http(output, "200 OK", TYPES.get(path), asset(path));
            } else {
                http(output, "404 Not Found", null, null);
            }
        } catch (Exception ignored) {
            // Invalid, closed, and timed-out client connections share the same teardown.
        } finally {
            if (peer != null) { peers.remove(peer); disconnect(peer); }
            sockets.remove(socket);
            connections.release();
        }
    }

    private String origin() { return "http://" + network.authority(); }

    private static boolean noBody(Map<String, String> headers) {
        return headers.getOrDefault("content-length", "0").equals("0");
    }

    private void serveFile(Socket socket, DataInputStream input, DataOutputStream output, String method,
                           String path, Map<String, String> headers) throws IOException {
        boolean post = "POST".equals(method);
        boolean upload = path.matches("/files/upload/[A-Za-z0-9_-]{22}");
        boolean download = path.matches("/files/download/[A-Za-z0-9_-]{22}");
        boolean session = path.equals("/files/session");
        if (!(post && (upload || session) || "GET".equals(method) && download)) {
            http(output, "404 Not Found", null, null);
            return;
        }
        if ((post && !origin().equals(headers.get("origin"))) || (!upload && !noBody(headers))) {
            http(output, "403 Forbidden", null, null);
            return;
        }
        String credential = post ? bearer(headers.get("authorization")) : fileCookie(headers.get("cookie"));
        Peer peer = authorizeFile(socket, credential, upload);
        if (peer == null) {
            http(output, "403 Forbidden", null, null);
            return;
        }
        try {
            if (session) {
                output.writeBytes("HTTP/1.1 204 No Content\r\nConnection: close\r\nCache-Control: no-store\r\n"
                        + "Set-Cookie: dexfile=" + peer.permission.token + "; Path=/files; HttpOnly; SameSite=Strict\r\n\r\n");
                output.flush();
                return;
            }
            socket.setSoTimeout(15_000);
            String id = path.substring(path.lastIndexOf('/') + 1);
            if (upload) receiveFile(peer, id, headers.get("content-length"), input, output);
            else downloadFile(peer, id, output);
        } finally {
            peer.fileSockets.remove(socket);
        }
    }

    private static String bearer(String header) {
        return header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
    }

    private static String fileCookie(String header) {
        if (header != null) for (String entry : header.split(";")) {
            String value = entry.strip();
            if (value.startsWith("dexfile=")) return value.substring("dexfile=".length());
        }
        return "";
    }

    private synchronized Peer authorizeFile(Socket socket, String token, boolean upload) {
        Peer peer = controller;
        if (!(upload ? canUpload(peer) : fileActive(peer)) || !peer.address.equals(socket.getInetAddress().getHostAddress())
                || !MessageDigest.isEqual(peer.permission.token.getBytes(StandardCharsets.US_ASCII),
                        token.getBytes(StandardCharsets.US_ASCII))) return null;
        peer.fileSockets.add(socket);
        return peer;
    }

    private synchronized boolean fileActive(Peer peer) {
        return DirectAccessPolicy.canTransferFiles(validFilePeer(peer), desktop.canAuthorize(), directAccess);
    }

    private synchronized boolean canUpload(Peer peer) {
        return DirectAccessPolicy.canReceiveUpload(
                validFilePeer(peer), desktop.canAuthorize(), directAccess, autoReceiveFiles());
    }

    private boolean validFilePeer(Peer peer) {
        return peer != null && controller == peer && !peer.socket.isClosed()
                && allowed.containsKey(peer.permission.device.id) && !closed && !captureFailed && desktop.canShare();
    }

    private boolean autoReceiveFiles() {
        return preferences.getBoolean(DexWeb.AUTO_RECEIVE_FILES, false);
    }

    private void receiveFile(Peer peer, String id, String length, InputStream input, DataOutputStream output) throws IOException {
        if (length == null || !length.matches("[0-9]{1,9}")) {
            http(output, "411 Length Required", null, null);
            return;
        }
        FileTransfers.Offer offer = files.claimUpload(peer.permission.device.id, id, Long.parseLong(length));
        if (offer == null) {
            http(output, "409 Conflict", null, null);
            return;
        }
        fileStatus = context.getString(R.string.web_receive_in_progress, offer.name());
        desktop.filesChanged();
        InputStream meteredInput = new FilterInputStream(input) {
            @Override public int read() throws IOException {
                int value = in.read();
                if (value >= 0) peer.uploadBytes.incrementAndGet();
                return value;
            }

            @Override public int read(byte[] bytes, int offset, int size) throws IOException {
                int count = in.read(bytes, offset, size);
                if (count > 0) peer.uploadBytes.addAndGet(count);
                return count;
            }
        };
        try {
            files.storage.save(offer.name(), offer.size(), meteredInput, () -> canUpload(peer) && files.uploadActive(offer));
        } catch (IOException | RuntimeException error) {
            fileStatus = context.getString(R.string.web_receive_failed, offer.name());
            desktop.filesChanged();
            Journal.add("Nhận file: " + error.getMessage());
            http(output, "500 Internal Server Error", null, null);
            return;
        } finally {
            files.finishUpload(offer);
        }
        fileStatus = context.getString(R.string.web_saved_file, offer.name());
        desktop.filesChanged();
        http(output, "200 OK", null, null);
    }

    private void downloadFile(Peer peer, String id, DataOutputStream output) throws IOException {
        FileTransfers.Download transfer = files.claimDownload(peer.permission.device.id, id);
        if (transfer == null) {
            http(output, "404 Not Found", null, null);
            return;
        }
        FileTransfers.Offer offer = transfer.offer();
        boolean complete = false;
        try (InputStream input = Files.newInputStream(transfer.file())) {
            String name = URLEncoder.encode(offer.name(), StandardCharsets.UTF_8).replace("+", "%20");
            output.writeBytes("HTTP/1.1 200 OK\r\nConnection: close\r\nCache-Control: no-store\r\n"
                    + "Content-Type: application/octet-stream\r\nX-Content-Type-Options: nosniff\r\n"
                    + "Content-Disposition: attachment; filename*=UTF-8''" + name + "\r\n"
                    + "Content-Length: " + offer.size() + "\r\n\r\n");
            var meteredOutput = new FilterOutputStream(output) {
                @Override public void write(int value) throws IOException {
                    out.write(value);
                    peer.downloadBytes.incrementAndGet();
                }

                @Override public void write(byte[] bytes, int offset, int count) throws IOException {
                    out.write(bytes, offset, count);
                    peer.downloadBytes.addAndGet(count);
                }
            };
            FileTransfers.copy(input, meteredOutput, offer.size(), () -> fileActive(peer) && files.outgoingActive(offer));
            output.flush();
            complete = true;
        } finally {
            files.finishDownload(offer, complete);
            if (complete) peer.file("file-download-complete", offer);
        }
    }

    FileTransfers.Offer incomingFile() { return files.incoming(); }

    String fileStatus() { return fileStatus; }

    synchronized boolean hasFilePeer() { return fileActive(controller); }

    synchronized boolean answerFile(String id, boolean accept) {
        if (!canUpload(controller)) return false;
        FileTransfers.Offer offer = files.respond(id, accept);
        if (offer == null || !controller.permission.device.id.equals(offer.owner())) return false;
        controller.file(accept ? "file-upload-approved" : "file-upload-rejected", offer);
        fileStatus = context.getString(accept ? R.string.web_chrome_can_send : R.string.web_file_declined);
        desktop.filesChanged();
        return true;
    }

    synchronized void approvePendingUpload() {
        FileTransfers.Offer offer = files.incoming();
        if (autoReceiveFiles() && offer != null) answerFile(offer.id(), true);
    }

    void offerFile(String name, InputStream input) throws IOException {
        Peer peer;
        FileTransfers.Offer offer;
        synchronized (this) {
            peer = controller;
            if (!fileActive(peer)) throw new IOException("Chrome chưa kết nối.");
            offer = files.reserveDownload(randomId(16), peer.permission.device.id, name);
        }
        if (offer == null) throw new IOException("Đang có file chờ tải xuống.");
        Path temp = null;
        try {
            BooleanSupplier active = () -> fileActive(peer) && files.outgoingActive(offer);
            temp = files.storage.stage(input, active);
            long size = Files.size(temp);
            synchronized (this) {
                if (!fileActive(peer)) throw new IOException("Chrome đã ngắt kết nối.");
                FileTransfers.Offer ready = files.stageDownload(offer, temp, size);
                if (ready == null) throw new IOException("Lượt gửi đã bị hủy.");
                temp = null;
                peer.file("file-download-offer", ready);
            }
        } catch (IOException | RuntimeException error) {
            files.cancelDownload(offer.owner(), offer.id());
            throw error;
        } finally {
            FileTransfers.delete(temp);
        }
    }

    private static void http(DataOutputStream out, String status, String type, byte[] body) throws IOException {
        out.writeBytes("HTTP/1.1 " + status + "\r\nConnection: close\r\nCache-Control: no-store\r\n"
                + "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n"
                + "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; "
                + "media-src blob:; connect-src 'self' ws:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n");
        if (type != null) out.writeBytes("Content-Type: " + type + "\r\n");
        out.writeBytes("Content-Length: " + (body == null ? 0 : body.length) + "\r\n\r\n");
        if (body != null) out.write(body);
        out.flush();
    }

    private static Map<String, String> headers(DataInputStream in) throws IOException {
        Map<String, String> result = new HashMap<>();
        int remaining = 12_288;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (remaining > 0) {
            String line = readLine(in, Math.min(remaining, 4096), deadline);
            if (line.isEmpty()) return result;
            remaining -= line.length() + 2;
            int colon = line.indexOf(':');
            if (colon <= 0) throw new IOException("Header");
            String key = line.substring(0, colon).toLowerCase(Locale.ROOT);
            if (!key.matches("[a-z0-9-]+") || result.putIfAbsent(key, line.substring(colon + 1).strip()) != null) {
                throw new IOException("Invalid header");
            }
        }
        throw new IOException("Header size");
    }

    private static String readLine(DataInputStream in, int limit, long deadline) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (bytes.size() < limit && System.nanoTime() < deadline) {
            int value = in.readUnsignedByte();
            if (value == '\r' && in.readUnsignedByte() == '\n') return bytes.toString(StandardCharsets.US_ASCII);
            if (value < 32 || value >= 127) throw new IOException("Invalid HTTP line");
            bytes.write(value);
        }
        throw new IOException("HTTP line size or deadline");
    }

    private static boolean hasToken(String list, String token) {
        if (list == null) return false;
        for (String entry : list.split(",")) if (entry.strip().equalsIgnoreCase(token)) return true;
        return false;
    }

    private static boolean validKey(String key) {
        try { return key != null && key.length() == 24 && Base64.decode(key, Base64.DEFAULT).length == 16; }
        catch (IllegalArgumentException e) { return false; }
    }

    synchronized Request pending() {
        expire();
        return pending;
    }

    synchronized List<Device> devices() {
        return allowed.values().stream().map(Permission::device).toList();
    }

    synchronized boolean approve(String code) {
        expire();
        if (closed || pending == null || !pending.code.equals(code) || !desktop.canAuthorize() || controller != null) return false;
        if (allowed.size() >= 8) return false;
        Peer approved = waiting;
        waiting = null;
        pending = null;
        return authorize(approved, true);
    }

    private boolean authorize(Peer peer, boolean remember) {
        if (!desktop.canAuthorize() || allowed.size() >= 8) return false;
        Device device = new Device(randomId(6), peer.address);
        Permission permission = new Permission(randomId(32), device, remember);
        allowed.put(device.id, permission);
        if (!attach(peer, permission)) {
            allowed.remove(device.id);
            return false;
        }
        if (remember) savePermissions();
        Journal.add("Đã ghép nối trình duyệt " + device.id + " tại " + device.address);
        return true;
    }

    boolean directAccessEnabled() { return directAccess; }

    synchronized boolean hasController() { return controller != null; }

    synchronized void setDirectAccess(boolean enabled) {
        if (this.directAccess == enabled) return;
        this.directAccess = enabled;
        if (!enabled) {
            String activeId = controller != null && controller.permission != null
                    ? controller.permission.device.id : null;
            allowed.values().removeIf(permission -> !permission.remembered
                    && !permission.device.id.equals(activeId));
            if (controller == null) uncontrolledSince = now();
        }
        Journal.add(enabled ? "Đã bật Kết nối ngay trong phiên." : "Đã tắt Kết nối ngay trong phiên.");
    }

    String accessUrl() { return network.url(); }

    private void restorePermissions() {
        for (String entry : preferences.getStringSet(trustedKey, Set.of())) {
            String[] parts = entry.split(" ", -1);
            if (parts.length != 3 || !parts[0].matches("[A-Za-z0-9_-]{8}")
                    || !parts[1].matches("[0-9.]+") || !parts[2].matches("[A-Za-z0-9_-]{43}")) continue;
            if (allowed.size() >= 8) break;
            Device device = new Device(parts[0], parts[1]);
            allowed.put(device.id, new Permission(parts[2], device, true));
        }
    }

    private void savePermissions() {
        Set<String> remembered = new HashSet<>();
        for (Permission permission : allowed.values()) {
            if (!permission.remembered) continue;
            remembered.add(permission.device.id + " " + permission.device.address + " " + permission.token);
        }
        preferences.edit().putStringSet(trustedKey, remembered).apply();
    }

    synchronized void deny(String code) {
        if (pending != null && pending.code.equals(code)) {
            waiting.close();
            waiting = null;
            pending = null;
        }
    }

    synchronized void revoke(String id) {
        Permission permission = allowed.remove(id);
        if (permission != null) {
            revokedFromDirectAccess.add(permission.device.address);
            if (directAccess) {
                revokedAddresses.add(permission.device.address);
                allowed.values().removeIf(other -> other.device.address.equals(permission.device.address));
            }
            if (controller != null && !allowed.containsKey(controller.permission.device.id)) controller.close();
            savePermissions();
            Journal.add("Đã thu hồi trình duyệt " + id);
        }
    }

    private void expire() {
        if (pending != null && now() >= pending.deadline) {
            waiting.close();
            waiting = null;
            pending = null;
        }
    }

    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    private String randomId(int bytes) {
        byte[] entropy = new byte[bytes];
        random.nextBytes(entropy);
        return Base64.encodeToString(entropy, Base64.NO_WRAP | Base64.NO_PADDING | Base64.URL_SAFE);
    }

    private boolean attach(Peer peer, Permission permission) {
        if (captureFailed || init == null || controller != null || peer.socket.isClosed() || closed || !desktop.canShare()) return false;
        controller = peer;
        peer.permission = permission;
        peer.text("ready", permission.token, desktop.descriptor());
        peer.reportTraffic(0, 0);
        sendVirtualState(peer, "");
        if (init != null) sendConfig(peer);
        desktop.keyframe();
        desktop.controllerChanged(true);
        return true;
    }

    private synchronized void onText(Peer peer, JSONObject json) {
        if (closed) return;
        expire();
        files.expire();
        String type = json.optString("type");
        if (type.equals("ping")) {
            if (peer == controller && !captureFailed && desktop.canShare()) {
                peer.reportTraffic(json.optInt("pingId", 0), System.nanoTime() / 1000L);
            }
            else peer.text("pong", "", "");
            return;
        }
        if (!desktop.canShare()) {
            peer.close();
            return;
        }
        if (captureFailed) {
            peer.text("capture-failed", "", "");
            return;
        }
        if (init == null) {
            peer.text("starting", "", "");
            return;
        }
        if (peer != controller) {
            if (type.equals("hello") && peer != waiting) {
                peer.timedFrames = json.optBoolean("timedVideo");
                if (controller != null) {
                    peer.text("error", context.getString(R.string.web_browser_busy), "");
                    return;
                }
                if (revokedAddresses.contains(peer.address)) {
                    peer.text("error", context.getString(R.string.web_browser_revoked), "");
                    return;
                }
                byte[] credential = json.optString("token").getBytes(StandardCharsets.US_ASCII);
                for (Permission permission : allowed.values()) {
                    if (permission.device.address.equals(peer.address)
                            && MessageDigest.isEqual(permission.token.getBytes(StandardCharsets.US_ASCII), credential)) {
                        if (!DirectAccessPolicy.canAttachAuthorized(desktop.canAuthorize(), directAccess)) {
                            peer.text("error", context.getString(R.string.web_unlock_required), "");
                            return;
                        }
                        if (attach(peer, permission)) return;
                    }
                }
                if (!directAccess) {
                    peer.text("pair-required", "", "");
                } else if (revokedFromDirectAccess.contains(peer.address)) {
                    peer.text("error", context.getString(R.string.web_browser_revoked), "");
                } else if (!DirectAccessPolicy.canAuthorizeNewBrowser(desktop.canAuthorize(), directAccess, false)) {
                    peer.text("error", context.getString(R.string.web_unlock_required), "");
                } else if (!authorize(peer, false)) {
                    peer.text("error", context.getString(R.string.web_session_unavailable), "");
                }
                return;
            }
            if (!directAccess && type.equals("pair") && peer != waiting) {
                if (controller != null || waiting != null || now() < nextPair || allowed.size() >= 8) {
                    peer.text("error", context.getString(R.string.web_device_limit), "");
                    return;
                }
                nextPair = now() + 3000;
                String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
                waiting = peer;
                pending = new Request(code, peer.address, now() + 60_000);
                peer.text("pair-code", code, "");
            }
            return;
        }
        if (!allowed.containsKey(peer.permission.device.id)) {
            peer.close();
            return;
        }
        if (type.equals("resize-virtual")) {
            if (desktop.virtualResolution() == null) return;
            VirtualResolution choice;
            try {
                choice = VirtualResolution.requireSupported(json.optInt("width"), json.optInt("height"));
            } catch (IllegalArgumentException invalid) {
                sendVirtualState(peer, context.getString(R.string.web_resize_unavailable));
                return;
            }
            boolean accepted = desktop.resizeVirtual(choice);
            sendVirtualState(peer, accepted ? "" : context.getString(R.string.web_resize_unavailable));
            return;
        }
        String owner = peer.permission.device.id;
        if (type.equals("file-upload-offer")) {
            int request = json.optInt("request", 0);
            if (!canUpload(peer)) {
                peer.text("file-error", "Mở khóa điện thoại hoặc bật Tự động nhận tệp.", Integer.toString(request));
                return;
            }
            var offer = files.addIncoming(randomId(16), owner, json.optString("name"), json.optLong("size", -1));
            if (offer == null) {
                peer.text("file-error", "Mỗi lượt nhận một file, tối đa 256 MB.", Integer.toString(request));
            } else {
                fileStatus = "";
                peer.file("file-upload-pending", offer, request);
                if (autoReceiveFiles()) answerFile(offer.id(), true);
                else desktop.filesChanged();
            }
            return;
        }
        if (type.equals("file-upload-cancel")) {
            files.cancelUpload(owner, json.optString("id"));
            desktop.filesChanged();
            return;
        }
        if (type.equals("file-download-decline")) {
            files.cancelDownload(owner, json.optString("id"));
            return;
        }
        if ("release".equals(type)) {
            desktop.releaseInput();
            return;
        }
        if (!Set.of("kd", "ku", "move", "down", "up", "scroll").contains(type)) return;
        Bundle event = new Bundle();
        event.putString("type", type);
        event.putString("code", json.optString("code"));
        event.putInt("button", json.optInt("button", -1));
        event.putFloat("x", (float) json.optDouble("x"));
        event.putFloat("y", (float) json.optDouble("y"));
        event.putFloat("h", (float) json.optDouble("h", 0));
        event.putFloat("v", (float) json.optDouble("v", 0));
        desktop.input(event);
    }

    private synchronized void disconnect(Peer peer) {
        peer.close();
        if (peer.permission != null) files.disconnect(peer.permission.device.id);
        for (Socket socket : peer.fileSockets) {
            try { socket.close(); } catch (IOException ignored) { }
        }
        if (waiting == peer) {
            waiting = null;
            pending = null;
        }
        if (controller == peer) {
            desktop.releaseInput();
            if (peer.permission != null
                    && !DirectAccessPolicy.shouldRetainOnDisconnect(peer.permission.remembered, directAccess)) {
                allowed.remove(peer.permission.device.id);
            }
            controller = null;
            uncontrolledSince = now();
            desktop.controllerChanged(false);
            Journal.add("Trình duyệt đã ngắt; đã yêu cầu nhả input.");
        }
    }

    synchronized boolean closeIfIdle(long timeoutMs) {
        if (!DirectAccessPolicy.shouldCloseIdleServer(!closed, directAccess, controller != null,
                now() - uncontrolledSince, timeoutMs)) return false;
        close();
        return true;
    }

    synchronized void captureFailed() {
        captureFailed = true;
        for (Peer peer : peers) peer.text("capture-failed", "", "");
        pending = null;
        waiting = null;
        allowed.clear();
        files.clear();
    }

    synchronized void config(String codec, byte[] init) {
        this.codec = codec;
        this.init = init;
        if (controller != null && desktop.canShare()) sendConfig(controller);
    }

    private void sendConfig(Peer peer) {
        peer.started = false;
        peer.text("video", codec, "");
        peer.enqueue(new Message(2, init));
    }

    synchronized void virtualStateChanged(String message) {
        if (controller != null && !closed && !captureFailed) sendVirtualState(controller, message);
    }

    private void sendVirtualState(Peer peer, String message) {
        VirtualResolution size = desktop.virtualResolution();
        if (size == null) return;
        var options = new StringBuilder("[");
        for (VirtualResolution.Ratio ratio : VirtualResolution.Ratio.values()) {
            if (options.length() > 1) options.append(',');
            options.append("{\"ratio\":").append(JSONObject.quote(ratio.toString())).append(",\"sizes\":[");
            for (int i = 0; i < ratio.resolutions.size(); i++) {
                VirtualResolution option = ratio.resolutions.get(i);
                if (i > 0) options.append(',');
                options.append('[').append(option.width()).append(',').append(option.height()).append(']');
            }
            options.append("]}");
        }
        String state = "{\"type\":\"virtual-display\",\"width\":" + size.width() + ",\"height\":" + size.height()
                + ",\"changing\":" + desktop.resizingVirtual() + ",\"message\":" + JSONObject.quote(message)
                + ",\"options\":" + options.append(']') + "}";
        peer.enqueue(new Message(1, state.getBytes(StandardCharsets.UTF_8)));
    }

    synchronized void video(byte[] fragment, boolean key, boolean timed) {
        if (captureFailed || controller == null || init == null || !desktop.canShare()) return;
        if (key) controller.started = true;
        if (!controller.started) return;
        if (timed && !controller.timedFrames) fragment = Arrays.copyOfRange(fragment, Wire.TIMING_BYTES, fragment.length);
        if (!controller.enqueue(new Message(2, fragment))) {
            Journal.add("Đã ngắt trình duyệt vì hàng đợi video đầy hoặc socket đã đóng.");
        }
    }

    @Override public void close() {
        closed = true;
        files.clear();
        try { listener.close(); } catch (IOException ignored) { }
        for (Socket socket : sockets) {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private final class Peer {
        final Socket socket;
        final DataInputStream input;
        final DataOutputStream output;
        final String address;
        final ArrayBlockingQueue<Message> queue = new ArrayBlockingQueue<>(64);
        final Thread writer;
        final Set<Socket> fileSockets = ConcurrentHashMap.newKeySet();
        final AtomicLong uploadBytes = new AtomicLong();
        final AtomicLong downloadBytes = new AtomicLong();
        Permission permission;
        boolean started;
        boolean timedFrames;
        int queuedBytes;

        Peer(Socket socket, DataInputStream input, DataOutputStream output) {
            this.socket = socket;
            this.input = input;
            this.output = output;
            address = socket.getInetAddress().getHostAddress();
            writer = new Thread(this::write, "dex-web-ws-send");
        }

        synchronized boolean enqueue(Message message) {
            if (socket.isClosed()) return false;
            if (queuedBytes + message.data.length > MAX_QUEUE_BYTES || !queue.offer(message)) {
                close();
                return false;
            }
            queuedBytes += message.data.length;
            return true;
        }

        void text(String type, String value, String description) {
            String data = "{\"type\":" + JSONObject.quote(type) + ",\"value\":" + JSONObject.quote(value)
                    + ",\"description\":" + JSONObject.quote(description) + "}";
            enqueue(new Message(1, data.getBytes(StandardCharsets.UTF_8)));
        }

        void reportTraffic(int pingId, long phoneReceiveUs) {
            String report = "{\"type\":\"pong\",\"atMs\":" + now()
                    + ",\"uploadBytes\":" + uploadBytes.get() + ",\"downloadBytes\":" + downloadBytes.get()
                    + ",\"pingId\":" + pingId + ",\"phoneReceiveUs\":" + phoneReceiveUs + "}";
            enqueue(new Message(1, report.getBytes(StandardCharsets.UTF_8), pingId > 0));
        }

        void file(String type, FileTransfers.Offer offer) {
            file(type, offer, 0);
        }

        void file(String type, FileTransfers.Offer offer, int request) {
            String data = "{\"type\":" + JSONObject.quote(type) + ",\"id\":" + JSONObject.quote(offer.id())
                    + ",\"name\":" + JSONObject.quote(offer.name()) + ",\"size\":" + offer.size() + ",\"request\":" + request + "}";
            enqueue(new Message(1, data.getBytes(StandardCharsets.UTF_8)));
        }

        void run() throws Exception {
            writer.start();
            long window = now();
            int count = 0;
            while (!socket.isClosed()) {
                int first = input.readUnsignedByte();
                int second = input.readUnsignedByte();
                int opcode = first & 15;
                int length = second & 127;
                if ((first & 0xf0) != 0x80 || (second & 0x80) == 0 || (opcode != 1 && opcode != 8 && opcode != 9 && opcode != 10)) {
                    throw new IOException("Unsupported WebSocket frame.");
                }
                if (length == 126 && opcode == 1) length = input.readUnsignedShort();
                if (length > MAX_TEXT || (opcode != 1 && length > 125) || (second & 127) == 127) {
                    throw new IOException("WebSocket message too large.");
                }
                byte[] mask = new byte[4];
                input.readFully(mask);
                byte[] data = new byte[length];
                input.readFully(data);
                uploadBytes.addAndGet(length);
                for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
                if (now() - window >= 1000) { window = now(); count = 0; }
                if (++count > 360) throw new IOException("WebSocket rate limit.");
                if (opcode == 8) return;
                if (opcode == 9) enqueue(new Message(10, data));
                if (opcode == 1) onText(this, new JSONObject(new String(data, StandardCharsets.UTF_8)));
            }
        }

        void write() {
            try {
                while (!socket.isClosed()) {
                    Message message = queue.take();
                    synchronized (this) { queuedBytes -= message.data.length; }
                    if (message.opcode == 2) {
                        if (!desktop.canShare()) break;
                        if (captureFailed) continue;
                    }
                    byte[] payload = message.data;
                    if (message.clockReply) {
                        String report = new String(payload, 0, payload.length - 1, StandardCharsets.UTF_8);
                        payload = (report + ",\"phoneSendUs\":" + System.nanoTime() / 1000L + "}")
                                .getBytes(StandardCharsets.UTF_8);
                    }
                    output.writeByte(0x80 | message.opcode);
                    int length = payload.length;
                    if (length < 126) output.writeByte(length);
                    else if (length <= 65535) {
                        output.writeByte(126);
                        output.writeShort(length);
                    } else {
                        output.writeByte(127);
                        output.writeLong(length);
                    }
                    output.write(payload);
                    output.flush();
                    downloadBytes.addAndGet(length);
                }
            } catch (IOException | InterruptedException ignored) {
                // The reader observes the closed socket and releases control.
            } finally {
                close();
            }
        }

        void close() {
            try { socket.close(); } catch (IOException ignored) { }
            writer.interrupt();
        }
    }
}
