package com.dexadvanced.camera

internal enum class UvcCommand { HELLO, OPEN, FRAME, CLOSE, EXIT }

internal sealed interface UvcProcessEvent {
    data class Opened(val config: CameraStreamConfig) : UvcProcessEvent
    data class Capabilities(val profiles: List<CameraStreamProfile>) : UvcProcessEvent
    data class Signal(val present: Boolean) : UvcProcessEvent
    data class Error(val code: CameraErrorCode, val detail: String?) : UvcProcessEvent
    data object Closed : UvcProcessEvent
}

/** Confined to the client IPC handler. Only binder death can release a bound session. */
internal class UvcProcessSession(
    private val generation: Long,
    private val transport: Transport,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val notify: (UvcProcessEvent) -> Unit,
) {
    interface Transport {
        fun bind(): Boolean
        fun send(command: UvcCommand): Boolean
        fun unbind()
    }

    private enum class Phase { NEW, BINDING, OPENING, STREAMING, CLOSING, EXITING, FINISHED }

    private var phase = Phase.NEW
    private var closing: (() -> Unit)? = null
    private var bound = false
    private var endpoint = false
    private val deadline = Runnable {
        when (phase) {
            Phase.BINDING -> bindingEnded()
            Phase.OPENING -> fail("USB camera process did not open in time")
            Phase.CLOSING -> if (endpoint) exit() else finish()
            else -> Unit
        }
    }

    fun start() {
        check(phase == Phase.NEW)
        phase = Phase.BINDING
        schedule(deadline, BIND_TIMEOUT_MS)
        bound = transport.bind()
        if (!bound) {
            fail("USB camera process could not be bound")
            finish()
        }
    }

    fun connected() {
        if (phase == Phase.FINISHED) return
        endpoint = true
        if (!transport.send(UvcCommand.HELLO)) {
            fail("USB camera process could not be reached")
            exit()
            return
        }
        if (phase != Phase.BINDING) {
            exit()
            return
        }
        cancel(deadline)
        phase = Phase.OPENING
        schedule(deadline, OPEN_TIMEOUT_MS)
        if (!transport.send(UvcCommand.OPEN)) fail("USB camera open could not be delivered")
    }

    fun disconnected() {
        if (!endpoint) {
            bindingEnded()
            return
        }
        if (phase in setOf(Phase.BINDING, Phase.OPENING, Phase.STREAMING)) {
            fail("USB camera service disconnected")
        }
        if (phase == Phase.CLOSING) exit()
    }

    fun bindingEnded() {
        if (endpoint) return
        // No binder was acquired, so this attempt never handed off a Surface or opened USB.
        fail("USB camera service was unavailable")
        finish()
    }

    fun binderDied() {
        if (phase in setOf(Phase.BINDING, Phase.OPENING, Phase.STREAMING)) {
            notify(UvcProcessEvent.Error(CameraErrorCode.USB_PROCESS_LOST, null))
        }
        finish()
    }

    fun event(eventGeneration: Long, event: UvcProcessEvent) {
        if (eventGeneration != generation) return
        when (event) {
            is UvcProcessEvent.Opened -> if (phase == Phase.OPENING) {
                cancel(deadline)
                phase = Phase.STREAMING
                notify(event)
            }
            is UvcProcessEvent.Capabilities -> if (phase == Phase.OPENING) notify(event)
            is UvcProcessEvent.Signal -> if (phase == Phase.STREAMING) notify(event)
            is UvcProcessEvent.Error -> if (phase == Phase.OPENING || phase == Phase.STREAMING) {
                notify(event)
                beginClose()
            }
            UvcProcessEvent.Closed -> if (phase == Phase.CLOSING) exit()
        }
    }

    fun frameRendered() {
        if (phase == Phase.STREAMING) transport.send(UvcCommand.FRAME)
    }

    fun close(onClosed: () -> Unit) {
        if (phase == Phase.FINISHED) {
            onClosed()
            return
        }
        closing = onClosed
        when (phase) {
            Phase.BINDING -> {
                // No native work was sent. Once the binder arrives, authenticate and exit it.
                phase = Phase.CLOSING
            }
            Phase.OPENING, Phase.STREAMING -> beginClose()
            else -> Unit
        }
    }

    private fun beginClose() {
        cancel(deadline)
        phase = Phase.CLOSING
        schedule(deadline, CLOSE_TIMEOUT_MS)
        if (!transport.send(UvcCommand.CLOSE)) exit()
    }

    private fun fail(detail: String) {
        if (phase in setOf(Phase.CLOSING, Phase.EXITING, Phase.FINISHED)) return
        notify(UvcProcessEvent.Error(CameraErrorCode.USB_PROCESS_LOST, detail))
        if (phase == Phase.BINDING) {
            phase = Phase.CLOSING
            cancel(deadline)
        } else {
            exit()
        }
    }

    private fun exit() {
        if (phase == Phase.EXITING || phase == Phase.FINISHED) return
        phase = Phase.EXITING
        cancel(deadline)
        // Drop AUTO_CREATE before asking this exact binder to exit; keep its death registration.
        unbind()
        transport.send(UvcCommand.EXIT)
    }

    private fun finish() {
        phase = Phase.FINISHED
        cancel(deadline)
        unbind()
        closing?.invoke()
        closing = null
    }

    private fun unbind() {
        if (bound) {
            bound = false
            transport.unbind()
        }
    }

    companion object {
        private const val BIND_TIMEOUT_MS = 4_000L
        private const val OPEN_TIMEOUT_MS = 8_000L
        internal const val CLOSE_TIMEOUT_MS = 1_500L
    }
}
