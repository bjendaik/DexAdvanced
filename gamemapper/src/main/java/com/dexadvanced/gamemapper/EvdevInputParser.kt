package com.dexadvanced.gamemapper

/**
 * Pure Linux evdev capability classifier, offset-safe `struct input_event` binary parser,
 * and zero-allocation stream packet decoder.
 *
 * Used inside `GameMapperUserService` (Shizuku UID 2000, group `input`) to read physical
 * keyboard and mouse events via blocking `FileInputStream.read()` with zero polling and zero shell spawns.
 */
object EvdevInputParser {
    const val EV_SYN = 0x00
    const val EV_KEY = 0x01
    const val EV_REL = 0x02
    const val EV_ABS = 0x03
    const val EV_MSC = 0x04

    const val SYN_REPORT = 0x00
    const val SYN_DROPPED = 0x03

    const val REL_X = 0x00
    const val REL_Y = 0x01
    const val REL_WHEEL = 0x08

    const val ABS_MT_POSITION_X = 0x35
    const val ABS_MT_POSITION_Y = 0x36

    const val STRUCT_SIZE_64 = 24
    const val STRUCT_SIZE_32 = 16

    private val EXCLUDED_EXACT_NAMES = setOf(
        "virtual",
    )

    private val EXCLUDED_NAME_TOKENS = listOf(
        "touchscreen",
        "sec_touchscreen",
        "sec_e-pen",
        "uinput",
        "dexadvanced",
        "spen",
        "virtual-search",
        "virtual_search",
        "virtual-touch",
        "virtual_touch",
        "gpio-keys",
        "qpnp_pon",
        "pmic_pwrkey",
        "hall",
        "headset",
        "jack",
        "fingerprint",
        "avrcp",
        "sec_key",
        "accdet",
    )

    private val NON_PRIMARY_ROLE_TOKENS = listOf(
        "consumer control",
        "system control",
        "wireless radio",
        "media control",
        "power button",
        "sleep button",
    )

    /** Returns true when a device name clearly denotes a touchscreen, stylus, synthetic injector, or system key. */
    fun isExcludedDeviceName(deviceName: String?): Boolean {
        val lower = deviceName.orEmpty().trim().lowercase()
        if (lower.isEmpty()) return false
        return lower in EXCLUDED_EXACT_NAMES || EXCLUDED_NAME_TOKENS.any { lower.contains(it) }
    }

    /** Returns true for secondary HID sub-nodes (consumer/media/system control) that should not be promoted via correlation. */
    fun isNonPrimarySubDeviceName(deviceName: String?): Boolean {
        val lower = deviceName.orEmpty().trim().lowercase()
        if (lower.isEmpty()) return false
        return NON_PRIMARY_ROLE_TOKENS.any { lower.contains(it) }
    }

    // Standard keyboard keys used to distinguish real physical keyboards / gaming keypads
    // from consumer-control, volume, power, or media-button-only devices.
    private val KEYBOARD_PROBE_KEYS = intArrayOf(
        InputBindings.EVDEV_W,
        InputBindings.EVDEV_A,
        InputBindings.EVDEV_S,
        InputBindings.EVDEV_D,
        InputBindings.EVDEV_Q,
        InputBindings.EVDEV_E,
        InputBindings.EVDEV_R,
        InputBindings.EVDEV_F,
        InputBindings.EVDEV_C,
        InputBindings.EVDEV_Z,
        InputBindings.EVDEV_X,
        InputBindings.EVDEV_G,
        InputBindings.EVDEV_T,
        InputBindings.EVDEV_B,
        InputBindings.EVDEV_M,
        InputBindings.EVDEV_SPACE,
        InputBindings.EVDEV_ENTER,
        InputBindings.EVDEV_ESC,
        InputBindings.EVDEV_TAB,
        InputBindings.EVDEV_LEFTSHIFT,
        InputBindings.EVDEV_LEFTCTRL,
        InputBindings.EVDEV_1,
        InputBindings.EVDEV_2,
        InputBindings.EVDEV_3,
        InputBindings.EVDEV_4,
        InputBindings.EVDEV_5,
        InputBindings.EVDEV_6,
        InputBindings.EVDEV_UP,
        InputBindings.EVDEV_DOWN,
        InputBindings.EVDEV_LEFT,
        InputBindings.EVDEV_RIGHT,
        InputBindings.EVDEV_F1,
        InputBindings.EVDEV_F8,
        InputBindings.EVDEV_F9,
    )

    private val MOUSE_BUTTON_KEYS = intArrayOf(
        InputBindings.EVDEV_BTN_LEFT,
        InputBindings.EVDEV_BTN_RIGHT,
        InputBindings.EVDEV_BTN_MIDDLE,
        InputBindings.EVDEV_BTN_SIDE,
        InputBindings.EVDEV_BTN_EXTRA,
    )

