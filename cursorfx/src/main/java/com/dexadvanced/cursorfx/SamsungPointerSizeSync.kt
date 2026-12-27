package com.dexadvanced.cursorfx

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlin.math.roundToInt

/**
 * Unified Samsung Pointer Size Synchronization (DEV.5 Section 5).
 *
 * Syncs CursorFX's single cursor size setting two-way with Samsung Settings:
 * - Setting key: `Settings.System` `"mouse_pointer_size_step"`
 * - Verified firmware formula: `scale = (mouse_pointer_size_step + 1) / 2`
 *   - Step 1 = 100% (`1.0x`)
 *   - Step 2 = 150% (`1.5x`)
 *   - Step 3 = 200% (`2.0x`)
 *
 * Guarantees:
 * - UI range stays strictly within verified Samsung Settings steps (`1..3`, never negative or 0).
 * - Uses `ContentObserver` (zero polling) with [TwoWaySyncGuard] to prevent echo feedback loops.
 * - Both Native Bitmap and Full Cursor Overlay render at the exact same [effectiveSizePxForStep]
 *   so there is zero double-scaling of Bitmaps or hotspots across backend transitions.
 * - Disabling CursorFX NEVER resets Samsung's system pointer size setting.
 */
object SamsungPointerSizeSync {
    const val SETTING_KEY = "mouse_pointer_size_step"
    const val LARGE_POINTER_SECURE_KEY = "accessibility_large_pointer_icon"
    const val MIN_UI_STEP = 1
    const val MAX_UI_STEP = 3
    const val MIN_RAW_STEP = 1
    const val MAX_RAW_STEP = 6
    const val DEFAULT_STEP = 1
    const val BASE_POINTER_SIZE_PX = 48

    /** Fixed DEV.14 CursorFX scale multiplier applied uniformly relative to base pointer size. */
    const val CURSORFX_SCALE_FACTOR = 0.9f

    /**
     * Independent fixed CursorFX target size (0.1.2-dev.2): always 90% of [BASE_POINTER_SIZE_PX]
     * (`43px`), completely decoupled from Samsung Settings `mouse_pointer_size_step`.
     */
    fun independentTargetSizePx(): Int =
        (BASE_POINTER_SIZE_PX * CURSORFX_SCALE_FACTOR).roundToInt().coerceIn(32, 128)

    /** Verified Samsung formula: `scale = (step + 1) / 2f`. Clamps safely so scale is never <= 0. */
    fun scaleForStep(step: Int): Float {
        val clamped = clampUiStep(step)
        return (clamped + 1) / 2f
    }

    /**
     * Raw Samsung step scale factor (`1..6`, never `<= 0`) used strictly to compensate Samsung's
     * native `PointerIcon` scaling without under-compensating firmware steps > 3.
     */
    fun scaleForRawStep(rawStep: Int): Float {
        val clamped = clampRawStep(rawStep)
        return (clamped + 1) / 2f
    }

    /** Clamps any step into Samsung Settings UI range (`1..3`); never permits negative or zero step. */
    fun clampUiStep(step: Int): Int = step.coerceIn(MIN_UI_STEP, MAX_UI_STEP)

    /** Clamps raw system step safely into `1..6`. */
    fun clampRawStep(rawStep: Int): Int = rawStep.coerceIn(MIN_RAW_STEP, MAX_RAW_STEP)

    /** Samsung base percentage display label (`100`, `150`, `200`). */
    fun scalePercentForStep(step: Int): Int = (scaleForStep(step) * 100f).roundToInt()

    /** Effective CursorFX scale relative to Samsung pointer size (`samsungCursorScale * 0.9f`). */
    fun effectiveCursorScaleForStep(step: Int): Float = scaleForStep(step) * CURSORFX_SCALE_FACTOR

    /** Effective CursorFX percentage relative to Samsung base (`90`, `135`, `180`). */
    fun effectiveCursorPercentForStep(step: Int): Int = (effectiveCursorScaleForStep(step) * 100f).roundToInt()

    /**
     * Samsung-synced target pixel size (`BASE_POINTER_SIZE_PX * scaleForRawStep * 0.9f`):
     * `43px` at Samsung 100% (90%), `65px` at Samsung 150% (135%), `86px` at Samsung 200% (180%),
     * `108px` at 250%, `130px` at 300%, `151px` at 350% (clamped to `32..160`).
     */
    fun effectiveSizePxForRawStep(rawStep: Int): Int =
        (BASE_POINTER_SIZE_PX * scaleForRawStep(rawStep) * CURSORFX_SCALE_FACTOR).roundToInt().coerceIn(32, 160)

    /**
     * Samsung-synced pixel size (`BASE_POINTER_SIZE_PX * samsungCursorScale * 0.9f`):
     * `43px` at Samsung 100% (90%), `65px` at Samsung 150% (135%), `86px` at Samsung 200% (180%).
     */
    fun effectiveSizePxForStep(step: Int): Int =
        effectiveSizePxForRawStep(clampUiStep(step))

    /**
     * Compensates Samsung One UI's native `PointerIcon` scaling (`scale = (rawStep + 1) / 2f`)
     * for any desired rendered [targetPx].
     */
    fun nativeInputSizeForTargetAndRawStep(targetPx: Int, rawSamsungStep: Int): Int {
        val samsungScale = scaleForRawStep(rawSamsungStep)
        return (targetPx / samsungScale).roundToInt().coerceAtLeast(1)
    }

    /**
     * Compensates Samsung One UI's native `PointerIcon` scaling (`scale = (step + 1) / 2f`).
     * Retained for compatibility with existing callers/tests.
     */
    fun nativeInputSizeForStep(targetPx: Int, step: Int): Int =
        nativeInputSizeForTargetAndRawStep(targetPx, step)

