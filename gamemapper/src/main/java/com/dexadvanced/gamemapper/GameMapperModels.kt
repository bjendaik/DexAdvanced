package com.dexadvanced.gamemapper

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Pure domain models for Game Mapper (module ID: "gamemapper").
 * Zero Android framework runtime dependencies so all serialization and logic are 100% JVM unit-testable.
 */
object GameMapperConstants {
    const val MODULE_ID = "gamemapper"
    const val MODULE_VERSION = "0.1.0-dev.5"
    const val USER_SERVICE_VERSION = 5

    const val MIN_MOUSE_SENSITIVITY = 0.1f
    const val MAX_MOUSE_SENSITIVITY = 3.0f
    const val DEFAULT_MOUSE_SENSITIVITY = 1.0f
    const val MOUSE_SENSITIVITY_STEP = 0.1f

    const val MIN_SWIPE_DURATION_MS = 60
    const val MAX_SWIPE_DURATION_MS = 1_200
    const val DEFAULT_SWIPE_DURATION_MS = 220

    const val MIN_CONTROL_RADIUS = 0.03f
    const val MAX_CONTROL_RADIUS = 0.25f
    const val DEFAULT_WASD_RADIUS = 0.11f
    const val DEFAULT_TAP_RADIUS = 0.045f

    const val MIN_LOOK_SIZE = 0.12f
    const val MAX_LOOK_SIZE = 0.85f
    const val DEFAULT_LOOK_WIDTH = 0.42f
    const val DEFAULT_LOOK_HEIGHT = 0.56f
    const val MIN_LOOK_MULTIPLIER = 0.25f
    const val MAX_LOOK_MULTIPLIER = 3.0f

    const val MIN_GAME_BOUNDS_PX = 100
    const val STORE_SCHEMA_VERSION = 1

    fun clampSensitivity(value: Float): Float {
        if (!value.isFinite()) return DEFAULT_MOUSE_SENSITIVITY
        val clamped = value.coerceIn(MIN_MOUSE_SENSITIVITY, MAX_MOUSE_SENSITIVITY)
        return (clamped * 10f).roundToInt() / 10f
    }

    fun clampNorm(value: Float): Float = if (value.isFinite()) value.coerceIn(0.02f, 0.98f) else 0.5f
}

enum class BindingKind(val key: String) {
    KEY("key"),
    MOUSE_BUTTON("mouse"),
    ;

    companion object {
        fun fromKey(raw: String): BindingKind =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: KEY
    }
}

data class InputBinding(
    val kind: BindingKind,
    val evdevCode: Int,
    val androidKeyCode: Int,
    val label: String,
) {
    val stableId: String get() = "${kind.key}:$evdevCode"

    fun toJson(): JSONObject = JSONObject()
        .put("kind", kind.key)
        .put("evdevCode", evdevCode)
        .put("androidKeyCode", androidKeyCode)
        .put("label", label)

    companion object {
        fun fromJson(obj: JSONObject?): InputBinding? {
            if (obj == null) return null
            val kind = BindingKind.fromKey(obj.optString("kind", "key"))
            val evdev = obj.optInt("evdevCode", -1)
            val androidCode = obj.optInt("androidKeyCode", 0)
            if (evdev < 0) return null
            val known = InputBindings.byEvdevCode(evdev)
            if (known != null && known.kind == kind) return known
            val label = obj.optString("label", "").trim().ifEmpty { "K$evdev" }
            return InputBinding(kind = kind, evdevCode = evdev, androidKeyCode = androidCode, label = label)
        }
    }
}

/**
 * Canonical mapping between Linux evdev key/button codes, Android KeyEvent codes, and short UI labels.
 * Kept independent of android.view.KeyEvent constants so JVM unit tests run without Robolectric.
 */
object InputBindings {
    // Linux evdev keycodes (linux/input-event-codes.h)
    const val EVDEV_ESC = 1
    const val EVDEV_1 = 2
    const val EVDEV_2 = 3
    const val EVDEV_3 = 4
    const val EVDEV_4 = 5
    const val EVDEV_5 = 6
    const val EVDEV_6 = 7
    const val EVDEV_7 = 8
    const val EVDEV_8 = 9
    const val EVDEV_9 = 10
    const val EVDEV_0 = 11
    const val EVDEV_MINUS = 12
    const val EVDEV_EQUAL = 13
    const val EVDEV_BACKSPACE = 14
    const val EVDEV_TAB = 15
    const val EVDEV_Q = 16
    const val EVDEV_W = 17
    const val EVDEV_E = 18
    const val EVDEV_R = 19
    const val EVDEV_T = 20
    const val EVDEV_Y = 21
    const val EVDEV_U = 22
    const val EVDEV_I = 23
    const val EVDEV_O = 24
    const val EVDEV_P = 25
    const val EVDEV_LEFTBRACE = 26
    const val EVDEV_RIGHTBRACE = 27
    const val EVDEV_ENTER = 28
    const val EVDEV_LEFTCTRL = 29
    const val EVDEV_A = 30
    const val EVDEV_S = 31
    const val EVDEV_D = 32
    const val EVDEV_F = 33
    const val EVDEV_G = 34
    const val EVDEV_H = 35
    const val EVDEV_J = 36
    const val EVDEV_K = 37
    const val EVDEV_L = 38
    const val EVDEV_SEMICOLON = 39
    const val EVDEV_APOSTROPHE = 40
    const val EVDEV_GRAVE = 41
    const val EVDEV_LEFTSHIFT = 42
    const val EVDEV_BACKSLASH = 43
    const val EVDEV_Z = 44
    const val EVDEV_X = 45
    const val EVDEV_C = 46
    const val EVDEV_V = 47
    const val EVDEV_B = 48
    const val EVDEV_N = 49
    const val EVDEV_M = 50
    const val EVDEV_COMMA = 51
    const val EVDEV_DOT = 52
    const val EVDEV_SLASH = 53
    const val EVDEV_RIGHTSHIFT = 54
    const val EVDEV_LEFTALT = 56
    const val EVDEV_SPACE = 57
    const val EVDEV_CAPSLOCK = 58
    const val EVDEV_F1 = 59
    const val EVDEV_F2 = 60
    const val EVDEV_F3 = 61
    const val EVDEV_F4 = 62
    const val EVDEV_F5 = 63
    const val EVDEV_F6 = 64
    const val EVDEV_F7 = 65
    const val EVDEV_F8 = 66
    const val EVDEV_F9 = 67
    const val EVDEV_F10 = 68
    const val EVDEV_F11 = 87
    const val EVDEV_F12 = 88
    const val EVDEV_RIGHTCTRL = 97
    const val EVDEV_RIGHTALT = 100
    const val EVDEV_UP = 103
    const val EVDEV_LEFT = 105
    const val EVDEV_RIGHT = 106
    const val EVDEV_DOWN = 108