    enum class DeviceRole {
        NONE,
        KEYBOARD,
        MOUSE,
        KEYBOARD_AND_MOUSE,
    }

    data class RawInputEvent(
        val type: Int,
        val code: Int,
        val value: Int,
    )

    interface StreamEventListener {
        fun onKey(code: Int, value: Int) {}
        fun onRelativeMove(dx: Int, dy: Int) {}
        fun onSyncDropped() {}
    }

    /** Parses Linux `/sys/class/input/eventN/device/capabilities` hex bitmasks (MSB word first). */
    fun hasCapabilityBit(capsHex: String?, bitCode: Int, wordBits: Int = 64): Boolean {
        if (capsHex.isNullOrBlank() || bitCode < 0) return false
        val words = capsHex.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        val bitsPerWord = if (wordBits == 32) 32 else 64
        val wordIndexFromLsb = bitCode / bitsPerWord
        val bitInWord = bitCode % bitsPerWord
        val arrIdx = words.size - 1 - wordIndexFromLsb
        if (arrIdx < 0 || arrIdx >= words.size) return false
        val wordVal = words[arrIdx].toULongOrNull(16) ?: return false
        return ((wordVal shr bitInWord) and 1UL) != 0UL
    }

    /**
     * Classifies an evdev node into KEYBOARD, MOUSE, KEYBOARD_AND_MOUSE, or NONE.
     *
     * Supports USB/Bluetooth keyboards, compact/one-handed gaming keypads, USB/Bluetooth mice,
     * and combined keyboard/mouse receivers while excluding touchscreens, styli, system GPIO/power
     * buttons, and virtual/uinput devices that could create feedback loops.
     */
    fun classifyDevice(
        deviceName: String?,
        evCapsHex: String?,
        keyCapsHex: String?,
        relCapsHex: String?,
        wordBits: Int = 64,
        absCapsHex: String? = null,
    ): DeviceRole {
        if (isExcludedDeviceName(deviceName)) {
            return DeviceRole.NONE
        }

        val hasEvKey = hasCapabilityBit(evCapsHex, EV_KEY, wordBits)
        val hasEvRel = hasCapabilityBit(evCapsHex, EV_REL, wordBits)
        val hasEvAbs = hasCapabilityBit(evCapsHex, EV_ABS, wordBits)

        val hasRelXY = hasEvRel &&
            hasCapabilityBit(relCapsHex, REL_X, wordBits) &&
            hasCapabilityBit(relCapsHex, REL_Y, wordBits)

        // Pure multi-touch digitizers / touchscreens report ABS_MT_POSITION_X/Y without REL_X/Y.
        val isMultiTouchDigitizer = hasEvAbs &&
            hasCapabilityBit(absCapsHex, ABS_MT_POSITION_X, wordBits) &&
            hasCapabilityBit(absCapsHex, ABS_MT_POSITION_Y, wordBits)

        var matchedKeyboardKeys = 0
        if (hasEvKey && !keyCapsHex.isNullOrBlank()) {
            for (keyCode in KEYBOARD_PROBE_KEYS) {
                if (hasCapabilityBit(keyCapsHex, keyCode, wordBits)) {
                    matchedKeyboardKeys++
                    if (matchedKeyboardKeys >= 4) break
                }
            }
        }
        val isKeyboard = hasEvKey && matchedKeyboardKeys >= 4 && !isMultiTouchDigitizer

        val hasMouseButtons = hasEvKey && MOUSE_BUTTON_KEYS.any { hasCapabilityBit(keyCapsHex, it, wordBits) }
        // Exclude pure touchpads/touchscreens unless they expose REL_X/Y or real mouse buttons without MT digitizer.
        val isMouse = hasRelXY || (hasMouseButtons && !isMultiTouchDigitizer)

        return when {
            isKeyboard && isMouse -> DeviceRole.KEYBOARD_AND_MOUSE
            isKeyboard -> DeviceRole.KEYBOARD
            isMouse -> DeviceRole.MOUSE
            else -> DeviceRole.NONE
        }
    }

    /**
     * Parses a 64-bit Linux `struct input_event` (24 bytes LE: tv_sec:8, tv_usec:8, type:2, code:2, value:4)
     * strictly relative to [offset].
     */
    fun parseEvent64(bytes: ByteArray, offset: Int = 0): RawInputEvent? {
        if (offset < 0 || bytes.size - offset < STRUCT_SIZE_64) return null
        val type = readUInt16LE(bytes, offset + 16)
        val code = readUInt16LE(bytes, offset + 18)
        val value = readInt32LE(bytes, offset + 20)
        return RawInputEvent(type = type, code = code, value = value)
    }

