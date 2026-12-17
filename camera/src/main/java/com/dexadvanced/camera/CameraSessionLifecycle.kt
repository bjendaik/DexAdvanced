package com.dexadvanced.camera

/** Main-thread state. Retired sessions keep their lane until their backend confirms teardown. */
internal class CameraSessionLifecycle<T : Any> {
    private var activeLane: String? = null
    var current: T? = null
        private set
    private val closing = mutableMapOf<String, T>()

    fun open(lane: String, session: T) {
        check(current == null && !blocked(lane))
        activeLane = lane
        current = session
    }

    fun retire(): T? {
        val session = current ?: return null
        closing[checkNotNull(activeLane)] = session
        current = null
        activeLane = null
        return session
    }

    fun isCurrent(session: T): Boolean = current == session
    fun blocked(lane: String): Boolean = lane in closing
    fun retiring(lane: String): T? = closing[lane]
    fun retiring(): List<T> = closing.values.toList()

    fun finish(lane: String, session: T): Boolean = closing.remove(lane, session)
}

internal data class UsbReconnectTarget(val model: String, val serial: String?, val peers: Set<Int>) {
    fun candidate(sources: List<CameraSourceDescriptor>): CameraSourceDescriptor? {
        val matching = sources.filter { it.usbModelKey == model && it.usbDeviceId != null }
        if (serial != null) {
            val exact = matching.filter { it.usbSerial == serial }
            if (exact.isNotEmpty()) return exact.singleOrNull()
        }
        if (!matching.mapNotNull { it.usbDeviceId }.containsAll(peers)) return null
        return matching.filter { it.usbDeviceId !in peers && (serial == null || it.usbSerial == null) }.singleOrNull()
    }
}
