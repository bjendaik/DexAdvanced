package dev.dexweb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

final class RtpAvc {
    private static final int TS_SIZE = 188;
    private static final long PTS_WRAP = 1L << 33;
    interface Samples { void accept(byte[] accessUnit, long ptsUs, boolean afterLoss) throws Exception; }

    private final Samples samples;
    private final ByteArrayOutputStream pes = new ByteArrayOutputStream(65536);
    private int videoPid = -1;
    private int continuity = -1;
    private int sequence = -1;
    private int missed;
    private long ptsBase = -1;
    private long priorPts;
    private long ptsEpoch;
    private boolean collecting;
    private boolean afterLoss = true;

    RtpAvc(Samples samples) { this.samples = samples; }
    int missed() { return missed; }
    int videoPid() { return videoPid; }

    boolean receive(byte[] bytes, int length) throws Exception {
        if (length < 12 || (u(bytes[0]) >>> 6) != 2) return false;
        int offset = 12 + (bytes[0] & 15) * 4;
        if ((bytes[0] & 16) != 0) {
            if (offset + 4 > length) return false;
            offset += 4 + u16(bytes, offset + 2) * 4;
        }
        if ((bytes[0] & 32) != 0) length -= u(bytes[length - 1]);
        if (length - offset < TS_SIZE || (length - offset) % TS_SIZE != 0 || bytes[offset] != 0x47) return false;

        int packet = u16(bytes, 2);
        if (sequence >= 0) {
            int gap = (packet - sequence) & 65535;
            if (gap == 0 || gap > 32768) return true;
            if (gap > 1) {
                missed += gap - 1;
                discard();
            }
        }
        sequence = packet;
        for (int pos = offset; pos < length; pos += TS_SIZE) readTs(bytes, pos);
        return true;
    }

    private void readTs(byte[] data, int start) throws Exception {
        int end = start + TS_SIZE;
        if (data[start] != 0x47) { discard(); return; }
        int pid = ((data[start + 1] & 31) << 8) | u(data[start + 2]);
        boolean newUnit = (data[start + 1] & 64) != 0;
        int flags = u(data[start + 3]);
        if ((flags & 16) == 0) return;
        int payload = start + 4;
        if ((flags & 32) != 0) payload += 1 + u(data[payload]);
        if (payload >= end) return;
        if (videoPid < 0) {
            // Miracast PMTs have one AVC elementary stream. Identify its first video PES.
            if (!newUnit || end - payload < 4 || !isVideoPes(data, payload)) return;
            videoPid = pid;
        }
        if (pid != videoPid) return;
        if ((data[start + 1] & 128) != 0 || (flags & 192) != 0) { discard(); return; }
        int cc = flags & 15;
        if (continuity == cc) return;
        if (continuity >= 0 && cc != ((continuity + 1) & 15)) discard();
        continuity = cc;

        if (newUnit) {
            if (collecting) finishPes();
            collecting = end - payload >= 4 && isVideoPes(data, payload);
        }
        if (collecting) {
            if (pes.size() + end - payload > 3 * 1024 * 1024) {
                throw new IOException("PES H.264 vượt giới hạn.");
            }
            pes.write(data, payload, end - payload);
        }
    }

    private void finishPes() throws Exception {
        byte[] data = pes.toByteArray();
        pes.reset();
        if (data.length < 14 || (data[7] & 128) == 0 || (data[8] & 255) < 5) { afterLoss = true; return; }
        int start = 9 + u(data[8]);
        int declared = u16(data, 4);
        if (declared != 0 && data.length < 6 + declared) { afterLoss = true; return; }
        int end = declared == 0 ? data.length : 6 + declared;
        if (start >= end) { afterLoss = true; return; }
        long ticks = ((long) (data[9] & 14) << 29) | ((long) u16(data, 10) >> 1 << 15) | (u16(data, 12) >> 1);
        if (ptsBase >= 0 && priorPts - ticks > PTS_WRAP / 2) ptsEpoch += PTS_WRAP;
        priorPts = ticks;
        long expanded = ticks + ptsEpoch;
        if (ptsBase < 0) ptsBase = expanded;
        samples.accept(java.util.Arrays.copyOfRange(data, start, end), (expanded - ptsBase) * 1_000_000 / 90_000, afterLoss);
        afterLoss = false;
    }

    private void discard() {
        pes.reset();
        collecting = false;
        continuity = -1;
        afterLoss = true;
    }

    private static boolean isVideoPes(byte[] b, int pos) {
        return b[pos] == 0 && b[pos + 1] == 0 && b[pos + 2] == 1 && (b[pos + 3] & 240) == 224;
    }

    private static int u(byte value) { return value & 255; }
    private static int u16(byte[] data, int pos) { return u(data[pos]) * 256 + u(data[pos + 1]); }
}