    /**
     * Parses a 32-bit Linux `struct input_event` (16 bytes LE: tv_sec:4, tv_usec:4, type:2, code:2, value:4)
     * strictly relative to [offset].
     */
    fun parseEvent32(bytes: ByteArray, offset: Int = 0): RawInputEvent? {
        if (offset < 0 || bytes.size - offset < STRUCT_SIZE_32) return null
        val type = readUInt16LE(bytes, offset + 8)
        val code = readUInt16LE(bytes, offset + 10)
        val value = readInt32LE(bytes, offset + 12)
        return RawInputEvent(type = type, code = code, value = value)
    }

    fun parseEvent(bytes: ByteArray, offset: Int, is64Bit: Boolean): RawInputEvent? =
        if (is64Bit) parseEvent64(bytes, offset) else parseEvent32(bytes, offset)

    fun readUInt16LE(bytes: ByteArray, pos: Int): Int {
        val b0 = bytes[pos].toInt() and 0xFF
        val b1 = bytes[pos + 1].toInt() and 0xFF
        return b0 or (b1 shl 8)
    }

    fun readInt32LE(bytes: ByteArray, pos: Int): Int {
        val b0 = bytes[pos].toInt() and 0xFF
        val b1 = bytes[pos + 1].toInt() and 0xFF
        val b2 = bytes[pos + 2].toInt() and 0xFF
        val b3 = bytes[pos + 3].toInt() and 0xFF
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    /**
     * Stateful, zero-allocation evdev stream packet decoder.
     *
     * Handles:
     * - Multiple `struct input_event` records in a single read buffer.
     * - Partial / split event structures carried cleanly across reads.
     * - `EV_MSC` and other metadata events without disturbing subsequent `EV_KEY` / `EV_REL` / `EV_SYN`.
     * - Accumulation of multiple `EV_REL` deltas flushed once per `SYN_REPORT`.
     * - Safe `SYN_DROPPED` recovery: discards corrupted pending deltas, ignores the remainder of
     *   the dropped frame until the recovery `SYN_REPORT`, and signals `onSyncDropped()`.
     */
    class StreamDecoder(val is64Bit: Boolean) {
        val structSize: Int = if (is64Bit) STRUCT_SIZE_64 else STRUCT_SIZE_32
        private val carry = ByteArray(structSize)
        private var carryLen: Int = 0
        private var pendingDx: Int = 0
        private var pendingDy: Int = 0
        private var droppingUntilSynReport: Boolean = false

        fun reset() {
            carryLen = 0
            pendingDx = 0
            pendingDy = 0
            droppingUntilSynReport = false
        }

        fun feed(bytes: ByteArray, length: Int, listener: StreamEventListener) {
            val safeLen = length.coerceIn(0, bytes.size)
            if (safeLen == 0) return

            var offset = 0
            if (carryLen > 0) {
                val needed = structSize - carryLen
                val take = minOf(needed, safeLen)
                System.arraycopy(bytes, 0, carry, carryLen, take)
                carryLen += take
                offset += take
                if (carryLen == structSize) {
                    dispatchRecord(carry, 0, listener)
                    carryLen = 0
                }
            }

            while (offset + structSize <= safeLen) {
                dispatchRecord(bytes, offset, listener)
                offset += structSize
            }

            val remaining = safeLen - offset
            if (remaining > 0) {
                System.arraycopy(bytes, offset, carry, 0, remaining)
                carryLen = remaining
            }
        }

        private fun dispatchRecord(buf: ByteArray, pos: Int, listener: StreamEventListener) {
            val typeOffset = if (is64Bit) 16 else 8
            val type = readUInt16LE(buf, pos + typeOffset)
            val code = readUInt16LE(buf, pos + typeOffset + 2)
            val value = readInt32LE(buf, pos + typeOffset + 4)

            when (type) {
                EV_SYN -> {
                    when (code) {
                        SYN_DROPPED -> {
                            pendingDx = 0
                            pendingDy = 0
                            droppingUntilSynReport = true
                            listener.onSyncDropped()
                        }
                        SYN_REPORT -> {
                            if (droppingUntilSynReport) {
                                pendingDx = 0
                                pendingDy = 0
                                droppingUntilSynReport = false
                            } else if (pendingDx != 0 || pendingDy != 0) {
                                val dx = pendingDx
                                val dy = pendingDy
                                pendingDx = 0
                                pendingDy = 0
                                listener.onRelativeMove(dx, dy)
                            }
                        }
                    }
                }
                EV_KEY -> {
                    if (!droppingUntilSynReport) {
                        listener.onKey(code, value)
                    }
                }
                EV_REL -> {
                    if (!droppingUntilSynReport) {
                        when (code) {
                            REL_X -> pendingDx += value
                            REL_Y -> pendingDy += value
                        }
                    }
                }
                else -> Unit // EV_MSC, EV_ABS, etc. intentionally ignored without affecting later events.
            }
        }
    }
}
