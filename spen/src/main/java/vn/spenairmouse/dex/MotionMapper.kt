package vn.spenairmouse.dex

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign

internal val SPEN_SENSITIVITY_RANGE = 100..400
internal const val SPEN_SENSITIVITY_STEP = 10
internal const val SPEN_SENSITIVITY_MAX_STEP = 30

internal fun normalizeSpenSensitivity(percent: Int): Int {
    val clamped = percent.coerceIn(SPEN_SENSITIVITY_RANGE)
    val offset = clamped - SPEN_SENSITIVITY_RANGE.first
    val snapped = ((offset + SPEN_SENSITIVITY_STEP / 2) / SPEN_SENSITIVITY_STEP) *
        SPEN_SENSITIVITY_STEP + SPEN_SENSITIVITY_RANGE.first
    return snapped.coerceIn(SPEN_SENSITIVITY_RANGE)
}

internal fun sensitivityStepFromPercent(percent: Int): Int =
    (normalizeSpenSensitivity(percent) - SPEN_SENSITIVITY_RANGE.first) / SPEN_SENSITIVITY_STEP

internal fun sensitivityPercentFromStep(step: Int): Int =
    SPEN_SENSITIVITY_RANGE.first + step.coerceIn(0, SPEN_SENSITIVITY_MAX_STEP) * SPEN_SENSITIVITY_STEP

internal fun formatSpenSensitivity(percent: Int): String {
    val normalized = normalizeSpenSensitivity(percent)
    return "×${normalized / 100}.${(normalized % 100) / 10}"
}

internal class MouseSettings(val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("mouse", Context.MODE_PRIVATE))
    val invertX get() = prefs.getBoolean("invertX", false)
    val invertY get() = prefs.getBoolean("invertY", false)
    val autoPenSession get() = prefs.getBoolean("autoPenSession", true)
    val biasX get() = prefs.getFloat("biasX", 0f)
    val biasY get() = prefs.getFloat("biasY", 0f)
    val sweep90 get() = prefs.getFloat("sweep90", 0f)
    val sensitivityPercent get() = normalizeSpenSensitivity(prefs.getInt("sensitivity", SPEN_SENSITIVITY_RANGE.first))

    val tuning get() = MotionTuning(
        sensitivity = sensitivityPercent / 100f,
        smoothing = prefs.getInt("smoothing", 33) / 100f,
        deadZone = prefs.getInt("deadZone", 8) / 1000f,
        invertX = invertX,
        invertY = invertY,
        biasX = biasX,
        biasY = biasY,
        sweep90 = sweep90
    )

    val buttonBindings: PenButtonBindings
        get() = PenButtonBindings(
            singleClick = buttonAction(PenButtonTrigger.SINGLE_CLICK),
            doubleClick = buttonAction(PenButtonTrigger.DOUBLE_CLICK),
            tripleClick = buttonAction(PenButtonTrigger.TRIPLE_CLICK),
            longPress = buttonAction(PenButtonTrigger.LONG_PRESS),
        )

    fun buttonAction(trigger: PenButtonTrigger): PenButtonAction =
        PenButtonAction.fromKey(prefs.getString(trigger.prefKey, null), trigger.defaultAction)

    fun setButtonAction(trigger: PenButtonTrigger, action: PenButtonAction) {
        prefs.edit().putString(trigger.prefKey, action.key).apply()
    }

    fun resetButtonBindings() {
        val editor = prefs.edit()
        for (trigger in PenButtonTrigger.entries) {
            editor.putString(trigger.prefKey, trigger.defaultAction.key)
        }
        editor.apply()
    }

    fun center(x: Float, y: Float) {
        prefs.edit().putFloat("biasX", x).putFloat("biasY", y).apply()
    }
}

internal data class MotionTuning(
    val sensitivity: Float,
    val smoothing: Float,
    val deadZone: Float,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
    val biasX: Float = 0f,
    val biasY: Float = 0f,
    val sweep90: Float = 0f
)

internal data class PointerExtent(val width: Int, val height: Int)