    // Linux evdev mouse buttons
    const val EVDEV_BTN_LEFT = 272
    const val EVDEV_BTN_RIGHT = 273
    const val EVDEV_BTN_MIDDLE = 274
    const val EVDEV_BTN_SIDE = 275
    const val EVDEV_BTN_EXTRA = 276

    val W = InputBinding(BindingKind.KEY, EVDEV_W, 51, "W")
    val A = InputBinding(BindingKind.KEY, EVDEV_A, 29, "A")
    val S = InputBinding(BindingKind.KEY, EVDEV_S, 47, "S")
    val D = InputBinding(BindingKind.KEY, EVDEV_D, 32, "D")
    val SPACE = InputBinding(BindingKind.KEY, EVDEV_SPACE, 62, "Space")
    val R = InputBinding(BindingKind.KEY, EVDEV_R, 46, "R")
    val E = InputBinding(BindingKind.KEY, EVDEV_E, 33, "E")
    val F = InputBinding(BindingKind.KEY, EVDEV_F, 34, "F")
    val C = InputBinding(BindingKind.KEY, EVDEV_C, 31, "C")
    val Q = InputBinding(BindingKind.KEY, EVDEV_Q, 45, "Q")
    val SHIFT_L = InputBinding(BindingKind.KEY, EVDEV_LEFTSHIFT, 59, "Shift")
    val CTRL_L = InputBinding(BindingKind.KEY, EVDEV_LEFTCTRL, 113, "Ctrl")
    val ALT_L = InputBinding(BindingKind.KEY, EVDEV_LEFTALT, 57, "Alt")
    val TAB = InputBinding(BindingKind.KEY, EVDEV_TAB, 61, "Tab")
    val F8 = InputBinding(BindingKind.KEY, EVDEV_F8, 138, "F8")
    val F9 = InputBinding(BindingKind.KEY, EVDEV_F9, 139, "F9")
    val LMB = InputBinding(BindingKind.MOUSE_BUTTON, EVDEV_BTN_LEFT, 0, "LMB")
    val RMB = InputBinding(BindingKind.MOUSE_BUTTON, EVDEV_BTN_RIGHT, 0, "RMB")
    val MMB = InputBinding(BindingKind.MOUSE_BUTTON, EVDEV_BTN_MIDDLE, 0, "MMB")
    val MB4 = InputBinding(BindingKind.MOUSE_BUTTON, EVDEV_BTN_SIDE, 0, "MB4")
    val MB5 = InputBinding(BindingKind.MOUSE_BUTTON, EVDEV_BTN_EXTRA, 0, "MB5")

    val ALL: List<InputBinding> = listOf(
        // Letters
        A,
        InputBinding(BindingKind.KEY, EVDEV_B, 30, "B"),
        C,
        D,
        E,
        F,
        InputBinding(BindingKind.KEY, EVDEV_G, 35, "G"),
        InputBinding(BindingKind.KEY, EVDEV_H, 36, "H"),
        InputBinding(BindingKind.KEY, EVDEV_I, 37, "I"),
        InputBinding(BindingKind.KEY, EVDEV_J, 38, "J"),
        InputBinding(BindingKind.KEY, EVDEV_K, 39, "K"),
        InputBinding(BindingKind.KEY, EVDEV_L, 40, "L"),
        InputBinding(BindingKind.KEY, EVDEV_M, 41, "M"),
        InputBinding(BindingKind.KEY, EVDEV_N, 42, "N"),
        InputBinding(BindingKind.KEY, EVDEV_O, 43, "O"),
        InputBinding(BindingKind.KEY, EVDEV_P, 44, "P"),
        Q,
        R,
        S,
        InputBinding(BindingKind.KEY, EVDEV_T, 48, "T"),
        InputBinding(BindingKind.KEY, EVDEV_U, 49, "U"),
        InputBinding(BindingKind.KEY, EVDEV_V, 50, "V"),
        W,
        InputBinding(BindingKind.KEY, EVDEV_X, 52, "X"),
        InputBinding(BindingKind.KEY, EVDEV_Y, 53, "Y"),
        InputBinding(BindingKind.KEY, EVDEV_Z, 54, "Z"),
        // Digits
        InputBinding(BindingKind.KEY, EVDEV_1, 8, "1"),
        InputBinding(BindingKind.KEY, EVDEV_2, 9, "2"),
        InputBinding(BindingKind.KEY, EVDEV_3, 10, "3"),
        InputBinding(BindingKind.KEY, EVDEV_4, 11, "4"),
        InputBinding(BindingKind.KEY, EVDEV_5, 12, "5"),
        InputBinding(BindingKind.KEY, EVDEV_6, 13, "6"),
        InputBinding(BindingKind.KEY, EVDEV_7, 14, "7"),
        InputBinding(BindingKind.KEY, EVDEV_8, 15, "8"),
        InputBinding(BindingKind.KEY, EVDEV_9, 16, "9"),
        InputBinding(BindingKind.KEY, EVDEV_0, 7, "0"),
        // Common gameplay keys
        SPACE,
        SHIFT_L,
        InputBinding(BindingKind.KEY, EVDEV_RIGHTSHIFT, 60, "RShift"),
        CTRL_L,
        InputBinding(BindingKind.KEY, EVDEV_RIGHTCTRL, 114, "RCtrl"),
        ALT_L,
        InputBinding(BindingKind.KEY, EVDEV_RIGHTALT, 58, "RAlt"),
        TAB,
        InputBinding(BindingKind.KEY, EVDEV_CAPSLOCK, 115, "Caps"),
        InputBinding(BindingKind.KEY, EVDEV_ENTER, 66, "Enter"),
        InputBinding(BindingKind.KEY, EVDEV_BACKSPACE, 67, "Bksp"),
        InputBinding(BindingKind.KEY, EVDEV_ESC, 111, "Esc"),
        InputBinding(BindingKind.KEY, EVDEV_GRAVE, 68, "`"),
        InputBinding(BindingKind.KEY, EVDEV_MINUS, 69, "-"),
        InputBinding(BindingKind.KEY, EVDEV_EQUAL, 70, "="),
        InputBinding(BindingKind.KEY, EVDEV_LEFTBRACE, 71, "["),
        InputBinding(BindingKind.KEY, EVDEV_RIGHTBRACE, 72, "]"),
        InputBinding(BindingKind.KEY, EVDEV_BACKSLASH, 73, "\\"),
        InputBinding(BindingKind.KEY, EVDEV_SEMICOLON, 74, ";"),
        InputBinding(BindingKind.KEY, EVDEV_APOSTROPHE, 75, "'"),
        InputBinding(BindingKind.KEY, EVDEV_COMMA, 55, ","),
        InputBinding(BindingKind.KEY, EVDEV_DOT, 56, "."),
        InputBinding(BindingKind.KEY, EVDEV_SLASH, 76, "/"),
        // Arrows
        InputBinding(BindingKind.KEY, EVDEV_UP, 19, "Up"),
        InputBinding(BindingKind.KEY, EVDEV_DOWN, 20, "Down"),
        InputBinding(BindingKind.KEY, EVDEV_LEFT, 21, "Left"),
        InputBinding(BindingKind.KEY, EVDEV_RIGHT, 22, "Right"),
        // Function keys
        InputBinding(BindingKind.KEY, EVDEV_F1, 131, "F1"),
        InputBinding(BindingKind.KEY, EVDEV_F2, 132, "F2"),
        InputBinding(BindingKind.KEY, EVDEV_F3, 133, "F3"),
        InputBinding(BindingKind.KEY, EVDEV_F4, 134, "F4"),
        InputBinding(BindingKind.KEY, EVDEV_F5, 135, "F5"),
        InputBinding(BindingKind.KEY, EVDEV_F6, 136, "F6"),
        InputBinding(BindingKind.KEY, EVDEV_F7, 137, "F7"),
        F8,
        F9,
        InputBinding(BindingKind.KEY, EVDEV_F10, 140, "F10"),
        InputBinding(BindingKind.KEY, EVDEV_F11, 141, "F11"),
        InputBinding(BindingKind.KEY, EVDEV_F12, 142, "F12"),
        // Mouse buttons
        LMB,
        RMB,
        MMB,
        MB4,
        MB5,
    )

