package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import com.dexadvanced.shizuku.CorePlatform
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

/**
 * Shared zero-churn Canvas motion effect engine used by both the DeX hardware-accelerated overlay
 * and the live interactive effect preview inside the Material 3 UI.
 */
class MotionEffectEngine {
    private data class TrailPoint(
        val x: Float,
        val y: Float,
        val bornMs: Long,
        val hue: Float,
    )

    private data class Particle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val bornMs: Long,
        val lifeMs: Long,
        val radiusPx: Float,
        val rotation: Float,
        val spin: Float,
        val colorArgb: Int,
        val isRing: Boolean,
    )

    private class ClickRipple {
        var active: Boolean = false
        var x: Float = 0f
        var y: Float = 0f
        var bornMs: Long = 0L
        var durationMs: Long = CursorClickHighlight.DEFAULT_DURATION_MS
        var maxRadiusPx: Float = 38f
        var colorArgb: Int = CursorClickHighlight.DEFAULT_LEFT_CLICK_COLOR
    }

    private val trail = ArrayDeque<TrailPoint>(48)
    private val particles = ArrayList<Particle>(104)
    private val clickRipples = Array(CursorClickHighlight.MAX_ACTIVE_RIPPLES) { ClickRipple() }
    private var nextRippleSlot = 0
    private val rng = Random(42)

    private var hasCursor = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var lastMoveMs = 0L
    private var lastUpdateMs = 0L
    private var huePhase = 0f
    private var spawnCarry = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPath = Path()

    val activeParticleCount: Int
        get() {
            var ripples = 0
            for (r in clickRipples) if (r.active) ripples++
            return particles.size + trail.size + ripples
        }

    val hasActiveClickRipples: Boolean
        get() {
            for (r in clickRipples) if (r.active) return true
            return false
        }

    fun emitClickHighlight(
        x: Float,
        y: Float,
        nowMs: Long,
        colorArgb: Int,
        maxRadiusPx: Float,
        durationMs: Long = CursorClickHighlight.DEFAULT_DURATION_MS,
    ) {
        if (!x.isFinite() || !y.isFinite()) return
        // Prefer an inactive slot; if all 12 slots are busy, recycle in ring order (zero allocation).
        var slot = clickRipples.firstOrNull { !it.active }
        if (slot == null) {
            slot = clickRipples[nextRippleSlot]
            nextRippleSlot = (nextRippleSlot + 1) % clickRipples.size
        }
        slot.active = true
        slot.x = x
        slot.y = y
        slot.bornMs = nowMs
        slot.durationMs = durationMs.coerceIn(150L, 600L)
        slot.maxRadiusPx = maxRadiusPx.coerceIn(18f, 110f)
        slot.colorArgb = colorArgb
    }

    fun clearClickRipples() {
        for (r in clickRipples) r.active = false
    }

    fun reset() {
        trail.clear()
        particles.clear()
        clearClickRipples()
        hasCursor = false
        spawnCarry = 0f
    }

    fun step(
        nowMs: Long,
        newX: Float?,
        newY: Float?,
        config: MotionEffectConfig,
        density: Float,
    ): Boolean {
        val c = config.clamped()
        if (!c.enabled || c.type == MotionEffectType.NONE) {
            if (trail.isNotEmpty() || particles.isNotEmpty()) {
                trail.clear()
                particles.clear()
            }
            if (hasActiveClickRipples) clearClickRipples()
            return false
        }

        if (c.type == MotionEffectType.CLICK_HIGHLIGHT) {
            if (trail.isNotEmpty() || particles.isNotEmpty()) {
                trail.clear()
                particles.clear()
            }
            var anyActive = false
            for (r in clickRipples) {
                if (!r.active) continue
                if (nowMs - r.bornMs >= r.durationMs) {
                    r.active = false
                } else {
                    anyActive = true
                }
            }
            return anyActive
        }

        if (hasActiveClickRipples) clearClickRipples()

        val dtSec = if (lastUpdateMs == 0L) 0.016f else ((nowMs - lastUpdateMs).coerceIn(1L, 100L)) / 1000f
        lastUpdateMs = nowMs
        huePhase = (huePhase + dtSec * 140f * c.animationSpeed) % 360f

        var movedDist = 0f
        if (newX != null && newY != null && newX.isFinite() && newY.isFinite()) {
            if (!hasCursor) {
                cursorX = newX; cursorY = newY; hasCursor = true; lastMoveMs = nowMs
            } else {
                movedDist = hypot(newX - cursorX, newY - cursorY)
                if (movedDist > 0.75f) {
                    cursorX = newX; cursorY = newY; lastMoveMs = nowMs
                }
            }
        }

        val sizePx = c.sizeDp * density
        if (hasCursor && movedDist > 1.2f) {
            if (c.type == MotionEffectType.TRAIL || c.type == MotionEffectType.RAINBOW) {
                trail.addLast(TrailPoint(cursorX, cursorY, nowMs, huePhase))
                while (trail.size > c.trailLength) trail.removeFirst()
            }
            spawnParticlesOnMove(nowMs, movedDist, sizePx, c)
        }

        while (trail.isNotEmpty() && nowMs - trail.first().bornMs > c.lifetimeMs) {
            trail.removeFirst()
        }

        val speedMul = c.animationSpeed
        var writeIdx = 0
        for (i in 0 until particles.size) {
            val p = particles[i]
            if (nowMs - p.bornMs < p.lifeMs) {
                p.x += p.vx * dtSec * speedMul
                p.y += p.vy * dtSec * speedMul
                if (p.isRing) p.vy -= 18f * density * dtSec * speedMul
                particles[writeIdx++] = p
            }
        }
        while (particles.size > writeIdx) particles.removeAt(particles.lastIndex)

        val ambientActive = hasCursor && (c.type == MotionEffectType.NEON_GLOW || c.type == MotionEffectType.HIGHLIGHT_RING)
        val recentlyMoved = hasCursor && (nowMs - lastMoveMs) < (c.lifetimeMs + 300L)
        return ambientActive || trail.isNotEmpty() || particles.isNotEmpty() || recentlyMoved
    }

    private fun spawnParticlesOnMove(nowMs: Long, movedDist: Float, sizePx: Float, c: MotionEffectConfig) {
        if (c.type != MotionEffectType.SPARKLES && c.type != MotionEffectType.BUBBLES && c.type != MotionEffectType.RAINBOW) {
            return
        }
        val baseRate = when (c.type) {
            MotionEffectType.SPARKLES -> 0.12f
            MotionEffectType.BUBBLES -> 0.08f
            MotionEffectType.RAINBOW -> 0.09f
            else -> 0f
        }
        val maxParticles = c.quality.maxParticles
        spawnCarry += (movedDist / 8f) * baseRate * c.particleDensity
        val toSpawn = spawnCarry.toInt().coerceAtMost(4)
        spawnCarry -= toSpawn

        for (i in 0 until toSpawn) {
            if (particles.size >= maxParticles) break
            val angle = rng.nextFloat() * (2f * PI.toFloat())
            val speed = (18f + rng.nextFloat() * 54f) * (sizePx / 28f)
            val color = if (c.type == MotionEffectType.RAINBOW) {
                Color.HSVToColor(floatArrayOf((huePhase + rng.nextFloat() * 40f) % 360f, 0.92f, 1f))
            } else {
                c.colorArgb
            }
            val radius = if (c.type == MotionEffectType.BUBBLES) {
                sizePx * (0.28f + rng.nextFloat() * 0.42f)
            } else {
                sizePx * (0.22f + rng.nextFloat() * 0.36f)
            }
            val jitter = sizePx * 0.35f
            particles.add(
                Particle(
                    x = cursorX + (rng.nextFloat() - 0.5f) * jitter,
                    y = cursorY + (rng.nextFloat() - 0.5f) * jitter,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed - if (c.type == MotionEffectType.BUBBLES) sizePx * 0.8f else 0f,
                    bornMs = nowMs,
                    lifeMs = (c.lifetimeMs * (0.7f + rng.nextFloat() * 0.5f)).roundToLong().coerceAtLeast(180L),
                    radiusPx = radius.coerceAtLeast(2f),
                    rotation = rng.nextFloat() * 360f,
                    spin = (rng.nextFloat() - 0.5f) * 180f,
                    colorArgb = color,
                    isRing = c.type == MotionEffectType.BUBBLES,
                ),
            )
        }
    }

    fun draw(canvas: Canvas, nowMs: Long, config: MotionEffectConfig, density: Float) {
        val c = config.clamped()
        if (!c.enabled || c.type == MotionEffectType.NONE) return
        val sizePx = c.sizeDp * density
        val maxAlpha = (c.opacity * 255f).roundToInt().coerceIn(0, 255)

        when (c.type) {
            MotionEffectType.CLICK_HIGHLIGHT -> drawClickRipples(canvas, nowMs)
            MotionEffectType.TRAIL -> drawTrail(canvas, nowMs, c, sizePx, maxAlpha, rainbow = false)
            MotionEffectType.RAINBOW -> {
                drawTrail(canvas, nowMs, c, sizePx, maxAlpha, rainbow = true)
                drawParticles(canvas, nowMs, maxAlpha)
            }
            MotionEffectType.SPARKLES,
            MotionEffectType.BUBBLES -> drawParticles(canvas, nowMs, maxAlpha)
            MotionEffectType.NEON_GLOW -> if (hasCursor) drawNeonGlow(canvas, nowMs, c, sizePx, maxAlpha)
            MotionEffectType.HIGHLIGHT_RING -> if (hasCursor) drawHighlightRing(canvas, nowMs, c, sizePx, maxAlpha)
            MotionEffectType.NONE -> Unit
        }
    }

    private fun drawClickRipples(canvas: Canvas, nowMs: Long) {
        paint.shader = null
        for (r in clickRipples) {
            if (!r.active) continue
            val elapsed = (nowMs - r.bornMs).coerceAtLeast(0L)
            if (elapsed >= r.durationMs) {
                r.active = false
                continue
            }
            val t = elapsed.toFloat() / r.durationMs.toFloat()
            val inv = 1f - t
            val easeOut = 1f - inv * inv * inv
            val radius = r.maxRadiusPx * (0.24f + 0.76f * easeOut)

            paint.color = r.colorArgb

            // 1. Subtle soft inner glow fill
            val fillAlpha = (inv * inv * 56f).roundToInt().coerceIn(0, 255)
            if (fillAlpha > 1) {
                paint.style = Paint.Style.FILL
                paint.alpha = fillAlpha
                canvas.drawCircle(r.x, r.y, radius * 0.92f, paint)
            }

            // 2. Soft outer halo ring
            val haloAlpha = (inv * inv * 72f).roundToInt().coerceIn(0, 255)
            if (haloAlpha > 1) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = (r.maxRadiusPx * 0.16f).coerceIn(3f, 8f)
                paint.alpha = haloAlpha
                canvas.drawCircle(r.x, r.y, radius, paint)
            }

            // 3. Crisp expanding primary highlight ring
            val ringAlpha = (inv * 224f).roundToInt().coerceIn(0, 255)
            if (ringAlpha > 2) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = (r.maxRadiusPx * (0.095f - 0.045f * t)).coerceIn(2f, 5.5f)
                paint.alpha = ringAlpha
                canvas.drawCircle(r.x, r.y, radius, paint)
            }
        }
    }

    private fun drawTrail(canvas: Canvas, nowMs: Long, c: MotionEffectConfig, sizePx: Float, maxAlpha: Int, rainbow: Boolean) {
        if (trail.size < 2) return
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        for (i in 1 until trail.size) {
            val a = trail[i - 1]
            val b = trail[i]
            val progress = i.toFloat() / (trail.size - 1).toFloat()
            val ageRatio = 1f - ((nowMs - b.bornMs).toFloat() / c.lifetimeMs.toFloat()).coerceIn(0f, 1f)
            val alpha = (maxAlpha * progress * ageRatio).roundToInt().coerceIn(0, 255)
            if (alpha <= 2) continue
            val segColor = if (rainbow) Color.HSVToColor(floatArrayOf(b.hue, 0.92f, 1f)) else c.colorArgb
            paint.color = segColor
            paint.alpha = (alpha * 0.35f).roundToInt()
            paint.strokeWidth = (sizePx * 0.95f * progress).coerceAtLeast(2f)
            canvas.drawLine(a.x, a.y, b.x, b.y, paint)
            paint.alpha = alpha
            paint.strokeWidth = (sizePx * 0.42f * progress).coerceAtLeast(1.5f)
            canvas.drawLine(a.x, a.y, b.x, b.y, paint)
        }
    }

    private fun drawParticles(canvas: Canvas, nowMs: Long, maxAlpha: Int) {
        paint.shader = null
        for (p in particles) {
            val t = ((nowMs - p.bornMs).toFloat() / p.lifeMs.toFloat()).coerceIn(0f, 1f)
            val alpha = (maxAlpha * (1f - t) * (1f - t * 0.35f)).roundToInt().coerceIn(0, 255)
            if (alpha <= 2) continue
            if (p.isRing) {
                val r = p.radiusPx * (0.7f + 0.55f * t)
                paint.style = Paint.Style.FILL
                paint.color = p.colorArgb
                paint.alpha = (alpha * 0.22f).roundToInt()
                canvas.drawCircle(p.x, p.y, r, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = (r * 0.18f).coerceAtLeast(1.5f)
                paint.alpha = alpha
                canvas.drawCircle(p.x, p.y, r, paint)
                paint.style = Paint.Style.FILL
                paint.color = Color.WHITE
                paint.alpha = (alpha * 0.7f).roundToInt()
                canvas.drawCircle(p.x - r * 0.32f, p.y - r * 0.32f, (r * 0.18f).coerceAtLeast(1f), paint)
            } else {
                drawFourPointStar(canvas, p.x, p.y, p.radiusPx * (1f - 0.45f * t), p.rotation + p.spin * t, p.colorArgb, alpha)
            }
        }
    }

    private fun drawFourPointStar(canvas: Canvas, cx: Float, cy: Float, outerR: Float, rotDeg: Float, colorArgb: Int, alpha: Int) {
        val innerR = outerR * 0.34f
        starPath.reset()
        for (i in 0 until 8) {
            val r = if (i % 2 == 0) outerR else innerR
            val ang = Math.toRadians(rotDeg + i * 45.0)
            val px = cx + (cos(ang) * r).toFloat()
            val py = cy + (sin(ang) * r).toFloat()
            if (i == 0) starPath.moveTo(px, py) else starPath.lineTo(px, py)
        }
        starPath.close()
        paint.style = Paint.Style.FILL
        paint.color = colorArgb
        paint.alpha = alpha
        canvas.drawPath(starPath, paint)
        paint.color = Color.WHITE
        paint.alpha = (alpha * 0.75f).roundToInt()
        canvas.drawCircle(cx, cy, (outerR * 0.24f).coerceAtLeast(1f), paint)
    }

    private fun drawNeonGlow(canvas: Canvas, nowMs: Long, c: MotionEffectConfig, sizePx: Float, maxAlpha: Int) {
        val pulse = 0.88f + 0.12f * sin((nowMs / 1000.0) * 4.0 * c.animationSpeed).toFloat()
        val radius = (sizePx * 1.9f * pulse).coerceAtLeast(12f)
        val r = Color.red(c.colorArgb); val g = Color.green(c.colorArgb); val b = Color.blue(c.colorArgb)
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cursorX, cursorY, radius,
            intArrayOf(
                Color.argb((maxAlpha * 0.72f).roundToInt().coerceIn(0, 255), r, g, b),
                Color.argb((maxAlpha * 0.28f).roundToInt().coerceIn(0, 255), r, g, b),
                Color.argb(0, r, g, b),
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cursorX, cursorY, radius, paint)
        paint.shader = null
    }

    private fun drawHighlightRing(canvas: Canvas, nowMs: Long, c: MotionEffectConfig, sizePx: Float, maxAlpha: Int) {
        val boost = if (nowMs - lastMoveMs < 240L) 1.12f else 1.0f
        val breathe = 0.95f + 0.05f * sin((nowMs / 1000.0) * 3.2 * c.animationSpeed).toFloat()
        val radius = (sizePx * 1.45f * boost * breathe).coerceAtLeast(10f)
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = c.colorArgb
        paint.alpha = (maxAlpha * 0.14f).roundToInt()
        canvas.drawCircle(cursorX, cursorY, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (sizePx * 0.18f).coerceIn(2f, 8f)
        paint.alpha = maxAlpha
        canvas.drawCircle(cursorX, cursorY, radius, paint)
    }
}

/**
 * Low Latency Contextual Cursor & Motion Effect Overlay Engine (DEV.4).
 *
 * DEV.4 upgrades preserving DEV.3 low-latency performance:
 * 1. True full-display coverage using `WindowManager.maximumWindowMetrics.bounds`, `fitInsetsTypes = 0`,
 *    `fitInsetsSides = 0`, and `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`, plus live `OnApplyWindowInsetsListener`
 *    and `DisplayManager.DisplayListener` for hotplug, rotation, density, and auto-hide taskbar updates.
 * 2. Precomputed [CursorCoordinateMapper.PreparedTransform] updated ONLY on layout/display/space change
 *    (zero per-frame math overhead, zero bogus `ovH/logH` taskbar squish!).
 * 3. Pre-allocated `RectF` + `Bitmap.DENSITY_NONE` rendering eliminates hidden Android phone-vs-DeX density
 *    scaling (`480dpi` vs `149dpi`).
 * 4. Transition-only **Auto System Region Native Fallback** ([TaskbarRegionFallbackPolicy]) cleanly reveals
 *    Samsung's native cursor over the DeX taskbar (or when moving off the DeX display) without per-frame
 *    Binder calls, flicker, or double cursors.
 * 5. Optional **Coordinate Calibration & Debug Mode** drawing a crosshair at `(localX, localY)` BEFORE
 *    hotspot subtraction plus live dual logical/physical coordinate telemetry.
 */
object CursorFxEffectOverlay {
    const val FULL_OVERLAY_LEASE_MS = 4_000L
    private const val LEASE_RENEW_INTERVAL_MS = 1_000L
    private const val COORD_STALE_FAILSAFE_MS = 2_500L

    data class CalibrationSnapshot(
        val rawLogicalX: Float = Float.NaN,
        val rawLogicalY: Float = Float.NaN,
        val rawPhysicalX: Float = Float.NaN,
        val rawPhysicalY: Float = Float.NaN,
        val targetDisplayId: Int = -1,
        val displayBoundsText: String = "",
        val physicalBoundsText: String = "",
        val usableBoundsText: String = "",
        val overlayBoundsText: String = "",
        val overlayOriginText: String = "",
        val canvasBoundsText: String = "",
        val insetsText: String = "",
        val taskbarRectText: String = "none",
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val localX: Float = Float.NaN,
        val localY: Float = Float.NaN,
        val sourceBitmapDims: String = "",
        val renderedBitmapDims: String = "",
        val sourceHotspotText: String = "",
        val scaledHotspotText: String = "",
        val finalDrawText: String = "",
        val windowTypeText: String = "TYPE_APPLICATION_OVERLAY (fitInsets=0)",
        val windowFlagsText: String = "NOT_FOCUSABLE|NOT_TOUCHABLE|LAYOUT_IN_SCREEN|NO_LIMITS|HW_ACCEL",
        val coversFullDisplay: Boolean = false,
        val regionState: String = "idle",
    )

    data class OverlayTelemetry(
        val running: Boolean = false,
        val fullCursorMode: Boolean = false,
        val displayId: Int = -1,
        val resolutionText: String = "",
        val refreshRateHz: Float = 0f,
        val coordinateSpace: CursorCoordinateMapper.CoordinateSpace = CursorCoordinateMapper.CoordinateSpace.LOGICAL,
        val renderBackend: RenderBackend = RenderBackend.HARDWARE_VIEW,
        val perf: CursorPerfMetrics.Snapshot = CursorPerfMetrics.Snapshot(),
        val currentPointerType: Int = CursorRoleRegistry.TYPE_ARROW,
        val currentRoleLabel: String = "Normal Select",
        val pointerSource: String = "unknown",
        val forceHideActive: Boolean = false,
        val watchdogStatus: String = "idle",
        val regionState: String = "idle",
        val taskbarCoverageSummary: String = "not_running",
        val popupSummary: String = "none",
        val overlayAlpha: Float = 0.79f,
        val frameTimestamps: CursorFrameScheduler.FrameTimestamps = CursorFrameScheduler.FrameTimestamps(),
        val calibration: CalibrationSnapshot = CalibrationSnapshot(),
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val metrics = CursorPerfMetrics()
    private val latestSample = AtomicReference<CursorFxClient.CursorFrameSample?>(null)
    private val latestDualSample = AtomicReference<CursorFxClient.DualCoordSample?>(null)
    private val latestPopups = AtomicReference(HybridCursorStateMachine.SystemPopupSnapshot())
    private val renderCacheRef = AtomicReference<CursorRenderCache?>(null)
    private val preparedTransformRef = AtomicReference<CursorCoordinateMapper.PreparedTransform?>(null)
    private val lastDrawCalibrationRef = AtomicReference<CalibrationSnapshot?>(null)
    private val regionPolicy = TaskbarRegionFallbackPolicy()
    private val hybridMachine = HybridCursorStateMachine()
    private val handoffState = MultiDisplayHandoff.StateMachine()
    private val latestTopology = AtomicReference(MultiDisplayHandoff.TopologySnapshot.EMPTY)
    private val topologyRefreshNeeded = AtomicBoolean(true)
    private val visibilityTracker = OverlayVisibilityMonitor.VisibilityHysteresisTracker()
    private data class PendingClick(
        val localX: Float,
        val localY: Float,
        val colorArgb: Int,
        val maxRadiusPx: Float,
    )

    private val readinessHandshake = CursorFrameScheduler.FrameReadinessHandshake()
    private val overlaySessionToken = java.util.concurrent.atomic.AtomicLong(0L)
    private val actualCursorHeadDrawSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val pendingClicks = java.util.concurrent.ConcurrentLinkedQueue<PendingClick>()

    @Volatile private var attachedAppContext: Context? = null
    @Volatile private var attachedDisplayId: Int = -1
    @Volatile private var attachedWindowManager: WindowManager? = null
    @Volatile private var attachedDisplayManager: DisplayManager? = null
    @Volatile private var attachedDisplayListener: DisplayManager.DisplayListener? = null
    @Volatile private var attachedOverlayContext: Context? = null
    @Volatile private var attachedRootView: View? = null
    @Volatile private var attachedLayoutParams: WindowManager.LayoutParams? = null
    @Volatile private var activeRenderer: RendererHandle? = null
    @Volatile private var samplerThread: Thread? = null
    @Volatile private var samplingActive = AtomicBoolean(false)
    @Volatile private var visibilityMonitorThread: Thread? = null
    @Volatile private var visibilityMonitorActive = AtomicBoolean(false)

    @Volatile private var fullCursorEnabled: Boolean = false
    @Volatile private var autoSystemRegionFallbackEnabled: Boolean = true
    @Volatile private var calibrationDebugEnabled: Boolean = false
    @Volatile private var suppressOverlayHeadForFallback: Boolean = false
    @Volatile private var currentEffectivePointerSizePx: Int = SamsungPointerSizeSync.effectiveSizePxForStep(SamsungPointerSizeSync.DEFAULT_STEP)
    @Volatile private var clickMonitorActiveState: Boolean = false
    @Volatile private var multiDisplayDragMonitorActiveState: Boolean = false
    @Volatile private var overlayRebindInProgress: Boolean = false
    @Volatile private var pendingRebindTargetDisplayId: Int = -1
    @Volatile private var rebindDrawSeqBaseline: Long = 0L
    @Volatile private var rebindOverlayReadyLogged: Boolean = false
    @Volatile private var lastObservedPointerDisplayForLog: Int = -1
    @Volatile private var activeTaskbarRect: TaskbarRegionFallbackPolicy.RectFSimple = TaskbarRegionFallbackPolicy.EMPTY_RECT
    @Volatile private var regionStateText: String = "idle"
    @Volatile private var overlayLaidOut: Boolean = false
    @Volatile private var localViewVisible: Boolean = true
    @Volatile private var localSurfaceAlive: Boolean = true
    @Volatile private var lastCursorActivityMs: Long = 0L
    @Volatile private var currentOverlayAlpha: Float = 0.79f
    @Volatile private var surfaceFallbackPromoted: Boolean = false
    @Volatile private var rendererSwapInProgress: Boolean = false

    @Volatile private var activeLeaseSessionId: String? = null
    @Volatile private var currentEffectConfig: MotionEffectConfig = MotionEffectConfig()
    @Volatile private var currentCoordSpace: CursorCoordinateMapper.CoordinateSpace = CursorCoordinateMapper.CoordinateSpace.LOGICAL
    @Volatile private var currentRenderBackend: RenderBackend = RenderBackend.HARDWARE_VIEW
    @Volatile private var currentSamplingTargetHz: Int = 0
    @Volatile private var currentGeometry: CursorCoordinateMapper.DisplayGeometry? = null
    @Volatile private var watchdogStatusText: String = "idle"
    @Volatile private var lastRenderFrameElapsedMs: Long = 0L
    @Volatile private var lastValidSampleElapsedMs: Long = 0L
    @Volatile private var lastActualCursorHeadDrawElapsedMs: Long = 0L
    @Volatile private var lastSurfaceSubmissionElapsedMs: Long = 0L
    @Volatile private var lastSubmissionSignalKind: String = "none"
    @Volatile private var firstFrameReadyDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var healthFailureCallback: ((String) -> Unit)? = null
    @Volatile private var displayHandedOffCallback: ((Int) -> Unit)? = null

    private interface RendererHandle {
        fun startLoop(initialMode: CursorFrameScheduler.SchedulerMode = CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY)
        fun stopLoop()
        fun wakeIfIdle()
        fun requestFrameForHandshake(nowMs: Long)
        fun checkSchedulerHealth(nowMs: Long, overlayVisible: Boolean, hasPendingWork: Boolean)
        fun forceBackgroundFallback(nowMs: Long, reason: String)
        fun hasPendingWorkForSample(sample: CursorFxClient.CursorFrameSample?): Boolean
        fun isSleepingIdle(): Boolean
        fun schedulerSnapshot(): CursorFrameScheduler.FrameTimestamps
        fun updateConfig(effect: MotionEffectConfig, fullCursor: Boolean)
        fun updateTransform(transform: CursorCoordinateMapper.PreparedTransform)
    }

    fun isRunning(): Boolean = attachedRootView != null && attachedDisplayId > 0

    fun isFullCursorOverlayActive(): Boolean = isRunning() && fullCursorEnabled

    /** Wakes the isolated visibility monitor immediately (e.g. View/Surface callback or SAF picker launch/return). */
    fun requestImmediateVisibilityCheck() {
        visibilityMonitorThread?.let { LockSupport.unpark(it) }
    }

    fun telemetry(): OverlayTelemetry {
        val g = currentGeometry
        val t = preparedTransformRef.get()
        val s = latestSample.get()
        val rawType = s?.pointerType ?: CursorRoleRegistry.TYPE_ARROW
        val overrides = renderCacheRef.get()?.oemRoleOverrides ?: emptyMap()
        val resolvedText = when (val r = CursorRoleRegistry.resolve(rawType, overrides)) {
            is CursorRoleRegistry.RoleResolution.Hidden -> "Hidden (${r.reason})"
            is CursorRoleRegistry.RoleResolution.Mapped -> "${r.role.enLabel} [${r.source}]"
        }
        val taskbarSummary = when {
            !isRunning() || g == null -> "not_running"
            !fullCursorEnabled -> "effects_only (coversFull=${g.coversFullDisplay})"
            activeTaskbarRect.isEmpty && g.coversFullDisplay -> "full_display_no_inset (auto-hide or zero bar)"
            autoSystemRegionFallbackEnabled -> "auto_native_fallback (bar=${activeTaskbarRect.formatCompact()}, state=$regionStateText)"
            else -> "full_overlay_forced (coversFull=${g.coversFullDisplay}, bar=${activeTaskbarRect.formatCompact()})"
        }
        val pop = latestPopups.get()
        val popupSummary = "${pop.source}(vis=${pop.overlayVisibility.key}:${pop.overlayVisibilityReason},full=${pop.fullDisplayPopupActive},focused=${pop.focusedSystemUiPopup},rects=${pop.popupRects.size})"
        val cal = lastDrawCalibrationRef.get() ?: buildBaseCalibration(g, t, s, latestDualSample.get())
        val ts = activeRenderer?.schedulerSnapshot() ?: CursorFrameScheduler.FrameTimestamps(
            lastValidSampleMs = lastValidSampleElapsedMs,
            lastActualCursorHeadDrawMs = lastActualCursorHeadDrawElapsedMs,
            lastSurfaceSubmissionMs = lastSurfaceSubmissionElapsedMs,
            cursorHeadDrawSeq = actualCursorHeadDrawSeq.get(),
            submissionSignalKind = lastSubmissionSignalKind,
        )
        return OverlayTelemetry(
            running = isRunning(),
            fullCursorMode = fullCursorEnabled,
            displayId = attachedDisplayId,
            resolutionText = g?.let { "${it.logicalWidth}×${it.logicalHeight} (rot=${it.rotation * 90}°, ${it.densityDpi}dpi)" }.orEmpty(),
            refreshRateHz = g?.refreshRateHz ?: 0f,
            coordinateSpace = currentCoordSpace,
            renderBackend = currentRenderBackend,
            perf = metrics.snapshot(),
            currentPointerType = rawType,
            currentRoleLabel = resolvedText,
            pointerSource = s?.pointerSource ?: "none",
            forceHideActive = s?.forceHideActive == true,
            watchdogStatus = watchdogStatusText,
            regionState = regionStateText,
            taskbarCoverageSummary = taskbarSummary,
            popupSummary = popupSummary,
            overlayAlpha = currentOverlayAlpha,
            frameTimestamps = ts,
            calibration = cal,
        )
    }

    private fun buildBaseCalibration(
        g: CursorCoordinateMapper.DisplayGeometry?,
        t: CursorCoordinateMapper.PreparedTransform?,
        s: CursorFxClient.CursorFrameSample?,
        dual: CursorFxClient.DualCoordSample?,
    ): CalibrationSnapshot {
        if (g == null) return CalibrationSnapshot()
        return CalibrationSnapshot(
            rawLogicalX = if (dual?.logicalValid == true) dual.logicalX else if (currentCoordSpace != CursorCoordinateMapper.CoordinateSpace.PHYSICAL && s?.validPos == true) s.x else Float.NaN,
            rawLogicalY = if (dual?.logicalValid == true) dual.logicalY else if (currentCoordSpace != CursorCoordinateMapper.CoordinateSpace.PHYSICAL && s?.validPos == true) s.y else Float.NaN,
            rawPhysicalX = if (dual?.physicalValid == true) dual.physicalX else if (currentCoordSpace == CursorCoordinateMapper.CoordinateSpace.PHYSICAL && s?.validPos == true) s.x else Float.NaN,
            rawPhysicalY = if (dual?.physicalValid == true) dual.physicalY else if (currentCoordSpace == CursorCoordinateMapper.CoordinateSpace.PHYSICAL && s?.validPos == true) s.y else Float.NaN,
            targetDisplayId = g.displayId,
            displayBoundsText = "${g.logicalWidth}×${g.logicalHeight} (${g.densityDpi}dpi, rot=${g.rotation * 90}°)",
            physicalBoundsText = "${g.physicalWidth}×${g.physicalHeight}",
            usableBoundsText = "${g.usableWidth}×${g.usableHeight}",
            overlayBoundsText = "${g.overlayWidth}×${g.overlayHeight}",
            overlayOriginText = "(${g.overlayOriginX}, ${g.overlayOriginY})",
            canvasBoundsText = "${g.effectiveCanvasWidth}×${g.effectiveCanvasHeight}",
            insetsText = "nav[${g.navBarInsets.formatCompact()}] tap[${g.tappableInsets.formatCompact()}] sys[${g.systemBarInsets.formatCompact()}]",
            taskbarRectText = activeTaskbarRect.formatCompact(),
            scaleX = t?.let { it.scaleX * it.canvasScaleX } ?: 1f,
            scaleY = t?.let { it.scaleY * it.canvasScaleY } ?: 1f,
            coversFullDisplay = g.coversFullDisplay,
            regionState = regionStateText,
        )
    }

    /** Updates the pre-decoded role Bitmap/ANI cache atomically without recreating the overlay window. */
    fun updateRenderCache(newCache: CursorRenderCache) {
        val old = renderCacheRef.getAndSet(newCache)
        activeRenderer?.wakeIfIdle()
        if (old != null && old !== newCache) {
            mainHandler.postDelayed({ old.recycleAll() }, 250L)
        }
    }

    /** Syncs effective Samsung cursor size (px) so Click Highlight ripple radius scales automatically. */
    fun updatePointerSizePx(effectiveSizePx: Int) {
        currentEffectivePointerSizePx = effectiveSizePx.coerceIn(32, 128)
    }

    fun bindLeaseSession(sessionId: String?, statusNote: String) {
        activeLeaseSessionId = sessionId
        watchdogStatusText = statusNote
        regionPolicy.reset(nativeInitiallyHidden = sessionId != null)
        hybridMachine.reset(
            initialState = if (sessionId != null) HybridCursorStateMachine.HybridState.FULL_OVERLAY else HybridCursorStateMachine.HybridState.NATIVE_FALLBACK,
            nativeInitiallyHidden = sessionId != null,
        )
        handoffState.reset()
        topologyRefreshNeeded.set(true)
        suppressOverlayHeadForFallback = false
        regionStateText = if (sessionId != null) HybridCursorStateMachine.HybridState.FULL_OVERLAY.key else "idle"
    }

    /**
     * Starts the overlay in Automatic Hybrid Full Cursor Overlay Mode and strictly awaits ALL readiness
     * gates BEFORE returning `true` (required before `forceHideCursor(true)`!):
     * 1. Overlay laid out (`width > 0 && height > 0`).
     * 2. Precomputed [CursorCoordinateMapper.PreparedTransform] ready.
     * 3. Valid coordinate sample received.
     * 4. First frame actually rendered.
     */
    suspend fun startFullOverlayAndAwaitReady(
        context: Context,
        dexDisplayId: Int,
        profile: CursorProfile,
        settings: CursorFxSettings,
        prebuiltCache: CursorRenderCache? = null,
        onDisplayHandedOff: ((Int) -> Unit)? = null,
        onHealthFailure: (String) -> Unit,
    ): Boolean {
        val app = context.applicationContext ?: context
        if (dexDisplayId <= 0 || !Settings.canDrawOverlays(app) || ShizukuAccess.status() != ShizukuStatus.READY) {
            return false
        }
        if (!CursorFxClient.ensureConnected(app)) return false

        val effectiveSize = SamsungPointerSizeSync.effectiveSizePxForStep(settings.pointerSizeStep)
        currentEffectivePointerSizePx = effectiveSize
        val cache = prebuiltCache ?: CursorRenderCache.build(app, profile, effectiveSize)
        updateRenderCache(cache)

        val ready = CompletableDeferred<Boolean>()
        firstFrameReadyDeferred = ready
        healthFailureCallback = onHealthFailure
        displayHandedOffCallback = onDisplayHandedOff
        watchdogStatusText = "awaiting_layout_and_sample"
        autoSystemRegionFallbackEnabled = true
        calibrationDebugEnabled = settings.calibrationDebugEnabled
        suppressOverlayHeadForFallback = false
        overlayLaidOut = false
        latestPopups.set(HybridCursorStateMachine.SystemPopupSnapshot())

        startInternal(
            app = app,
            dexDisplayId = dexDisplayId,
            effectConfig = profile.effect,
            fullCursor = true,
            coordSpace = settings.coordinateSpace,
            backend = settings.renderBackend,
            samplingTargetHz = settings.samplingTargetHz,
            autoSystemRegionFallback = true,
            calibrationDebug = settings.calibrationDebugEnabled,
        )

        val ok = withTimeoutOrNull(3_000L) { ready.await() } == true
        firstFrameReadyDeferred = null
        if (!ok) {
            stop()
            watchdogStatusText = "startup_timeout_not_ready"
        }
        return ok
    }

    /** Syncs Native-Mode effects overlay or live-updates settings on an already running overlay. */
    fun sync(
        context: Context,
        dexDisplayId: Int,
        effectConfig: MotionEffectConfig,
        activeEnabled: Boolean,
        coordSpace: CursorCoordinateMapper.CoordinateSpace = CursorCoordinateMapper.CoordinateSpace.LOGICAL,
        backend: RenderBackend = RenderBackend.HARDWARE_VIEW,
        samplingTargetHz: Int = 0,
        autoSystemRegionFallback: Boolean = true,
        calibrationDebug: Boolean = false,
        effectivePointerSizePx: Int = currentEffectivePointerSizePx,
    ) {
        val app = context.applicationContext ?: context
        val spaceChanged = currentCoordSpace != coordSpace
        currentEffectConfig = effectConfig.clamped()
        currentEffectivePointerSizePx = effectivePointerSizePx.coerceIn(32, 128)
        currentCoordSpace = coordSpace
        currentSamplingTargetHz = samplingTargetHz
        autoSystemRegionFallbackEnabled = autoSystemRegionFallback
        calibrationDebugEnabled = calibrationDebug
        if (!calibrationDebug) {
            latestDualSample.set(null)
        }
        if (currentEffectConfig.type != MotionEffectType.CLICK_HIGHLIGHT) {
            pendingClicks.clear()
        }

        if (spaceChanged) {
            currentGeometry?.let { g -> rebuildPreparedTransform(g) }
        }

        if (fullCursorEnabled && isRunning()) {
            if (currentRenderBackend == backend) {
                activeRenderer?.updateConfig(currentEffectConfig, fullCursor = true)
                samplerThread?.let { LockSupport.unpark(it) }
                return
            }
            // Backend changed in Full Overlay Mode -> controller handles safe restart/restore.
            return
        }

        val shouldRunEffects = activeEnabled &&
            (calibrationDebug || (currentEffectConfig.enabled && currentEffectConfig.type != MotionEffectType.NONE)) &&
            dexDisplayId > 0 &&
            ShizukuAccess.status() == ShizukuStatus.READY &&
            Settings.canDrawOverlays(app)

        if (!shouldRunEffects) {
            stop()
            return
        }

        if (isRunning() && attachedDisplayId == dexDisplayId && currentRenderBackend == backend) {
            activeRenderer?.updateConfig(currentEffectConfig, fullCursor = false)
            samplerThread?.let { LockSupport.unpark(it) }
            return
        }

        stop()
        startInternal(
            app = app,
            dexDisplayId = dexDisplayId,
            effectConfig = currentEffectConfig,
            fullCursor = false,
            coordSpace = coordSpace,
            backend = backend,
            samplingTargetHz = samplingTargetHz,
            autoSystemRegionFallback = autoSystemRegionFallback,
            calibrationDebug = calibrationDebug,
        )
    }

    fun stop() {
        overlaySessionToken.incrementAndGet()
        readinessHandshake.cancel()
        handoffState.reset()
        latestTopology.set(MultiDisplayHandoff.TopologySnapshot.EMPTY)
        topologyRefreshNeeded.set(true)
        pendingClicks.clear()
        samplingActive.set(false)
        visibilityMonitorActive.set(false)
        samplerThread?.let { t ->
            t.interrupt()
            LockSupport.unpark(t)
        }
        samplerThread = null
        visibilityMonitorThread?.let { t ->
            t.interrupt()
            LockSupport.unpark(t)
        }
        visibilityMonitorThread = null
        val stopClickMon = clickMonitorActiveState
        val stopDragMon = multiDisplayDragMonitorActiveState
        clickMonitorActiveState = false
        multiDisplayDragMonitorActiveState = false
        if (stopClickMon || stopDragMon) {
            // Disable passive evdev monitor off UI thread so FDs close promptly.
            Thread(
                {
                    if (stopClickMon) runCatching { CursorFxClient.setClickMonitorEnabledDirect(false, -1) }
                    if (stopDragMon) runCatching { CursorFxClient.setMultiDisplayDragMonitorEnabledDirect(false) }
                },
                "cursorfx_click_stop",
            ).apply { isDaemon = true; start() }
        }
        activeLeaseSessionId = null
        fullCursorEnabled = false
        suppressOverlayHeadForFallback = false
        overlayRebindInProgress = false
        pendingRebindTargetDisplayId = -1
        rebindOverlayReadyLogged = false
        lastObservedPointerDisplayForLog = -1
        overlayLaidOut = false
        localViewVisible = true
        localSurfaceAlive = true
        surfaceFallbackPromoted = false
        rendererSwapInProgress = false
        lastActualCursorHeadDrawElapsedMs = 0L
        lastSurfaceSubmissionElapsedMs = 0L
        lastSubmissionSignalKind = "none"
        visibilityTracker.reset()
        healthFailureCallback = null
        displayHandedOffCallback = null
        firstFrameReadyDeferred?.complete(false)
        firstFrameReadyDeferred = null
        latestSample.set(null)
        latestDualSample.set(null)
        latestPopups.set(HybridCursorStateMachine.SystemPopupSnapshot())
        lastDrawCalibrationRef.set(null)
        preparedTransformRef.set(null)
        activeTaskbarRect = TaskbarRegionFallbackPolicy.EMPTY_RECT
        regionStateText = "stopped"

        val dm = attachedDisplayManager
        val listener = attachedDisplayListener
        attachedDisplayManager = null
        attachedDisplayListener = null
        if (dm != null && listener != null) {
            runCatching { dm.unregisterDisplayListener(listener) }
        }

        val view = attachedRootView
        val wm = attachedWindowManager
        val renderer = activeRenderer
        attachedRootView = null
        attachedLayoutParams = null
        attachedWindowManager = null
        attachedOverlayContext = null
        attachedAppContext = null
        activeRenderer = null
        attachedDisplayId = -1
        currentGeometry = null
        watchdogStatusText = "stopped"

        if (view != null && wm != null) {
            mainHandler.post {
                renderer?.stopLoop()
                runCatching { wm.removeViewImmediate(view) }
            }
        }
    }

    private fun readDisplayGeometry(
        dm: DisplayManager,
        wm: WindowManager,
        overlayCtx: Context,
        dexDisplayId: Int,
        existing: CursorCoordinateMapper.DisplayGeometry? = null,
    ): CursorCoordinateMapper.DisplayGeometry? {
        val display = dm.getDisplay(dexDisplayId) ?: return null
        val dmMetrics = overlayCtx.resources.displayMetrics
        val mode = display.mode
        val maxBounds = runCatching { wm.maximumWindowMetrics.bounds }.getOrNull()
        val curBounds = runCatching { wm.currentWindowMetrics.bounds }.getOrNull()
        val maxW = (maxBounds?.width() ?: dmMetrics.widthPixels).coerceAtLeast(1)
        val maxH = (maxBounds?.height() ?: dmMetrics.heightPixels).coerceAtLeast(1)
        val usableW = (curBounds?.width() ?: dmMetrics.widthPixels).coerceAtLeast(1)
        val usableH = (curBounds?.height() ?: dmMetrics.heightPixels).coerceAtLeast(1)
        val physW = (mode?.physicalWidth ?: maxW).coerceAtLeast(1)
        val physH = (mode?.physicalHeight ?: maxH).coerceAtLeast(1)

        return CursorCoordinateMapper.DisplayGeometry(
            displayId = dexDisplayId,
            logicalWidth = maxW,
            logicalHeight = maxH,
            physicalWidth = physW,
            physicalHeight = physH,
            rotation = display.rotation,
            densityDpi = dmMetrics.densityDpi,
            refreshRateHz = (mode?.refreshRate ?: display.refreshRate).coerceIn(30f, 240f),
            overlayOriginX = existing?.overlayOriginX ?: 0,
            overlayOriginY = existing?.overlayOriginY ?: 0,
            overlayWidth = existing?.overlayWidth?.takeIf { it > 0 } ?: maxW,
            overlayHeight = existing?.overlayHeight?.takeIf { it > 0 } ?: maxH,
            usableWidth = usableW,
            usableHeight = usableH,
            canvasWidth = existing?.canvasWidth ?: 0,
            canvasHeight = existing?.canvasHeight ?: 0,
            systemBarInsets = existing?.systemBarInsets ?: CursorCoordinateMapper.InsetsRect(),
            navBarInsets = existing?.navBarInsets ?: CursorCoordinateMapper.InsetsRect(),
            tappableInsets = existing?.tappableInsets ?: CursorCoordinateMapper.InsetsRect(),
        )
    }

    private fun rebuildPreparedTransform(geom: CursorCoordinateMapper.DisplayGeometry) {
        currentGeometry = geom
        val prepared = CursorCoordinateMapper.prepare(currentCoordSpace, geom)
        preparedTransformRef.set(prepared)
        activeTaskbarRect = regionPolicy.primaryTaskbarRect(geom)
        activeRenderer?.updateTransform(prepared)
    }

    private fun startInternal(
        app: Context,
        dexDisplayId: Int,
        effectConfig: MotionEffectConfig,
        fullCursor: Boolean,
        coordSpace: CursorCoordinateMapper.CoordinateSpace,
        backend: RenderBackend,
        samplingTargetHz: Int,
        autoSystemRegionFallback: Boolean,
        calibrationDebug: Boolean,
    ) {
        val dm = app.getSystemService(DisplayManager::class.java) ?: return
        val display = dm.getDisplay(dexDisplayId) ?: return
        val overlayCtx = runCatching { CorePlatform.overlayContext(app, display) }.getOrNull() ?: return
        val wm = overlayCtx.getSystemService(WindowManager::class.java) ?: return

        val geom = readDisplayGeometry(dm, wm, overlayCtx, dexDisplayId) ?: return

        val mySessionToken = overlaySessionToken.incrementAndGet()
        readinessHandshake.cancel()
        handoffState.reset()
        topologyRefreshNeeded.set(true)
        currentEffectConfig = effectConfig.clamped()
        currentCoordSpace = coordSpace
        currentRenderBackend = backend
        currentSamplingTargetHz = samplingTargetHz
        autoSystemRegionFallbackEnabled = autoSystemRegionFallback
        calibrationDebugEnabled = calibrationDebug
        fullCursorEnabled = fullCursor
        suppressOverlayHeadForFallback = false
        overlayRebindInProgress = false
        pendingRebindTargetDisplayId = -1
        rebindOverlayReadyLogged = false
        lastObservedPointerDisplayForLog = dexDisplayId
        overlayLaidOut = false
        localViewVisible = true
        localSurfaceAlive = true
        surfaceFallbackPromoted = backend == RenderBackend.HARDWARE_SURFACE_VIEW
        rendererSwapInProgress = false
        regionPolicy.reset(nativeInitiallyHidden = false)
        metrics.reset(SystemClock.elapsedRealtimeNanos())
        lastRenderFrameElapsedMs = SystemClock.elapsedRealtime()
        lastValidSampleElapsedMs = SystemClock.elapsedRealtime()
        lastActualCursorHeadDrawElapsedMs = 0L
        lastSurfaceSubmissionElapsedMs = 0L
        lastSubmissionSignalKind = "none"
        actualCursorHeadDrawSeq.set(0L)

        val initialTransform = CursorCoordinateMapper.prepare(coordSpace, geom)
        currentGeometry = geom
        preparedTransformRef.set(initialTransform)
        activeTaskbarRect = regionPolicy.primaryTaskbarRect(geom)

        // DEV.7 ANDROID 12–17 UNTRUSTED-TOUCH PASS-THROUGH FIX:
        // Android's InputDispatcher blocks left/right mouse clicks & hover pass-through and displays
        // "App is not optimized for the current Android version" if a TYPE_APPLICATION_OVERLAY with
        // FLAG_NOT_TOUCHABLE has LayoutParams.alpha > InputManager.getMaximumObscuringOpacityForTouch() (0.8f).
        val maxTouchOpacity = runCatching {
            app.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch
        }.getOrNull()
        val safeOverlayAlpha = HybridCursorStateMachine.computeSafePassThroughOverlayAlpha(maxTouchOpacity)
        currentOverlayAlpha = safeOverlayAlpha

        // DEV.4 FULL-DISPLAY COVERAGE FIX:
        // Explicitly clear `fitInsetsTypes` and `fitInsetsSides` (API 30+), set cutout mode ALWAYS,
        // and request exact `maximumWindowMetrics` full-display bounds so WindowManager does NOT
        // shrink the overlay above the DeX taskbar!
        val params = buildOverlayLayoutParams(geom.logicalWidth, geom.logicalHeight, safeOverlayAlpha)

        val rootView: View
        val renderer: RendererHandle
        if (backend == RenderBackend.HARDWARE_SURFACE_VIEW) {
            val sv = HardwareSurfaceCursorView(overlayCtx, mySessionToken, initialTransform, currentEffectConfig, fullCursor)
            rootView = sv
            renderer = sv
        } else {
            val hv = HardwareNodeCursorView(overlayCtx, mySessionToken, initialTransform, currentEffectConfig, fullCursor)
            rootView = hv
            renderer = hv
        }

        installInsetsListener(rootView)

        // Track display hotplug, topology changes, resolution, rotation, density, and refresh-rate dynamically.
        val dispListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                topologyRefreshNeeded.set(true)
                requestImmediateVisibilityCheck()
            }

            override fun onDisplayRemoved(displayId: Int) {
                topologyRefreshNeeded.set(true)
                if (displayId == attachedDisplayId) {
                    val fallbackId = CursorFxController.detectAllEligibleDexDisplayIds(app)
                        .firstOrNull { it > 0 && it != displayId }
                    if (fallbackId != null && fullCursorEnabled && activeLeaseSessionId != null) {
                        val action = handoffState.onAttachedDisplayDisconnected(
                            disconnectedDisplayId = displayId,
                            fallbackEligibleDisplayId = fallbackId,
                            nowMs = SystemClock.elapsedRealtime(),
                        )
                        if (action is MultiDisplayHandoff.Action.RebindOverlayToDisplay) {
                            Log.i(
                                MultiDisplayHandoff.LOG_TAG,
                                "HANDOFF_BEGIN from=d$displayId to=d$fallbackId reason=${action.reason.token}",
                            )
                            suppressOverlayHeadForFallback = true
                            val sid = activeLeaseSessionId
                            if (sid != null) {
                                Thread(
                                    {
                                        if (CursorFxClient.setHandoffNativeVisibleDirect(sid, nativeVisible = true)) {
                                            hybridMachine.commitBinderHideState(false)
                                            regionPolicy.commitBinderHideState(false)
                                            Log.i(MultiDisplayHandoff.LOG_TAG, "NATIVE_CURSOR_RESTORED")
                                        }
                                        CursorFxClient.updateFullOverlayLeaseDisplayDirect(sid, fallbackId)
                                    },
                                    "cursorfx_handoff_disc",
                                ).apply { isDaemon = true; start() }
                            }
                            rebindOverlayWindowToDisplay(
                                targetDisplayId = fallbackId,
                                sessionToken = mySessionToken,
                                fromDisplayId = displayId,
                            )
                            return
                        }
                    }
                    watchdogStatusText = "display_removed"
                    healthFailureCallback?.invoke("display_removed")
                } else {
                    requestImmediateVisibilityCheck()
                }
            }

            override fun onDisplayChanged(displayId: Int) {
                topologyRefreshNeeded.set(true)
                if (displayId != attachedDisplayId) {
                    requestImmediateVisibilityCheck()
                    return
                }
                val curWm = attachedWindowManager ?: return
                val curCtx = attachedOverlayContext ?: return
                val curView = attachedRootView ?: return
                val refreshed = readDisplayGeometry(dm, curWm, curCtx, displayId, currentGeometry) ?: return
                val sizeChanged = refreshed.logicalWidth != currentGeometry?.logicalWidth ||
                    refreshed.logicalHeight != currentGeometry?.logicalHeight
                rebuildPreparedTransform(refreshed)
                if (sizeChanged) {
                    val lp = curView.layoutParams as? WindowManager.LayoutParams
                    if (lp != null) {
                        lp.width = refreshed.logicalWidth
                        lp.height = refreshed.logicalHeight
                        attachedLayoutParams = lp
                        runCatching { curWm.updateViewLayout(curView, lp) }
                    }
                }
            }
        }
        dm.registerDisplayListener(dispListener, mainHandler)

        attachedAppContext = app
        attachedDisplayId = dexDisplayId
        attachedDisplayManager = dm
        attachedDisplayListener = dispListener
        attachedWindowManager = wm
        attachedOverlayContext = overlayCtx
        attachedRootView = rootView
        attachedLayoutParams = params
        activeRenderer = renderer

        mainHandler.post {
            if (attachedRootView !== rootView || overlaySessionToken.get() != mySessionToken) return@post
            val added = runCatching {
                wm.addView(rootView, params)
                rootView.requestApplyInsets()
                renderer.startLoop(CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY)
            }.isSuccess
            if (!added) {
                firstFrameReadyDeferred?.complete(false)
                stop()
            }
        }

        startDedicatedSamplerThread(dexDisplayId, mySessionToken)
        if (fullCursor) {
            startVisibilityMonitorThread(mySessionToken)
        }
    }

    private fun buildOverlayLayoutParams(width: Int, height: Int, safeOverlayAlpha: Float): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            x = 0
            y = 0
            gravity = Gravity.TOP or Gravity.START
            title = "DexAdvancedCursorFx"
            alpha = safeOverlayAlpha
            fitInsetsTypes = 0
            fitInsetsSides = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

    /**
     * DEV.11 Seamless In-Place Multi-Display Overlay Rebind:
     * Migrates the single hardware-accelerated overlay window from [fromDisplayId] to [targetDisplayId]
     * with the target display's exact `DisplayContext`, `WindowManager`, resolution, density, rotation,
     * `WindowInsets`, and `PreparedTransform` — reusing the existing `CursorRenderCache`, `samplerThread`,
     * `visibilityMonitorThread`, and Shizuku lease with zero Bitmap re-decode and zero Activity dependency.
     * Native cursor stays visible until the destination overlay passes `OVERLAY_READY` + Frame Readiness Handshake!
     */
    private fun rebindOverlayWindowToDisplay(
        targetDisplayId: Int,
        sessionToken: Long,
        fromDisplayId: Int,
    ) {
        val app = attachedAppContext ?: return
        val dm = attachedDisplayManager ?: app.getSystemService(DisplayManager::class.java) ?: return
        if (overlaySessionToken.get() != sessionToken) return
        if (overlayRebindInProgress && pendingRebindTargetDisplayId == targetDisplayId) return

        overlayRebindInProgress = true
        pendingRebindTargetDisplayId = targetDisplayId
        rebindOverlayReadyLogged = false
        readinessHandshake.cancel()
        pendingClicks.clear()

        mainHandler.post {
            if (overlaySessionToken.get() != sessionToken) {
                overlayRebindInProgress = false
                return@post
            }
            val targetDisplay = dm.getDisplay(targetDisplayId)
            val targetOverlayCtx = targetDisplay?.let { d -> runCatching { CorePlatform.overlayContext(app, d) }.getOrNull() }
            val targetWm = targetOverlayCtx?.getSystemService(WindowManager::class.java)
            val newGeom = if (targetOverlayCtx != null && targetWm != null) {
                readDisplayGeometry(dm, targetWm, targetOverlayCtx, targetDisplayId)
            } else {
                null
            }
            if (targetOverlayCtx == null || targetWm == null || newGeom == null) {
                overlayRebindInProgress = false
                pendingRebindTargetDisplayId = -1
                handoffState.onRebindFailed(SystemClock.elapsedRealtime())
                Log.w(MultiDisplayHandoff.LOG_TAG, "HANDOFF_ABORT reason=target_display_unavailable(d$targetDisplayId)")
                return@post
            }

            val oldWm = attachedWindowManager
            val oldView = attachedRootView
            val oldRenderer = activeRenderer
            val newTransform = CursorCoordinateMapper.prepare(currentCoordSpace, newGeom)
            val newParams = buildOverlayLayoutParams(newGeom.logicalWidth, newGeom.logicalHeight, currentOverlayAlpha)

            val swapped = runCatching {
                oldRenderer?.stopLoop()
                if (oldView != null && oldWm != null) {
                    runCatching { oldWm.removeViewImmediate(oldView) }
                }
                val useSurface = surfaceFallbackPromoted || currentRenderBackend == RenderBackend.HARDWARE_SURFACE_VIEW
                val newView: View
                val newRenderer: RendererHandle
                if (useSurface) {
                    val sv = HardwareSurfaceCursorView(targetOverlayCtx, sessionToken, newTransform, currentEffectConfig, fullCursorEnabled)
                    newView = sv
                    newRenderer = sv
                } else {
                    val hv = HardwareNodeCursorView(targetOverlayCtx, sessionToken, newTransform, currentEffectConfig, fullCursorEnabled)
                    newView = hv
                    newRenderer = hv
                }
                installInsetsListener(newView)

                rebindDrawSeqBaseline = actualCursorHeadDrawSeq.get()
                overlayLaidOut = false
                localViewVisible = true
                localSurfaceAlive = !useSurface
                suppressOverlayHeadForFallback = false
                visibilityTracker.reset()
                latestPopups.set(HybridCursorStateMachine.SystemPopupSnapshot())
                latestSample.set(null)

                attachedDisplayId = targetDisplayId
                attachedWindowManager = targetWm
                attachedOverlayContext = targetOverlayCtx
                attachedRootView = newView
                attachedLayoutParams = newParams
                activeRenderer = newRenderer
                currentGeometry = newGeom
                preparedTransformRef.set(newTransform)
                activeTaskbarRect = regionPolicy.primaryTaskbarRect(newGeom)

                targetWm.addView(newView, newParams)
                newView.requestApplyInsets()
                val initialSchedMode = if (useSurface) {
                    CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK
                } else {
                    CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY
                }
                newRenderer.startLoop(initialSchedMode)
            }.isSuccess

            overlayRebindInProgress = false
            if (!swapped) {
                pendingRebindTargetDisplayId = -1
                suppressOverlayHeadForFallback = true
                handoffState.onRebindFailed(SystemClock.elapsedRealtime())
                Log.w(MultiDisplayHandoff.LOG_TAG, "HANDOFF_ABORT reason=overlay_rebind_failed(from=d$fromDisplayId,to=d$targetDisplayId)")
            } else {
                displayHandedOffCallback?.invoke(targetDisplayId)
                topologyRefreshNeeded.set(true)
                requestImmediateVisibilityCheck()
                samplerThread?.let { LockSupport.unpark(it) }
            }
        }
    }

    private fun installInsetsListener(rootView: View) {
        // Track live WindowInsets dynamically (adapts automatically when DeX taskbar auto-hides or resizes!)
        rootView.setOnApplyWindowInsetsListener { _, insets ->
            val nav = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
            val navVis = insets.getInsets(WindowInsets.Type.navigationBars())
            val tap = insets.getInsets(WindowInsets.Type.tappableElement())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            val sys = insets.getInsets(WindowInsets.Type.systemBars())
            val navVisible = insets.isVisible(WindowInsets.Type.navigationBars())
            val effectiveNav = if (navVisible) {
                CursorCoordinateMapper.InsetsRect(
                    left = maxOf(nav.left, navVis.left),
                    top = maxOf(nav.top, navVis.top),
                    right = maxOf(nav.right, navVis.right),
                    bottom = maxOf(nav.bottom, navVis.bottom),
                )
            } else {
                // Auto-hide taskbar is currently hidden -> zero bottom bar!
                CursorCoordinateMapper.InsetsRect(navVis.left, navVis.top, navVis.right, navVis.bottom)
            }
            // Merge IME bottom inset cleanly into tappableInsets so soft keyboard popups use Native Bitmap too.
            val effectiveTap = CursorCoordinateMapper.InsetsRect(
                left = maxOf(tap.left, ime.left),
                top = maxOf(tap.top, ime.top),
                right = maxOf(tap.right, ime.right),
                bottom = maxOf(tap.bottom, ime.bottom),
            )
            val effectiveSys = CursorCoordinateMapper.InsetsRect(sys.left, sys.top, sys.right, sys.bottom)
            currentGeometry?.let { cur ->
                val updated = cur.copy(
                    navBarInsets = effectiveNav,
                    tappableInsets = effectiveTap,
                    systemBarInsets = effectiveSys,
                )
                if (updated != cur) {
                    rebuildPreparedTransform(updated)
                }
            }
            insets
        }
    }

    /**
     * DEV.9 Controlled In-Place Renderer Recovery:
     * If `HardwareNodeCursorView` cannot produce a verified `onDraw()` frame in background even under
     * `BACKGROUND_FALLBACK` (e.g. firmware suspends ViewRootImpl traversal when Activity is closed),
     * swaps ONLY the overlay view in-place to `HardwareSurfaceCursorView` (`lockHardwareCanvas()` +
     * `unlockCanvasAndPost()` on `HandlerThread`), preserving the exact `CursorRenderCache`,
     * `PreparedTransform`, `DisplayListener`, sampler, visibility monitor, and Shizuku lease with
     * ZERO Activity dependency! Native cursor stays visible until the new renderer passes handshake.
     */
    private fun attemptInPlaceSurfaceRendererPromotion(sessionToken: Long, reason: String): Boolean {
        if (surfaceFallbackPromoted || rendererSwapInProgress) return false
        val wm = attachedWindowManager ?: return false
        val overlayCtx = attachedOverlayContext ?: return false
        val oldView = attachedRootView ?: return false
        val oldRenderer = activeRenderer
        val lp = attachedLayoutParams ?: (oldView.layoutParams as? WindowManager.LayoutParams) ?: return false
        val transform = preparedTransformRef.get() ?: return false
        if (overlaySessionToken.get() != sessionToken) return false

        surfaceFallbackPromoted = true
        rendererSwapInProgress = true
        watchdogStatusText = "renderer_promote_surface($reason)"

        mainHandler.post {
            if (overlaySessionToken.get() != sessionToken) {
                rendererSwapInProgress = false
                return@post
            }
            val swapped = runCatching {
                oldRenderer?.stopLoop()
                runCatching { wm.removeViewImmediate(oldView) }
                val sv = HardwareSurfaceCursorView(
                    context = overlayCtx,
                    sessionToken = sessionToken,
                    transform = transform,
                    effectConfig = currentEffectConfig,
                    drawCursorHead = fullCursorEnabled,
                )
                installInsetsListener(sv)
                currentRenderBackend = RenderBackend.HARDWARE_SURFACE_VIEW
                attachedRootView = sv
                activeRenderer = sv
                localViewVisible = true
                localSurfaceAlive = false
                overlayLaidOut = false
                wm.addView(sv, lp)
                sv.requestApplyInsets()
                sv.startLoop(CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK)
            }.isSuccess
            rendererSwapInProgress = false
            if (!swapped) {
                watchdogStatusText = "renderer_promote_failed($reason)"
                healthFailureCallback?.invoke("renderer_promote_failed:$reason")
            } else {
                requestImmediateVisibilityCheck()
                samplerThread?.let { LockSupport.unpark(it) }
            }
        }
        return true
    }

    /**
     * DEV.8/DEV.9/DEV.11 Isolated Off-Hot-Path Overlay Visibility, Z-Order & Display Topology Monitor Thread.
     * Never blocks `cursorfx_sampler` or UI/Choreographer rendering; follows `attachedDisplayId` across
     * multi-display handoffs; refreshes Samsung `DisplayTopology` on startup, display hotplug/change, or
     * every 3s while multiple displays exist (zero overhead on single-display setups).
     */
    private fun startVisibilityMonitorThread(sessionToken: Long) {
        visibilityTracker.reset()
        visibilityMonitorActive.set(true)
        val thread = Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                var lastTopoRefreshMs = 0L
                while (visibilityMonitorActive.get() && overlaySessionToken.get() == sessionToken) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val curDisplay = attachedDisplayId

                    // Refresh live DisplayTopology off the hot path on startup, hotplug/layout change, or 3s heartbeat when multi-display.
                    val dm = attachedDisplayManager
                    val displayCount = runCatching { dm?.displays?.size ?: 1 }.getOrDefault(1)
                    val wantTopoRefresh = topologyRefreshNeeded.getAndSet(false) ||
                        ((displayCount >= 2 || latestTopology.get().isMultiDisplay) && (nowMs - lastTopoRefreshMs) >= 3_000L)
                    if (wantTopoRefresh && activeLeaseSessionId != null) {
                        lastTopoRefreshMs = nowMs
                        val nextTopo = CursorFxClient.readDisplayTopologyBlocking()
                        val prevTopo = latestTopology.getAndSet(nextTopo)
                        if (prevTopo.signature != nextTopo.signature) {
                            samplerThread?.let { LockSupport.unpark(it) }
                        }
                    }

                    if (fullCursorEnabled && activeLeaseSessionId != null && curDisplay > 0 && !overlayRebindInProgress) {
                        val raw = CursorFxClient.readOverlayVisibilityAndPopupsBlocking(curDisplay)
                        val reconciled = visibilityTracker.reconcile(raw)
                        val nextSnap = HybridCursorStateMachine.fromVisibilitySnapshot(reconciled)
                        val prevSnap = latestPopups.getAndSet(nextSnap)
                        if (prevSnap.overlayVisibility != nextSnap.overlayVisibility ||
                            prevSnap.fullDisplayPopupActive != nextSnap.fullDisplayPopupActive ||
                            prevSnap.focusedSystemUiPopup != nextSnap.focusedSystemUiPopup ||
                            prevSnap.popupRects.size != nextSnap.popupRects.size
                        ) {
                            // Wake sampler immediately so state transition executes with sub-frame latency!
                            samplerThread?.let { LockSupport.unpark(it) }
                        }
                    }

                    val snap = latestPopups.get()
                    val recentlyMoved = (nowMs - lastCursorActivityMs) < 2_500L
                    val inTransition = overlayRebindInProgress ||
                        handoffState.phase() == MultiDisplayHandoff.HandoffPhase.REBINDING_OVERLAY
                    val inFallback = snap.overlayVisibility != OverlayVisibilityMonitor.OverlayVisibility.VISIBLE ||
                        snap.fullDisplayPopupActive ||
                        snap.focusedSystemUiPopup ||
                        snap.popupRects.isNotEmpty() ||
                        suppressOverlayHeadForFallback ||
                        readinessHandshake.isPending()
                    val sleepMs = when {
                        inTransition -> 50L
                        inFallback || recentlyMoved -> 250L
                        else -> 700L
                    }
                    LockSupport.parkNanos(sleepMs * 1_000_000L)
                }
            },
            "cursorfx_vis_monitor",
        ).apply {
            isDaemon = true
            start()
        }
        visibilityMonitorThread = thread
    }

    private fun startDedicatedSamplerThread(initialDexDisplayId: Int, sessionToken: Long) {
        samplingActive.set(true)
        val thread = Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                var prevX = Float.NaN
                var prevY = Float.NaN
                var prevType = Int.MIN_VALUE
                var prevLeftClicks = -1
                var prevRightClicks = -1
                var syncedClickMonitorOn = false
                var syncedMultiDisplayDragMonOn = false
                var lastMoveMs = SystemClock.elapsedRealtime()
                var lastRenewMs = SystemClock.elapsedRealtime()
                var lastDualReadMs = 0L
                var consecutiveNullSamples = 0
                var pendingDrawSinceMs = 0L

                // Initial topology fetch off UI thread so multi-display shared edges are live immediately!
                val initTopo = CursorFxClient.readDisplayTopologyBlocking()
                if (initTopo.tiles.isNotEmpty()) {
                    latestTopology.set(initTopo)
                    topologyRefreshNeeded.set(false)
                }

                while (samplingActive.get() && overlaySessionToken.get() == sessionToken) {
                    val curDisplay = attachedDisplayId.takeIf { it > 0 } ?: initialDexDisplayId
                    val renderer = activeRenderer
                    val effCfg = currentEffectConfig
                    val topo = latestTopology.get()

                    val wantClickMonitor = effCfg.isActive && effCfg.type == MotionEffectType.CLICK_HIGHLIGHT
                    if (wantClickMonitor != syncedClickMonitorOn) {
                        CursorFxClient.setClickMonitorEnabledDirect(wantClickMonitor, curDisplay)
                        syncedClickMonitorOn = wantClickMonitor
                        clickMonitorActiveState = wantClickMonitor
                        prevLeftClicks = -1
                        prevRightClicks = -1
                        if (!wantClickMonitor) pendingClicks.clear()
                    }

                    // Enable passive physical BTN_LEFT monitor ONLY when multiple displays exist in topology!
                    // Zero overhead when single-display (CursorFX ON + Multi Monitor OFF).
                    val wantDragMonitor = fullCursorEnabled && topo.isMultiDisplay
                    if (wantDragMonitor != syncedMultiDisplayDragMonOn) {
                        CursorFxClient.setMultiDisplayDragMonitorEnabledDirect(wantDragMonitor)
                        syncedMultiDisplayDragMonOn = wantDragMonitor
                        multiDisplayDragMonitorActiveState = wantDragMonitor
                    }

                    val usePhysical = currentCoordSpace == CursorCoordinateMapper.CoordinateSpace.PHYSICAL
                    val probeOtherDisplays = fullCursorEnabled && topo.isMultiDisplay && handoffState.shouldProbeAllDisplays()
                    val sample = CursorFxClient.readCursorFrameBlocking(
                        dexDisplayId = curDisplay,
                        usePhysical = usePhysical,
                        probeOtherDisplays = probeOtherDisplays,
                    )
                    val nowMs = SystemClock.elapsedRealtime()
                    val nowNs = SystemClock.elapsedRealtimeNanos()

                    if (sample != null) {
                        metrics.recordSample(sample.binderRttNs, nowNs)
                        if (sample.validPos) {
                            consecutiveNullSamples = 0
                            lastValidSampleElapsedMs = nowMs

                            // Log real pointer display changes strictly on transitions (never per-frame).
                            val actualDisp = sample.actualPointerDisplayId
                            if (actualDisp >= 0 && lastObservedPointerDisplayForLog >= 0 && actualDisp != lastObservedPointerDisplayForLog) {
                                Log.i(
                                    MultiDisplayHandoff.LOG_TAG,
                                    "DISPLAY_CHANGED from=d$lastObservedPointerDisplayForLog to=d$actualDisp",
                                )
                            }
                            if (actualDisp >= 0) {
                                lastObservedPointerDisplayForLog = actualDisp
                            }

                            // Only publish sample to current display's overlay renderer when pointer is on `curDisplay`!
                            val onAttachedDisplay = actualDisp < 0 || actualDisp == curDisplay
                            if (onAttachedDisplay) {
                                val moved = !prevX.isFinite() ||
                                    hypot(sample.x - prevX, sample.y - prevY) > 0.25f ||
                                    sample.pointerType != prevType
                                latestSample.set(sample)
                                if (moved) {
                                    prevX = sample.x
                                    prevY = sample.y
                                    prevType = sample.pointerType
                                    lastMoveMs = nowMs
                                    lastCursorActivityMs = nowMs
                                    renderer?.wakeIfIdle()
                                }

                                // DEV.10 Mouse Click Highlight: piggybacked on existing frame sample (ZERO extra Binder calls!)
                                if (wantClickMonitor) {
                                    if (prevLeftClicks < 0 || prevRightClicks < 0) {
                                        prevLeftClicks = sample.leftClickCount
                                        prevRightClicks = sample.rightClickCount
                                    } else {
                                        val dLeft = CursorClickHighlight.counterDelta(sample.leftClickCount, prevLeftClicks)
                                        val dRight = CursorClickHighlight.counterDelta(sample.rightClickCount, prevRightClicks)
                                        prevLeftClicks = sample.leftClickCount
                                        prevRightClicks = sample.rightClickCount
                                        if (dLeft > 0 || dRight > 0) {
                                            val popNow = latestPopups.get()
                                            val overlayAllowedToDraw = localViewVisible &&
                                                localSurfaceAlive &&
                                                !rendererSwapInProgress &&
                                                !overlayRebindInProgress &&
                                                !handoffState.isForceHideBlocked() &&
                                                (!fullCursorEnabled || (!suppressOverlayHeadForFallback && popNow.overlayVisibility == OverlayVisibilityMonitor.OverlayVisibility.VISIBLE))
                                            val transform = preparedTransformRef.get()
                                            if (overlayAllowedToDraw && transform != null) {
                                                val mappedClick = transform.map(sample.x, sample.y)
                                                if (mappedClick.inDisplayBounds) {
                                                    val maxR = CursorClickHighlight.rippleMaxRadiusPx(currentEffectivePointerSizePx)
                                                    repeat(dLeft) {
                                                        pendingClicks.offer(PendingClick(mappedClick.localX, mappedClick.localY, effCfg.leftClickColorArgb, maxR))
                                                    }
                                                    repeat(dRight) {
                                                        pendingClicks.offer(PendingClick(mappedClick.localX, mappedClick.localY, effCfg.rightClickColorArgb, maxR))
                                                    }
                                                    lastMoveMs = nowMs
                                                    renderer?.wakeIfIdle()
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                lastMoveMs = nowMs
                                lastCursorActivityMs = nowMs
                            }
                        } else {
                            consecutiveNullSamples++
                        }
                    } else {
                        consecutiveNullSamples++
                    }

                    // Startup pre-lease BBA protection: if Choreographer is already suppressed in background
                    // during startup (`activeLeaseSessionId == null`), switch scheduler to BACKGROUND_FALLBACK
                    // (and promote to SurfaceView if View.onDraw is also halted) so startup succeeds without UI!
                    if (fullCursorEnabled && activeLeaseSessionId == null && renderer != null && sample?.validPos == true) {
                        renderer.checkSchedulerHealth(
                            nowMs = nowMs,
                            overlayVisible = localViewVisible && localSurfaceAlive,
                            hasPendingWork = true,
                        )
                        if (actualCursorHeadDrawSeq.get() == 0L &&
                            !surfaceFallbackPromoted &&
                            !rendererSwapInProgress &&
                            (nowMs - lastRenderFrameElapsedMs) >= 500L
                        ) {
                            attemptInPlaceSurfaceRendererPromotion(sessionToken, "startup_bg_draw_stalled")
                        }
                    }

                    // Internal Calibration Debug dual-API read (only when explicitly enabled).
                    if (calibrationDebugEnabled && nowMs - lastDualReadMs >= 50L) {
                        lastDualReadMs = nowMs
                        CursorFxClient.readDualCursorCoordsBlocking(curDisplay)?.let { dual ->
                            latestDualSample.set(dual)
                        }
                    }

                    // DEV.11 Multi-Display Cursor Handoff + Automatic Hybrid State Machine + Frame Readiness Handshake.
                    val sid = activeLeaseSessionId
                    if (fullCursorEnabled && sid != null && renderer != null) {
                        val popSnap = latestPopups.get()
                        val effectiveVisibility = when {
                            !localViewVisible || !localSurfaceAlive -> OverlayVisibilityMonitor.OverlayVisibility.HIDDEN
                            else -> popSnap.overlayVisibility
                        }
                        val overlayVisNow = effectiveVisibility == OverlayVisibilityMonitor.OverlayVisibility.VISIBLE

                        // Step 1: Evaluate Multi-Display Cursor Handoff FIRST (strictly isolated from User ON/OFF & Hybrid).
                        val appCtx = attachedAppContext
                        val geomNow = currentGeometry
                        val sampleActualDisp = if (sample?.validPos == true) sample.actualPointerDisplayId else -1
                        val sampleLogicalW = if (sampleActualDisp == curDisplay && geomNow != null) geomNow.logicalWidth else 0
                        val sampleLogicalH = if (sampleActualDisp == curDisplay && geomNow != null) geomNow.logicalHeight else 0
                        val handoffAction = handoffState.evaluate(
                            attachedDisplayId = curDisplay,
                            actualPointerDisplayId = sampleActualDisp,
                            logicalX = sample?.x ?: Float.NaN,
                            logicalY = sample?.y ?: Float.NaN,
                            logicalWidth = sampleLogicalW,
                            logicalHeight = sampleLogicalH,
                            topology = topo,
                            isEligibleOverlayDisplay = { dispId ->
                                dispId > 0 && (appCtx == null || CursorFxController.isEligibleDexOverlayDisplay(appCtx, dispId))
                            },
                            buttonState = sample?.leftButtonState ?: MultiDisplayHandoff.PhysicalButtonState.UNKNOWN,
                            nowMs = nowMs,
                        )

                        when (handoffAction) {
                            is MultiDisplayHandoff.Action.BeginHandoffRevealNative -> {
                                Log.i(
                                    MultiDisplayHandoff.LOG_TAG,
                                    "HANDOFF_BEGIN from=d${handoffAction.fromDisplayId} to=d${handoffAction.targetDisplayId} reason=${handoffAction.reason.token}",
                                )
                                readinessHandshake.cancel()
                                suppressOverlayHeadForFallback = true
                                val revealed = CursorFxClient.setHandoffNativeVisibleDirect(sid, nativeVisible = true)
                                if (revealed) {
                                    hybridMachine.commitBinderHideState(false)
                                    regionPolicy.commitBinderHideState(false)
                                    Log.i(MultiDisplayHandoff.LOG_TAG, "NATIVE_CURSOR_RESTORED")
                                }
                                regionStateText = "handoff:${handoffAction.reason.token}"
                                renderer.wakeIfIdle()
                            }
                            is MultiDisplayHandoff.Action.RebindOverlayToDisplay -> {
                                Log.i(
                                    MultiDisplayHandoff.LOG_TAG,
                                    "HANDOFF_BEGIN from=d${handoffAction.fromDisplayId} to=d${handoffAction.targetDisplayId} reason=${handoffAction.reason.token}",
                                )
                                readinessHandshake.cancel()
                                suppressOverlayHeadForFallback = true
                                if (hybridMachine.isNativeHiddenConfirmed()) {
                                    val revealed = CursorFxClient.setHandoffNativeVisibleDirect(sid, nativeVisible = true)
                                    if (revealed) {
                                        hybridMachine.commitBinderHideState(false)
                                        regionPolicy.commitBinderHideState(false)
                                        Log.i(MultiDisplayHandoff.LOG_TAG, "NATIVE_CURSOR_RESTORED")
                                    }
                                }
                                CursorFxClient.updateFullOverlayLeaseDisplayDirect(sid, handoffAction.targetDisplayId)
                                prevX = Float.NaN
                                prevY = Float.NaN
                                regionStateText = "handoff_rebind:d${handoffAction.targetDisplayId}"
                                rebindOverlayWindowToDisplay(
                                    targetDisplayId = handoffAction.targetDisplayId,
                                    sessionToken = sessionToken,
                                    fromDisplayId = handoffAction.fromDisplayId,
                                )
                            }
                            is MultiDisplayHandoff.Action.EnterNonOverlayDisplay -> {
                                Log.i(
                                    MultiDisplayHandoff.LOG_TAG,
                                    "HANDOFF_BEGIN from=d${handoffAction.fromDisplayId} to=d${handoffAction.nonOverlayDisplayId} reason=NON_OVERLAY_DISPLAY",
                                )
                                readinessHandshake.cancel()
                                suppressOverlayHeadForFallback = true
                                if (hybridMachine.isNativeHiddenConfirmed()) {
                                    val revealed = CursorFxClient.setHandoffNativeVisibleDirect(sid, nativeVisible = true)
                                    if (revealed) {
                                        hybridMachine.commitBinderHideState(false)
                                        regionPolicy.commitBinderHideState(false)
                                        Log.i(MultiDisplayHandoff.LOG_TAG, "NATIVE_CURSOR_RESTORED")
                                    }
                                }
                                regionStateText = "handoff_non_overlay:d${handoffAction.nonOverlayDisplayId}"
                                renderer.wakeIfIdle()
                            }
                            is MultiDisplayHandoff.Action.AbortHandoffReturnToSource -> {
                                Log.i(
                                    MultiDisplayHandoff.LOG_TAG,
                                    "HANDOFF_ABORT reason=${handoffAction.reason} display=d${handoffAction.displayId}",
                                )
                                // Normal Hybrid State Machine below will cleanly run Frame Readiness Handshake on source display.
                                renderer.wakeIfIdle()
                            }
                            MultiDisplayHandoff.Action.None -> Unit
                        }

                        // Step 2: Handle active REBINDING_OVERLAY readiness handshake BEFORE allowing forceHideCursor(true)!
                        val handoffPhase = handoffState.phase()
                        if (handoffPhase == MultiDisplayHandoff.HandoffPhase.REBINDING_OVERLAY) {
                            val targetDisp = pendingRebindTargetDisplayId
                            if (!overlayRebindInProgress && curDisplay == targetDisp && targetDisp > 0 && sample?.validPos == true && sampleActualDisp == targetDisp) {
                                if (overlayVisNow && overlayLaidOut && localSurfaceAlive) {
                                    if (!readinessHandshake.isPending()) {
                                        suppressOverlayHeadForFallback = false
                                        readinessHandshake.begin(nowMs, maxOf(rebindDrawSeqBaseline, actualCursorHeadDrawSeq.get()))
                                        renderer.requestFrameForHandshake(nowMs)
                                    }
                                    if (readinessHandshake.elapsedMs(nowMs) >= CursorFrameScheduler.FrameReadinessHandshake.FALLBACK_ESCALATION_MS &&
                                        !readinessHandshake.hasEscalatedToFallback()
                                    ) {
                                        readinessHandshake.markEscalatedToFallback()
                                        renderer.forceBackgroundFallback(nowMs, "handoff_rebind_vsync_timeout")
                                    }
                                    when (
                                        readinessHandshake.evaluate(
                                            nowMs = nowMs,
                                            currentDrawSeq = actualCursorHeadDrawSeq.get(),
                                            lastActualCursorHeadDrawMs = lastActualCursorHeadDrawElapsedMs,
                                            overlayVisible = true,
                                            surfaceAlive = true,
                                        )
                                    ) {
                                        CursorFrameScheduler.HandshakeOutcome.READY_TO_HIDE_NATIVE -> {
                                            if (!rebindOverlayReadyLogged) {
                                                rebindOverlayReadyLogged = true
                                                Log.i(MultiDisplayHandoff.LOG_TAG, "OVERLAY_READY display=d$targetDisp")
                                            }
                                            val hiddenOk = CursorFxClient.setHandoffNativeVisibleDirect(sid, nativeVisible = false)
                                            if (hiddenOk) {
                                                hybridMachine.reset(
                                                    initialState = HybridCursorStateMachine.HybridState.FULL_OVERLAY,
                                                    nativeInitiallyHidden = true,
                                                )
                                                regionPolicy.reset(nativeInitiallyHidden = true)
                                                handoffState.onRebindComplete(targetDisp)
                                                pendingRebindTargetDisplayId = -1
                                                regionStateText = "${HybridCursorStateMachine.HybridState.FULL_OVERLAY.key}:handoff_complete"
                                                Log.i(MultiDisplayHandoff.LOG_TAG, "HANDOFF_COMPLETE display=d$targetDisp")
                                            } else {
                                                suppressOverlayHeadForFallback = true
                                                handoffState.onRebindFailed(nowMs)
                                                Log.w(MultiDisplayHandoff.LOG_TAG, "HANDOFF_ABORT reason=force_hide_failed(d$targetDisp)")
                                            }
                                            renderer.wakeIfIdle()
                                        }
                                        CursorFrameScheduler.HandshakeOutcome.TIMED_OUT -> {
                                            suppressOverlayHeadForFallback = true
                                            val promoted = attemptInPlaceSurfaceRendererPromotion(sessionToken, "handoff_rebind_timeout")
                                            if (!promoted) {
                                                handoffState.onRebindFailed(nowMs)
                                                Log.w(MultiDisplayHandoff.LOG_TAG, "HANDOFF_ABORT reason=rebind_handshake_timeout(d$targetDisp)")
                                            }
                                        }
                                        CursorFrameScheduler.HandshakeOutcome.CANCELLED_OVERLAY_UNAVAILABLE -> {
                                            suppressOverlayHeadForFallback = true
                                        }
                                        CursorFrameScheduler.HandshakeOutcome.WAITING,
                                        CursorFrameScheduler.HandshakeOutcome.IDLE -> {
                                            regionStateText = "handoff_ready_wait:d$targetDisp"
                                        }
                                    }
                                } else {
                                    // Target overlay is currently hidden by a protected window (e.g. Settings on d9) -> keep native visible!
                                    if (effectiveVisibility == OverlayVisibilityMonitor.OverlayVisibility.HIDDEN) {
                                        suppressOverlayHeadForFallback = true
                                        handoffState.onRebindComplete(targetDisp)
                                        pendingRebindTargetDisplayId = -1
                                        Log.i(MultiDisplayHandoff.LOG_TAG, "OVERLAY_READY display=d$targetDisp (protected_native_kept)")
                                        Log.i(MultiDisplayHandoff.LOG_TAG, "HANDOFF_COMPLETE display=d$targetDisp")
                                    }
                                }
                            }
                        }

                        // Step 3: Normal DEV.9/DEV.10 Hybrid State Machine runs ONLY when handoff is IDLE
                        // (strictly preventing race conditions or premature forceHideCursor(true) during handoff!).
                        if (!handoffState.isForceHideBlocked()) {
                            val rendererSleeping = renderer.isSleepingIdle()
                            val hasPendingWork = !suppressOverlayHeadForFallback && renderer.hasPendingWorkForSample(sample)
                            if (overlayVisNow && !rendererSwapInProgress && !overlayRebindInProgress) {
                                renderer.checkSchedulerHealth(
                                    nowMs = nowMs,
                                    overlayVisible = true,
                                    hasPendingWork = hasPendingWork || readinessHandshake.isPending(),
                                )
                            }

                            // Track real cursor-head draw stall (separate from valid idle sleep and system-hidden states!).
                            if (overlayVisNow && hasPendingWork && !suppressOverlayHeadForFallback && !rendererSwapInProgress && !overlayRebindInProgress && hybridMachine.isNativeHiddenConfirmed()) {
                                if (pendingDrawSinceMs == 0L) {
                                    pendingDrawSinceMs = nowMs
                                } else if (lastActualCursorHeadDrawElapsedMs >= pendingDrawSinceMs) {
                                    pendingDrawSinceMs = 0L
                                }
                            } else {
                                pendingDrawSinceMs = 0L
                            }

                            val sampleStale = (nowMs - lastValidSampleElapsedMs) > COORD_STALE_FAILSAFE_MS
                            val activeHeadDrawStalled = pendingDrawSinceMs > 0L && (nowMs - pendingDrawSinceMs) > 650L

                            if (activeHeadDrawStalled && hybridMachine.isNativeHiddenConfirmed()) {
                                // NEVER leave user with invisible cursor: immediately reveal Native FIRST, then recover!
                                readinessHandshake.cancel()
                                suppressOverlayHeadForFallback = true
                                val revealed = CursorFxClient.setFullOverlayNativeHiddenDirect(sid, hide = false)
                                if (revealed) {
                                    hybridMachine.commitBinderHideState(false)
                                    regionPolicy.commitBinderHideState(false)
                                }
                                pendingDrawSinceMs = 0L
                                val promoted = attemptInPlaceSurfaceRendererPromotion(sessionToken, "draw_stalled_in_bg")
                                if (!promoted) {
                                    watchdogStatusText = "health_fault:cursor_head_draw_stalled"
                                    healthFailureCallback?.invoke("cursor_head_draw_stalled")
                                    break
                                }
                            }

                            if (sampleStale || consecutiveNullSamples >= 40) {
                                val why = if (sampleStale) "coordinate_stream_lost" else "binder_sampling_failed"
                                watchdogStatusText = "health_fault:$why"
                                healthFailureCallback?.invoke(why)
                                break
                            }

                            // Evaluate Hybrid State Machine (zero per-frame Binder calls; transition-only!).
                            val transform = preparedTransformRef.get()
                            val geom = currentGeometry
                            if (sample != null && sample.validPos && (sampleActualDisp < 0 || sampleActualDisp == curDisplay) && transform != null && geom != null) {
                                val mapped = transform.map(sample.x, sample.y)
                                val rendererHealthy = !rendererSwapInProgress &&
                                    !overlayRebindInProgress &&
                                    overlayLaidOut &&
                                    localSurfaceAlive &&
                                    (suppressOverlayHeadForFallback || rendererSleeping || !activeHeadDrawStalled)
                                val decision = hybridMachine.evaluate(
                                    displayX = mapped.displayX,
                                    displayY = mapped.displayY,
                                    inDisplayBounds = mapped.inDisplayBounds,
                                    geometry = geom,
                                    popups = popSnap,
                                    fullOverlayCapable = true,
                                    rendererHealthy = rendererHealthy,
                                    faultActive = false,
                                    nowMs = nowMs,
                                    overlayVisibility = effectiveVisibility,
                                )
                                val prevSuppress = suppressOverlayHeadForFallback
                                activeTaskbarRect = decision.obstructedRegions.firstOrNull() ?: TaskbarRegionFallbackPolicy.EMPTY_RECT
                                regionStateText = "${decision.state.key}:${decision.reason}"

                                val toggleHide = decision.binderHideChange
                                if (toggleHide != null) {
                                    if (!toggleHide) {
                                        // Transition -> NATIVE:
                                        // Cancel any pending Full Overlay handshake immediately!
                                        readinessHandshake.cancel()
                                        if (decision.state == HybridCursorStateMachine.HybridState.NATIVE_OVERLAY_HIDDEN) {
                                            suppressOverlayHeadForFallback = true
                                        }
                                        val revealed = CursorFxClient.setFullOverlayNativeHiddenDirect(sid, hide = false)
                                        if (revealed) {
                                            hybridMachine.commitBinderHideState(false)
                                            regionPolicy.commitBinderHideState(false)
                                            suppressOverlayHeadForFallback = true
                                        }
                                        renderer.wakeIfIdle()
                                    } else {
                                        // DEV.9 STRICT PRE-HIDE FRAME READINESS HANDSHAKE (Transition -> FULL_OVERLAY):
                                        if (!readinessHandshake.isPending()) {
                                            suppressOverlayHeadForFallback = false
                                            readinessHandshake.begin(nowMs, actualCursorHeadDrawSeq.get())
                                            renderer.requestFrameForHandshake(nowMs)
                                        }
                                        if (readinessHandshake.elapsedMs(nowMs) >= CursorFrameScheduler.FrameReadinessHandshake.FALLBACK_ESCALATION_MS &&
                                            !readinessHandshake.hasEscalatedToFallback()
                                        ) {
                                            readinessHandshake.markEscalatedToFallback()
                                            renderer.forceBackgroundFallback(nowMs, "handshake_vsync_timeout")
                                        }
                                        when (
                                            readinessHandshake.evaluate(
                                                nowMs = nowMs,
                                                currentDrawSeq = actualCursorHeadDrawSeq.get(),
                                                lastActualCursorHeadDrawMs = lastActualCursorHeadDrawElapsedMs,
                                                overlayVisible = overlayVisNow,
                                                surfaceAlive = localSurfaceAlive && overlayLaidOut,
                                            )
                                        ) {
                                            CursorFrameScheduler.HandshakeOutcome.READY_TO_HIDE_NATIVE -> {
                                                val hiddenOk = CursorFxClient.setFullOverlayNativeHiddenDirect(sid, hide = true)
                                                if (hiddenOk) {
                                                    hybridMachine.commitBinderHideState(true)
                                                    regionPolicy.commitBinderHideState(true)
                                                } else {
                                                    suppressOverlayHeadForFallback = true
                                                }
                                                renderer.wakeIfIdle()
                                            }
                                            CursorFrameScheduler.HandshakeOutcome.CANCELLED_OVERLAY_UNAVAILABLE -> {
                                                suppressOverlayHeadForFallback = true
                                            }
                                            CursorFrameScheduler.HandshakeOutcome.TIMED_OUT -> {
                                                // Keep native cursor visible! Attempt controlled in-place SurfaceView recovery.
                                                suppressOverlayHeadForFallback = true
                                                val promoted = attemptInPlaceSurfaceRendererPromotion(sessionToken, "handshake_timeout")
                                                if (!promoted) {
                                                    watchdogStatusText = "health_fault:handshake_frame_timeout"
                                                    healthFailureCallback?.invoke("handshake_frame_timeout")
                                                    break
                                                }
                                            }
                                            CursorFrameScheduler.HandshakeOutcome.WAITING,
                                            CursorFrameScheduler.HandshakeOutcome.IDLE -> {
                                                regionStateText = "${decision.state.key}:awaiting_head_frame"
                                            }
                                        }
                                    }
                                } else {
                                    if (!decision.drawOverlayHead) {
                                        readinessHandshake.cancel()
                                    }
                                    suppressOverlayHeadForFallback = !decision.drawOverlayHead
                                    if (prevSuppress != suppressOverlayHeadForFallback) {
                                        renderer.wakeIfIdle()
                                    }
                                }
                            }
                        } else {
                            // While handoff is active, keep `pendingDrawSinceMs` clean and ensure overlay head stays suppressed during SUSPENDED/NON_OVERLAY.
                            pendingDrawSinceMs = 0L
                            if (handoffPhase == MultiDisplayHandoff.HandoffPhase.HANDOFF_SUSPENDED ||
                                handoffPhase == MultiDisplayHandoff.HandoffPhase.NON_OVERLAY_DISPLAY
                            ) {
                                suppressOverlayHeadForFallback = true
                            }
                        }

                        if (nowMs - lastRenewMs >= LEASE_RENEW_INTERVAL_MS) {
                            lastRenewMs = nowMs
                            val ok = CursorFxClient.renewFullOverlayLeaseDirect(sid, FULL_OVERLAY_LEASE_MS)
                            if (!ok) {
                                watchdogStatusText = "lease_rejected_or_expired"
                                healthFailureCallback?.invoke("lease_expired")
                                break
                            }
                            val schedMode = renderer.schedulerSnapshot().schedulerMode.key
                            val stateTag = if (handoffState.isForceHideBlocked()) {
                                "handoff:${handoffState.phase().key}"
                            } else {
                                hybridMachine.currentState().key
                            }
                            watchdogStatusText = "healthy($stateTag,$schedMode,d$curDisplay,lease=4s)"
                        }
                    }

                    val perfSnap = metrics.snapshot()
                    val refreshHz = currentGeometry?.refreshRateHz ?: 60f
                    val periodNs = CursorPerfMetrics.computeAdaptiveSamplePeriodNs(
                        requestedHz = currentSamplingTargetHz,
                        displayRefreshHz = refreshHz,
                        binderP95Ms = perfSnap.binderRttP95Ms,
                        idleMs = (nowMs - lastMoveMs).coerceAtLeast(0L),
                    )
                    val spentNs = (SystemClock.elapsedRealtimeNanos() - nowNs).coerceAtLeast(0L)
                    val sleepNs = (periodNs - spentNs).coerceAtLeast(1_500_000L)
                    LockSupport.parkNanos(sleepNs)
                }
            },
            "cursorfx_sampler",
        ).apply {
            isDaemon = true
            start()
        }
        samplerThread = thread
    }

    /** Shared zero-allocation calibration crosshair + HUD drawer (used ONLY when calibrationDebugEnabled == true). */
    private class CalibrationDebugPainter {
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val taskbarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xCCFFD600.toInt()
            strokeWidth = 2.5f
            pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
        }
        private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xCC0D131D.toInt()
        }
        private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE6F1FF.toInt()
            textSize = 18f
            typeface = Typeface.MONOSPACE
        }

        fun draw(
            canvas: Canvas,
            mapped: CursorCoordinateMapper.MappedPoint,
            cal: CalibrationSnapshot,
            taskbarRect: TaskbarRegionFallbackPolicy.RectFSimple,
            originX: Int,
            originY: Int,
        ) {
            // 1. Draw detected taskbar region outline (if any)
            if (!taskbarRect.isEmpty) {
                canvas.drawRect(
                    taskbarRect.left - originX,
                    taskbarRect.top - originY,
                    taskbarRect.right - originX,
                    taskbarRect.bottom - originY,
                    taskbarPaint,
                )
            }

            // 2. Draw crisp debug crosshair + center dot at (localX, localY) BEFORE hotspot subtraction!
            val cx = mapped.localX
            val cy = mapped.localY
            val arm = 18f
            linePaint.color = Color.WHITE
            linePaint.strokeWidth = 4f
            canvas.drawLine(cx - arm, cy, cx + arm, cy, linePaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, linePaint)
            linePaint.color = 0xFFFF00FF.toInt() // High-contrast magenta
            linePaint.strokeWidth = 2f
            canvas.drawLine(cx - arm, cy, cx + arm, cy, linePaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, linePaint)
            fillPaint.color = 0xFF00E5FF.toInt()
            canvas.drawCircle(cx, cy, 3f, fillPaint)

            // 3. Draw compact telemetry HUD at top-left (non-blocking)
            val lines = arrayOf(
                "CALIBRATION DEBUG (${currentCoordSpace.key}) · Disp #${cal.targetDisplayId}",
                String.format(Locale.US, "RawLog=(%.1f, %.1f)  RawPhys=(%.1f, %.1f)", cal.rawLogicalX, cal.rawLogicalY, cal.rawPhysicalX, cal.rawPhysicalY),
                "Disp=${cal.displayBoundsText}  Phys=${cal.physicalBoundsText}",
                "Overlay=${cal.overlayBoundsText} Origin=${cal.overlayOriginText} Canvas=${cal.canvasBoundsText}",
                String.format(Locale.US, "Scale=(%.4f, %.4f)  Local=(%.1f, %.1f)", cal.scaleX, cal.scaleY, cal.localX, cal.localY),
                "Src=${cal.sourceBitmapDims} Ren=${cal.renderedBitmapDims} SrcHS=${cal.sourceHotspotText} SclHS=${cal.scaledHotspotText}",
                "Draw=${cal.finalDrawText}  Region=${cal.regionState}  Bar=${cal.taskbarRectText}",
            )
            val pad = 12f
            val lh = 22f
            val boxW = 720f.coerceAtMost(canvas.width - 24f)
            val boxH = pad * 2f + lines.size * lh
            canvas.drawRoundRect(12f, 12f, 12f + boxW, 12f + boxH, 10f, 10f, hudBgPaint)
            var y = 12f + pad + 16f
            for (line in lines) {
                canvas.drawText(line, 24f, y, hudTextPaint)
                y += lh
            }
        }
    }

    /**
     * Primary hardware-accelerated View + RenderNode pipeline:
     * - Cursor head drawn directly from pre-decoded [CursorRenderCache] at full VSync rate
     *   using the freshest atomic sample read INSIDE `onDraw()` (zero smoothing, zero lerp),
     *   with pre-allocated `RectF` + `Bitmap.DENSITY_NONE` (zero hidden density scaling).
     * - Motion effects isolated in their own [RenderNode] with independent FPS cap and automatic
     *   overload frame-skipping so effects NEVER slow down cursor head tracking.
     * - ANI animation clock runs on monotonic `uptimeMillis()`, decoupled from input sampling,
     *   continuing smoothly even while the cursor is stationary.
     */
    private class HardwareNodeCursorView(
        context: Context,
        private val sessionToken: Long,
        @Volatile private var transform: CursorCoordinateMapper.PreparedTransform,
        @Volatile private var effectConfig: MotionEffectConfig,
        @Volatile private var drawCursorHead: Boolean,
    ) : View(context), RendererHandle {

        private val engine = MotionEffectEngine()
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private val cursorPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val cursorDstRect = RectF()
        private val debugPainter = CalibrationDebugPainter()
        private val effectsNode = RenderNode("CursorFxEffects")
        private val locBuf = IntArray(2)
        private val scheduler = CursorFrameScheduler.Policy()

        @Volatile private var pendingForceHandshakeDraw = false
        private var lastVsyncNs = 0L
        private var lastEffectStepMs = 0L
        @Volatile private var lastDrawnSampleNs = 0L
        @Volatile private var lastDrawnSuppressed = false
        @Volatile private var activeVsyncCallback: Choreographer.FrameCallback? = null
        @Volatile private var activeProbeCallback: Choreographer.FrameCallback? = null
        @Volatile private var activeFallbackRunnable: Runnable? = null

        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setLayerType(LAYER_TYPE_NONE, null)
        }

        override fun updateConfig(effect: MotionEffectConfig, fullCursor: Boolean) {
            effectConfig = effect.clamped()
            drawCursorHead = fullCursor
            wakeIfIdle()
        }

        override fun updateTransform(transform: CursorCoordinateMapper.PreparedTransform) {
            this.transform = transform
            wakeIfIdle()
        }

        override fun startLoop(initialMode: CursorFrameScheduler.SchedulerMode) {
            if (scheduler.isRunning()) return
            val nowMs = SystemClock.elapsedRealtime()
            val gen = scheduler.start(nowMs, initialMode)
            lastVsyncNs = 0L
            scheduleNextOnMain(initialMode, gen, immediate = true)
        }

        override fun stopLoop() {
            scheduler.stop()
            pendingForceHandshakeDraw = false
            mainHandler.post {
                cancelPendingCallbacksLockedOnMain()
                engine.reset()
                effectsNode.discardDisplayList()
            }
        }

        override fun isSleepingIdle(): Boolean = scheduler.isSleepingIdle()

        override fun schedulerSnapshot(): CursorFrameScheduler.FrameTimestamps =
            CursorFrameScheduler.FrameTimestamps(
                lastValidSampleMs = lastValidSampleElapsedMs,
                lastScheduledFrameMs = scheduler.lastScheduledFrameMs(),
                lastActualCallbackMs = scheduler.lastActualCallbackMs(),
                lastActualCursorHeadDrawMs = lastActualCursorHeadDrawElapsedMs,
                lastSurfaceSubmissionMs = lastSurfaceSubmissionElapsedMs,
                cursorHeadDrawSeq = actualCursorHeadDrawSeq.get(),
                submissionSignalKind = lastSubmissionSignalKind,
                rendererIdle = scheduler.isSleepingIdle(),
                schedulerMode = scheduler.mode(),
                schedulerGeneration = scheduler.generation(),
                stallReason = scheduler.stallReason(),
                fallbackSwitchCount = scheduler.fallbackSwitchCount(),
                primaryRecoveryCount = scheduler.primaryRecoveryCount(),
            )

        override fun hasPendingWorkForSample(sample: CursorFxClient.CursorFrameSample?): Boolean {
            if (pendingForceHandshakeDraw) return true
            if (sample != null && sample.validPos && sample.sampleTimeNs != lastDrawnSampleNs) return true
            if (lastDrawnSuppressed != suppressOverlayHeadForFallback) return true
            if (drawCursorHead && !suppressOverlayHeadForFallback && sample != null) {
                val asset = resolveAsset(sample.pointerType)
                if (asset?.isAnimated == true) return true
            }
            val eff = effectConfig
            if (eff.enabled && eff.type != MotionEffectType.NONE) {
                if (eff.type == MotionEffectType.CLICK_HIGHLIGHT) {
                    return !pendingClicks.isEmpty() || engine.hasActiveClickRipples
                }
                if (engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING) {
                    return true
                }
            }
            return false
        }

        override fun wakeIfIdle() {
            if (!scheduler.isRunning()) return
            val nowMs = SystemClock.elapsedRealtime()
            val wake = scheduler.wakeFromIdle(nowMs)
            if (wake != null) {
                scheduleNextOnMain(wake.first, wake.second, immediate = true)
            }
        }

        override fun requestFrameForHandshake(nowMs: Long) {
            if (!scheduler.isRunning()) return
            pendingForceHandshakeDraw = true
            val wake = scheduler.wakeFromIdle(nowMs)
            val mode = wake?.first ?: scheduler.mode()
            val gen = wake?.second ?: scheduler.generation()
            scheduleNextOnMain(mode, gen, immediate = true)
        }

        override fun checkSchedulerHealth(nowMs: Long, overlayVisible: Boolean, hasPendingWork: Boolean) {
            if (!scheduler.isRunning()) return
            val hz = transform.geometry.refreshRateHz
            if (scheduler.shouldSwitchToBackgroundFallback(nowMs, hz, overlayVisible, hasPendingWork)) {
                forceBackgroundFallback(nowMs, "choreographer_bba_stall")
                return
            }
            val probeToken = scheduler.maybeBeginVsyncRecoveryProbe(nowMs, hz)
            if (probeToken != null) {
                mainHandler.post {
                    if (!scheduler.isRunning() || scheduler.mode() != CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK) {
                        return@post
                    }
                    activeProbeCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
                    val cb = Choreographer.FrameCallback {
                        val firedAt = SystemClock.elapsedRealtime()
                        val newGen = scheduler.onVsyncProbeFired(probeToken, firedAt, transform.geometry.refreshRateHz)
                        if (newGen != null) {
                            cancelPendingCallbacksLockedOnMain()
                            scheduleNextOnMain(CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY, newGen, immediate = true)
                        }
                    }
                    activeProbeCallback = cb
                    Choreographer.getInstance().postFrameCallback(cb)
                }
            }
        }

        override fun forceBackgroundFallback(nowMs: Long, reason: String) {
            if (!scheduler.isRunning()) return
            val gen = scheduler.switchToBackgroundFallback(nowMs, reason)
            mainHandler.post {
                if (!scheduler.isValidCallback(gen, CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK)) return@post
                cancelPendingCallbacksLockedOnMain()
                scheduleNextOnMain(CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK, gen, immediate = true)
            }
        }

        private fun cancelPendingCallbacksLockedOnMain() {
            activeVsyncCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
            activeVsyncCallback = null
            activeProbeCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
            activeProbeCallback = null
            activeFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
            activeFallbackRunnable = null
        }

        private fun scheduleNextOnMain(mode: CursorFrameScheduler.SchedulerMode, gen: Long, immediate: Boolean) {
            mainHandler.post {
                if (!scheduler.isValidCallback(gen, mode)) return@post
                val nowElapsed = SystemClock.elapsedRealtime()
                scheduler.recordScheduled(nowElapsed, mode)
                if (mode == CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY) {
                    activeFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
                    activeFallbackRunnable = null
                    activeVsyncCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
                    val cb = Choreographer.FrameCallback { frameTimeNanos ->
                        activeVsyncCallback = null
                        onSchedulerTick(frameTimeNanos, gen, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY)
                    }
                    activeVsyncCallback = cb
                    Choreographer.getInstance().postFrameCallback(cb)
                } else {
                    activeVsyncCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
                    activeVsyncCallback = null
                    activeFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
                    val runnable = Runnable {
                        activeFallbackRunnable = null
                        onSchedulerTick(SystemClock.elapsedRealtimeNanos(), gen, CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK)
                    }
                    activeFallbackRunnable = runnable
                    val nowUptime = SystemClock.uptimeMillis()
                    if (immediate) {
                        mainHandler.postAtTime(runnable, nowUptime)
                    } else {
                        val targetElapsed = scheduler.nextFallbackScheduleTimeMs(nowElapsed, transform.geometry.refreshRateHz)
                        val delayMs = (targetElapsed - nowElapsed).coerceAtLeast(0L)
                        mainHandler.postAtTime(runnable, nowUptime + delayMs)
                    }
                }
            }
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            localViewVisible = visibility == VISIBLE
            requestImmediateVisibilityCheck()
            samplerThread?.let { LockSupport.unpark(it) }
            if (visibility == VISIBLE) wakeIfIdle()
        }

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            localViewVisible = isVisible
            requestImmediateVisibilityCheck()
            samplerThread?.let { LockSupport.unpark(it) }
            if (isVisible) wakeIfIdle()
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (width > 0 && height > 0) {
                overlayLaidOut = true
                getLocationOnScreen(locBuf)
                val base = currentGeometry ?: transform.geometry
                val updated = base.copy(
                    overlayOriginX = locBuf[0],
                    overlayOriginY = locBuf[1],
                    overlayWidth = width,
                    overlayHeight = height,
                    canvasWidth = 0,
                    canvasHeight = 0,
                )
                if (updated != currentGeometry) {
                    rebuildPreparedTransform(updated)
                }
            }
        }

        private fun onSchedulerTick(frameTimeNanos: Long, gen: Long, mode: CursorFrameScheduler.SchedulerMode) {
            if (!scheduler.isValidCallback(gen, mode)) return
            val nowElapsed = SystemClock.elapsedRealtime()
            scheduler.recordTickExecuted(nowElapsed, mode)

            val geom = transform.geometry
            val vsyncPeriodNs = (1_000_000_000.0 / geom.refreshRateHz.coerceIn(30f, 240f)).toLong()
            val dropped = lastVsyncNs > 0L && (frameTimeNanos - lastVsyncNs) > (vsyncPeriodNs * 16L / 10L)
            lastVsyncNs = frameTimeNanos

            val sample = latestSample.get()
            val nowMs = SystemClock.uptimeMillis()
            val hasNewSample = sample != null && sample.validPos && sample.sampleTimeNs != lastDrawnSampleNs
            val suppressChanged = lastDrawnSuppressed != suppressOverlayHeadForFallback
            val forceDraw = pendingForceHandshakeDraw

            // ANI animation keeps ticking cleanly even when cursor is stationary and app is in background!
            val activeAsset = if (drawCursorHead && !suppressOverlayHeadForFallback && sample != null) resolveAsset(sample.pointerType) else null
            val aniTicking = activeAsset?.isAnimated == true

            val eff = effectConfig
            val effMinIntervalMs = (1000L / minOf(eff.targetFps, eff.quality.fpsCap).coerceIn(15, 60)).coerceAtLeast(16L)
            var effectsActive = false
            var effectClearFlush = false
            var effectSkipped = false
            if (eff.enabled && eff.type == MotionEffectType.CLICK_HIGHLIGHT) {
                val hadRipples = engine.hasActiveClickRipples
                if (suppressOverlayHeadForFallback && fullCursorEnabled) {
                    pendingClicks.clear()
                    if (hadRipples) {
                        engine.clearClickRipples()
                        recordEffectsRenderNode(nowMs, eff)
                        effectClearFlush = true
                    }
                } else {
                    while (true) {
                        val c = pendingClicks.poll() ?: break
                        engine.emitClickHighlight(c.localX, c.localY, nowMs, c.colorArgb, c.maxRadiusPx)
                    }
                    effectsActive = engine.step(nowMs, null, null, eff, density)
                    if (effectsActive || hadRipples) {
                        recordEffectsRenderNode(nowMs, eff)
                        if (!effectsActive) effectClearFlush = true
                    }
                }
            } else if (eff.enabled && eff.type != MotionEffectType.NONE) {
                if (dropped) {
                    effectSkipped = true
                    effectsActive = engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING
                } else if (nowMs - lastEffectStepMs >= effMinIntervalMs - 2L) {
                    lastEffectStepMs = nowMs
                    val mappedPos = sample?.takeIf { it.validPos }?.let { transform.map(it.x, it.y) }
                    effectsActive = engine.step(nowMs, mappedPos?.localX, mappedPos?.localY, eff, density)
                    recordEffectsRenderNode(nowMs, eff)
                } else {
                    effectsActive = engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING
                }
            } else if (engine.activeParticleCount > 0 || effectsNode.hasDisplayList()) {
                engine.reset()
                effectsNode.discardDisplayList()
                effectClearFlush = true
            }

            val needDraw = forceDraw || hasNewSample || suppressChanged || effectsActive || effectClearFlush || aniTicking || calibrationDebugEnabled
            if (needDraw) {
                // Uses View.invalidate() (CALLBACK_TRAVERSAL = 3), NEVER postInvalidateOnAnimation (CALLBACK_ANIMATION = 1)!
                invalidate()
            }

            if (sample != null && sample.validPos) {
                lastRenderFrameElapsedMs = nowElapsed
                val ageNs = (SystemClock.elapsedRealtimeNanos() - sample.sampleTimeNs).coerceAtLeast(0L)
                metrics.recordRenderFrame(ageNs, dropped, effectSkipped, engine.activeParticleCount, SystemClock.elapsedRealtimeNanos())
            }

            // Only keep scheduler ticking while real work remains (never stay awake when click ripple finished!).
            val keepTicking = forceDraw || hasNewSample || suppressChanged || effectsActive || aniTicking || calibrationDebugEnabled
            if (keepTicking) {
                scheduleNextOnMain(mode, gen, immediate = false)
            } else {
                scheduler.enterIdleSleep()
            }
        }

        private fun recordEffectsRenderNode(nowMs: Long, eff: MotionEffectConfig) {
            if (width <= 0 || height <= 0) return
            effectsNode.setPosition(0, 0, width, height)
            val rc = effectsNode.beginRecording(width, height)
            try {
                engine.draw(rc, nowMs, eff, density)
            } finally {
                effectsNode.endRecording()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val g = transform.geometry
            if (canvas.width > 0 && canvas.height > 0 && (canvas.width != g.effectiveCanvasWidth || canvas.height != g.effectiveCanvasHeight)) {
                rebuildPreparedTransform(g.copy(canvasWidth = canvas.width, canvasHeight = canvas.height))
            }

            // 1. Draw isolated effects RenderNode underneath cursor head (paused in suppressed Hybrid regions for Click Highlight).
            val drawEffectsNow = effectConfig.enabled && effectConfig.type != MotionEffectType.NONE &&
                !(effectConfig.type == MotionEffectType.CLICK_HIGHLIGHT && suppressOverlayHeadForFallback && fullCursorEnabled)
            if (drawEffectsNow && effectsNode.hasDisplayList() && canvas.isHardwareAccelerated) {
                canvas.drawRenderNode(effectsNode)
            } else if (drawEffectsNow) {
                engine.draw(canvas, SystemClock.uptimeMillis(), effectConfig, density)
            }

            val sample = latestSample.get() ?: return
            if (!sample.validPos) return
            lastDrawnSampleNs = sample.sampleTimeNs
            lastDrawnSuppressed = suppressOverlayHeadForFallback

            val t = transform
            var activeFrame: CursorRenderCache.CachedFrame? = null
            var drawnMapped: CursorCoordinateMapper.MappedPoint? = null
            var bitmapPresent = false
            var bitmapRecycled = true
            var isValidTypeNull = false

            // 2. Draw cursor head using precomputed transform + exact pixel RectF (zero hidden density scaling).
            if (drawCursorHead && !suppressOverlayHeadForFallback) {
                val cache = renderCacheRef.get()
                if (cache != null) {
                    val resolution = CursorRoleRegistry.resolve(sample.pointerType, cache.oemRoleOverrides)
                    if (resolution is CursorRoleRegistry.RoleResolution.Hidden) {
                        isValidTypeNull = true
                    } else {
                        val role = (resolution as CursorRoleRegistry.RoleResolution.Mapped).role
                        val asset = cache.assetFor(role)
                        if (asset != null) {
                            val frame = asset.frameAt(SystemClock.uptimeMillis())
                            bitmapPresent = true
                            bitmapRecycled = frame.bitmap.isRecycled
                            if (!bitmapRecycled) {
                                activeFrame = frame
                                val mapped = t.map(sample.x, sample.y, frame.hotspotX, frame.hotspotY)
                                drawnMapped = mapped
                                cursorDstRect.set(
                                    mapped.drawLeft,
                                    mapped.drawTop,
                                    mapped.drawLeft + frame.bitmap.width,
                                    mapped.drawTop + frame.bitmap.height,
                                )
                                canvas.drawBitmap(frame.bitmap, null, cursorDstRect, cursorPaint)
                            }
                        }
                    }
                }
            }

            // DEV.9 STRICT DRAW VERIFICATION: only record cursor-head draw & advance handshake seq when
            // bitmap was genuinely drawn (or valid TYPE_NULL handled) for the active session!
            val validHeadDraw = drawCursorHead && CursorFrameScheduler.isCursorHeadFrameValid(
                bitmapPresent = bitmapPresent,
                bitmapRecycled = bitmapRecycled,
                headSuppressed = suppressOverlayHeadForFallback,
                hasValidSample = sample.validPos,
                surfaceAvailable = overlayLaidOut && localSurfaceAlive && canvas.width > 0 && canvas.height > 0,
                sessionMatches = sessionToken == overlaySessionToken.get(),
                isValidTypeNull = isValidTypeNull,
            )
            if (validHeadDraw) {
                val doneMs = SystemClock.elapsedRealtime()
                pendingForceHandshakeDraw = false
                lastActualCursorHeadDrawElapsedMs = doneMs
                lastSurfaceSubmissionElapsedMs = doneMs
                lastSubmissionSignalKind = "view_on_draw_completed"
                lastRenderFrameElapsedMs = doneMs
                actualCursorHeadDrawSeq.incrementAndGet()
                signalFirstFrameReadyIfGatesMet()
                samplerThread?.let { LockSupport.unpark(it) }
            }

            // 3. Draw Calibration Debug crosshair + HUD ONLY when explicitly toggled ON.
            if (calibrationDebugEnabled) {
                val m = drawnMapped ?: t.map(sample.x, sample.y)
                val base = buildBaseCalibration(t.geometry, t, sample, latestDualSample.get())
                val cal = base.copy(
                    localX = m.localX,
                    localY = m.localY,
                    sourceBitmapDims = activeFrame?.let { "${it.sourceWidth}×${it.sourceHeight}" } ?: "—",
                    renderedBitmapDims = activeFrame?.let { "${it.bitmap.width}×${it.bitmap.height}" } ?: "—",
                    sourceHotspotText = activeFrame?.let { String.format(Locale.US, "(%.1f, %.1f)", it.sourceHotspotX, it.sourceHotspotY) } ?: "—",
                    scaledHotspotText = activeFrame?.let { String.format(Locale.US, "(%.1f, %.1f)", it.hotspotX, it.hotspotY) } ?: "—",
                    finalDrawText = String.format(Locale.US, "(%.1f, %.1f)", m.drawLeft, m.drawTop),
                )
                lastDrawCalibrationRef.set(cal)
                debugPainter.draw(canvas, m, cal, activeTaskbarRect, t.geometry.overlayOriginX, t.geometry.overlayOriginY)
            }
        }

        private fun resolveAsset(pointerType: Int): CursorRenderCache.CachedRoleAsset? {
            val cache = renderCacheRef.get() ?: return null
            val res = CursorRoleRegistry.resolve(pointerType, cache.oemRoleOverrides) as? CursorRoleRegistry.RoleResolution.Mapped ?: return null
            return cache.assetFor(res.role)
        }
    }

    /**
     * Off-UI-thread Hardware SurfaceView pipeline (`lockHardwareCanvas()` + `unlockCanvasAndPost()`):
     * completely bypasses `ViewRootImpl` and `Choreographer.CALLBACK_ANIMATION` in `BACKGROUND_FALLBACK`
     * mode, serving both explicit SurfaceView selection and automatic DEV.9 in-place background recovery.
     */
    private class HardwareSurfaceCursorView(
        context: Context,
        private val sessionToken: Long,
        @Volatile private var transform: CursorCoordinateMapper.PreparedTransform,
        @Volatile private var effectConfig: MotionEffectConfig,
        @Volatile private var drawCursorHead: Boolean,
    ) : SurfaceView(context), SurfaceHolder.Callback, RendererHandle {

        private val engine = MotionEffectEngine()
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private val cursorPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val cursorDstRect = RectF()
        private val debugPainter = CalibrationDebugPainter()
        private val locBuf = IntArray(2)
        private val scheduler = CursorFrameScheduler.Policy()

        private var renderThread: HandlerThread? = null
        @Volatile private var renderHandler: Handler? = null
        @Volatile private var surfaceReady = false
        @Volatile private var pendingForceHandshakeDraw = false
        private var lastVsyncNs = 0L
        private var lastEffectStepMs = 0L
        @Volatile private var lastDrawnSampleNs = 0L
        @Volatile private var lastDrawnSuppressed = false
        @Volatile private var activeVsyncCallback: Choreographer.FrameCallback? = null
        @Volatile private var activeProbeCallback: Choreographer.FrameCallback? = null
        @Volatile private var activeFallbackRunnable: Runnable? = null

        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setZOrderOnTop(true)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            holder.addCallback(this)
        }

        override fun updateConfig(effect: MotionEffectConfig, fullCursor: Boolean) {
            effectConfig = effect.clamped()
            drawCursorHead = fullCursor
            wakeIfIdle()
        }

        override fun updateTransform(transform: CursorCoordinateMapper.PreparedTransform) {
            this.transform = transform
            wakeIfIdle()
        }

        override fun startLoop(initialMode: CursorFrameScheduler.SchedulerMode) {
            if (scheduler.isRunning()) return
            val ht = HandlerThread("cursorfx_hw_surface", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
            renderThread = ht
            renderHandler = Handler(ht.looper)
            val gen = scheduler.start(SystemClock.elapsedRealtime(), initialMode)
            lastVsyncNs = 0L
            if (surfaceReady) {
                scheduleNextOnRenderThread(initialMode, gen, immediate = true)
            }
        }

        override fun stopLoop() {
            scheduler.stop()
            pendingForceHandshakeDraw = false
            val h = renderHandler
            h?.post {
                cancelPendingOnRenderThread()
                engine.reset()
            }
            renderThread?.quitSafely()
            renderThread = null
            renderHandler = null
        }

        override fun isSleepingIdle(): Boolean = scheduler.isSleepingIdle()

        override fun schedulerSnapshot(): CursorFrameScheduler.FrameTimestamps =
            CursorFrameScheduler.FrameTimestamps(
                lastValidSampleMs = lastValidSampleElapsedMs,
                lastScheduledFrameMs = scheduler.lastScheduledFrameMs(),
                lastActualCallbackMs = scheduler.lastActualCallbackMs(),
                lastActualCursorHeadDrawMs = lastActualCursorHeadDrawElapsedMs,
                lastSurfaceSubmissionMs = lastSurfaceSubmissionElapsedMs,
                cursorHeadDrawSeq = actualCursorHeadDrawSeq.get(),
                submissionSignalKind = lastSubmissionSignalKind,
                rendererIdle = scheduler.isSleepingIdle(),
                schedulerMode = scheduler.mode(),
                schedulerGeneration = scheduler.generation(),
                stallReason = scheduler.stallReason(),
                fallbackSwitchCount = scheduler.fallbackSwitchCount(),
                primaryRecoveryCount = scheduler.primaryRecoveryCount(),
            )

        override fun hasPendingWorkForSample(sample: CursorFxClient.CursorFrameSample?): Boolean {
            if (pendingForceHandshakeDraw) return true
            if (sample != null && sample.validPos && sample.sampleTimeNs != lastDrawnSampleNs) return true
            if (lastDrawnSuppressed != suppressOverlayHeadForFallback) return true
            if (drawCursorHead && !suppressOverlayHeadForFallback && sample != null) {
                val cache = renderCacheRef.get()
                val res = CursorRoleRegistry.resolve(sample.pointerType, cache?.oemRoleOverrides ?: emptyMap()) as? CursorRoleRegistry.RoleResolution.Mapped
                if (res != null && cache?.assetFor(res.role)?.isAnimated == true) return true
            }
            val eff = effectConfig
            if (eff.enabled && eff.type != MotionEffectType.NONE) {
                if (eff.type == MotionEffectType.CLICK_HIGHLIGHT) {
                    return !pendingClicks.isEmpty() || engine.hasActiveClickRipples
                }
                if (engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING) {
                    return true
                }
            }
            return false
        }

        override fun wakeIfIdle() {
            if (!scheduler.isRunning() || !surfaceReady) return
            val wake = scheduler.wakeFromIdle(SystemClock.elapsedRealtime())
            if (wake != null) {
                scheduleNextOnRenderThread(wake.first, wake.second, immediate = true)
            }
        }

        override fun requestFrameForHandshake(nowMs: Long) {
            if (!scheduler.isRunning() || !surfaceReady) return
            pendingForceHandshakeDraw = true
            val wake = scheduler.wakeFromIdle(nowMs)
            val mode = wake?.first ?: scheduler.mode()
            val gen = wake?.second ?: scheduler.generation()
            scheduleNextOnRenderThread(mode, gen, immediate = true)
        }

        override fun checkSchedulerHealth(nowMs: Long, overlayVisible: Boolean, hasPendingWork: Boolean) {
            if (!scheduler.isRunning() || !surfaceReady) return
            val hz = transform.geometry.refreshRateHz
            if (scheduler.shouldSwitchToBackgroundFallback(nowMs, hz, overlayVisible, hasPendingWork)) {
                forceBackgroundFallback(nowMs, "surface_choreographer_bba_stall")
                return
            }
            val probeToken = scheduler.maybeBeginVsyncRecoveryProbe(nowMs, hz)
            if (probeToken != null) {
                renderHandler?.post {
                    if (!scheduler.isRunning() || scheduler.mode() != CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK) {
                        return@post
                    }
                    activeProbeCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
                    val cb = Choreographer.FrameCallback {
                        val firedAt = SystemClock.elapsedRealtime()
                        val newGen = scheduler.onVsyncProbeFired(probeToken, firedAt, transform.geometry.refreshRateHz)
                        if (newGen != null) {
                            cancelPendingOnRenderThread()
                            scheduleNextOnRenderThread(CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY, newGen, immediate = true)
                        }
                    }
                    activeProbeCallback = cb
                    runCatching { Choreographer.getInstance().postFrameCallback(cb) }
                }
            }
        }

        override fun forceBackgroundFallback(nowMs: Long, reason: String) {
            if (!scheduler.isRunning()) return
            val gen = scheduler.switchToBackgroundFallback(nowMs, reason)
            renderHandler?.post {
                if (!scheduler.isValidCallback(gen, CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK)) return@post
                cancelPendingOnRenderThread()
                if (surfaceReady) {
                    scheduleNextOnRenderThread(CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK, gen, immediate = true)
                }
            }
        }

        private fun cancelPendingOnRenderThread() {
            activeVsyncCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
            activeVsyncCallback = null
            activeProbeCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
            activeProbeCallback = null
            activeFallbackRunnable?.let { renderHandler?.removeCallbacks(it) }
            activeFallbackRunnable = null
        }

        private fun scheduleNextOnRenderThread(mode: CursorFrameScheduler.SchedulerMode, gen: Long, immediate: Boolean) {
            val h = renderHandler ?: return
            h.post {
                if (!surfaceReady || !scheduler.isValidCallback(gen, mode)) return@post
                val nowElapsed = SystemClock.elapsedRealtime()
                scheduler.recordScheduled(nowElapsed, mode)
                if (mode == CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY) {
                    activeFallbackRunnable?.let { h.removeCallbacks(it) }
                    activeFallbackRunnable = null
                    activeVsyncCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
                    val cb = Choreographer.FrameCallback { frameTimeNanos ->
                        activeVsyncCallback = null
                        renderTick(frameTimeNanos, gen, CursorFrameScheduler.SchedulerMode.VSYNC_PRIMARY)
                    }
                    activeVsyncCallback = cb
                    Choreographer.getInstance().postFrameCallback(cb)
                } else {
                    activeVsyncCallback?.let { runCatching { Choreographer.getInstance().removeFrameCallback(it) } }
                    activeVsyncCallback = null
                    activeFallbackRunnable?.let { h.removeCallbacks(it) }
                    val runnable = Runnable {
                        activeFallbackRunnable = null
                        renderTick(SystemClock.elapsedRealtimeNanos(), gen, CursorFrameScheduler.SchedulerMode.BACKGROUND_FALLBACK)
                    }
                    activeFallbackRunnable = runnable
                    val nowUptime = SystemClock.uptimeMillis()
                    if (immediate) {
                        h.postAtTime(runnable, nowUptime)
                    } else {
                        val targetElapsed = scheduler.nextFallbackScheduleTimeMs(nowElapsed, transform.geometry.refreshRateHz)
                        val delayMs = (targetElapsed - nowElapsed).coerceAtLeast(0L)
                        h.postAtTime(runnable, nowUptime + delayMs)
                    }
                }
            }
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceReady = true
            localSurfaceAlive = true
            overlayLaidOut = width > 0 && height > 0
            getLocationOnScreen(locBuf)
            val base = currentGeometry ?: transform.geometry
            rebuildPreparedTransform(
                base.copy(
                    overlayOriginX = locBuf[0],
                    overlayOriginY = locBuf[1],
                    overlayWidth = width.coerceAtLeast(1),
                    overlayHeight = height.coerceAtLeast(1),
                ),
            )
            requestImmediateVisibilityCheck()
            samplerThread?.let { LockSupport.unpark(it) }
            if (scheduler.isRunning()) {
                pendingForceHandshakeDraw = true
                scheduleNextOnRenderThread(scheduler.mode(), scheduler.generation(), immediate = true)
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            overlayLaidOut = width > 0 && height > 0
            getLocationOnScreen(locBuf)
            val base = currentGeometry ?: transform.geometry
            rebuildPreparedTransform(
                base.copy(
                    overlayOriginX = locBuf[0],
                    overlayOriginY = locBuf[1],
                    overlayWidth = width.coerceAtLeast(1),
                    overlayHeight = height.coerceAtLeast(1),
                    canvasWidth = width.coerceAtLeast(1),
                    canvasHeight = height.coerceAtLeast(1),
                ),
            )
            if (scheduler.isRunning()) {
                scheduleNextOnRenderThread(scheduler.mode(), scheduler.generation(), immediate = true)
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            localSurfaceAlive = false
            overlayLaidOut = false
            renderHandler?.post { cancelPendingOnRenderThread() }
            requestImmediateVisibilityCheck()
            samplerThread?.let { LockSupport.unpark(it) }
        }

        private fun renderTick(frameTimeNanos: Long, gen: Long, mode: CursorFrameScheduler.SchedulerMode) {
            if (!surfaceReady || !scheduler.isValidCallback(gen, mode)) return
            val nowElapsed = SystemClock.elapsedRealtime()
            scheduler.recordTickExecuted(nowElapsed, mode)

            val t = transform
            val vsyncPeriodNs = (1_000_000_000.0 / t.geometry.refreshRateHz.coerceIn(30f, 240f)).toLong()
            val dropped = lastVsyncNs > 0L && (frameTimeNanos - lastVsyncNs) > (vsyncPeriodNs * 16L / 10L)
            lastVsyncNs = frameTimeNanos

            val sample = latestSample.get()
            val nowMs = SystemClock.uptimeMillis()
            val eff = effectConfig
            var effectsActive = false
            var effectClearFlush = false
            var effectSkipped = false
            if (eff.enabled && eff.type == MotionEffectType.CLICK_HIGHLIGHT) {
                val hadRipples = engine.hasActiveClickRipples
                if (suppressOverlayHeadForFallback && fullCursorEnabled) {
                    pendingClicks.clear()
                    if (hadRipples) {
                        engine.clearClickRipples()
                        effectClearFlush = true
                    }
                } else {
                    while (true) {
                        val c = pendingClicks.poll() ?: break
                        engine.emitClickHighlight(c.localX, c.localY, nowMs, c.colorArgb, c.maxRadiusPx)
                    }
                    effectsActive = engine.step(nowMs, null, null, eff, density)
                    if (hadRipples && !effectsActive) effectClearFlush = true
                }
            } else if (eff.enabled && eff.type != MotionEffectType.NONE) {
                val effMinMs = (1000L / minOf(eff.targetFps, eff.quality.fpsCap).coerceIn(15, 60)).coerceAtLeast(16L)
                if (dropped) {
                    effectSkipped = true
                    effectsActive = engine.activeParticleCount > 0
                } else if (nowMs - lastEffectStepMs >= effMinMs - 2L) {
                    lastEffectStepMs = nowMs
                    val mapped = sample?.takeIf { it.validPos }?.let { t.map(it.x, it.y) }
                    effectsActive = engine.step(nowMs, mapped?.localX, mapped?.localY, eff, density)
                } else {
                    effectsActive = engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING
                }
            } else if (engine.activeParticleCount > 0) {
                engine.reset()
                effectClearFlush = true
            }

            val hasNewSample = sample != null && sample.validPos && sample.sampleTimeNs != lastDrawnSampleNs
            val suppressChanged = lastDrawnSuppressed != suppressOverlayHeadForFallback
            val forceDraw = pendingForceHandshakeDraw
            val cache = renderCacheRef.get()
            val roleRes = sample?.let { CursorRoleRegistry.resolve(it.pointerType, cache?.oemRoleOverrides ?: emptyMap()) }
            val asset = if (drawCursorHead && !suppressOverlayHeadForFallback && roleRes is CursorRoleRegistry.RoleResolution.Mapped) {
                cache?.assetFor(roleRes.role)
            } else null
            val aniTicking = asset?.isAnimated == true

            val needDraw = forceDraw || hasNewSample || suppressChanged || effectsActive || effectClearFlush || aniTicking || calibrationDebugEnabled
            if (needDraw) {
                val canvas = runCatching { holder.lockHardwareCanvas() }.getOrNull()
                if (canvas != null) {
                    var bitmapPresent = false
                    var bitmapRecycled = true
                    var isValidTypeNull = false
                    var unlockedOk = false
                    try {
                        lastDrawnSuppressed = suppressOverlayHeadForFallback
                        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                        val drawEffectsNow = eff.enabled && eff.type != MotionEffectType.NONE &&
                            !(eff.type == MotionEffectType.CLICK_HIGHLIGHT && suppressOverlayHeadForFallback && fullCursorEnabled)
                        if (drawEffectsNow) {
                            engine.draw(canvas, nowMs, eff, density)
                        }
                        var activeFrame: CursorRenderCache.CachedFrame? = null
                        var drawnMapped: CursorCoordinateMapper.MappedPoint? = null
                        if (drawCursorHead && !suppressOverlayHeadForFallback && sample != null && sample.validPos && asset != null) {
                            lastDrawnSampleNs = sample.sampleTimeNs
                            val frame = asset.frameAt(nowMs)
                            bitmapPresent = true
                            bitmapRecycled = frame.bitmap.isRecycled
                            if (!bitmapRecycled) {
                                activeFrame = frame
                                val mapped = t.map(sample.x, sample.y, frame.hotspotX, frame.hotspotY)
                                drawnMapped = mapped
                                cursorDstRect.set(
                                    mapped.drawLeft,
                                    mapped.drawTop,
                                    mapped.drawLeft + frame.bitmap.width,
                                    mapped.drawTop + frame.bitmap.height,
                                )
                                canvas.drawBitmap(frame.bitmap, null, cursorDstRect, cursorPaint)
                            }
                        } else if (drawCursorHead && sample != null && sample.validPos) {
                            lastDrawnSampleNs = sample.sampleTimeNs
                            if (!suppressOverlayHeadForFallback && roleRes is CursorRoleRegistry.RoleResolution.Hidden) {
                                isValidTypeNull = true
                            }
                        }
                        if (calibrationDebugEnabled && sample != null && sample.validPos) {
                            val m = drawnMapped ?: t.map(sample.x, sample.y)
                            val base = buildBaseCalibration(t.geometry, t, sample, latestDualSample.get())
                            val cal = base.copy(
                                localX = m.localX,
                                localY = m.localY,
                                sourceBitmapDims = activeFrame?.let { "${it.sourceWidth}×${it.sourceHeight}" } ?: "—",
                                renderedBitmapDims = activeFrame?.let { "${it.bitmap.width}×${it.bitmap.height}" } ?: "—",
                                sourceHotspotText = activeFrame?.let { String.format(Locale.US, "(%.1f, %.1f)", it.sourceHotspotX, it.sourceHotspotY) } ?: "—",
                                scaledHotspotText = activeFrame?.let { String.format(Locale.US, "(%.1f, %.1f)", it.hotspotX, it.hotspotY) } ?: "—",
                                finalDrawText = String.format(Locale.US, "(%.1f, %.1f)", m.drawLeft, m.drawTop),
                            )
                            lastDrawCalibrationRef.set(cal)
                            debugPainter.draw(canvas, m, cal, activeTaskbarRect, t.geometry.overlayOriginX, t.geometry.overlayOriginY)
                        }
                    } finally {
                        unlockedOk = runCatching { holder.unlockCanvasAndPost(canvas) }.isSuccess
                    }

                    val validHeadDraw = unlockedOk && drawCursorHead && sample != null && CursorFrameScheduler.isCursorHeadFrameValid(
                        bitmapPresent = bitmapPresent,
                        bitmapRecycled = bitmapRecycled,
                        headSuppressed = suppressOverlayHeadForFallback,
                        hasValidSample = sample.validPos,
                        surfaceAvailable = surfaceReady && overlayLaidOut && localSurfaceAlive,
                        sessionMatches = sessionToken == overlaySessionToken.get(),
                        isValidTypeNull = isValidTypeNull,
                    )
                    if (validHeadDraw) {
                        val doneMs = SystemClock.elapsedRealtime()
                        pendingForceHandshakeDraw = false
                        lastActualCursorHeadDrawElapsedMs = doneMs
                        lastSurfaceSubmissionElapsedMs = doneMs
                        lastSubmissionSignalKind = "surface_unlock_and_post"
                        lastRenderFrameElapsedMs = doneMs
                        actualCursorHeadDrawSeq.incrementAndGet()
                        signalFirstFrameReadyIfGatesMet()
                        samplerThread?.let { LockSupport.unpark(it) }
                    }
                }
                if (sample != null && sample.validPos) {
                    lastRenderFrameElapsedMs = nowElapsed
                    val ageNs = (SystemClock.elapsedRealtimeNanos() - sample.sampleTimeNs).coerceAtLeast(0L)
                    metrics.recordRenderFrame(ageNs, dropped, effectSkipped, engine.activeParticleCount, SystemClock.elapsedRealtimeNanos())
                }
                val keepTicking = forceDraw || hasNewSample || suppressChanged || effectsActive || aniTicking || calibrationDebugEnabled
                if (keepTicking) {
                    scheduleNextOnRenderThread(mode, gen, immediate = false)
                } else {
                    scheduler.enterIdleSleep()
                }
            } else {
                scheduler.enterIdleSleep()
            }
        }
    }

    /** Strictly enforces all DEV.4/DEV.9 pre-hide readiness gates before `forceHideCursor(true)` can proceed. */
    private fun signalFirstFrameReadyIfGatesMet() {
        val d = firstFrameReadyDeferred ?: return
        if (d.isCompleted) return
        val hasLayout = overlayLaidOut
        val hasTransform = preparedTransformRef.get() != null
        val hasSample = latestSample.get()?.validPos == true
        val hasDrawnHead = actualCursorHeadDrawSeq.get() > 0L && lastActualCursorHeadDrawElapsedMs > 0L
        if (hasLayout && hasTransform && hasSample && hasDrawnHead) {
            d.complete(true)
        }
    }
}
