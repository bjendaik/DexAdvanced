package com.dexadvanced.gamemapper

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Linux evdev capability classifier and `struct input_event` binary parser.
 *
 * Used inside `GameMapperUserService` (Shizuku UID 2000, group `input`) to read physical
 * keyboard and mouse events via blocking `FileInputStream.read()` with zero polling and zero shell spawns.
 */
object EvdevInputParser {
    const val EV_SYN = 0x00
    const val EV_KEY = 0x01
    const val EV_REL = 0x02
    const val EV_ABS = 0x03

    const val SYN_REPORT = 0x00
    const val REL_X = 0x00
    const val REL_Y = 0x01

    private val EXCLUDED_NAME_TOKENS = listOf(
        "touchscreen",
        "sec_touchscreen",
        "sec_e-pen",
        "uinput",
        "dexadvanced",
        "spen",
        "virtual",
        "gpio-keys",
        "qpnp_pon",
        "pmic_pwrkey",
        "hall",
        "headset",
        "jack",
        "fingerprint",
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

    /** Parses Linux `/sys/class/input/eventN/device/capabilities/*` hex bitmask (MSB word first). */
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
     * Excludes touchscreens, power/volume GPIO keys, and virtual/uinput devices to avoid echo/duplicate input.
     */
    fun classifyDevice(
        deviceName: String?,
        evCapsHex: String?,
        keyCapsHex: String?,
        relCapsHex: String?,
        wordBits: Int = 64,
    ): DeviceRole {
        val lower = deviceName.orEmpty().trim().lowercase()
        if (lower.isNotEmpty() && EXCLUDED_NAME_TOKENS.any { lower.contains(it) }) {
            return DeviceRole.NONE
        }
        val hasEvKey = hasCapabilityBit(evCapsHex, EV_KEY, wordBits)
        val hasEvRel = hasCapabilityBit(evCapsHex, EV_REL, wordBits)

        val isKeyboard = hasEvKey &&
            hasCapabilityBit(keyCapsHex, InputBindings.EVDEV_W, wordBits) &&
            hasCapabilityBit(keyCapsHex, InputBindings.EVDEV_A, wordBits) &&
            hasCapabilityBit(keyCapsHex, InputBindings.EVDEV_S, wordBits) &&
            hasCapabilityBit(keyCapsHex, InputBindings.EVDEV_D, wordBits) &&
            hasCapabilityBit(keyCapsHex, InputBindings.EVDEV_SPACE, wordBits)

        val hasRelXY = hasEvRel &&
            hasCapabilityBit(relCapsHex, REL_X, wordBits) &&
            hasCapabilityBit(relCapsHex, REL_Y, wordBits)
        val hasMouseButtons = hasEvKey &&
            (hasCapabilityBit(keyCapsHex, InputBindings.EVDEV_BTN_LEFT, wordBits) ||
                hasCapabilityBit(keyCapsHex, InputBindings.EVDEV_BTN_RIGHT, wordBits))
        val isMouse = hasRelXY || hasMouseButtons

        return when {
            isKeyboard && isMouse -> DeviceRole.KEYBOARD_AND_MOUSE
            isKeyboard -> DeviceRole.KEYBOARD
            isMouse -> DeviceRole.MOUSE
            else -> DeviceRole.NONE
        }
    }

    /** Parses a 64-bit Linux `struct input_event` (24 bytes LE: tv_sec:8, tv_usec:8, type:2, code:2, value:4). */
    fun parseEvent64(bytes: ByteArray, offset: Int = 0): RawInputEvent? {
        if (offset < 0 || bytes.size - offset < 24) return null
        val bb = ByteBuffer.wrap(bytes, offset, 24).order(ByteOrder.LITTLE_ENDIAN)
        val type = bb.getShort(16).toInt() and 0xFFFF
        val code = bb.getShort(18).toInt() and 0xFFFF
        val value = bb.getInt(20)
        return RawInputEvent(type = type, code = code, value = value)
    }

    /** Parses a 32-bit Linux `struct input_event` (16 bytes LE: tv_sec:4, tv_usec:4, type:2, code:2, value:4). */
    fun parseEvent32(bytes: ByteArray, offset: Int = 0): RawInputEvent? {
        if (offset < 0 || bytes.size - offset < 16) return null
        val bb = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
        val type = bb.getShort(8).toInt() and 0xFFFF
        val code = bb.getShort(10).toInt() and 0xFFFF
        val value = bb.getInt(12)
        return RawInputEvent(type = type, code = code, value = value)
    }
}
