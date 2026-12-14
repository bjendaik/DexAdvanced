package com.dexadvanced.multimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionProblemTest {
    @Test
    fun identifiesTheStageOfAFailedConnection() {
        assertEquals(R.string.mm_wifi_enable_timeout, connectionProblemMessage("wifiEnableTimeout"))
        assertEquals(R.string.mm_enable_timeout, connectionProblemMessage("enableTimeout"))
        assertEquals(R.string.mm_receiver_not_found, connectionProblemMessage("receiverNotFound"))
        assertEquals(R.string.mm_timeout, connectionProblemMessage("timeout"))
    }

    @Test
    fun ignoresNormalSessionTransitions() {
        for (phase in listOf("idle", "scan", "connecting", "connected", "ended", "wiredDisconnected")) {
            assertNull(connectionProblemMessage(phase))
        }
    }
}