    private val byEvdev: Map<Int, InputBinding> = ALL.associateBy { it.evdevCode }
    private val byAndroidKey: Map<Int, InputBinding> = ALL
        .filter { it.kind == BindingKind.KEY && it.androidKeyCode > 0 }
        .associateBy { it.androidKeyCode }

    val QUICK_PICK_CONTROLS: List<InputBinding> = listOf(
        LMB, RMB, MMB, MB4, MB5,
        SPACE, E, R, F, C, Q, SHIFT_L, CTRL_L, TAB,
        byEvdev[EVDEV_1]!!, byEvdev[EVDEV_2]!!, byEvdev[EVDEV_3]!!, byEvdev[EVDEV_4]!!,
        byEvdev[EVDEV_G]!!, byEvdev[EVDEV_X]!!, byEvdev[EVDEV_Z]!!, byEvdev[EVDEV_V]!!,
    )

    val QUICK_PICK_SHORTCUTS: List<InputBinding> = listOf(
        byEvdev[EVDEV_F1]!!, byEvdev[EVDEV_F2]!!, byEvdev[EVDEV_F3]!!, byEvdev[EVDEV_F4]!!,
        byEvdev[EVDEV_F5]!!, byEvdev[EVDEV_F6]!!, byEvdev[EVDEV_F7]!!, F8, F9,
        byEvdev[EVDEV_F10]!!, byEvdev[EVDEV_F11]!!, byEvdev[EVDEV_F12]!!,
        byEvdev[EVDEV_GRAVE]!!, ALT_L, CTRL_L, TAB,
    )

    fun byEvdevCode(code: Int): InputBinding? = byEvdev[code]

    fun byAndroidKeyCode(keyCode: Int): InputBinding? = byAndroidKey[keyCode]

    fun byAndroidMouseButton(button: Int): InputBinding? = when (button) {
        1 -> LMB   // MotionEvent.BUTTON_PRIMARY
        2 -> RMB   // MotionEvent.BUTTON_SECONDARY
        4 -> MMB   // MotionEvent.BUTTON_TERTIARY
        8 -> MB4   // MotionEvent.BUTTON_BACK
        16 -> MB5  // MotionEvent.BUTTON_FORWARD
        else -> null
    }
}

enum class ControlType(val key: String) {
    WASD("wasd"),
    TAP_HOLD("tap_hold"),
    LOOK("look"),
    SWIPE("swipe"),
    ;

    companion object {
        fun fromKey(raw: String): ControlType? =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) }
    }
}

sealed interface MappingControl {
    val id: String
    val type: ControlType
    val centerX: Float
    val centerY: Float

    fun boundInputs(): List<InputBinding>
    fun toJson(): JSONObject

    data class Wasd(
        override val id: String = UUID.randomUUID().toString(),
        override val centerX: Float = 0.18f,
        override val centerY: Float = 0.72f,
        val radiusNorm: Float = GameMapperConstants.DEFAULT_WASD_RADIUS,
        val keyUp: InputBinding = InputBindings.W,
        val keyDown: InputBinding = InputBindings.S,
        val keyLeft: InputBinding = InputBindings.A,
        val keyRight: InputBinding = InputBindings.D,
    ) : MappingControl {
        override val type: ControlType get() = ControlType.WASD
        override fun boundInputs(): List<InputBinding> = listOf(keyUp, keyDown, keyLeft, keyRight)

        override fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("type", type.key)
            .put("centerX", centerX.toDouble())
            .put("centerY", centerY.toDouble())
            .put("radiusNorm", radiusNorm.toDouble())
            .put("keyUp", keyUp.toJson())
            .put("keyDown", keyDown.toJson())
            .put("keyLeft", keyLeft.toJson())
            .put("keyRight", keyRight.toJson())
    }

    data class TapHold(
        override val id: String = UUID.randomUUID().toString(),
        override val centerX: Float = 0.82f,
        override val centerY: Float = 0.72f,
        val radiusNorm: Float = GameMapperConstants.DEFAULT_TAP_RADIUS,
        val binding: InputBinding = InputBindings.SPACE,
    ) : MappingControl {
        override val type: ControlType get() = ControlType.TAP_HOLD
        override fun boundInputs(): List<InputBinding> = listOf(binding)

        override fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("type", type.key)
            .put("centerX", centerX.toDouble())
            .put("centerY", centerY.toDouble())
            .put("radiusNorm", radiusNorm.toDouble())
            .put("binding", binding.toJson())
    }

