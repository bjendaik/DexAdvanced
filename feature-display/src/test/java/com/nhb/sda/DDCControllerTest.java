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
        assertTrue(DDCController.matchesProduct(edid(), "SAM", "4660"));
        assertFalse(DDCController.matchesProduct(edid(), "SAM", "4661"));
    }

    @Test public void mapsConnectorsAndExtconStatesSafely() {
        assertEquals("DisplayPort (có thể qua USB-C)", DDCController.connectorLabel("card0-DP-1"));
        assertEquals("HDMI", DDCController.connectorLabel("card0-HDMI-A-1"));
        assertEquals("", DDCController.connectorLabel("card0-DSI-1"));
        assertEquals("DisplayPort (có thể qua USB-C)", DDCController.parseExtconState("DP=1\nHDMI=0\n"));
        assertEquals("HDMI", DDCController.parseExtconState("DP=0\nHDMI=1\n"));
        assertEquals("", DDCController.parseExtconState("DP=1\nHDMI=1\n"));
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
