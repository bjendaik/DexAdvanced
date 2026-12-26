package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.dexadvanced.shizuku.CorePlatform
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

/**
 * Shared Canvas particle & trail simulation used by both the transparent DeX overlay
 * and the live interactive effect preview inside the Material 3 UI.
 * Never renders a fake cursor arrow — purely draws motion/ambient effects around the real cursor.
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

    private val trail = ArrayDeque<TrailPoint>(64)
    private val particles = ArrayList<Particle>(120)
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

    fun reset() {
        trail.clear()
        particles.clear()
        hasCursor = false
        spawnCarry = 0f
    }

    /** Updates simulation state and returns true if the Canvas needs another frame. */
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
            return false
        }

        val dtSec = if (lastUpdateMs == 0L) {
            0.016f
        } else {
            ((nowMs - lastUpdateMs).coerceIn(1L, 100L)) / 1000f
        }
        lastUpdateMs = nowMs
        huePhase = (huePhase + dtSec * 140f * c.animationSpeed) % 360f

        var movedDist = 0f
        if (newX != null && newY != null && newX.isFinite() && newY.isFinite()) {
            if (!hasCursor) {
                cursorX = newX
                cursorY = newY
                hasCursor = true
                lastMoveMs = nowMs
            } else {
                movedDist = hypot(newX - cursorX, newY - cursorY)
                if (movedDist > 0.75f) {
                    cursorX = newX
                    cursorY = newY
                    lastMoveMs = nowMs
                }
            }
        }

        val sizePx = c.sizeDp * density
        if (hasCursor && movedDist > 1.2f) {
            if (c.type == MotionEffectType.TRAIL || c.type == MotionEffectType.RAINBOW) {
                trail.addLast(TrailPoint(cursorX, cursorY, nowMs, huePhase))
                while (trail.size > c.trailLength) {
                    trail.removeFirst()
                }
            }
            spawnParticlesOnMove(nowMs, movedDist, sizePx, c)
        }

        // Expire old trail points.
        while (trail.isNotEmpty() && nowMs - trail.first().bornMs > c.lifetimeMs) {
            trail.removeFirst()
        }

        // Advance and prune particles.
        val speedMul = c.animationSpeed
        var writeIdx = 0
        for (i in 0 until particles.size) {
            val p = particles[i]
            val age = nowMs - p.bornMs
            if (age < p.lifeMs) {
                p.x += p.vx * dtSec * speedMul
                p.y += p.vy * dtSec * speedMul
                if (p.isRing) {
                    p.vy -= 18f * density * dtSec * speedMul
                }
                particles[writeIdx++] = p
            }
        }
        while (particles.size > writeIdx) {
            particles.removeAt(particles.lastIndex)
        }

        val ambientActive = hasCursor && (c.type == MotionEffectType.NEON_GLOW || c.type == MotionEffectType.HIGHLIGHT_RING)
        val recentlyMoved = hasCursor && (nowMs - lastMoveMs) < (c.lifetimeMs + 400L)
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
        spawnCarry += (movedDist / 8f) * baseRate * c.particleDensity
        val toSpawn = spawnCarry.toInt().coerceAtMost(4)
        spawnCarry -= toSpawn

        for (i in 0 until toSpawn) {
            if (particles.size >= 96) break
            val angle = rng.nextFloat() * (2f * PI.toFloat())
            val speed = (18f + rng.nextFloat() * 54f) * (sizePx / 28f)
            val color = when (c.type) {
                MotionEffectType.RAINBOW -> Color.HSVToColor(floatArrayOf((huePhase + rng.nextFloat() * 40f) % 360f, 0.92f, 1f))
                else -> c.colorArgb
            }
            val radius = when (c.type) {
                MotionEffectType.BUBBLES -> sizePx * (0.28f + rng.nextFloat() * 0.42f)
                else -> sizePx * (0.22f + rng.nextFloat() * 0.36f)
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

    private fun drawTrail(
        canvas: Canvas,
        nowMs: Long,
        c: MotionEffectConfig,
        sizePx: Float,
        maxAlpha: Int,
        rainbow: Boolean,
    ) {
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
            // Soft outer glow stroke
            paint.color = segColor
            paint.alpha = (alpha * 0.35f).roundToInt()
            paint.strokeWidth = (sizePx * 0.95f * progress).coerceAtLeast(2f)
            canvas.drawLine(a.x, a.y, b.x, b.y, paint)

            // Crisp core ribbon
            paint.alpha = alpha
            paint.strokeWidth = (sizePx * 0.42f * progress).coerceAtLeast(1.5f)
            canvas.drawLine(a.x, a.y, b.x, b.y, paint)
        }
    }

    private fun drawParticles(canvas: Canvas, nowMs: Long, maxAlpha: Int) {
        paint.shader = null
        for (p in particles) {
            val t = ((nowMs - p.bornMs).toFloat() / p.lifeMs.toFloat()).coerceIn(0f, 1f)
            val fade = (1f - t) * (1f - t * 0.35f)
            val alpha = (maxAlpha * fade).roundToInt().coerceIn(0, 255)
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

                // Small specular highlight dot
                paint.style = Paint.Style.FILL
                paint.color = Color.WHITE
                paint.alpha = (alpha * 0.7f).roundToInt()
                canvas.drawCircle(p.x - r * 0.32f, p.y - r * 0.32f, (r * 0.18f).coerceAtLeast(1f), paint)
            } else {
                val r = p.radiusPx * (1f - 0.45f * t)
                drawFourPointStar(canvas, p.x, p.y, r, p.rotation + p.spin * t, p.colorArgb, alpha)
            }
        }
    }

    private fun drawFourPointStar(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        outerR: Float,
        rotDeg: Float,
        colorArgb: Int,
        alpha: Int,
    ) {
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

    private fun drawNeonGlow(
        canvas: Canvas,
        nowMs: Long,
        c: MotionEffectConfig,
        sizePx: Float,
        maxAlpha: Int,
    ) {
        val pulse = 0.88f + 0.12f * sin((nowMs / 1000.0) * 4.0 * c.animationSpeed).toFloat()
        val radius = (sizePx * 1.9f * pulse).coerceAtLeast(12f)
        val centerColor = Color.argb(
            (maxAlpha * 0.72f).roundToInt().coerceIn(0, 255),
            Color.red(c.colorArgb),
            Color.green(c.colorArgb),
            Color.blue(c.colorArgb),
        )
        val midColor = Color.argb(
            (maxAlpha * 0.28f).roundToInt().coerceIn(0, 255),
            Color.red(c.colorArgb),
            Color.green(c.colorArgb),
            Color.blue(c.colorArgb),
        )
        val edgeColor = Color.argb(0, Color.red(c.colorArgb), Color.green(c.colorArgb), Color.blue(c.colorArgb))

        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cursorX,
            cursorY,
            radius,
            intArrayOf(centerColor, midColor, edgeColor),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cursorX, cursorY, radius, paint)
        paint.shader = null
    }

    private fun drawHighlightRing(
        canvas: Canvas,
        nowMs: Long,
        c: MotionEffectConfig,
        sizePx: Float,
        maxAlpha: Int,
    ) {
        val idleBoost = if (nowMs - lastMoveMs < 240L) 1.12f else 1.0f
        val breathe = 0.95f + 0.05f * sin((nowMs / 1000.0) * 3.2 * c.animationSpeed).toFloat()
        val radius = (sizePx * 1.45f * idleBoost * breathe).coerceAtLeast(10f)

        paint.shader = null
        // Subtle soft translucent fill inside ring
        paint.style = Paint.Style.FILL
        paint.color = c.colorArgb
        paint.alpha = (maxAlpha * 0.14f).roundToInt()
        canvas.drawCircle(cursorX, cursorY, radius, paint)

        // Crisp outer spotlight ring
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (sizePx * 0.18f).coerceIn(2f, 8f)
        paint.alpha = maxAlpha
        canvas.drawCircle(cursorX, cursorY, radius, paint)
    }
}

