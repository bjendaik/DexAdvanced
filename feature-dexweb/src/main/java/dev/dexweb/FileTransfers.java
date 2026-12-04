package dev.dexweb;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class FileTransfers {
    static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final long OFFER_LIFETIME = TimeUnit.MINUTES.toNanos(2);
    private static final long TRANSFER_LIFETIME = TimeUnit.MINUTES.toNanos(10);

    interface Storage {
        Path stage(InputStream input, BooleanSupplier active) throws IOException;
        void save(String name, long size, InputStream input, BooleanSupplier active) throws IOException;
    }

    record Offer(String id, String owner, String name, long size) {}
    record Download(Offer offer, Path file) {}
    private enum State { WAITING, APPROVED, COPYING }

    final Storage storage;
    private Offer incoming;
    private State incomingState;
    private long incomingUntil;
    private Offer outgoing;
    private Path staged;
    private boolean downloading;
    private long outgoingUntil;

    FileTransfers(Storage storage) { this.storage = storage; }

    synchronized Offer incoming() {
        expire();
        return incomingState == State.WAITING ? incoming : null;
    }

    synchronized Offer addIncoming(String id, String owner, String name, long size) {
        expire();
        if (incoming != null || size < 0 || size > MAX_BYTES) return null;
        incoming = new Offer(id, owner, fileName(name), size);
        incomingState = State.WAITING;
        incomingUntil = System.nanoTime() + OFFER_LIFETIME;
        return incoming;
    }

    synchronized Offer respond(String id, boolean accept) {
        Offer offer = incoming();
        if (offer == null || !offer.id.equals(id)) return null;
        if (accept) {
            incomingState = State.APPROVED;
            incomingUntil = System.nanoTime() + OFFER_LIFETIME;
        } else clearIncoming();
        return offer;
    }

    synchronized Offer claimUpload(String owner, String id, long length) {
        expire();
        if (incomingState != State.APPROVED || !matches(incoming, owner, id) || incoming.size != length) return null;
        incomingState = State.COPYING;
        incomingUntil = System.nanoTime() + TRANSFER_LIFETIME;
        return incoming;
    }

    synchronized boolean uploadActive(Offer offer) {
        expire();
        return incoming == offer && incomingState == State.COPYING;
    }

    synchronized void finishUpload(Offer offer) {
        if (incoming == offer) clearIncoming();
    }

    synchronized void cancelUpload(String owner, String id) {
        if (incoming != null && incoming.owner.equals(owner) && (id.isEmpty() || incoming.id.equals(id))) clearIncoming();
    }

    synchronized Offer reserveDownload(String id, String owner, String name) {
        expire();
        if (outgoing != null) return null;
        outgoing = new Offer(id, owner, fileName(name), -1);
        outgoingUntil = System.nanoTime() + TRANSFER_LIFETIME;
        return outgoing;
    }

    synchronized boolean outgoingActive(Offer offer) {
        expire();
        return outgoing == offer;
    }

    synchronized Offer stageDownload(Offer offer, Path file, long size) {
        expire();
        if (outgoing != offer || size < 0 || size > MAX_BYTES) return null;
        outgoing = new Offer(offer.id, offer.owner, offer.name, size);
        staged = file;
        outgoingUntil = System.nanoTime() + OFFER_LIFETIME;
        return outgoing;
    }

    synchronized Download claimDownload(String owner, String id) {
        expire();
        if (!matches(outgoing, owner, id) || staged == null || downloading) return null;
        downloading = true;
        outgoingUntil = System.nanoTime() + TRANSFER_LIFETIME;
        return new Download(outgoing, staged);
    }

    synchronized void finishDownload(Offer offer, boolean success) {
        if (outgoing != offer) return;
        if (success) clearOutgoing();
        else {
            downloading = false;
            outgoingUntil = System.nanoTime() + OFFER_LIFETIME;
        }
    }

    synchronized void cancelDownload(String owner, String id) {
        if (matches(outgoing, owner, id)) clearOutgoing();
    }

    synchronized void disconnect(String owner) {
        cancelUpload(owner, "");
        if (outgoing != null && outgoing.owner.equals(owner)) clearOutgoing();
    }

    synchronized void clear() {
        clearIncoming();
        clearOutgoing();
    }

    synchronized void expire() {
        long now = System.nanoTime();
        if (incoming != null && now >= incomingUntil) clearIncoming();
        if (outgoing != null && now >= outgoingUntil) clearOutgoing();
    }

    private void clearIncoming() {
        incoming = null;
        incomingState = null;
    }

    private void clearOutgoing() {
        outgoing = null;
        downloading = false;
        delete(staged);
        staged = null;
    }

    static void delete(Path file) {
        if (file == null) return;
        try { Files.deleteIfExists(file); } catch (IOException e) { Journal.add("Dọn file tạm: " + e.getMessage()); }
    }

    private static boolean matches(Offer offer, String owner, String id) {
        return offer != null && offer.owner.equals(owner) && offer.id.equals(id);
    }

    static String fileName(String name) {
        String clean = name.replaceAll("[\\p{C}/\\\\:*?\"<>|]", "_").strip();
        int length = clean.codePointCount(0, clean.length());
        if (length > 100) clean = clean.substring(0, clean.offsetByCodePoints(0, 100));
        if (clean.startsWith(".")) clean = "_" + clean;
        if (clean.isBlank()) clean = "file";
        return clean;
    }

    static void copy(InputStream input, OutputStream output, long length, BooleanSupplier active) throws IOException {
        byte[] buffer = new byte[65536];
        long remaining = length;
        while (remaining != 0) {
            if (!active.getAsBoolean()) throw new IOException("Đã hủy truyền file.");
            int request = remaining < 0 ? buffer.length : (int) Math.min(remaining, buffer.length);
            int count = input.read(buffer, 0, request);
            if (count < 0) {
                if (remaining < 0) return;
                throw new IOException("File nhận được chưa đủ dữ liệu.");
            }
            if (remaining < 0 && count > MAX_BYTES + remaining + 1) throw new IOException("File vượt quá 256 MB.");
            output.write(buffer, 0, count);
            remaining -= count;
        }
        if (!active.getAsBoolean()) throw new IOException("Đã hủy truyền file.");
    }
}
