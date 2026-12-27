package com.dexadvanced.cursorfx

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.roundToInt

/**
 * DEV.10 Pure JVM-testable Mouse Click Highlight utilities:
 * - [ClickEdgeTracker]: rising-edge detector for Android `MotionEvent` button state (ensures exactly
 *   one highlight per physical left/right click, supporting double clicks & rapid clicks, never firing on move).
 * - [EvdevMouseParser]: passive Linux `/dev/input/event*` mouse capability & `struct input_event` parser
 *   (fallback when `MONITOR_INPUT` is restricted on a firmware, with zero shell spawning).
 * - [ClickHighlightColorUtil]: safe HEX color parser & formatter for independent Left/Right color pickers.
 * - [CursorPreviewSizing]: real-size cursor preview `dp` sizing synchronized with Samsung DeX pointer size
 *   and target display density (never stretches bitmaps to fill the preview card).
 */
object CursorClickHighlight {
    const val DEFAULT_LEFT_CLICK_COLOR: Int = 0xFF38A7FF.toInt()
    const val DEFAULT_RIGHT_CLICK_COLOR: Int = 0xFFFF5265.toInt()
    const val DEFAULT_DURATION_MS: Long = 300L
    const val MAX_ACTIVE_RIPPLES: Int = 12
    const val COUNTER_WRAP_MODULO: Int = 1_000_000

    // Android MotionEvent constants (duplicated here so pure JVM unit tests need zero Android stubs)
    const val ACTION_DOWN = 0
    const val ACTION_UP = 1
    const val ACTION_MOVE = 2
    const val ACTION_CANCEL = 3
    const val ACTION_HOVER_MOVE = 7
    const val ACTION_BUTTON_PRESS = 11
    const val ACTION_BUTTON_RELEASE = 12
    const val BUTTON_PRIMARY = 1 shl 0
    const val BUTTON_SECONDARY = 1 shl 1

    // Linux input-event-codes.h constants
    const val EV_KEY = 1
    const val BTN_LEFT = 0x110 // 272
    const val BTN_RIGHT = 0x111 // 273

    enum class ClickButton {
        LEFT,
        RIGHT,
    }

    /**
     * Computes the ripple maximum radius in pixels synchronized with Samsung pointer size.
     * Subtle, clean, proportional across 100% / 150% / 200% Samsung cursor steps.
     */
    fun rippleMaxRadiusPx(effectivePointerSizePx: Int): Float =
        (effectivePointerSizePx.coerceIn(32, 128) * 0.72f).coerceIn(22f, 96f)

    /** Computes wrapped counter delta (supports rapid clicks/double clicks between samples, capped cleanly). */
    fun counterDelta(current: Int, previous: Int): Int {
        if (current == previous) return 0
        val raw = if (current >= previous) {
            current - previous
        } else {
            (COUNTER_WRAP_MODULO - previous) + current
        }
        return raw.coerceIn(0, 4)
    }

    /**
     * Pure JVM-testable rising-edge tracker for Android `MotionEvent` mouse buttons:
     * - Emits [ClickButton.LEFT] once per real `BUTTON_PRIMARY` press.
     * - Emits [ClickButton.RIGHT] once per real `BUTTON_SECONDARY` press.
     * - Never emits on hover/move or repeated move frames while button is held (drag).
     * - Supports rapid clicks and double clicks cleanly.
     */
    class ClickEdgeTracker {
        private var primaryDown = false
        private var secondaryDown = false

        fun reset() {
            primaryDown = false
            secondaryDown = false
        }

