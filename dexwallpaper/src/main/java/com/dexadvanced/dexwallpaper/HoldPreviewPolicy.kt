package com.dexadvanced.dexwallpaper

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM-testable policy for Hold-to-Preview interactions across Samsung DeX mouse (left button)
 * and touchscreens, ensuring previews only run while actively pressed inside bounds and focused.
 */
object HoldPreviewPolicy {
    /** Brief threshold to distinguish intentional hold from quick tap or touch scroll. */
    const val HOLD_ACTIVATION_DELAY_MS = 160L

    fun isValidHoldStart(
        isMouse: Boolean,
        isPrimaryButtonPressed: Boolean,
        isEnabled: Boolean,
        hasMedia: Boolean,
    ): Boolean {
        if (!isEnabled || !hasMedia) return false
        return if (isMouse) isPrimaryButtonPressed else true
    }

    fun isInsideBounds(x: Float, y: Float, width: Float, height: Float): Boolean =
        width > 0f && height > 0f && x >= 0f && y >= 0f && x <= width && y <= height

    fun shouldContinueHold(
        isMouse: Boolean,
        isPressed: Boolean,
        isPrimaryButtonPressed: Boolean,
        isInsideBounds: Boolean,
        isExitOrCancel: Boolean,
        isWindowFocused: Boolean = true,
        isLifecycleResumed: Boolean = true,
    ): Boolean {
        if (!isWindowFocused || !isLifecycleResumed) return false
        if (isExitOrCancel || !isInsideBounds || !isPressed) return false
        if (isMouse && !isPrimaryButtonPressed) return false
        return true
    }

    fun shouldRunSlideshowWhileHolding(isHolding: Boolean, imageCount: Int): Boolean =
        isHolding && imageCount >= 2

    fun nextSlideshowIndex(currentIndex: Int, imageCount: Int): Int {
        if (imageCount <= 1) return 0
        val safe = currentIndex.coerceIn(0, imageCount - 1)
        return (safe + 1) % imageCount
    }
}

/**
 * Pure JVM-testable generation and active-count guard for transient preview MediaPlayer sessions.
 * Prevents stale `onPrepared` callbacks from starting playback after the user has already released.
 */
internal class PreviewSessionGuard(
    private val activeCounter: AtomicInteger = AtomicInteger(0),
) {
    private val lock = Any()
    private var generation: Long = 0L
    private var active: Boolean = false
    private var countedActive: Boolean = false

    val activeCount: Int
        get() = activeCounter.get()

    fun beginSession(): Long = synchronized(lock) {
        if (countedActive) {
            activeCounter.decrementAndGet().coerceAtLeast(0)
            countedActive = false
        }
        generation++
        active = true
        activeCounter.incrementAndGet()
        countedActive = true
        generation
    }

    fun isCurrentActive(token: Long): Boolean = synchronized(lock) {
        active && generation == token
    }

    fun endSession(): Long = synchronized(lock) {
        generation++
        active = false
        if (countedActive) {
            val next = activeCounter.decrementAndGet()
            if (next < 0) activeCounter.set(0)
            countedActive = false
        }
        generation
    }
}

/**
 * Returns `true` only while the host window is focused AND the lifecycle is actively resumed.
 * Any focus loss, app minimize, or background transition flips this to `false` immediately.
 */
@Composable
internal fun rememberPreviewEnvironmentActive(): Boolean {
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY,
                -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    return windowFocused && resumed
}

/**
 * Modifier that triggers [onHoldChanged] (`true`) only while the user holds the left mouse button
 * (Samsung DeX) or touches and holds (touchscreen) inside the composable's bounds.
 *
 * Immediately emits `false` on release, pointer exit outside bounds, gesture cancellation,
 * scroll drag on touch before activation, or when [enabled] / [environmentActive] becomes `false`.
 */