    data class Look(
        override val id: String = UUID.randomUUID().toString(),
        override val centerX: Float = 0.68f,
        override val centerY: Float = 0.45f,
        val widthNorm: Float = GameMapperConstants.DEFAULT_LOOK_WIDTH,
        val heightNorm: Float = GameMapperConstants.DEFAULT_LOOK_HEIGHT,
        val sensitivityMultiplier: Float = 1.0f,
    ) : MappingControl {
        override val type: ControlType get() = ControlType.LOOK
        override fun boundInputs(): List<InputBinding> = emptyList()

        override fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("type", type.key)
            .put("centerX", centerX.toDouble())
            .put("centerY", centerY.toDouble())
            .put("widthNorm", widthNorm.toDouble())
            .put("heightNorm", heightNorm.toDouble())
            .put("sensitivityMultiplier", sensitivityMultiplier.toDouble())
    }

    data class Swipe(
        override val id: String = UUID.randomUUID().toString(),
        val startX: Float = 0.50f,
        val startY: Float = 0.65f,
        val endX: Float = 0.50f,
        val endY: Float = 0.35f,
        val durationMs: Int = GameMapperConstants.DEFAULT_SWIPE_DURATION_MS,
        val binding: InputBinding = InputBindings.E,
    ) : MappingControl {
        override val type: ControlType get() = ControlType.SWIPE
        override val centerX: Float get() = (startX + endX) * 0.5f
        override val centerY: Float get() = (startY + endY) * 0.5f
        override fun boundInputs(): List<InputBinding> = listOf(binding)

        fun shiftedBy(dx: Float, dy: Float): Swipe {
            val minDx = maxOf(0.02f - startX, 0.02f - endX)
            val maxDx = minOf(0.98f - startX, 0.98f - endX)
            val minDy = maxOf(0.02f - startY, 0.02f - endY)
            val maxDy = minOf(0.98f - startY, 0.98f - endY)
            val clampedDx = dx.coerceIn(minOf(minDx, maxDx), maxOf(minDx, maxDx))
            val clampedDy = dy.coerceIn(minOf(minDy, maxDy), maxOf(minDy, maxDy))
            return copy(
                startX = GameMapperConstants.clampNorm(startX + clampedDx),
                startY = GameMapperConstants.clampNorm(startY + clampedDy),
                endX = GameMapperConstants.clampNorm(endX + clampedDx),
                endY = GameMapperConstants.clampNorm(endY + clampedDy),
            )
        }

        override fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("type", type.key)
            .put("startX", startX.toDouble())
            .put("startY", startY.toDouble())
            .put("endX", endX.toDouble())
            .put("endY", endY.toDouble())
            .put("durationMs", durationMs)
            .put("binding", binding.toJson())
    }

    companion object {
        fun fromJson(obj: JSONObject?): MappingControl? {
            if (obj == null) return null
            val type = ControlType.fromKey(obj.optString("type", "")) ?: return null
            val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
            return when (type) {
                ControlType.WASD -> Wasd(
                    id = id,
                    centerX = GameMapperConstants.clampNorm(obj.optDouble("centerX", 0.18).toFloat()),
                    centerY = GameMapperConstants.clampNorm(obj.optDouble("centerY", 0.72).toFloat()),
                    radiusNorm = obj.optDouble("radiusNorm", GameMapperConstants.DEFAULT_WASD_RADIUS.toDouble())
                        .toFloat().coerceIn(GameMapperConstants.MIN_CONTROL_RADIUS, GameMapperConstants.MAX_CONTROL_RADIUS),
                    keyUp = InputBinding.fromJson(obj.optJSONObject("keyUp")) ?: InputBindings.W,
                    keyDown = InputBinding.fromJson(obj.optJSONObject("keyDown")) ?: InputBindings.S,
                    keyLeft = InputBinding.fromJson(obj.optJSONObject("keyLeft")) ?: InputBindings.A,
                    keyRight = InputBinding.fromJson(obj.optJSONObject("keyRight")) ?: InputBindings.D,
                )
                ControlType.TAP_HOLD -> TapHold(
                    id = id,
                    centerX = GameMapperConstants.clampNorm(obj.optDouble("centerX", 0.82).toFloat()),
                    centerY = GameMapperConstants.clampNorm(obj.optDouble("centerY", 0.72).toFloat()),
                    radiusNorm = obj.optDouble("radiusNorm", GameMapperConstants.DEFAULT_TAP_RADIUS.toDouble())
                        .toFloat().coerceIn(GameMapperConstants.MIN_CONTROL_RADIUS, 0.16f),
                    binding = InputBinding.fromJson(obj.optJSONObject("binding")) ?: InputBindings.SPACE,
                )
                ControlType.LOOK -> Look(
                    id = id,
                    centerX = GameMapperConstants.clampNorm(obj.optDouble("centerX", 0.68).toFloat()),
                    centerY = GameMapperConstants.clampNorm(obj.optDouble("centerY", 0.45).toFloat()),
                    widthNorm = obj.optDouble("widthNorm", GameMapperConstants.DEFAULT_LOOK_WIDTH.toDouble())
                        .toFloat().coerceIn(GameMapperConstants.MIN_LOOK_SIZE, GameMapperConstants.MAX_LOOK_SIZE),
                    heightNorm = obj.optDouble("heightNorm", GameMapperConstants.DEFAULT_LOOK_HEIGHT.toDouble())
                        .toFloat().coerceIn(GameMapperConstants.MIN_LOOK_SIZE, GameMapperConstants.MAX_LOOK_SIZE),
                    sensitivityMultiplier = obj.optDouble("sensitivityMultiplier", 1.0)
                        .toFloat().coerceIn(GameMapperConstants.MIN_LOOK_MULTIPLIER, GameMapperConstants.MAX_LOOK_MULTIPLIER),
                )
                ControlType.SWIPE -> Swipe(
                    id = id,
                    startX = GameMapperConstants.clampNorm(obj.optDouble("startX", 0.5).toFloat()),
                    startY = GameMapperConstants.clampNorm(obj.optDouble("startY", 0.65).toFloat()),
                    endX = GameMapperConstants.clampNorm(obj.optDouble("endX", 0.5).toFloat()),
                    endY = GameMapperConstants.clampNorm(obj.optDouble("endY", 0.35).toFloat()),
                    durationMs = obj.optInt("durationMs", GameMapperConstants.DEFAULT_SWIPE_DURATION_MS)
                        .coerceIn(GameMapperConstants.MIN_SWIPE_DURATION_MS, GameMapperConstants.MAX_SWIPE_DURATION_MS),
                    binding = InputBinding.fromJson(obj.optJSONObject("binding")) ?: InputBindings.E,
                )
            }
        }
    }
}