        fun onMotionEvent(
            actionMasked: Int,
            actionButton: Int,
            buttonState: Int,
        ): ClickButton? {
            return when (actionMasked) {
                ACTION_BUTTON_PRESS -> {
                    when (actionButton) {
                        BUTTON_PRIMARY -> {
                            if (!primaryDown) {
                                primaryDown = true
                                ClickButton.LEFT
                            } else {
                                null
                            }
                        }
                        BUTTON_SECONDARY -> {
                            if (!secondaryDown) {
                                secondaryDown = true
                                ClickButton.RIGHT
                            } else {
                                null
                            }
                        }
                        else -> null
                    }
                }
                ACTION_BUTTON_RELEASE -> {
                    if (actionButton == BUTTON_PRIMARY || (buttonState and BUTTON_PRIMARY) == 0) {
                        primaryDown = false
                    }
                    if (actionButton == BUTTON_SECONDARY || (buttonState and BUTTON_SECONDARY) == 0) {
                        secondaryDown = false
                    }
                    null
                }
                ACTION_DOWN -> {
                    // Some devices emit ACTION_DOWN with buttonState set before or without ACTION_BUTTON_PRESS
                    val pNow = (buttonState and BUTTON_PRIMARY) != 0
                    val sNow = (buttonState and BUTTON_SECONDARY) != 0
                    when {
                        pNow && !primaryDown -> {
                            primaryDown = true
                            ClickButton.LEFT
                        }
                        sNow && !secondaryDown -> {
                            secondaryDown = true
                            ClickButton.RIGHT
                        }
                        else -> null
                    }
                }
                ACTION_UP, ACTION_CANCEL -> {
                    if ((buttonState and BUTTON_PRIMARY) == 0) primaryDown = false
                    if ((buttonState and BUTTON_SECONDARY) == 0) secondaryDown = false
                    null
                }
                ACTION_MOVE, ACTION_HOVER_MOVE -> {
                    // Never fire clicks on movement; sync release if buttonState cleared outside event
                    if ((buttonState and BUTTON_PRIMARY) == 0) primaryDown = false
                    if ((buttonState and BUTTON_SECONDARY) == 0) secondaryDown = false
                    null
                }
                else -> null
            }
        }
    }

    /**
     * Passive Linux evdev capability & event parser used as a safe fallback in `CursorFxUserService`
     * (Shizuku UID 2000, group `input`) when `IInputManager.monitorGestureInput` is unavailable.
     */
    object EvdevMouseParser {
        /**
         * Parses `/sys/class/input/eventN/device/capabilities/key` (space-separated hex longs,
         * most-significant word first) and returns true if `BTN_LEFT (272)` or `BTN_RIGHT (273)` is supported.
         */
        fun hasMouseButtonsCapability(keyCapsHex: String, wordBits: Int = 64): Boolean {
            val words = keyCapsHex.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) return false
            val bitsPerWord = if (wordBits == 32) 32 else 64
            fun hasBit(code: Int): Boolean {
                val wordIndexFromLsb = code / bitsPerWord
                val bitInWord = code % bitsPerWord
                val arrIdx = words.size - 1 - wordIndexFromLsb
                if (arrIdx < 0 || arrIdx >= words.size) return false
                val wordVal = words[arrIdx].toULongOrNull(16) ?: return false
                return ((wordVal shr bitInWord) and 1UL) != 0UL
            }
            return hasBit(BTN_LEFT) || hasBit(BTN_RIGHT)
        }

        data class EvdevKeyEvent(
            val button: ClickButton,
            val pressed: Boolean,
        )

        /**
         * Ignores Multi Monitor's virtual `uinput` mouse (`DexAdvanced Drag Reset`) so synthetic 1px
         * RESET pulses never masquerade as physical mouse clicks or button releases.
         */
        fun isVirtualDragResetDevice(deviceName: String?): Boolean {
            if (deviceName.isNullOrBlank()) return false
            val trimmed = deviceName.trim()
            return trimmed.equals("DexAdvanced Drag Reset", ignoreCase = true) ||
                trimmed.contains("dexadvanced-window-drag-reset", ignoreCase = true)
        }

        /**
         * Parses a single 64-bit Linux `struct input_event` (24 bytes, little-endian) for BOTH
         * press (`value == 1`) and release (`value == 0`) of `BTN_LEFT` / `BTN_RIGHT`.
         * Ignores auto-repeat (`value == 2`) and all non-button events.
         */
        fun parseKeyEvent64(bytes: ByteArray, offset: Int = 0): EvdevKeyEvent? {
            if (offset < 0 || bytes.size - offset < 24) return null
            val bb = ByteBuffer.wrap(bytes, offset, 24).order(ByteOrder.LITTLE_ENDIAN)
            val type = bb.getShort(16).toInt() and 0xFFFF
            val code = bb.getShort(18).toInt() and 0xFFFF
            val value = bb.getInt(20)
            if (type != EV_KEY || (value != 0 && value != 1)) return null
            val btn = when (code) {
                BTN_LEFT -> ClickButton.LEFT
                BTN_RIGHT -> ClickButton.RIGHT
                else -> return null
            }
            return EvdevKeyEvent(btn, pressed = value == 1)
        }

