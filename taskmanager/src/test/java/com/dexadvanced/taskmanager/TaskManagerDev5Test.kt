package com.dexadvanced.taskmanager

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class TaskManagerDev5Test {

    private fun validHandshake(
        pid: Int = 12345,
        uid: Int = 2000,
        proto: Int = TaskManagerProtocol.SERVICE_VERSION,
        moduleId: String = TaskManagerProtocol.MODULE_ID,
        ok: Boolean = true,
        lastErr: String = "",
    ) = HandshakeInfo(
        ok = ok,
        protocolVersion = proto,
        moduleId = moduleId,
        remotePid = pid,
        shellUid = uid,
        androidSdk = 37,
        oneUiPlatform = 180000,
        bootId = "boot-test-1",
        coreCount = 8,
        lastUserServiceError = lastErr,
    )

    @Test
    fun protocolConstantsMatchDev5Invariants() {
        assertEquals("taskmanager", TaskManagerProtocol.MODULE_ID)
        assertEquals("0.1.0-dev.5", TaskManagerProtocol.MODULE_VERSION)
        assertEquals(5, TaskManagerProtocol.SERVICE_VERSION)
        assertEquals(2, TaskManagerProtocol.MAX_CONCURRENT_IPC)
        assertEquals(5, TaskManagerProtocol.MAX_AUTO_RECONNECT_ATTEMPTS)
        assertTrue(TaskManagerProtocol.MAX_REPLY_BYTES < 1024 * 1024)
        assertEquals(1_000L, TaskManagerProtocol.backoffDelayMs(1))
        assertEquals(2_000L, TaskManagerProtocol.backoffDelayMs(2))
        assertEquals(4_000L, TaskManagerProtocol.backoffDelayMs(3))
        assertEquals(8_000L, TaskManagerProtocol.backoffDelayMs(4))
        assertEquals(15_000L, TaskManagerProtocol.backoffDelayMs(5))
        assertEquals(15_000L, TaskManagerProtocol.backoffDelayMs(99))
    }

    @Test
    fun deadBeforeReadAndMidQueryTriggerRecoveryAndTrackCounters() {
        val coord = SingleFlightConnectionCoordinator()
        val g1 = coord.tryBeginConnect(nowMs = 1_000L)
        assertNotNull(g1)
        assertEquals(BinderConnectionState.CONNECTING, coord.currentState())
        assertTrue(coord.markVerifying(g1!!, elapsedBindMs = 120L))
        assertEquals(BinderConnectionState.VERIFYING, coord.currentState())
        assertTrue(coord.markReady(g1, validHandshake(pid = 4100)))
        assertTrue(coord.isReady())

        // Simulate DeadObjectException before/during query.
        assertTrue(coord.invalidateIfCurrent(g1, IpcErrorKind.DEAD_OBJECT, "dead:readCpuAndProcesses", 2_500L))
        assertFalse(coord.isReady())
        assertEquals(BinderConnectionState.RECOVERING, coord.currentState())

        val snap = coord.snapshot("none", 0, 0, 0, 0L)
        assertEquals(1, snap.deadCountSession)
        assertEquals(2_500L, snap.lastDeadAtMs)
        assertEquals("dead:readCpuAndProcesses", snap.invalidationReason)

        // Single recovery attempt succeeds.
        val g2 = coord.tryBeginConnect(nowMs = 2_600L)
        assertNotNull(g2)
        assertEquals(BinderConnectionState.RECOVERING, coord.currentState())
        assertTrue(coord.markVerifying(g2!!, 95L))
        assertTrue(coord.markReady(g2, validHandshake(pid = 4200, lastErr = "prev_err")))
        val snap2 = coord.snapshot("none", 0, 0, 0, 0L)
        assertEquals(1, snap2.reconnectAttempts)
        assertEquals(1, snap2.reconnectSucceeded)
        assertEquals(0, snap2.reconnectFailed)
        assertEquals(4200, snap2.remotePid)
        assertEquals("prev_err", snap2.lastUserServiceError)
    }

    @Test
    fun multipleConcurrentDeadObjectsTriggerOnlyOneInvalidationAndOneReconnect() {
        val coord = SingleFlightConnectionCoordinator()
        val g1 = coord.tryBeginConnect(1_000L)!!
        assertTrue(coord.markReady(g1, validHandshake()))

        val invWins = AtomicInteger(0)
        val connWins = AtomicInteger(0)
        val threads = 6
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { idx ->
                pool.submit {
                    start.await()
                    if (coord.invalidateIfCurrent(g1, IpcErrorKind.DEAD_OBJECT, "dead:$idx", 2_000L)) {
                        invWins.incrementAndGet()
                    }
                    if (coord.tryBeginConnect(2_010L) != null) {
                        connWins.incrementAndGet()
                    }
                    done.countDown()
                }
            }
            start.countDown()
            done.await()
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, invWins.get())
        assertEquals(1, connWins.get())
        assertEquals(1, coord.snapshot("none", 0, 0, 0, 0L).deadCountSession)
    }

    @Test
    fun staleCallbackAndDeathRecipientCannotInvalidateNewGeneration() {
        val coord = SingleFlightConnectionCoordinator()
        val g1 = coord.tryBeginConnect(1_000L)!!
        assertTrue(coord.markReady(g1, validHandshake(pid = 100)))
        assertTrue(coord.invalidateIfCurrent(g1, IpcErrorKind.DEAD_OBJECT, "dead:g1", 1_100L))

        val g2 = coord.tryBeginConnect(1_200L)!!
        assertTrue(coord.markReady(g2, validHandshake(pid = 200)))

        // Late DeathRecipient / onServiceDisconnected / markConnectFailed / markVerifying from g1 MUST be ignored.
        assertFalse(coord.invalidateIfCurrent(g1, IpcErrorKind.DEAD_OBJECT, "stale_death:g1", 1_300L))
        assertFalse(coord.markVerifying(g1, 50L))
        assertFalse(coord.markReady(g1, validHandshake(pid = 100)))
        assertEquals(BinderConnectionState.READY, coord.markConnectFailed(g1, "stale_fail:g1", 1_300L))
        assertTrue(coord.isReady())
        assertEquals(g2, coord.activeGenerationId())
        assertEquals(200, coord.snapshot("none", 0, 0, 0, 0L).remotePid)
        assertEquals(1, coord.snapshot("none", 0, 0, 0, 0L).deadCountSession)
    }

    @Test
    fun deathDuringBindAndHandshakeEntersBackoffSafely() {
        val coord = SingleFlightConnectionCoordinator()
        val g1 = coord.tryBeginConnect(1_000L)!!
        assertTrue(coord.markVerifying(g1, 80L))
        // Handshake fails because binder died mid-handshake.
        assertEquals(BinderConnectionState.BACKOFF, coord.markConnectFailed(g1, "handshake_dead_object", 1_100L))
        assertEquals(0L, coord.activeGenerationId())
        // Auto-retry suppressed while inside 1s backoff window.
        assertNull(coord.tryBeginConnect(1_500L))
        // Allowed once backoff expires.
        val g2 = coord.tryBeginConnect(2_100L)
        assertNotNull(g2)
    }

    @Test
    fun handshakeRejectsProtocolModuleUidAndNotOkMismatches() {
        val coord = SingleFlightConnectionCoordinator()
        val g1 = coord.tryBeginConnect(1_000L)!!
        assertFalse(coord.markReady(g1, validHandshake(proto = 4)))
        assertFalse(coord.markReady(g1, validHandshake(moduleId = "firewall")))
        assertFalse(coord.markReady(g1, validHandshake(uid = 1000)))
        assertFalse(coord.markReady(g1, validHandshake(ok = false)))
        assertFalse(coord.isReady())
        assertTrue(coord.markReady(g1, validHandshake()))
        assertTrue(coord.isReady())
    }

    @Test
    fun boundedBackoffStopsAtMaxAttemptsAndManualRetryResets() {
        val coord = SingleFlightConnectionCoordinator(maxAutoAttempts = 5)
        var t = 10_000L
        val expectedDelays = listOf(1_000L, 2_000L, 4_000L, 8_000L)
        for (attempt in 1..4) {
            val g = coord.tryBeginConnect(t)
            assertNotNull("attempt $attempt should start", g)
            val state = coord.markConnectFailed(g!!, "fail_$attempt", t)
            assertEquals(BinderConnectionState.BACKOFF, state)
            assertNull(coord.tryBeginConnect(t + expectedDelays[attempt - 1] - 1L))
            t += expectedDelays[attempt - 1]
        }
        val g5 = coord.tryBeginConnect(t)
        assertNotNull(g5)
        assertEquals(BinderConnectionState.ERROR, coord.markConnectFailed(g5!!, "fail_5", t))
        // Auto retry blocked indefinitely once ERROR reached.
        assertNull(coord.tryBeginConnect(t + 60_000L))
        // Manual retry resets backoff and starts immediately.
        coord.resetBackoffForManualRetry()
        assertEquals(BinderConnectionState.DISCONNECTED, coord.currentState())
        assertNotNull(coord.tryBeginConnect(t + 100L, isManualRetry = true))
    }

    @Test
    fun errorClassifierDistinguishesFatalFromNonInvalidatingAndCancellation() {
        // Must invalidate connection
        assertTrue(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.DEAD_OBJECT))
        assertTrue(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.BINDER_TRANSACTION_FAILED))
        assertTrue(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.PROTOCOL_MISMATCH))
        assertTrue(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.SHIZUKU_UNAVAILABLE))

        // Must NOT invalidate connection
        assertFalse(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.IPC_BUSY))
        assertFalse(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.PARSER_ERROR))
        assertFalse(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.FIRMWARE_UNSUPPORTED))
        assertFalse(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.TRANSACTION_TOO_LARGE))
        assertFalse(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.TIMEOUT))
        assertFalse(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.PERMISSION_DENIED))
        assertFalse(BinderErrorClassifier.shouldInvalidateConnection(IpcErrorKind.CANCELLED))

        // Cancellation never classified as Binder failure
        assertEquals(IpcErrorKind.CANCELLED, BinderErrorClassifier.classifyThrowable(CancellationException("leave screen")))
        assertEquals(IpcErrorKind.IPC_BUSY, BinderErrorClassifier.classifyErrorCode("ipc_busy"))
        assertEquals(IpcErrorKind.TRANSACTION_TOO_LARGE, BinderErrorClassifier.classifyErrorCode("transaction_too_large"))
        assertEquals(IpcErrorKind.PROTOCOL_MISMATCH, BinderErrorClassifier.classifyErrorCode("protocol_mismatch"))
        assertEquals(IpcErrorKind.FIRMWARE_UNSUPPORTED, BinderErrorClassifier.classifyErrorCode("app_netstats_unavailable"))
        assertEquals(IpcErrorKind.PARSER_ERROR, BinderErrorClassifier.classifyErrorCode("malformed_reply"))
        assertEquals(IpcErrorKind.SHIZUKU_UNAVAILABLE, BinderErrorClassifier.classifyErrorCode("shizuku_stopped"))

        // RemoteException message disambiguation (DEV1/DEV4 signature)
        class RemoteException(msg: String) : Exception(msg)
        assertEquals(
            IpcErrorKind.DEAD_OBJECT,
            BinderErrorClassifier.classifyThrowable(
                RemoteException("Transaction failed on small parcel; remote process probably died"),
            ),
        )
        assertEquals(
            IpcErrorKind.BINDER_TRANSACTION_FAILED,
            BinderErrorClassifier.classifyThrowable(RemoteException("Unknown binder error")),
        )
    }

    @Test
    fun forceStopAmbiguityPreventsAutoRetryAfterDispatch() {
        assertTrue(BinderErrorClassifier.isAmbiguousAfterSend(IpcErrorKind.DEAD_OBJECT))
        assertTrue(BinderErrorClassifier.isAmbiguousAfterSend(IpcErrorKind.BINDER_TRANSACTION_FAILED))
        assertTrue(BinderErrorClassifier.isAmbiguousAfterSend(IpcErrorKind.TIMEOUT))
        assertFalse(BinderErrorClassifier.isAmbiguousAfterSend(IpcErrorKind.IPC_BUSY))
        assertFalse(BinderErrorClassifier.isAmbiguousAfterSend(IpcErrorKind.PERMISSION_DENIED))
        assertFalse(BinderErrorClassifier.isAmbiguousAfterSend(IpcErrorKind.SHIZUKU_UNAVAILABLE))
        assertFalse(BinderErrorClassifier.isAmbiguousAfterSend(IpcErrorKind.CANCELLED))
    }

    @Test
    fun payloadGuardMeasuresUtf8BytesAndCapsSafely() {
        val viText = "Trình quản lý tác vụ"
        val utf8Bytes = PayloadGuard.utf8ByteSize(viText)
        assertTrue(utf8Bytes > viText.length)
        assertFalse(PayloadGuard.exceedsLimit(viText, limitBytes = utf8Bytes))
        assertTrue(PayloadGuard.exceedsLimit(viText, limitBytes = utf8Bytes - 1))
        assertTrue(PayloadGuard.canAppend(currentBytes = 100, itemBytes = 50, limitBytes = 152))
        assertFalse(PayloadGuard.canAppend(currentBytes = 100, itemBytes = 51, limitBytes = 152))
    }

    @Test
    fun shizukuUnavailableTransitionsToDisconnectedNotRecovering() {
        val coord = SingleFlightConnectionCoordinator()
        val g1 = coord.tryBeginConnect(1_000L)!!
        assertTrue(coord.markReady(g1, validHandshake()))
        assertTrue(coord.invalidateIfCurrent(g1, IpcErrorKind.SHIZUKU_UNAVAILABLE, "shizuku_stopped", 2_000L))
        assertEquals(BinderConnectionState.DISCONNECTED, coord.currentState())
        assertEquals(0L, coord.activeGenerationId())
    }
}