internal fun Modifier.holdToPreviewGesture(
    key: Any?,
    enabled: Boolean,
    hasMedia: Boolean,
    environmentActive: Boolean,
    onHoldChanged: (Boolean) -> Unit,
): Modifier {
    if (!enabled || !hasMedia || !environmentActive) {
        return this
    }
    return this.pointerInput(key, enabled, hasMedia, environmentActive) {
        val touchSlopSq = viewConfiguration.touchSlop * viewConfiguration.touchSlop
        awaitPointerEventScope {
            while (true) {
                val downEvent = awaitPointerEvent(PointerEventPass.Main)
                if (downEvent.type != PointerEventType.Press) continue
                val down = downEvent.changes.firstOrNull { it.pressed && !it.isConsumed } ?: continue
                val isMouse = down.type == PointerType.Mouse
                if (!HoldPreviewPolicy.isValidHoldStart(
                        isMouse = isMouse,
                        isPrimaryButtonPressed = downEvent.buttons.isPrimaryPressed,
                        isEnabled = enabled,
                        hasMedia = hasMedia,
                    )
                ) {
                    continue
                }
                if (!HoldPreviewPolicy.isInsideBounds(
                        down.position.x,
                        down.position.y,
                        size.width.toFloat(),
                        size.height.toFloat(),
                    )
                ) {
                    continue
                }

                // Wait briefly so quick taps or touch scrolls do not allocate a MediaPlayer/decoder.
                val deadlineMs = System.nanoTime() / 1_000_000L + HoldPreviewPolicy.HOLD_ACTIVATION_DELAY_MS
                var cancelledBeforeStart = false
                while (true) {
                    val remaining = deadlineMs - (System.nanoTime() / 1_000_000L)
                    if (remaining <= 0L) break
                    val next = withTimeoutOrNull(remaining) { awaitPointerEvent(PointerEventPass.Main) }
                        ?: break
                    val tracked = next.changes.firstOrNull { it.id == down.id }
                    val stillValid = tracked != null && HoldPreviewPolicy.shouldContinueHold(
                        isMouse = isMouse,
                        isPressed = tracked.pressed,
                        isPrimaryButtonPressed = next.buttons.isPrimaryPressed,
                        isInsideBounds = HoldPreviewPolicy.isInsideBounds(
                            tracked.position.x,
                            tracked.position.y,
                            size.width.toFloat(),
                            size.height.toFloat(),
                        ),
                        isExitOrCancel = next.type == PointerEventType.Exit || tracked.isConsumed,
                    )
                    if (!stillValid) {
                        cancelledBeforeStart = true
                        break
                    }
                    if (!isMouse) {
                        val dx = tracked.position.x - down.position.x
                        val dy = tracked.position.y - down.position.y
                        if (dx * dx + dy * dy > touchSlopSq) {
                            cancelledBeforeStart = true
                            break
                        }
                    }
                }
                if (cancelledBeforeStart) continue

                onHoldChanged(true)
                try {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Main)
                        val tracked = ev.changes.firstOrNull { it.id == down.id }
                        if (ev.type == PointerEventType.Exit || tracked == null) {
                            break
                        }
                        val keepHolding = HoldPreviewPolicy.shouldContinueHold(
                            isMouse = isMouse,
                            isPressed = tracked.pressed,
                            isPrimaryButtonPressed = ev.buttons.isPrimaryPressed,
                            isInsideBounds = HoldPreviewPolicy.isInsideBounds(
                                tracked.position.x,
                                tracked.position.y,
                                size.width.toFloat(),
                                size.height.toFloat(),
                            ),
                            isExitOrCancel = ev.type == PointerEventType.Release || tracked.isConsumed,
                        )
                        if (!keepHolding) {
                            break
                        }
                        // Consume active hold drag so parent scroll container does not hijack the hold.
                        tracked.consume()
                    }
                } finally {
                    onHoldChanged(false)
                }
            }
        }
    }
}
