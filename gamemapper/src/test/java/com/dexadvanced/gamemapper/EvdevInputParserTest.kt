package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EvdevInputParserTest {

    private fun hexMaskForBits(vararg bits: Int, wordBits: Int = 64): String {
        val maxBit = bits.maxOrNull() ?: 0
        val wordCount = (maxBit / wordBits) + 1
        val words = LongArray(wordCount)
        for (bit in bits) {
            val idxFromLsb = bit / wordBits
            val offset = bit % wordBits
            words[wordCount - 1 - idxFromLsb] = words[wordCount - 1 - idxFromLsb] or (1L shl offset)
        }
        return words.joinToString(" ") { java.lang.Long.toHexString(it) }
    }

    private fun encode64(type: Int, code: Int, value: Int, sec: Long = 1L, usec: Long = 2L): ByteArray =
        ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(sec)
            putLong(usec)
            putShort(type.toShort())
            putShort(code.toShort())
            putInt(value)
        }.array()

    private fun encode32(type: Int, code: Int, value: Int, sec: Int = 1, usec: Int = 2): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(sec)
            putInt(usec)
            putShort(type.toShort())
            putShort(code.toShort())
            putInt(value)
        }.array()

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArray(chunks.sumOf { it.size })
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    @Test
    fun classifyDevice_detectsUsbBluetoothComboAndCompactKeypads_excludesTouchscreenAndVirtual() {
        val evKeyOnly = hexMaskForBits(EvdevInputParser.EV_SYN, EvdevInputParser.EV_KEY)
        val fullKbCaps = hexMaskForBits(
            InputBindings.EVDEV_W,
            InputBindings.EVDEV_A,
            InputBindings.EVDEV_S,
            InputBindings.EVDEV_D,
            InputBindings.EVDEV_SPACE,
        )
        assertEquals(
            EvdevInputParser.DeviceRole.KEYBOARD,
            EvdevInputParser.classifyDevice("Logitech USB Keyboard", evKeyOnly, fullKbCaps, "0"),
        )

        // Compact one-handed Bluetooth gaming keypad (missing Space, has W/A/S/D/Q/E) must still be accepted
        val keypadCaps = hexMaskForBits(
            InputBindings.EVDEV_W,
            InputBindings.EVDEV_A,
            InputBindings.EVDEV_S,
            InputBindings.EVDEV_D,
            InputBindings.EVDEV_Q,
            InputBindings.EVDEV_E,
        )
        assertEquals(
            EvdevInputParser.DeviceRole.KEYBOARD,
            EvdevInputParser.classifyDevice("Keychron BT Keypad", evKeyOnly, keypadCaps, "0"),
        )

        // Combined USB keyboard+mouse receiver
        val evCombo = hexMaskForBits(EvdevInputParser.EV_SYN, EvdevInputParser.EV_KEY, EvdevInputParser.EV_REL)
        val comboKeyCaps = hexMaskForBits(
            InputBindings.EVDEV_W,
            InputBindings.EVDEV_A,
            InputBindings.EVDEV_S,
            InputBindings.EVDEV_D,
            InputBindings.EVDEV_BTN_LEFT,
            InputBindings.EVDEV_BTN_RIGHT,
            InputBindings.EVDEV_BTN_MIDDLE,
        )
        val mouseRelCaps = hexMaskForBits(EvdevInputParser.REL_X, EvdevInputParser.REL_Y)
        assertEquals(
            EvdevInputParser.DeviceRole.KEYBOARD_AND_MOUSE,
            EvdevInputParser.classifyDevice("Logitech Unifying Receiver", evCombo, comboKeyCaps, mouseRelCaps),
        )

        // Mouse with side buttons only
        val sideBtnCaps = hexMaskForBits(InputBindings.EVDEV_BTN_LEFT, InputBindings.EVDEV_BTN_SIDE, InputBindings.EVDEV_BTN_EXTRA)
        assertEquals(
            EvdevInputParser.DeviceRole.MOUSE,
            EvdevInputParser.classifyDevice("Razer Viper BT Mouse", evCombo, sideBtnCaps, mouseRelCaps),
        )

        // Multi-touch touchscreen digitizer (ABS_MT_POSITION_X/Y) excluded even with generic name
        val evAbsKey = hexMaskForBits(EvdevInputParser.EV_SYN, EvdevInputParser.EV_KEY, EvdevInputParser.EV_ABS)
        val mtAbsCaps = hexMaskForBits(EvdevInputParser.ABS_MT_POSITION_X, EvdevInputParser.ABS_MT_POSITION_Y)
        assertEquals(
            EvdevInputParser.DeviceRole.NONE,
            EvdevInputParser.classifyDevice("fts_ts_panel", evAbsKey, fullKbCaps, "0", 64, mtAbsCaps),
        )

        // Consumer/power button device with only 1 key must be excluded
        val singleKeyCaps = hexMaskForBits(InputBindings.EVDEV_ESC)
        assertEquals(
            EvdevInputParser.DeviceRole.NONE,
            EvdevInputParser.classifyDevice("System Control", evKeyOnly, singleKeyCaps, "0"),
        )

        // Virtual / uinput / touchscreen named devices excluded to prevent feedback loops
        assertEquals(
            EvdevInputParser.DeviceRole.NONE,
            EvdevInputParser.classifyDevice("dexadvanced-uinput-mouse", evCombo, sideBtnCaps, mouseRelCaps),
        )
        assertEquals(
            EvdevInputParser.DeviceRole.NONE,
            EvdevInputParser.classifyDevice("sec_touchscreen", evKeyOnly, fullKbCaps, "0"),
        )
        assertEquals(
            EvdevInputParser.DeviceRole.NONE,
            EvdevInputParser.classifyDevice("Virtual", evKeyOnly, fullKbCaps, "0"),
        )
        // Physical Bluetooth HID device whose name includes "virtual" must NOT be blindly rejected
        assertEquals(
            EvdevInputParser.DeviceRole.KEYBOARD,
            EvdevInputParser.classifyDevice("Keychron Virtual BT Keyboard", evKeyOnly, fullKbCaps, "0"),
        )
    }

    @Test
    fun parseEvent64And32_decodesNonZeroOffsetsWithoutRepeatingFirstEvent() {
        val buf64 = concat(
            encode64(EvdevInputParser.EV_MSC, 0x04, 0x7001a), // offset 0
            encode64(EvdevInputParser.EV_KEY, InputBindings.EVDEV_W, 1), // offset 24
            encode64(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0), // offset 48
            encode64(EvdevInputParser.EV_KEY, InputBindings.EVDEV_W, 0), // offset 72
        )
        val e0 = EvdevInputParser.parseEvent64(buf64, 0)
        val e1 = EvdevInputParser.parseEvent64(buf64, 24)
        val e2 = EvdevInputParser.parseEvent64(buf64, 48)
        val e3 = EvdevInputParser.parseEvent64(buf64, 72)
        assertNotNull(e0); assertNotNull(e1); assertNotNull(e2); assertNotNull(e3)

        assertEquals(EvdevInputParser.RawInputEvent(EvdevInputParser.EV_MSC, 0x04, 0x7001a), e0)
        assertEquals(EvdevInputParser.RawInputEvent(EvdevInputParser.EV_KEY, InputBindings.EVDEV_W, 1), e1)
        assertEquals(EvdevInputParser.RawInputEvent(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0), e2)
        assertEquals(EvdevInputParser.RawInputEvent(EvdevInputParser.EV_KEY, InputBindings.EVDEV_W, 0), e3)
        assertNull(EvdevInputParser.parseEvent64(buf64, 80)) // partial tail
        assertNull(EvdevInputParser.parseEvent64(buf64, -1))

        val buf32 = concat(
            encode32(EvdevInputParser.EV_REL, EvdevInputParser.REL_X, -15), // offset 0
            encode32(EvdevInputParser.EV_REL, EvdevInputParser.REL_Y, 27), // offset 16
            encode32(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0), // offset 32
        )
        assertEquals(EvdevInputParser.RawInputEvent(EvdevInputParser.EV_REL, EvdevInputParser.REL_X, -15), EvdevInputParser.parseEvent32(buf32, 0))
        assertEquals(EvdevInputParser.RawInputEvent(EvdevInputParser.EV_REL, EvdevInputParser.REL_Y, 27), EvdevInputParser.parseEvent32(buf32, 16))
        assertEquals(EvdevInputParser.RawInputEvent(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0), EvdevInputParser.parseEvent32(buf32, 32))
        assertNull(EvdevInputParser.parseEvent32(buf32, 40))
    }

    @Test
    fun streamDecoder_handlesMscKeyDownKeyUpMultiRelAndPartialBuffers_64And32Bit() {
        for (is64 in listOf(true, false)) {
            fun enc(t: Int, c: Int, v: Int) = if (is64) encode64(t, c, v) else encode32(t, c, v)
            val stream = concat(
                // Real Linux keyboard DOWN packet: EV_MSC + EV_KEY(1) + SYN_REPORT
                enc(EvdevInputParser.EV_MSC, 4, 0x7001a),
                enc(EvdevInputParser.EV_KEY, InputBindings.EVDEV_W, 1),
                enc(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0),
                // Multi-event mouse packet: REL_X + REL_Y + REL_X + SYN_REPORT
                enc(EvdevInputParser.EV_REL, EvdevInputParser.REL_X, 6),
                enc(EvdevInputParser.EV_REL, EvdevInputParser.REL_Y, -4),
                enc(EvdevInputParser.EV_REL, EvdevInputParser.REL_X, 4),
                enc(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0),
                // Second separate mouse packet
                enc(EvdevInputParser.EV_REL, EvdevInputParser.REL_Y, 9),
                enc(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0),
                // Keyboard UP packet
                enc(EvdevInputParser.EV_MSC, 4, 0x7001a),
                enc(EvdevInputParser.EV_KEY, InputBindings.EVDEV_W, 0),
                enc(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0),
            )

            val keys = mutableListOf<Pair<Int, Int>>()
            val moves = mutableListOf<Pair<Int, Int>>()
            val decoder = EvdevInputParser.StreamDecoder(is64Bit = is64)
            val listener = object : EvdevInputParser.StreamEventListener {
                override fun onKey(code: Int, value: Int) { keys += code to value }
                override fun onRelativeMove(dx: Int, dy: Int) { moves += dx to dy }
            }

            // Feed in uneven partial chunks (7 bytes at a time) to stress carry-buffer assembly!
            var pos = 0
            while (pos < stream.size) {
                val len = minOf(7, stream.size - pos)
                val slice = stream.copyOfRange(pos, pos + len)
                decoder.feed(slice, slice.size, listener)
                pos += len
            }

            assertEquals(listOf(InputBindings.EVDEV_W to 1, InputBindings.EVDEV_W to 0), keys)
            assertEquals(listOf(10 to -4, 0 to 9), moves)
        }
    }

    @Test
    fun streamDecoder_recoversSafelyFromSynDroppedWithoutCorruptingNextEvents() {
        val decoder = EvdevInputParser.StreamDecoder(is64Bit = true)
        val keys = mutableListOf<Pair<Int, Int>>()
        val moves = mutableListOf<Pair<Int, Int>>()
        var droppedCount = 0
        val listener = object : EvdevInputParser.StreamEventListener {
            override fun onKey(code: Int, value: Int) { keys += code to value }
            override fun onRelativeMove(dx: Int, dy: Int) { moves += dx to dy }
            override fun onSyncDropped() { droppedCount++ }
        }

        val packet = concat(
            // Partial mouse delta before queue overflow -> must be discarded on SYN_DROPPED
            encode64(EvdevInputParser.EV_REL, EvdevInputParser.REL_X, 99),
            encode64(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_DROPPED, 0),
            // Events before recovery SYN_REPORT -> ignored
            encode64(EvdevInputParser.EV_KEY, InputBindings.EVDEV_SPACE, 1),
            encode64(EvdevInputParser.EV_REL, EvdevInputParser.REL_Y, 55),
            encode64(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0),
            // Clean events after recovery -> delivered normally
            encode64(EvdevInputParser.EV_KEY, InputBindings.EVDEV_D, 1),
            encode64(EvdevInputParser.EV_REL, EvdevInputParser.REL_X, -7),
            encode64(EvdevInputParser.EV_SYN, EvdevInputParser.SYN_REPORT, 0),
        )
        decoder.feed(packet, packet.size, listener)

        assertEquals(1, droppedCount)
        assertEquals(listOf(InputBindings.EVDEV_D to 1), keys)
        assertEquals(listOf(-7 to 0), moves)
        assertTrue(moves.none { it.first == 99 || it.second == 55 })
    }
}