    /**
     * Native `PointerIcon` input pixel size whose rendered size after Samsung scaling matches
     * [effectiveSizePxForRawStep] (`43px` across steps 1..6 — never downsampled to blurry 22px/29px!).
     */
    fun nativeInputSizePxForRawStep(rawSamsungStep: Int): Int =
        nativeInputSizeForTargetAndRawStep(effectiveSizePxForRawStep(rawSamsungStep), rawSamsungStep)

    /** Single native `PointerIcon` input pixel size matching [effectiveSizePxForStep] after Samsung scaling. */
    fun nativeInputSizePxForStep(step: Int): Int =
        nativeInputSizeForStep(effectiveSizePxForStep(step), step)

    /** Maps a legacy DEV.2–DEV.4 `sizePx` value cleanly to the nearest Samsung step `1..3`. */
    fun nearestStepForLegacySizePx(sizePx: Int): Int = when {
        sizePx >= 84 -> 3
        sizePx >= 60 -> 2
        else -> 1
    }

    /**
     * Pure JVM-testable anti-loop guard preventing two-way update echoes between
     * CursorFX UI writes and Samsung Settings `ContentObserver` notifications.
     */
    class TwoWaySyncGuard(
        private val echoWindowMs: Long = 1_500L,
    ) {
        private var lastLocalWriteStep: Int = -1
        private var lastLocalWriteAtMs: Long = 0L

        /** Call right before writing [step] to Samsung Settings from CursorFX UI. */
        fun recordLocalWrite(step: Int, nowMs: Long) {
            lastLocalWriteStep = clampUiStep(step)
            lastLocalWriteAtMs = nowMs
        }

        /**
         * Returns `true` if an incoming `ContentObserver` notification for [observedStep]
         * represents a genuine external change (from Samsung Settings) and should update compensation.
         * Returns `false` if it is merely the echo of our own write.
         */
        fun shouldAcceptExternalChange(observedStep: Int, currentAppStep: Int, nowMs: Long): Boolean {
            val clean = clampRawStep(observedStep)
            if (clean == lastLocalWriteStep && (nowMs - lastLocalWriteAtMs) in 0L..echoWindowMs) {
                return false
            }
            return clean != clampRawStep(currentAppStep)
        }
    }

    /** Returns `MAX_UI_STEP` (3) when [systemStep] exceeds 3, or `null` if already within `1..3`. */
    fun clampTargetIfExceedsUiMax(systemStep: Int): Int? =
        if (systemStep > MAX_UI_STEP) MAX_UI_STEP else null

    /** True only when CursorFX is active/enabled, not manually stopped, and [systemStep] exceeds `3`. */
    fun shouldEnforceUiMax(
        cursorFxEnabled: Boolean,
        manualStopInEffect: Boolean,
        systemStep: Int?,
    ): Boolean = cursorFxEnabled && !manualStopInEffect && systemStep != null && systemStep > MAX_UI_STEP

    /** Reads the true unclamped `Settings.System.mouse_pointer_size_step` (null if missing). */
    fun readUnclampedSystemStepOrNull(context: Context): Int? = runCatching {
        Settings.System.getInt(context.contentResolver, SETTING_KEY)
    }.getOrNull()

    /** Reads raw `Settings.System.mouse_pointer_size_step` (clamped only to `1..6`) without WRITE_SETTINGS. */
    fun readRawSystemStepOrNull(context: Context): Int? = runCatching {
        val raw = Settings.System.getInt(context.contentResolver, SETTING_KEY)
        if (raw >= MIN_RAW_STEP) clampRawStep(raw) else MIN_RAW_STEP
    }.getOrNull()

    /** Reads `Settings.System.mouse_pointer_size_step` clamped to UI range `1..3`. */
    fun readSystemStepOrNull(context: Context): Int? = readRawSystemStepOrNull(context)?.let(::clampUiStep)

    /** Reads raw string value of `mouse_pointer_size_step` for diagnostics (null if missing). */
    fun readRawSystemStepString(context: Context): String? = runCatching {
        Settings.System.getString(context.contentResolver, SETTING_KEY)
    }.getOrNull()

    /** Reads Android's `accessibility_large_pointer_icon` Secure setting for diagnostics only. */
    fun readLargePointerIconEnabled(context: Context): Boolean? = runCatching {
        Settings.Secure.getInt(context.contentResolver, LARGE_POINTER_SECURE_KEY) != 0
    }.getOrNull()

    /** Checks whether `mouse_pointer_size_step` exists on this Samsung firmware. */
    fun isSettingSupported(context: Context): Boolean = runCatching {
        Settings.System.getString(context.contentResolver, SETTING_KEY) != null
    }.getOrDefault(false)

    /** Registers a zero-polling `ContentObserver` for live raw step changes made in Samsung Settings. */
    fun registerObserver(
        context: Context,
        onExternalStepChanged: (Int) -> Unit,
    ): ContentObserver? {
        val app = context.applicationContext ?: context
        val uri = Settings.System.getUriFor(SETTING_KEY) ?: return null
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                val step = readRawSystemStepOrNull(app) ?: return
                onExternalStepChanged(step)
            }
        }
        return runCatching {
            app.contentResolver.registerContentObserver(uri, false, observer)
            observer
        }.getOrNull()
    }

    fun unregisterObserver(context: Context, observer: ContentObserver?) {
        if (observer == null) return
        val app = context.applicationContext ?: context
        runCatching { app.contentResolver.unregisterContentObserver(observer) }
    }
}