internal data class MouseDelta(val x: Int, val y: Int, val wheel: Int) {
    fun changed(): Boolean = x != 0 || y != 0 || wheel != 0
}

internal class MotionMapper {
    private var filteredX = 0f
    private var filteredY = 0f
    private var remainderX = 0f
    private var remainderY = 0f
    private var remainderWheel = 0f
    private var previousSampleNanos = 0L

    fun reset() {
        filteredX = 0f
        filteredY = 0f
        remainderX = 0f
        remainderY = 0f
        remainderWheel = 0f
        previousSampleNanos = 0L
    }

    fun map(
        rawX: Float,
        rawY: Float,
        settings: MotionTuning,
        scroll: Boolean,
        pointerScale: Float = 1f,
        sampleNanos: Long = 0L,
        screen: PointerExtent? = null
    ): MouseDelta {
        val interval = if (sampleNanos > previousSampleNanos && previousSampleNanos > 0L) {
            (sampleNanos - previousSampleNanos) / 1_000_000f
        } else 16f
        if (interval > 160f) reset()
        previousSampleNanos = sampleNanos
        val zone = settings.deadZone
        val x = removeDeadZone(rawX - settings.biasX, zone) * if (settings.invertX) -1 else 1
        // Samsung reports +Y up. Linux relative mouse +Y points down.
        val y = removeDeadZone(rawY - settings.biasY, zone) * if (settings.invertY && !scroll) 1 else -1
        val smoothing = settings.smoothing
        filteredX = if (x == 0f) 0f else x * (1f - smoothing) + filteredX * smoothing
        filteredY = if (y == 0f) 0f else y * (1f - smoothing) + filteredY * smoothing
        if (scroll) {
            if (y == 0f) return MouseDelta(0, 0, 0)
            // Negative wheel values scroll down, as requested for an upward pen motion.
            val wheel = (remainderWheel + filteredY * settings.sensitivity * 9f).coerceIn(-127f, 127f)
            val steps = wheel.toInt()
            remainderWheel = wheel - steps
            return MouseDelta(0, 0, steps)
        }
        val speed = hypot(x, y) * (16f / interval.coerceIn(5f, 80f))
        val progress = ((speed - 0.020f) / 0.110f).coerceIn(0f, 1f)
        val acceleration = progress * progress * (3f - 2f * progress)
        val reference = screen?.takeIf { settings.sweep90 in 0.06f..180f && it.width > 0 && it.height > 0 }
        val calibrated = reference != null
        val defaultFastGain = 46f * 2.2f * pointerScale
        val maxGainX = reference?.let { it.width / settings.sweep90 } ?: defaultFastGain
        val maxGainY = reference?.let { it.height / settings.sweep90 } ?: defaultFastGain
        val gainX = pointerGain(maxGainX, acceleration, settings.sensitivity, calibrated)
        val gainY = pointerGain(maxGainY, acceleration, settings.sensitivity, calibrated)
        val limit = if (calibrated) MAX_POINTER_DELTA.toFloat() else 127f
        val moveX = if (x == 0f) 0f else (remainderX + filteredX * gainX).coerceIn(-limit, limit)
        val moveY = if (y == 0f) 0f else (remainderY + filteredY * gainY).coerceIn(-limit, limit)
        val dx = moveX.roundToInt()
        val dy = moveY.roundToInt()
        if (x != 0f) remainderX = moveX - dx
        if (y != 0f) remainderY = moveY - dy
        return MouseDelta(dx, dy, 0)
    }

    private fun pointerGain(fast: Float, acceleration: Float, sensitivity: Float, calibrated: Boolean): Float {
        val fine = if (calibrated) minOf(46f, fast * 0.16f) else 46f
        return sensitivity * (fine + (fast - fine) * acceleration)
    }
}

internal const val MAX_POINTER_DELTA = 508

internal fun removeDeadZone(value: Float, threshold: Float): Float =
    (abs(value) - threshold).coerceAtLeast(0f) * sign(value)
