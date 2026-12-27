package com.dexadvanced.cursorfx

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * DEV.10 Unit Tests:
 * - Mouse Click Highlight rising-edge detection (left/right, double click, rapid click, no move triggers).
 * - Passive Linux evdev capability & 64-bit / 32-bit `struct input_event` parsing.
 * - Independent Left/Right click HEX color parsing and formatting.
 * - Real-size cursor preview `dp` sizing synchronized with Samsung DeX pointer size & display density.
 * - DEV.9 -> DEV.10 direct effect selection migration (`No effect` vs active effect, preserving saved colors).
 * - Counter wrap-around and Samsung pointer-size-synced ripple radius calculation.
 */
class CursorFxDev10Test {

    @Test
    fun clickEdgeTracker_emitsOncePerPress_supportsDoubleClickAndIgnoresDragMove() {
        val tracker = CursorClickHighlight.ClickEdgeTracker()

        // Pure mouse hover/move never fires click highlight
        assertNull(tracker.onMotionEvent(CursorClickHighlight.ACTION_HOVER_MOVE, 0, 0))
        assertNull(tracker.onMotionEvent(CursorClickHighlight.ACTION_MOVE, 0, 0))

        // Left button press -> emits LEFT once
        assertEquals(
            CursorClickHighlight.ClickButton.LEFT,
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_PRESS,
                CursorClickHighlight.BUTTON_PRIMARY,
                CursorClickHighlight.BUTTON_PRIMARY,
            ),
        )
        // Duplicate press or drag moves while held -> must NOT re-emit
        assertNull(
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_PRESS,
                CursorClickHighlight.BUTTON_PRIMARY,
                CursorClickHighlight.BUTTON_PRIMARY,
            ),
        )
        assertNull(
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_MOVE,
                0,
                CursorClickHighlight.BUTTON_PRIMARY,
            ),
        )
        // Release
        assertNull(
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_RELEASE,
                CursorClickHighlight.BUTTON_PRIMARY,
                0,
            ),
        )

        // Second click (double click) -> emits LEFT again
        assertEquals(
            CursorClickHighlight.ClickButton.LEFT,
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_PRESS,
                CursorClickHighlight.BUTTON_PRIMARY,
                CursorClickHighlight.BUTTON_PRIMARY,
            ),
        )
        assertNull(
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_RELEASE,
                CursorClickHighlight.BUTTON_PRIMARY,
                0,
            ),
        )

        // Right button press -> emits RIGHT once
        assertEquals(
            CursorClickHighlight.ClickButton.RIGHT,
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_PRESS,
                CursorClickHighlight.BUTTON_SECONDARY,
                CursorClickHighlight.BUTTON_SECONDARY,
            ),
        )
        assertNull(
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_RELEASE,
                CursorClickHighlight.BUTTON_SECONDARY,
                0,
            ),
        )
    }

    @Test
    fun clickEdgeTracker_handlesActionDownFallbackAndCancel() {
        val tracker = CursorClickHighlight.ClickEdgeTracker()
        assertEquals(
            CursorClickHighlight.ClickButton.RIGHT,
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_DOWN,
                0,
                CursorClickHighlight.BUTTON_SECONDARY,
            ),
        )
        // Subsequent ACTION_BUTTON_PRESS while already down does not double-fire
        assertNull(
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_BUTTON_PRESS,
                CursorClickHighlight.BUTTON_SECONDARY,
                CursorClickHighlight.BUTTON_SECONDARY,
            ),
        )
        // Cancel clears state so next click works
        assertNull(tracker.onMotionEvent(CursorClickHighlight.ACTION_CANCEL, 0, 0))
        assertEquals(
            CursorClickHighlight.ClickButton.RIGHT,
            tracker.onMotionEvent(
                CursorClickHighlight.ACTION_DOWN,
                0,
                CursorClickHighlight.BUTTON_SECONDARY,
            ),
        )
    }

    @Test
    fun evdevMouseParser_detectsMouseButtonsCapability64And32Bit() {
        // BTN_LEFT = 272 -> word 4, bit 16 (0x10000); BTN_RIGHT = 273 -> bit 17 (0x20000) in 64-bit words
        val mouseCaps64 = "70000 0 0 0 0"
        assertTrue(CursorClickHighlight.EvdevMouseParser.hasMouseButtonsCapability(mouseCaps64, wordBits = 64))

        // Typical keyboard capability (only bits 0..255) -> no BTN_LEFT/BTN_RIGHT
        val keyboardCaps64 = "1000000000007 ff9f207ac14057ff febeffdfffefffff fffffffffffffffe"
        assertFalse(CursorClickHighlight.EvdevMouseParser.hasMouseButtonsCapability(keyboardCaps64, wordBits = 64))

        // Empty or touchscreen-only -> false
        assertFalse(CursorClickHighlight.EvdevMouseParser.hasMouseButtonsCapability("", wordBits = 64))
        assertFalse(CursorClickHighlight.EvdevMouseParser.hasMouseButtonsCapability("400 0 0 0 0 0", wordBits = 64))

        // 32-bit word layout: 272 / 32 = word 8, bit 16 (0x10000) -> 9 words total
        val mouseCaps32 = "30000 0 0 0 0 0 0 0 0"
        assertTrue(CursorClickHighlight.EvdevMouseParser.hasMouseButtonsCapability(mouseCaps32, wordBits = 32))
    }

    @Test
    fun evdevMouseParser_parses64BitAnd32BitInputEvents() {
        fun buildEvent64(type: Int, code: Int, value: Int): ByteArray =
            ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(1234L)
                .putLong(5678L)
                .putShort(type.toShort())
                .putShort(code.toShort())
                .putInt(value)
                .array()

        fun buildEvent32(type: Int, code: Int, value: Int): ByteArray =
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(1234)
                .putInt(5678)
                .putShort(type.toShort())
                .putShort(code.toShort())
                .putInt(value)
                .array()

        // 64-bit down events
        assertEquals(
            CursorClickHighlight.ClickButton.LEFT,
            CursorClickHighlight.EvdevMouseParser.parseInputEvent64(
                buildEvent64(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_LEFT, 1),
            ),
        )
        assertEquals(
            CursorClickHighlight.ClickButton.RIGHT,
            CursorClickHighlight.EvdevMouseParser.parseInputEvent64(
                buildEvent64(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_RIGHT, 1),
            ),
        )
        // Release (0), repeat (2), relative mouse move (EV_REL=2), middle button (274) -> null
        assertNull(
            CursorClickHighlight.EvdevMouseParser.parseInputEvent64(
                buildEvent64(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_LEFT, 0),
            ),
        )
        assertNull(
            CursorClickHighlight.EvdevMouseParser.parseInputEvent64(
                buildEvent64(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_LEFT, 2),
            ),
        )
        assertNull(
            CursorClickHighlight.EvdevMouseParser.parseInputEvent64(
                buildEvent64(2, 0, 12),
            ),
        )
        assertNull(
            CursorClickHighlight.EvdevMouseParser.parseInputEvent64(
                buildEvent64(CursorClickHighlight.EV_KEY, 0x112, 1),
            ),
        )

        // 32-bit down events
        assertEquals(
            CursorClickHighlight.ClickButton.LEFT,
            CursorClickHighlight.EvdevMouseParser.parseInputEvent32(
                buildEvent32(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_LEFT, 1),
            ),
        )
        assertEquals(
            CursorClickHighlight.ClickButton.RIGHT,
            CursorClickHighlight.EvdevMouseParser.parseInputEvent32(
                buildEvent32(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_RIGHT, 1),
            ),
        )
        assertNull(
            CursorClickHighlight.EvdevMouseParser.parseInputEvent32(
                buildEvent32(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_RIGHT, 0),
            ),
        )
    }

    @Test
    fun colorUtil_parsesAndFormatsHexColorsSafely() {
        assertEquals(
            CursorClickHighlight.DEFAULT_LEFT_CLICK_COLOR,
            CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb("#38A7FF"),
        )
        assertEquals(
            CursorClickHighlight.DEFAULT_RIGHT_CLICK_COLOR,
            CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb("ff5265"),
        )
        assertEquals(
            0xFF00E5FF.toInt(),
            CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb("#FF00E5FF"),
        )
        assertEquals(
            "#38A7FF",
            CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(CursorClickHighlight.DEFAULT_LEFT_CLICK_COLOR),
        )
        assertEquals(
            "#FF5265",
            CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(CursorClickHighlight.DEFAULT_RIGHT_CLICK_COLOR),
        )
        assertNull(CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb(""))
        assertNull(CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb("#12345"))
        assertNull(CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb("#ZZZZZZ"))
    }

    @Test
    fun cursorPreviewSizing_matchesRealDexSizeWithoutUpscalingOrDistortion() {
        // Samsung DeX external display 149 dpi, 100% cursor (48px) -> 48 / (149/160) ≈ 51.5 dp
        val step1 = CursorClickHighlight.CursorPreviewSizing.computeRealSizeDp(
            bitmapWidthPx = 48,
            bitmapHeightPx = 48,
            targetDisplayDensityDpi = 149,
        )
        assertEquals(51.5f, step1.cursorWidthDp, 0.2f)
        assertEquals(51.5f, step1.cursorHeightDp, 0.2f)
        assertTrue(step1.containerHeightDp >= step1.cursorHeightDp + 32f)

        // 150% cursor (72px) and 200% cursor (96px) scale linearly
        val step2 = CursorClickHighlight.CursorPreviewSizing.computeRealSizeDp(72, 72, 149)
        val step3 = CursorClickHighlight.CursorPreviewSizing.computeRealSizeDp(96, 96, 149)
        assertTrue(step2.cursorWidthDp > step1.cursorWidthDp)
        assertTrue(step3.cursorWidthDp > step2.cursorWidthDp)
        assertTrue(step3.containerHeightDp >= step3.cursorHeightDp + 32f)

        // Non-square aspect ratio (e.g. horizontal resize 64x32) preserves 2:1 ratio
        val wide = CursorClickHighlight.CursorPreviewSizing.computeRealSizeDp(64, 32, 160)
        assertEquals(64f, wide.cursorWidthDp, 0.1f)
        assertEquals(32f, wide.cursorHeightDp, 0.1f)
    }

    @Test
    fun motionEffectConfig_migratesDev9LegacyToggleAndPersistsClickHighlightColors() {
        // Legacy DEV.9 JSON with toggle OFF and saved type = trail -> migrates to NONE without losing colors
        val legacyDisabled = JSONObject()
            .put("enabled", false)
            .put("type", "trail")
            .put("colorArgb", 0xFF00E5FF.toInt())
        val migratedOff = MotionEffectConfig.fromJson(legacyDisabled)
        assertEquals(MotionEffectType.NONE, migratedOff.type)
        assertFalse(migratedOff.isActive)
        assertEquals(0xFF00E5FF.toInt(), migratedOff.colorArgb)
        assertEquals(CursorClickHighlight.DEFAULT_LEFT_CLICK_COLOR, migratedOff.leftClickColorArgb)
        assertEquals(CursorClickHighlight.DEFAULT_RIGHT_CLICK_COLOR, migratedOff.rightClickColorArgb)

        // Legacy DEV.9 JSON with toggle ON and type = sparkles -> remains active SPARKLES
        val legacyEnabled = JSONObject()
            .put("enabled", true)
            .put("type", "sparkles")
        val migratedOn = MotionEffectConfig.fromJson(legacyEnabled)
        assertEquals(MotionEffectType.SPARKLES, migratedOn.type)
        assertTrue(migratedOn.isActive)

        // DEV.13: CLICK_HIGHLIGHT is retired and never appears in selectableEntries or activates
        assertFalse(MotionEffectType.selectableEntries.contains(MotionEffectType.CLICK_HIGHLIGHT))
        val selectedClick = MotionEffectConfig()
            .withSelectedType(MotionEffectType.CLICK_HIGHLIGHT)
            .copy(
                leftClickColorArgb = 0xFF00E5FF.toInt(),
                rightClickColorArgb = 0xFFFFAA00.toInt(),
            )
        assertEquals(MotionEffectType.NONE, selectedClick.type)
        assertFalse(selectedClick.isActive)

        // Legacy saved config that previously had CLICK_HIGHLIGHT enabled migrates safely to NONE
        val legacyClickEnabled = JSONObject()
            .put("directEffectSelection", true)
            .put("enabled", true)
            .put("type", "click_highlight")
            .put("leftClickColorArgb", 0xFF00E5FF.toInt())
            .put("rightClickColorArgb", 0xFFFFAA00.toInt())
        val migratedLegacyClick = MotionEffectConfig.fromJson(legacyClickEnabled)
        assertEquals(MotionEffectType.NONE, migratedLegacyClick.type)
        assertFalse(migratedLegacyClick.isActive)
        // Stored color fields remain harmlessly preserved without corrupting user data
        assertEquals(0xFF00E5FF.toInt(), migratedLegacyClick.leftClickColorArgb)
        assertEquals(0xFFFFAA00.toInt(), migratedLegacyClick.rightClickColorArgb)

        // Even forcing type = CLICK_HIGHLIGHT directly is neutralized by clamped() / isActive
        val forcedClick = MotionEffectConfig(enabled = true, type = MotionEffectType.CLICK_HIGHLIGHT)
        assertFalse(forcedClick.isActive)
        assertEquals(MotionEffectType.NONE, forcedClick.clamped().type)
        assertFalse(forcedClick.clamped().isActive)
    }

    @Test
    fun cursorFxColorMath_roundTripsHsvAndArgbAccurately() {
        val samples = listOf(
            0xFF39FF14.toInt(),
            0xFF00E5FF.toInt(),
            0xFF38A7FF.toInt(),
            0xFFFF3D71.toInt(),
            0xFFFFD600.toInt(),
            0xFFB388FF.toInt(),
            0xFFFFFFFF.toInt(),
            0xFF000000.toInt(),
            0xFF111827.toInt(),
        )
        for (color in samples) {
            val hsv = CursorFxColorMath.argbToHsv(color)
            val roundTrip = CursorFxColorMath.hsvToArgb(hsv.hue, hsv.saturation, hsv.value)
            assertEquals("Round-trip mismatch for ${CursorFxColorMath.formatHex(color)}", color, roundTrip)
        }
        assertEquals("#38A7FF", CursorFxColorMath.formatHex(0xFF38A7FF.toInt()))
        assertEquals(0xFF38A7FF.toInt(), CursorFxColorMath.parseHex("#38a7ff"))
    }

    @Test
    fun clickHighlightHelpers_handleCounterWrapAndPointerSizeSync() {
        assertEquals(0, CursorClickHighlight.counterDelta(10, 10))
        assertEquals(2, CursorClickHighlight.counterDelta(12, 10))
        assertEquals(2, CursorClickHighlight.counterDelta(1, CursorClickHighlight.COUNTER_WRAP_MODULO - 1))
        // Capped at 4 per burst so stale counters never flood the ripple pool
        assertEquals(4, CursorClickHighlight.counterDelta(50, 10))

        val r100 = CursorClickHighlight.rippleMaxRadiusPx(SamsungPointerSizeSync.effectiveSizePxForStep(1))
        val r150 = CursorClickHighlight.rippleMaxRadiusPx(SamsungPointerSizeSync.effectiveSizePxForStep(2))
        val r200 = CursorClickHighlight.rippleMaxRadiusPx(SamsungPointerSizeSync.effectiveSizePxForStep(3))
        assertTrue(r150 > r100)
        assertTrue(r200 > r150)
    }
}