enum class DisplayKind(val key: String) {
    WIRED_DEX("wired_dex"),
    WIRELESS_DEX("wireless_dex"),
    VIRTUAL("virtual"),
    PHONE("phone"),
    UNKNOWN("unknown"),
    ;

    val isDexCapable: Boolean get() = this == WIRED_DEX || this == WIRELESS_DEX || this == VIRTUAL

    companion object {
        fun fromKey(raw: String): DisplayKind =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: UNKNOWN
    }
}

enum class TargetDisplayPolicy(val key: String) {
    ACTIVE_DEX("active_dex"),
    SPECIFIC_DISPLAY("specific_display"),
    ;

    companion object {
        fun fromKey(raw: String): TargetDisplayPolicy =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: ACTIVE_DEX
    }
}

data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isValid: Boolean get() = right > left && bottom > top

    fun toJson(): JSONObject = JSONObject()
        .put("left", left)
        .put("top", top)
        .put("right", right)
        .put("bottom", bottom)

    companion object {
        fun fromDisplaySize(width: Int, height: Int): PixelRect =
            PixelRect(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))

        fun fromJson(obj: JSONObject?): PixelRect? {
            if (obj == null) return null
            val r = PixelRect(
                left = obj.optInt("left", 0),
                top = obj.optInt("top", 0),
                right = obj.optInt("right", 0),
                bottom = obj.optInt("bottom", 0),
            )
            return r.takeIf { it.isValid }
        }
    }
}

data class TargetDisplayConfig(
    val policy: TargetDisplayPolicy = TargetDisplayPolicy.ACTIVE_DEX,
    val uniqueId: String = "",
    val displayName: String = "",
    val kind: DisplayKind = DisplayKind.WIRED_DEX,
    val lastKnownDisplayId: Int = -1,
    val lastWidthPx: Int = 0,
    val lastHeightPx: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("policy", policy.key)
        .put("uniqueId", uniqueId)
        .put("displayName", displayName)
        .put("kind", kind.key)
        .put("lastKnownDisplayId", lastKnownDisplayId)
        .put("lastWidthPx", lastWidthPx)
        .put("lastHeightPx", lastHeightPx)

    companion object {
        val DEFAULT_ACTIVE_DEX = TargetDisplayConfig(policy = TargetDisplayPolicy.ACTIVE_DEX)

        fun fromJson(obj: JSONObject?): TargetDisplayConfig {
            if (obj == null) return DEFAULT_ACTIVE_DEX
            return TargetDisplayConfig(
                policy = TargetDisplayPolicy.fromKey(obj.optString("policy", TargetDisplayPolicy.ACTIVE_DEX.key)),
                uniqueId = obj.optString("uniqueId", ""),
                displayName = obj.optString("displayName", ""),
                kind = DisplayKind.fromKey(obj.optString("kind", DisplayKind.WIRED_DEX.key)),
                lastKnownDisplayId = obj.optInt("lastKnownDisplayId", -1),
                lastWidthPx = obj.optInt("lastWidthPx", 0),
                lastHeightPx = obj.optInt("lastHeightPx", 0),
            )
        }
    }
}

data class LiveDisplayInfo(
    val displayId: Int,
    val uniqueId: String,
    val name: String,
    val kind: DisplayKind,
    val widthPx: Int,
    val heightPx: Int,
    val dpi: Int,
    val rotation: Int,
    val workArea: PixelRect,
    val stateOn: Boolean = true,
    val dexPriority: Int = 0,
)

data class InstalledGameApp(
    val packageName: String,
    val className: String,
    val label: String,
    val isGameHint: Boolean = false,
) {
    val componentKey: String get() = "$packageName/$className"
}

data class GameBounds(
    val displayId: Int,
    val displayWidthPx: Int,
    val displayHeightPx: Int,
    val windowBounds: PixelRect,
    val contentBounds: PixelRect,
    val focused: Boolean,
    val source: String = "unknown",
) {
    val isReliable: Boolean
        get() = displayId >= 0 &&
            displayWidthPx >= GameMapperConstants.MIN_GAME_BOUNDS_PX &&
            displayHeightPx >= GameMapperConstants.MIN_GAME_BOUNDS_PX &&
            contentBounds.isValid &&
            contentBounds.width >= GameMapperConstants.MIN_GAME_BOUNDS_PX &&
            contentBounds.height >= GameMapperConstants.MIN_GAME_BOUNDS_PX &&
            contentBounds.left >= 0 &&
            contentBounds.top >= 0 &&
            contentBounds.right <= displayWidthPx + 4 &&
            contentBounds.bottom <= displayHeightPx + 4

    fun toJson(): JSONObject = JSONObject()
        .put("displayId", displayId)
        .put("displayWidthPx", displayWidthPx)
        .put("displayHeightPx", displayHeightPx)
        .put("windowBounds", windowBounds.toJson())
        .put("contentBounds", contentBounds.toJson())
        .put("focused", focused)
        .put("source", source)

    companion object {
        fun fromJson(obj: JSONObject?): GameBounds? {
            if (obj == null) return null
            val displayId = obj.optInt("displayId", -1)
            val dw = obj.optInt("displayWidthPx", 0)
            val dh = obj.optInt("displayHeightPx", 0)
            val wb = PixelRect.fromJson(obj.optJSONObject("windowBounds")) ?: return null
            val cb = PixelRect.fromJson(obj.optJSONObject("contentBounds")) ?: wb
            return GameBounds(
                displayId = displayId,
                displayWidthPx = dw,
                displayHeightPx = dh,
                windowBounds = wb,
                contentBounds = cb,
                focused = obj.optBoolean("focused", false),
                source = obj.optString("source", "unknown"),
            )
        }
    }
}

