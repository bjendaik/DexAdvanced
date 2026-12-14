package dev.dexweb;

import android.annotation.TargetApi;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

@TargetApi(34) // Only used by the Android 14+ DeX Web components.
final class AvcMp4 {
    private static final int TIMESCALE = 90_000;
    private final int width;
    private final int height;
    private final int nominalDuration;
    private byte[] sps;
    private byte[] pps;
    private byte[] init;
    private int sequence = 1;
    private long decodeTime;
    private long lastPts = Long.MIN_VALUE;

    AvcMp4(int width, int height, int fps) {
        this.width = width;
        this.height = height;
        nominalDuration = TIMESCALE / fps;
    }

    void parameters(byte[] data) {
        if (data.length >= 7 && data[0] == 1) {
            ByteBuffer record = ByteBuffer.wrap(data);
            record.position(5);
            int spsCount = record.get() & 31;
            for (int i = 0; i < spsCount; i++) parameter(recordNal(record));
            int ppsCount = record.get() & 255;
            for (int i = 0; i < ppsCount; i++) parameter(recordNal(record));
        } else {
            for (byte[] nal : nalUnits(data)) parameter(nal);
        }
    }

    private static byte[] recordNal(ByteBuffer data) {
        byte[] nal = new byte[data.getShort() & 65535];
        data.get(nal);
        return nal;
    }

    void parameter(byte[] nal) {
        int type = nal[0] & 31;
        if (type == 7) {
            if (sps != null && !Arrays.equals(sps, nal)) throw new IllegalStateException("Encoder SPS changed.");
            sps = nal;
        } else if (type == 8) {
            if (pps != null && !Arrays.equals(pps, nal)) throw new IllegalStateException("Encoder PPS changed.");
            pps = nal;
        }
    }

    String codec() {
        return String.format(Locale.ROOT, "avc1.%02X%02X%02X", sps[1] & 255, sps[2] & 255, sps[3] & 255);
    }

    byte[] takeInit() {
        byte[] value = init;
        init = null;
        return value;
    }

    long nextFrameTicks() { return decodeTime; }

    byte[] sample(byte[] data, boolean key, long pts) throws IOException {
        return sample(nalUnits(data), key, pts);
    }

    byte[] sample(List<byte[]> units, boolean key, long pts) throws IOException {
        for (byte[] nal : units) parameter(nal);
        if (lastPts == Long.MIN_VALUE && (!key || sps == null || sps.length < 4 || pps == null)) return null;
        if (lastPts == Long.MIN_VALUE) init = initialization();
        if (pts <= lastPts) return null;

        int duration = nominalDuration;
        if (lastPts != Long.MIN_VALUE) {
            long delta = (pts - lastPts) * TIMESCALE / 1_000_000;
            duration = (int) Math.max(nominalDuration / 2L, Math.min(nominalDuration * 3L, delta));
        }
        lastPts = pts;

        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        DataOutputStream avcc = new DataOutputStream(payload);
        for (byte[] nal : units) {
            int type = nal[0] & 31;
            if (type == 7 || type == 8 || type == 9) continue;
            avcc.writeInt(nal.length);
            avcc.write(nal);
        }
        if (payload.size() == 0) return null;
        byte[] mfhd = full("mfhd", 0, ints(sequence++));
        byte[] tfhd = full("tfhd", 0x020000, ints(1));
        byte[] tfdt = full("tfdt", 0x01000000, ints((int) (decodeTime >>> 32), (int) decodeTime));
        // moof header + mfhd + traf header + tfhd + tfdt + trun (32 bytes) + mdat header.
        int offset = 8 + mfhd.length + 8 + tfhd.length + tfdt.length + 32 + 8;
        byte[] trun = full("trun", 0x000701, ints(1, offset, duration, payload.size(),
                key ? 0x02000000 : 0x01010000));
        decodeTime += duration;
        return join(box("moof", mfhd, box("traf", tfhd, tfdt, trun)), box("mdat", payload.toByteArray()));
    }

