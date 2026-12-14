package com.dexadvanced.shizuku;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SamsungDexSessionTest {
    @Test public void onlyConfirmedDesktopExitRestoresSessionSettings() {
        assertEquals(SamsungDexSession.State.ACTIVE, SamsungDexSession.classify(4, 102));
        assertEquals(SamsungDexSession.State.ENDED, SamsungDexSession.classify(1, 0));
        assertEquals(SamsungDexSession.State.UNKNOWN, SamsungDexSession.classify(-1, -1));
        assertEquals(SamsungDexSession.State.UNKNOWN, SamsungDexSession.classify(2, 102));
        assertEquals(SamsungDexSession.State.UNKNOWN, SamsungDexSession.classify(3, 102));
    }
}