        fun parseKeyEvent32(bytes: ByteArray, offset: Int = 0): EvdevKeyEvent? {
            if (offset < 0 || bytes.size - offset < 16) return null
            val bb = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
            val type = bb.getShort(8).toInt() and 0xFFFF
            val code = bb.getShort(10).toInt() and 0xFFFF
            val value = bb.getInt(12)
            if (type != EV_KEY || (value != 0 && value != 1)) return null
            val btn = when (code) {
                BTN_LEFT -> ClickButton.LEFT
                BTN_RIGHT -> ClickButton.RIGHT
                else -> return null
            }
            return EvdevKeyEvent(btn, pressed = value == 1)
        }

        /**
         * Parses a single 64-bit Linux `struct input_event` (24 bytes, little-endian:
         * `tv_sec:8, tv_usec:8, type:2, code:2, value:4`).
         * Returns [ClickButton.LEFT] on `EV_KEY + BTN_LEFT + value=1`,
         * [ClickButton.RIGHT] on `EV_KEY + BTN_RIGHT + value=1`, or `null` otherwise.
         */
        fun parseInputEvent64(bytes: ByteArray, offset: Int = 0): ClickButton? =
            parseKeyEvent64(bytes, offset)?.takeIf { it.pressed }?.button

        fun parseInputEvent32(bytes: ByteArray, offset: Int = 0): ClickButton? =
            parseKeyEvent32(bytes, offset)?.takeIf { it.pressed }?.button
    }

    object ClickHighlightColorUtil {
        /**
         * Parses `#RRGGBB`, `RRGGBB`, `#AARRGGBB`, or `AARRGGBB` into an opaque ARGB int
         * (forces alpha `0xFF` for 6-digit RGB input). Returns `null` if invalid.
         */
        fun parseHexColorArgb(input: String?): Int? {
            val clean = input?.trim()?.removePrefix("#")?.trim().orEmpty()
            return when (clean.length) {
                6 -> {
                    val rgb = clean.toLongOrNull(16) ?: return null
                    (0xFF000000L or (rgb and 0xFFFFFFL)).toInt()
                }
                8 -> {
                    val argb = clean.toLongOrNull(16) ?: return null
                    // Keep alpha opaque if user pasted 00RRGGBB accidentally; respect explicit non-zero alpha
                    val a = (argb ushr 24) and 0xFFL
                    val effectiveA = if (a == 0L) 0xFFL else a
                    ((effectiveA shl 24) or (argb and 0xFFFFFFL)).toInt()
                }
                else -> null
            }
        }

        /** Formats an ARGB integer as uppercase `#RRGGBB` (e.g. `#38A7FF`). */
        fun formatHexRgb(argb: Int): String =
            String.format(Locale.US, "#%06X", argb and 0xFFFFFF)
    }

    /**
     * Computes exact real-size cursor preview dimensions in `dp` synchronized with the active
     * Samsung pointer size and target DeX display density (never stretches bitmaps to fill box).
     */
    object CursorPreviewSizing {
        data class PreviewMetricsDp(
            val cursorWidthDp: Float,
            val cursorHeightDp: Float,
            val containerHeightDp: Float,
        )

        fun computeRealSizeDp(
            bitmapWidthPx: Int,
            bitmapHeightPx: Int,
            targetDisplayDensityDpi: Int,
        ): PreviewMetricsDp {
            val wPx = bitmapWidthPx.coerceAtLeast(1)
            val hPx = bitmapHeightPx.coerceAtLeast(1)
            val dpi = if (targetDisplayDensityDpi in 72..640) targetDisplayDensityDpi else 160
            val densityScale = dpi / 160f
            val wDp = (wPx / densityScale).coerceIn(16f, 160f)
            val hDp = (hPx / densityScale).coerceIn(16f, 160f)
            // Compact container that comfortably fits even 200% animated frames with breathing room for hotspot crosshair.
            val boxHDp = (hDp + 44f).coerceIn(112f, 196f)
            return PreviewMetricsDp(
                cursorWidthDp = (wDp * 10f).roundToInt() / 10f,
                cursorHeightDp = (hDp * 10f).roundToInt() / 10f,
                containerHeightDp = (boxHDp * 10f).roundToInt() / 10f,
            )
        }
    }
}