data class GameProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val packageName: String = "",
    val activityClassName: String = "",
    val appLabel: String = "",
    val targetDisplay: TargetDisplayConfig = TargetDisplayConfig.DEFAULT_ACTIVE_DEX,
    val controls: List<MappingControl> = emptyList(),
    val mouseSensitivity: Float = GameMapperConstants.DEFAULT_MOUSE_SENSITIVITY,
    val showKeyMappings: Boolean = true,
    val lockCursorDuringGameplay: Boolean = false,
    val toggleShortcut: InputBinding = InputBindings.F8,
    val releaseCursorShortcut: InputBinding = InputBindings.F9,
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("packageName", packageName)
        .put("activityClassName", activityClassName)
        .put("appLabel", appLabel)
        .put("targetDisplay", targetDisplay.toJson())
        .put("controls", JSONArray().apply { controls.forEach { put(it.toJson()) } })
        .put("mouseSensitivity", GameMapperConstants.clampSensitivity(mouseSensitivity).toDouble())
        .put("showKeyMappings", showKeyMappings)
        .put("lockCursorDuringGameplay", lockCursorDuringGameplay)
        .put("toggleShortcut", toggleShortcut.toJson())
        .put("releaseCursorShortcut", releaseCursorShortcut.toJson())
        .put("updatedAtMs", updatedAtMs)

    companion object {
        fun fromJson(obj: JSONObject?): GameProfile? {
            if (obj == null) return null
            val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
            val name = obj.optString("name", "").trim()
            if (name.isEmpty()) return null
            val controlsArr = obj.optJSONArray("controls")
            val parsedControls = buildList {
                if (controlsArr != null) {
                    for (i in 0 until controlsArr.length()) {
                        MappingControl.fromJson(controlsArr.optJSONObject(i))?.let { add(it) }
                    }
                }
            }
            return GameProfile(
                id = id,
                name = name,
                packageName = obj.optString("packageName", "").trim(),
                activityClassName = obj.optString("activityClassName", "").trim(),
                appLabel = obj.optString("appLabel", "").trim(),
                targetDisplay = TargetDisplayConfig.fromJson(obj.optJSONObject("targetDisplay")),
                controls = parsedControls,
                mouseSensitivity = GameMapperConstants.clampSensitivity(
                    obj.optDouble("mouseSensitivity", GameMapperConstants.DEFAULT_MOUSE_SENSITIVITY.toDouble()).toFloat(),
                ),
                showKeyMappings = obj.optBoolean("showKeyMappings", true),
                lockCursorDuringGameplay = obj.optBoolean("lockCursorDuringGameplay", false),
                toggleShortcut = InputBinding.fromJson(obj.optJSONObject("toggleShortcut")) ?: InputBindings.F8,
                releaseCursorShortcut = InputBinding.fromJson(obj.optJSONObject("releaseCursorShortcut")) ?: InputBindings.F9,
                updatedAtMs = obj.optLong("updatedAtMs", 0L),
            )
        }
    }
}

enum class ShortcutConflictKind {
    TOGGLE_VS_RELEASE,
    TOGGLE_VS_CONTROL,
    RELEASE_VS_CONTROL,
}

data class ShortcutConflict(
    val kind: ShortcutConflictKind,
    val binding: InputBinding,
    val controlId: String? = null,
    val controlType: ControlType? = null,
)

object ShortcutValidator {
    fun findConflicts(profile: GameProfile): List<ShortcutConflict> {
        val out = mutableListOf<ShortcutConflict>()
        if (profile.toggleShortcut.stableId == profile.releaseCursorShortcut.stableId) {
            out += ShortcutConflict(ShortcutConflictKind.TOGGLE_VS_RELEASE, profile.toggleShortcut)
        }
        for (control in profile.controls) {
            for (bound in control.boundInputs()) {
                if (bound.stableId == profile.toggleShortcut.stableId) {
                    out += ShortcutConflict(ShortcutConflictKind.TOGGLE_VS_CONTROL, bound, control.id, control.type)
                }
                if (bound.stableId == profile.releaseCursorShortcut.stableId) {
                    out += ShortcutConflict(ShortcutConflictKind.RELEASE_VS_CONTROL, bound, control.id, control.type)
                }
            }
        }
        return out
    }

    fun conflictsWithShortcuts(binding: InputBinding, profile: GameProfile): Boolean =
        binding.stableId == profile.toggleShortcut.stableId ||
            binding.stableId == profile.releaseCursorShortcut.stableId
}

enum class CursorLockCapabilityState(val key: String) {
    READY_FULL("ready_full"),
    READY_HIDE_ONLY("ready_hide_only"),
    WAITING_SHIZUKU("waiting_shizuku"),
    WAITING_MOUSE("waiting_mouse"),
    TRANSIENT_ERROR("transient_error"),
    CONFLICT_ACTIVE("conflict_active"),
    UNSUPPORTED("unsupported"),
    ;

    companion object {
        fun fromKey(raw: String): CursorLockCapabilityState =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: UNSUPPORTED
    }
}

