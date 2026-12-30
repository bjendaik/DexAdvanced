package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EvdevInputParserTest {

    private fun hexMaskForBits(vararg bits: Int): String {
        val maxBit = bits.maxOrNull() ?: 0
        val wordCount = (maxBit / 64) + 1
        val words = LongArray(wordCount)
        for (bit in bits) {
            val idxFromLsb = bit / 64
            val offset = bit % 64
            words[wordCount - 1 - idxFromLsb] = words[wordCount - 1 - idxFromLsb] or (1L shl offset)
        }
        return words.joinToString(" ") { java.lang.Long.toHexString(it) }
    }

    @Test
    fun classifyDevice_detectsPhysicalKeyboardAndMouse_excludesTouchscreenAndVirtual() {
        val evKeyOnly = hexMaskForBits(EvdevInputParser.EV_SYN, EvdevInputParser.EV_KEY)
        val kbKeyCaps = hexMaskForBits(
            InputBindings.EVDEV_W,
            InputBindings.EVDEV_A,
            InputBindings.EVDEV_S,
            InputBindings.EVDEV_D,
            InputBindings.EVDEV_SPACE,
        )
        assertEquals(
            EvdevInputParser.DeviceRole.KEYBOARD,
            EvdevInputParser.classifyDevice("Logitech USB Keyboard", evKeyOnly, kbKeyCaps, "0"),
        )

        val evMouse = hexMaskForBits(EvdevInputParser.EV_SYN, EvdevInputParser.EV_KEY, EvdevInputParser.EV_REL)
        val mouseKeyCaps = hexMaskForBits(InputBindings.EVDEV_BTN_LEFT, InputBindings.EVDEV_BTN_RIGHT)
        val mouseRelCaps = hexMaskForBits(EvdevInputParser.REL_X, EvdevInputParser.REL_Y)
        assertEquals(
            EvdevInputParser.DeviceRole.MOUSE,
            EvdevInputParser.classifyDevice("Razer Viper Mouse", evMouse, mouseKeyCaps, mouseRelCaps),
        )

        // Virtual / touchscreen devices must be excluded to prevent echo loops
        assertEquals(
            EvdevInputParser.DeviceRole.NONE,
            EvdevInputParser.classifyDevice("dexadvanced-uinput-mouse", evMouse, mouseKeyCaps, mouseRelCaps),
        )
        assertEquals(
            EvdevInputParser.DeviceRole.NONE,
            EvdevInputParser.classifyDevice("sec_touchscreen", evKeyOnly, kbKeyCaps, "0"),
        )
    }

    @Test
    fun parseEvent64And32_decodesTypeCodeValueAccurately() {
        val b64 = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(1234L)
            putLong(5678L)
            putShort(EvdevInputParser.EV_REL.toShort())
            putShort(EvdevInputParser.REL_X.toShort())
            putInt(-18)
        }.array()
        val ev64 = EvdevInputParser.parseEvent64(b64, 0)
        assertNotNull(ev64)
        assertEquals(EvdevInputParser.EV_REL, ev64!!.type)
        assertEquals(EvdevInputParser.REL_X, ev64.code)
        assertEquals(-18, ev64.value)

        val b32 = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(100)
            putInt(200)
            putShort(EvdevInputParser.EV_KEY.toShort())
            putShort(InputBindings.EVDEV_F9.toShort())
            putInt(1)
        }.array()
        val ev32 = EvdevInputParser.parseEvent32(b32, 0)
        assertNotNull(ev32)
        assertEquals(EvdevInputParser.EV_KEY, ev32!!.type)
        assertEquals(InputBindings.EVDEV_F9, ev32.code)
        assertEquals(1, ev32.value)
    }
}
