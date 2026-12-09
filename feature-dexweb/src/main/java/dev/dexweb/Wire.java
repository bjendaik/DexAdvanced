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
    static final int MAX_PACKET = 4 * 1024 * 1024;

    private Wire() {}

    static void send(DataOutputStream out, int kind, byte[] data) throws IOException {
        out.writeByte(kind);
        out.writeInt(data.length);
        out.write(data);
        out.flush();
    }

}