/**
 * Transparent, non-focusable, non-touchable motion effects overlay attached to the active Samsung DeX
 * display via [CorePlatform.overlayContext]. Never intercepts mouse input and never renders a fake arrow.
 */
object CursorFxEffectOverlay {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var attachedDisplayId: Int = -1
    @Volatile
    private var attachedWindowManager: WindowManager? = null
    @Volatile
    private var attachedView: OverlayEffectView? = null
    @Volatile
    private var pollJob: Job? = null
    @Volatile
    private var currentConfig: MotionEffectConfig = MotionEffectConfig()

    @Volatile
    private var latestX: Float = Float.NaN
    @Volatile
    private var latestY: Float = Float.NaN
    @Volatile
    private var lastMotionElapsedMs: Long = 0L

    fun isRunning(): Boolean = attachedView != null && attachedDisplayId > 0

    fun sync(context: Context, dexDisplayId: Int, config: MotionEffectConfig, activeEnabled: Boolean) {
        val app = context.applicationContext ?: context
        currentConfig = config.clamped()

        val shouldRun = activeEnabled &&
            currentConfig.enabled &&
            currentConfig.type != MotionEffectType.NONE &&
            dexDisplayId > 0 &&
            ShizukuAccess.status() == ShizukuStatus.READY &&
            Settings.canDrawOverlays(app)

        if (!shouldRun) {
            stop()
            return
        }

        if (attachedView != null && attachedDisplayId == dexDisplayId) {
            attachedView?.updateConfig(currentConfig)
            return
        }

        stop()
        startOnDisplay(app, dexDisplayId, currentConfig)
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        latestX = Float.NaN
        latestY = Float.NaN
        val view = attachedView
        val wm = attachedWindowManager
        attachedView = null
        attachedWindowManager = null
        attachedDisplayId = -1
        if (view != null && wm != null) {
            mainHandler.post {
                view.stopLoop()
                runCatching { wm.removeViewImmediate(view) }
            }
        }
    }

