package dev.dexweb;

import java.io.DataOutputStream;
import java.io.IOException;

final class Wire {
    interface Guard { boolean active() throws Exception; }
    static final int CONFIG = 1;
    static final int VIDEO = 2;
    static final int STATS = 3;
    static final int ERROR = 4;
    static final int KEYFRAME = 5;
    static final int TIMED_VIDEO = 6;
    static final int TIMED_KEYFRAME = 7;
    static final int RESIZED = 8;
    static final int RESIZE_FAILED = 9;
    static final int TIMING_MAGIC = 0x44585431; // DXT1
    static final int TIMING_BYTES = 20;
    static final int MAX_PACKET = 4 * 1024 * 1024;

    private Wire() {}

    static void send(DataOutputStream out, int kind, byte[] data) throws IOException {
        out.writeByte(kind);
        out.writeInt(data.length);
        out.write(data);
        out.flush();
    }

    static void sendTimedFrame(DataOutputStream out, boolean key, long captureUs, long mediaTicks, byte[] sample)
            throws IOException {
        out.writeByte(key ? TIMED_KEYFRAME : TIMED_VIDEO);
        out.writeInt(TIMING_BYTES + sample.length);
        out.writeInt(TIMING_MAGIC);
        out.writeLong(captureUs);
        out.writeLong(mediaTicks);
        out.write(sample);
        out.flush();
    }
}
