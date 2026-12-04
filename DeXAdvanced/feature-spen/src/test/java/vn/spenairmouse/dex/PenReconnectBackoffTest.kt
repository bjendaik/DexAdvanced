package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PenReconnectBackoffTest {
    @Test fun retriesAreDelayedAndBounded() {
        val backoff = PenReconnectBackoff()
        val delays: List<Long?> = List(4) { backoff.nextDelayMillis() }
        assertEquals(listOf(1_000L, 3_000L, 8_000L, 20_000L), delays)
        assertNull(backoff.nextDelayMillis())
        assertNull(backoff.nextDelayMillis())
    }

    @Test fun retryBudgetRestartsAfterReset() {
        val backoff = PenReconnectBackoff()
        repeat(4) { backoff.nextDelayMillis() }
        assertNull(backoff.nextDelayMillis())
        backoff.reset()
        assertEquals(1_000L, backoff.nextDelayMillis())
    }
}