    private fun startOnDisplay(app: Context, dexDisplayId: Int, config: MotionEffectConfig) {
        val dm = app.getSystemService(DisplayManager::class.java) ?: return
        val display = dm.getDisplay(dexDisplayId) ?: return
        val overlayCtx = runCatching { CorePlatform.overlayContext(app, display) }.getOrNull() ?: return
        val wm = overlayCtx.getSystemService(WindowManager::class.java) ?: return

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "DexAdvancedCursorFx"
        }

        val view = OverlayEffectView(overlayCtx, config)
        attachedDisplayId = dexDisplayId
        attachedWindowManager = wm
        attachedView = view

        mainHandler.post {
            if (attachedView !== view) return@post
            val added = runCatching {
                wm.addView(view, params)
                view.startLoop()
            }.isSuccess
            if (!added) {
                attachedView = null
                attachedWindowManager = null
                attachedDisplayId = -1
            }
        }

        pollJob = pollScope.launch {
            var prevX = Float.NaN
            var prevY = Float.NaN
            while (isActive && attachedView === view && attachedDisplayId == dexDisplayId) {
                val pos = CursorFxClient.readCursorPositionFast(app, dexDisplayId)
                val now = SystemClock.uptimeMillis()
                if (pos != null) {
                    val moved = !prevX.isFinite() || hypot(pos.first - prevX, pos.second - prevY) > 0.75f
                    if (moved) {
                        prevX = pos.first
                        prevY = pos.second
                        latestX = pos.first
                        latestY = pos.second
                        lastMotionElapsedMs = now
                        view.wakeIfIdle()
                    }
                }
                val idle = (now - lastMotionElapsedMs) > 450L
                val activePeriodMs = (1000L / currentConfig.targetFps.coerceIn(30, 60)).coerceAtLeast(16L)
                delay(if (idle) 120L else activePeriodMs)
            }
        }
    }

    private class OverlayEffectView(
        context: Context,
        @Volatile private var config: MotionEffectConfig,
    ) : View(context), Choreographer.FrameCallback {

        private val engine = MotionEffectEngine()
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        @Volatile
        private var running = false
        @Volatile
        private var sleeping = false
        private var lastFrameMs = 0L

        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun updateConfig(updated: MotionEffectConfig) {
            config = updated.clamped()
            wakeIfIdle()
        }

        fun startLoop() {
            if (running) return
            running = true
            sleeping = false
            Choreographer.getInstance().postFrameCallback(this)
        }

        fun stopLoop() {
            running = false
            sleeping = false
            Choreographer.getInstance().removeFrameCallback(this)
            engine.reset()
        }

        fun wakeIfIdle() {
            if (!running) return
            if (sleeping) {
                sleeping = false
                post {
                    if (running) {
                        Choreographer.getInstance().postFrameCallback(this)
                    }
                }
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val nowMs = SystemClock.uptimeMillis()
            val minIntervalMs = (1000L / config.targetFps.coerceIn(30, 60)).coerceAtLeast(16L)
            if (nowMs - lastFrameMs < minIntervalMs - 2L) {
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            lastFrameMs = nowMs

            val nx = latestX.takeIf { it.isFinite() }
            val ny = latestY.takeIf { it.isFinite() }
            val active = engine.step(nowMs, nx, ny, config, density)
            invalidate()

            if (active) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                // Conserve CPU/battery while mouse is stationary and all particles have faded.
                sleeping = true
            }
        }

        override fun onDraw(canvas: Canvas) {
            engine.draw(canvas, SystemClock.uptimeMillis(), config, density)
        }
    }
}
