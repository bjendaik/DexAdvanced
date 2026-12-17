package com.dexadvanced.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UvcProcessSessionTest {
    private val config = CameraStreamConfig(CameraResolution(1280, 720), CameraStreamFormat.MJPEG)

    @Test fun deliversCurrentCallbacksAndRetiresOnlyAfterBinderDeath() {
        val remote = FakeRemote()
        remote.session.start()
        remote.session.connected()
        remote.session.event(40, UvcProcessEvent.Opened(config))
        remote.session.event(41, UvcProcessEvent.Opened(config))
        remote.session.event(41, UvcProcessEvent.Signal(false))
        remote.session.frameRendered()
        remote.close()
        remote.session.event(41, UvcProcessEvent.Signal(true))
        remote.session.event(40, UvcProcessEvent.Closed)
        assertEquals(listOf("bind", "HELLO", "OPEN", "FRAME", "CLOSE"), remote.commands)
        remote.session.event(41, UvcProcessEvent.Closed)
        assertEquals(listOf("unbind", "EXIT"), remote.commands.takeLast(2))
        assertEquals(listOf(UvcProcessEvent.Opened(config), UvcProcessEvent.Signal(false)), remote.events)
        assertEquals(0, remote.closed)
        remote.session.binderDied()
        assertEquals(1, remote.closed)
    }

    @Test fun cancellationWhileBindingNeverSendsOpen() {
        val remote = FakeRemote()
        remote.session.start()
        remote.close()
        remote.session.connected()
        assertEquals(listOf("bind", "HELLO", "unbind", "EXIT"), remote.commands)
        assertEquals(0, remote.closed)
        remote.session.binderDied()
        assertEquals(1, remote.closed)
        assertTrue(remote.events.isEmpty())
    }

    @Test fun nativeCloseTimeoutExitsAndIgnoresLateCallbacksUntilDeath() {
        val remote = FakeRemote()
        remote.session.start()
        remote.session.connected()
        remote.close()
        remote.expireDeadline()
        assertEquals(listOf("CLOSE", "unbind", "EXIT"), remote.commands.takeLast(3))
        remote.session.event(41, UvcProcessEvent.Opened(config))
        remote.session.event(41, UvcProcessEvent.Closed)
        assertEquals(0, remote.closed)
        assertTrue(remote.events.isEmpty())
        remote.session.binderDied()
        assertEquals(1, remote.closed)
    }

    @Test fun openTimeoutExitsAndReportsOneRetryableFailure() {
        val remote = FakeRemote()
        remote.session.start()
        remote.session.connected()
        remote.expireDeadline()
        assertEquals(listOf("unbind", "EXIT"), remote.commands.takeLast(2))
        remote.session.binderDied()
        remote.close()
        assertEquals(1, remote.closed)
        assertEquals(CameraErrorCode.USB_PROCESS_LOST,
            (remote.events.single() as UvcProcessEvent.Error).code)
    }

    @Test fun serviceDisconnectionDoesNotConfirmTeardownOrDeliverLateOpen() {
        val remote = FakeRemote()
        remote.session.start()
        remote.session.connected()
        remote.session.disconnected()
        remote.session.event(41, UvcProcessEvent.Opened(config))
        remote.close()
        assertEquals(0, remote.closed)
        remote.session.binderDied()
        assertEquals(1, remote.closed)
        assertEquals(CameraErrorCode.USB_PROCESS_LOST,
            (remote.events.single() as UvcProcessEvent.Error).code)
    }

    @Test fun unexpectedBinderDeathWhileStreamingReportsLossAndReleasesTheBinding() {
        val remote = FakeRemote()
        remote.session.start()
        remote.session.connected()
        remote.session.event(41, UvcProcessEvent.Opened(config))
        remote.session.binderDied()
        remote.session.event(41, UvcProcessEvent.Signal(true))
        remote.close()
        assertEquals(listOf("bind", "HELLO", "OPEN", "unbind"), remote.commands)
        assertEquals(listOf(UvcProcessEvent.Opened(config),
            UvcProcessEvent.Error(CameraErrorCode.USB_PROCESS_LOST, null)), remote.events)
        assertEquals(1, remote.closed)
    }

    @Test fun bindingTimeoutRetiresAnAttemptThatNeverOwnedAProducer() {
        val remote = FakeRemote()
        remote.session.start()
        remote.expireDeadline()
        remote.session.connected()
        remote.close()
        assertEquals(listOf("bind", "unbind"), remote.commands)
        assertEquals(CameraErrorCode.USB_PROCESS_LOST,
            (remote.events.single() as UvcProcessEvent.Error).code)
        assertEquals(1, remote.closed)
    }

    @Test fun cancelledBindingThatNeverConnectedFinishesWithoutProcessDeath() {
        val remote = FakeRemote()
        remote.session.start()
        remote.close()
        remote.expireDeadline()
        assertEquals(listOf("bind", "unbind"), remote.commands)
        assertEquals(1, remote.closed)
    }

    private class FakeRemote : UvcProcessSession.Transport {
        val commands = mutableListOf<String>()
        val events = mutableListOf<UvcProcessEvent>()
        var closed = 0
        private var deadline: Runnable? = null
        val session = UvcProcessSession(41, this, { task, _ -> deadline = task },
            { deadline = null }, events::add)

        override fun bind(): Boolean {
            commands += "bind"
            return true
        }

        override fun send(command: UvcCommand): Boolean {
            commands += command.name
            return true
        }

        override fun unbind() {
            commands += "unbind"
        }

        fun close() = session.close { closed++ }
        fun expireDeadline() = checkNotNull(deadline).run()
    }
}