data class GameMapperCapabilities(
    val probed: Boolean = false,
    val shellUid: Int = -1,
    val androidSdk: Int = 0,
    val oneUiPlatform: Int = 0,
    val shellInputReady: Boolean = false,
    val evdevReadable: Boolean = false,
    val keyboardNodesCount: Int = 0,
    val readableKeyboardNodesCount: Int = 0,
    val mouseNodesCount: Int = 0,
    val readableMouseNodesCount: Int = 0,
    val inputProbeError: String = "",
    val androidKeyboardCount: Int = 0,
    val androidMouseCount: Int = 0,
    val androidExternalCount: Int = 0,
    val androidVirtualSkippedCount: Int = 0,
    val androidInputError: String = "",
    val sysfsNodesCount: Int = 0,
    val devInputNodesCount: Int = 0,
    val procInputNodesCount: Int = 0,
    val getEventStatus: String = "not_run",
    val discoverySource: String = "none",
    val selectedInputBackend: String = "none",
    val inputPipelineState: String = "unknown",
    val monitorGestureApiProbe: String = "not_checked",
    val taskStackListenerReady: Boolean = false,
    val multiControlServiceAlive: Boolean = false,
    val multiControlDescriptorOk: Boolean = false,
    val forceHideMethodFound: Boolean = false,
    val forceHideRuntimeVerified: Boolean = false,
    val multiControlConflict: String = "unknown",
    val cursorHideSupported: Boolean = false,
    val cursorRecenterSupported: Boolean = false,
    val cursorProbeTransientError: Boolean = false,
    val cursorProbeError: String = "",
    val overlayPermissionGranted: Boolean = false,
    val detail: String = "",
) {
    /**
     * Granular, honest cursor-lock capability classification.
     * Never permanently stamps a device UNSUPPORTED because of Shizuku not ready, missing mouse,
     * or a transient Binder/probe failure.
     */
    val cursorLockCapabilityState: CursorLockCapabilityState
        get() = when {
            !probed -> if (cursorProbeTransientError) {
                CursorLockCapabilityState.TRANSIENT_ERROR
            } else {
                CursorLockCapabilityState.WAITING_SHIZUKU
            }
            shellUid != 2000 -> CursorLockCapabilityState.WAITING_SHIZUKU
            cursorProbeTransientError -> CursorLockCapabilityState.TRANSIENT_ERROR
            multiControlConflict.startsWith("ACTIVE", ignoreCase = true) -> CursorLockCapabilityState.CONFLICT_ACTIVE
            !cursorHideSupported -> CursorLockCapabilityState.UNSUPPORTED
            readableMouseNodesCount <= 0 -> CursorLockCapabilityState.WAITING_MOUSE
            cursorRecenterSupported && shellInputReady -> CursorLockCapabilityState.READY_FULL
            else -> CursorLockCapabilityState.READY_HIDE_ONLY
        }

    /** True when cursor hide/lock can activate immediately (hardware mouse + verified hide API ready). */
    val cursorLockSupported: Boolean
        get() = cursorLockCapabilityState == CursorLockCapabilityState.READY_FULL ||
            cursorLockCapabilityState == CursorLockCapabilityState.READY_HIDE_ONLY

    /**
     * True when the firmware itself supports cursor hiding (even if waiting for a physical mouse to be connected),
     * so the user can configure and preserve their profile preference without a false "Not supported" block.
     */
    val cursorLockConfigurable: Boolean
        get() = cursorLockSupported || cursorLockCapabilityState == CursorLockCapabilityState.WAITING_MOUSE

    companion object {
        fun fromJson(raw: String, overlayPermission: Boolean): GameMapperCapabilities = runCatching {
            val j = JSONObject(raw)
            val kbCount = j.optInt("keyboardNodesCount", 0)
            val readableKb = j.optInt("readableKeyboardNodesCount", kbCount)
            val mouseCount = j.optInt("mouseNodesCount", 0)
            val readableMouse = j.optInt("readableMouseNodesCount", mouseCount)
            val hideSupported = j.optBoolean("cursorHideSupported", false)
            GameMapperCapabilities(
                probed = j.optBoolean("ok", false),
                shellUid = j.optInt("shellUid", -1),
                androidSdk = j.optInt("androidSdk", 0),
                oneUiPlatform = j.optInt("oneUiPlatform", 0),
                shellInputReady = j.optBoolean("shellInputReady", false),
                evdevReadable = j.optBoolean("evdevReadable", false),
                keyboardNodesCount = kbCount,
                readableKeyboardNodesCount = readableKb,
                mouseNodesCount = mouseCount,
                readableMouseNodesCount = readableMouse,
                inputProbeError = j.optString("inputProbeError", ""),
                androidKeyboardCount = j.optInt("androidKeyboardCount", 0),
                androidMouseCount = j.optInt("androidMouseCount", 0),
                androidExternalCount = j.optInt("androidExternalCount", 0),
                androidVirtualSkippedCount = j.optInt("androidVirtualSkippedCount", 0),
                androidInputError = j.optString("androidInputError", ""),
                sysfsNodesCount = j.optInt("sysfsNodesCount", 0),
                devInputNodesCount = j.optInt("devInputNodesCount", 0),
                procInputNodesCount = j.optInt("procInputNodesCount", 0),
                getEventStatus = j.optString("getEventStatus", "not_run"),
                discoverySource = j.optString("discoverySource", "none"),
                selectedInputBackend = j.optString("selectedInputBackend", "none"),
                inputPipelineState = j.optString("inputPipelineState", "unknown"),
                monitorGestureApiProbe = j.optString("monitorGestureApiProbe", "not_checked"),
                taskStackListenerReady = j.optBoolean("taskStackListenerReady", false),
                multiControlServiceAlive = j.optBoolean("multiControlServiceAlive", hideSupported),
                multiControlDescriptorOk = j.optBoolean("multiControlDescriptorOk", hideSupported),
                forceHideMethodFound = j.optBoolean("forceHideMethodFound", hideSupported),
                forceHideRuntimeVerified = j.optBoolean("forceHideRuntimeVerified", false),
                multiControlConflict = j.optString("multiControlConflict", "unknown"),
                cursorHideSupported = hideSupported,
                cursorRecenterSupported = j.optBoolean("cursorRecenterSupported", false),
                cursorProbeTransientError = j.optBoolean("cursorProbeTransientError", false),
                cursorProbeError = j.optString("cursorProbeError", ""),
                overlayPermissionGranted = overlayPermission,
                detail = j.optString("detail", ""),
            )
        }.getOrElse {
            GameMapperCapabilities(
                cursorProbeTransientError = true,
                cursorProbeError = "probe_parse_error",
                overlayPermissionGranted = overlayPermission,
                detail = "probe_parse_error",
            )
        }
    }
}

enum class SessionPhase(val key: String) {
    IDLE("idle"),
    STARTING("starting"),
    ACTIVE("active"),
    PAUSED_USER("paused_user"),
    PAUSED_FOCUS("paused_focus"),
    PAUSED_EDITING("paused_editing"),
    PAUSED_BOUNDS("paused_bounds"),
    PAUSED_INPUT("paused_input"),
    STOPPED("stopped"),
    ;

    val isRunning: Boolean
        get() = this == STARTING || this == ACTIVE || this == PAUSED_USER ||
            this == PAUSED_FOCUS || this == PAUSED_EDITING || this == PAUSED_BOUNDS ||
            this == PAUSED_INPUT

    companion object {
        fun fromKey(raw: String): SessionPhase =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: IDLE
    }
}