    private byte[] initialization() throws IOException {
        byte[] ftyp = box("ftyp", ascii("isom"), ints(0x200), ascii("isomiso6avc1mp41"));
        byte[] matrix = ints(65536, 0, 0, 0, 65536, 0, 0, 0, 0x40000000);
        byte[] mvhd = full("mvhd", 0, ints(0, 0, TIMESCALE, 0, 65536), shorts(256, 0),
                ints(0, 0), matrix, new byte[24], ints(2));
        byte[] tkhd = full("tkhd", 7, ints(0, 0, 1, 0, 0, 0, 0), shorts(0, 0, 0, 0), matrix,
                ints(width << 16, height << 16));
        byte[] mdhd = full("mdhd", 0, ints(0, 0, TIMESCALE, 0), shorts(0x55c4, 0));
        byte[] hdlr = full("hdlr", 0, ints(0), ascii("vide"), new byte[12], ascii("DeX Web\0"));
        byte[] avcC = box("avcC", new byte[]{1, sps[1], sps[2], sps[3], -1, -31},
                shorts(sps.length), sps, new byte[]{1}, shorts(pps.length), pps);
        byte[] avc1 = box("avc1", new byte[6], shorts(1), new byte[16], shorts(width, height),
                ints(0x00480000, 0x00480000, 0), shorts(1), new byte[32], shorts(24, 65535), avcC);
        byte[] stbl = box("stbl", full("stsd", 0, ints(1), avc1), full("stts", 0, ints(0)),
                full("stsc", 0, ints(0)), full("stsz", 0, ints(0, 0)), full("stco", 0, ints(0)));
        byte[] dinf = box("dinf", full("dref", 0, ints(1), full("url ", 1)));
        byte[] minf = box("minf", full("vmhd", 1, shorts(0, 0, 0, 0)), dinf, stbl);
        return join(ftyp, box("moov", mvhd, box("trak", tkhd, box("mdia", mdhd, hdlr, minf)),
                box("mvex", full("trex", 0, ints(1, 1, 0, 0, 0)))));
    }

    static List<byte[]> nalUnits(byte[] data) {
        if (data.length == 0) return List.of();
        List<byte[]> units = new ArrayList<>();
        ByteBuffer cursor = ByteBuffer.wrap(data);
        while (cursor.remaining() >= 5) {
            int size = cursor.getInt();
            if (size <= 0 || size > cursor.remaining()) break;
            byte[] nal = new byte[size];
            cursor.get(nal);
            units.add(nal);
        }
        if (cursor.remaining() == 0 && !units.isEmpty() && units.stream().allMatch(nal -> (nal[0] & 31) != 0)) {
            return units;
        }
        units.clear();
        int start = startCode(data, 0);
        if (start < 0) return List.of(data);
        while (start >= 0) {
            int body = start + (data[start + 2] == 1 ? 3 : 4);
            start = startCode(data, body);
            int end = start < 0 ? data.length : start;
            while (end > body && data[end - 1] == 0) end--;
            if (end > body) units.add(Arrays.copyOfRange(data, body, end));
        }
        return units;
    }

    private static int startCode(byte[] data, int from) {
        for (int i = from; i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && (data[i + 2] == 1
                    || (data[i + 2] == 0 && i + 3 < data.length && data[i + 3] == 1))) return i;
        }
        return -1;
    }

    private static byte[] full(String type, int flags, byte[]... payload) {
        return box(type, ints(flags), join(payload));
    }

    private static byte[] box(String type, byte[]... payload) {
        byte[] body = join(payload);
        return join(ints(8 + body.length), ascii(type), body);
    }

    private static byte[] ints(int... values) {
        ByteBuffer result = ByteBuffer.allocate(4 * values.length);
        for (int value : values) result.putInt(value);
        return result.array();
    }

    private static byte[] shorts(int... values) {
        ByteBuffer result = ByteBuffer.allocate(2 * values.length);
        for (int value : values) result.putShort((short) value);
        return result.array();
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }

    private static byte[] join(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] array : arrays) out.writeBytes(array);
        return out.toByteArray();
    }
}
