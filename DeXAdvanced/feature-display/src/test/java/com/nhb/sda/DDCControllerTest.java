package com.nhb.sda;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class DDCControllerTest {
    @Test public void requiresExactProductAndValidEdidChecksum() {
        byte[] edid = edid();
        assertTrue(DDCController.matches(edid, "SAM", "4660", "Test Display"));
        assertFalse(DDCController.matches(edid, "ACR", "4660", "Test Display"));
        assertFalse(DDCController.matches(edid, "SAM", "4661", "Test Display"));
        assertFalse(DDCController.matches(edid, "SAM", "4660", "Other Display"));
        edid[9] ^= 1;
        assertFalse(DDCController.matches(edid, "SAM", "4660", "Test Display"));
    }

    @Test public void rejectsTruncatedAndUnidentifiedEdid() {
        assertFalse(DDCController.matches(new byte[127], "SAM", "4660", "Test Display"));
        assertFalse(DDCController.matches(edid(), "SAM", "4660", ""));
    }

    private static byte[] edid() {
        byte[] edid = new byte[128];
        Arrays.fill(edid, 1, 7, (byte) 0xff);
        int pnp = 19 << 10 | 1 << 5 | 13;
        edid[8] = (byte) (pnp >> 8);
        edid[9] = (byte) pnp;
        edid[10] = 0x34;
        edid[11] = 0x12;
        edid[57] = (byte) 0xfc;
        byte[] name = "Test Display\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(name, 0, edid, 59, name.length);
        int checksum = 0;
        for (int i = 0; i < 127; i++) checksum -= edid[i] & 255;
        edid[127] = (byte) checksum;
        return edid;
    }
}