data class SessionRuntimeSnapshot(
    val phase: SessionPhase = SessionPhase.IDLE,
    val profileId: String = "",
    val packageName: String = "",
    val targetDisplayId: Int = -1,
    val gameBounds: GameBounds? = null,
    val focusReason: String = "",
    val controlCount: Int = 0,
    val activeTouchCount: Int = 0,
    val connectedKeyboardsCount: Int = 0,
    val connectedMiceCount: Int = 0,
    val androidKeyboardsCount: Int = 0,
    val androidMiceCount: Int = 0,
    val activeEvdevReadersCount: Int = 0,
    val activeMouseReadersCount: Int = 0,
    val discoverySource: String = "none",
    val selectedInputBackend: String = "none",
    val inputPipelineState: String = "unknown",
    val inputReaderFailures: String = "",
    val lastMeaningfulInputFailure: String = "",
    val receivedKeyDownCount: Long = 0L,
    val receivedKeyUpCount: Long = 0L,
    val receivedMouseEventCount: Long = 0L,
    val synDroppedCount: Long = 0L,
    val matchedMappingEventCount: Long = 0L,
    val injectionAttemptCount: Long = 0L,
    val injectionAcceptedCount: Long = 0L,
    val injectionFailedCount: Long = 0L,
    val injectionErrorCount: Long = 0L,
    val lastInjectionError: String = "",
    val cursorLockRequested: Boolean = false,
    val cursorLockActive: Boolean = false,
    val cursorHideRuntimeStatus: String = "idle",
    val cursorConfinementRuntimeStatus: String = "idle",
    val lastCursorError: String = "",
    val cursorReleasedByUser: Boolean = false,
    val mappingEnabledByUser: Boolean = true,
    val endReason: String = "none",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("phase", phase.key)
        .put("profileId", profileId)
        .put("packageName", packageName)
        .put("targetDisplayId", targetDisplayId)
        .apply { if (gameBounds != null) put("gameBounds", gameBounds.toJson()) }
        .put("focusReason", focusReason)
        .put("controlCount", controlCount)
        .put("activeTouchCount", activeTouchCount)
        .put("connectedKeyboardsCount", connectedKeyboardsCount)
        .put("connectedMiceCount", connectedMiceCount)
        .put("androidKeyboardsCount", androidKeyboardsCount)
        .put("androidMiceCount", androidMiceCount)
        .put("activeEvdevReadersCount", activeEvdevReadersCount)
        .put("activeMouseReadersCount", activeMouseReadersCount)
        .put("discoverySource", discoverySource)
        .put("selectedInputBackend", selectedInputBackend)
        .put("inputPipelineState", inputPipelineState)
        .put("inputReaderFailures", inputReaderFailures)
        .put("lastMeaningfulInputFailure", lastMeaningfulInputFailure)
        .put("receivedKeyDownCount", receivedKeyDownCount)
        .put("receivedKeyUpCount", receivedKeyUpCount)
        .put("receivedMouseEventCount", receivedMouseEventCount)
        .put("synDroppedCount", synDroppedCount)
        .put("matchedMappingEventCount", matchedMappingEventCount)
        .put("injectionAttemptCount", injectionAttemptCount)
        .put("injectionAcceptedCount", injectionAcceptedCount)
        .put("injectionFailedCount", injectionFailedCount)
        .put("injectionErrorCount", injectionErrorCount)
        .put("lastInjectionError", lastInjectionError)
        .put("cursorLockRequested", cursorLockRequested)
        .put("cursorLockActive", cursorLockActive)
        .put("cursorHideRuntimeStatus", cursorHideRuntimeStatus)
        .put("cursorConfinementRuntimeStatus", cursorConfinementRuntimeStatus)
        .put("lastCursorError", lastCursorError)
        .put("cursorReleasedByUser", cursorReleasedByUser)
        .put("mappingEnabledByUser", mappingEnabledByUser)
        .put("endReason", endReason)

    companion object {
        fun fromJson(raw: String): SessionRuntimeSnapshot? = runCatching {
            val j = JSONObject(raw)
            val failed = j.optLong("injectionFailedCount", j.optLong("injectionErrorCount", 0L))
            val readerFailures = j.optString("inputReaderFailures", "")
            SessionRuntimeSnapshot(
                phase = SessionPhase.fromKey(j.optString("phase", SessionPhase.IDLE.key)),
                profileId = j.optString("profileId", ""),
                packageName = j.optString("packageName", ""),
                targetDisplayId = j.optInt("targetDisplayId", -1),
                gameBounds = GameBounds.fromJson(j.optJSONObject("gameBounds")),
                focusReason = j.optString("focusReason", ""),
                controlCount = j.optInt("controlCount", 0),
                activeTouchCount = j.optInt("activeTouchCount", 0),
                connectedKeyboardsCount = j.optInt("connectedKeyboardsCount", 0),
                connectedMiceCount = j.optInt("connectedMiceCount", 0),
                androidKeyboardsCount = j.optInt("androidKeyboardsCount", 0),
                androidMiceCount = j.optInt("androidMiceCount", 0),
                activeEvdevReadersCount = j.optInt("activeEvdevReadersCount", 0),
                activeMouseReadersCount = j.optInt("activeMouseReadersCount", 0),
                discoverySource = j.optString("discoverySource", "none"),
                selectedInputBackend = j.optString("selectedInputBackend", "none"),
                inputPipelineState = j.optString("inputPipelineState", "unknown"),
                inputReaderFailures = readerFailures,
                lastMeaningfulInputFailure = j.optString("lastMeaningfulInputFailure", readerFailures),
                receivedKeyDownCount = j.optLong("receivedKeyDownCount", 0L),
                receivedKeyUpCount = j.optLong("receivedKeyUpCount", 0L),
                receivedMouseEventCount = j.optLong("receivedMouseEventCount", 0L),
                synDroppedCount = j.optLong("synDroppedCount", 0L),
                matchedMappingEventCount = j.optLong("matchedMappingEventCount", 0L),
                injectionAttemptCount = j.optLong("injectionAttemptCount", 0L),
                injectionAcceptedCount = j.optLong("injectionAcceptedCount", 0L),
                injectionFailedCount = failed,
                injectionErrorCount = j.optLong("injectionErrorCount", failed),
                lastInjectionError = j.optString("lastInjectionError", ""),
                cursorLockRequested = j.optBoolean("cursorLockRequested", false),
                cursorLockActive = j.optBoolean("cursorLockActive", false),
                cursorHideRuntimeStatus = j.optString("cursorHideRuntimeStatus", "idle"),
                cursorConfinementRuntimeStatus = j.optString("cursorConfinementRuntimeStatus", "idle"),
                lastCursorError = j.optString("lastCursorError", ""),
                cursorReleasedByUser = j.optBoolean("cursorReleasedByUser", false),
                mappingEnabledByUser = j.optBoolean("mappingEnabledByUser", true),
                endReason = j.optString("endReason", "none"),
            )
        }.getOrNull()
    }
}
