package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RenderNode
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import com.dexadvanced.shizuku.CorePlatform
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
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

    private val trail = ArrayDeque<TrailPoint>(48)
    private val particles = ArrayList<Particle>(104)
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

    val activeParticleCount: Int get() = particles.size + trail.size

    fun reset() {
        trail.clear()
        particles.clear()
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
            return false
        }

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
 * Low Latency Contextual Cursor & Motion Effect Overlay Engine (DEV.3).
 *
 * Key low-latency improvements over DEV.2:
 * 1. Explicitly enables `WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED` on the overlay window
 *    (eliminating 2560x1440 software SkCanvas CPU blits).
 * 2. Dedicated high-priority input sampling thread (`Process.THREAD_PRIORITY_URGENT_DISPLAY`) using
 *    `LockSupport.parkNanos` with at most ONE in-flight Binder request, latest-sample-wins atomic slot,
 *    zero stale queues, and adaptive RTT backoff + low-lag idle tiers (30 Hz warm / 15 Hz deep).
 * 3. Reads freshest atomic sample RIGHT at render time with ZERO smoothing, ZERO lerp, ZERO easing.
 * 4. Separates cursor head rendering (always full VSync priority, pre-decoded Bitmap/ANI cache) from
 *    motion effects (`RenderNode` / independent FPS cap + overload frame skip).
 * 5. Supports both `HARDWARE_VIEW` (default, RenderNode) and `HARDWARE_SURFACE_VIEW` (off-UI-thread
 *    `lockHardwareCanvas()`).
 * 6. Actively renews the Shizuku lease ONLY while samples and frames remain healthy; triggers immediate
 *    fail-safe callback if coordinate stream drops or rendering faults.
 */
object CursorFxEffectOverlay {
    const val FULL_OVERLAY_LEASE_MS = 4_000L
    private const val LEASE_RENEW_INTERVAL_MS = 1_000L
    private const val COORD_STALE_FAILSAFE_MS = 2_500L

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
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val metrics = CursorPerfMetrics()
    private val latestSample = AtomicReference<CursorFxClient.CursorFrameSample?>(null)
    private val renderCacheRef = AtomicReference<CursorRenderCache?>(null)

    @Volatile private var attachedDisplayId: Int = -1
    @Volatile private var attachedWindowManager: WindowManager? = null
    @Volatile private var attachedRootView: View? = null
    @Volatile private var activeRenderer: RendererHandle? = null
    @Volatile private var samplerThread: Thread? = null
    @Volatile private var samplingActive = AtomicBoolean(false)

    @Volatile private var fullCursorEnabled: Boolean = false
    @Volatile private var activeLeaseSessionId: String? = null
    @Volatile private var currentEffectConfig: MotionEffectConfig = MotionEffectConfig()
    @Volatile private var currentCoordSpace: CursorCoordinateMapper.CoordinateSpace = CursorCoordinateMapper.CoordinateSpace.LOGICAL
    @Volatile private var currentRenderBackend: RenderBackend = RenderBackend.HARDWARE_VIEW
    @Volatile private var currentSamplingTargetHz: Int = 0
    @Volatile private var currentGeometry: CursorCoordinateMapper.DisplayGeometry? = null
    @Volatile private var watchdogStatusText: String = "idle"
    @Volatile private var lastRenderFrameElapsedMs: Long = 0L
    @Volatile private var lastValidSampleElapsedMs: Long = 0L
    @Volatile private var firstFrameReadyDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var healthFailureCallback: ((String) -> Unit)? = null

    private interface RendererHandle {
        fun startLoop()
        fun stopLoop()
        fun wakeIfIdle()
        fun updateConfig(effect: MotionEffectConfig, fullCursor: Boolean)
        fun updateGeometry(geometry: CursorCoordinateMapper.DisplayGeometry)
    }

    fun isRunning(): Boolean = attachedRootView != null && attachedDisplayId > 0

    fun isFullCursorOverlayActive(): Boolean = isRunning() && fullCursorEnabled

    fun telemetry(): OverlayTelemetry {
        val g = currentGeometry
        val s = latestSample.get()
        val rawType = s?.pointerType ?: CursorRoleRegistry.TYPE_ARROW
        val overrides = renderCacheRef.get()?.oemRoleOverrides ?: emptyMap()
        val resolvedText = when (val r = CursorRoleRegistry.resolve(rawType, overrides)) {
            is CursorRoleRegistry.RoleResolution.Hidden -> "Hidden (${r.reason})"
            is CursorRoleRegistry.RoleResolution.Mapped -> "${r.role.enLabel} [${r.source}]"
        }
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

    fun bindLeaseSession(sessionId: String?, statusNote: String) {
        activeLeaseSessionId = sessionId
        watchdogStatusText = statusNote
    }

    /**
     * Starts the overlay in Full Cursor Overlay Mode and awaits BOTH a valid cursor coordinate
     * AND the first rendered frame BEFORE returning true (required before `forceHideCursor(true)`!).
     */
    suspend fun startFullOverlayAndAwaitReady(
        context: Context,
        dexDisplayId: Int,
        profile: CursorProfile,
        settings: CursorFxSettings,
        onHealthFailure: (String) -> Unit,
    ): Boolean {
        val app = context.applicationContext ?: context
        if (dexDisplayId <= 0 || !Settings.canDrawOverlays(app) || ShizukuAccess.status() != ShizukuStatus.READY) {
            return false
        }
        if (!CursorFxClient.ensureConnected(app)) return false

        val cache = CursorRenderCache.build(app, profile)
        updateRenderCache(cache)

        val ready = CompletableDeferred<Boolean>()
        firstFrameReadyDeferred = ready
        healthFailureCallback = onHealthFailure
        watchdogStatusText = "awaiting_first_sample"

        startInternal(
            app = app,
            dexDisplayId = dexDisplayId,
            effectConfig = profile.effect,
            fullCursor = true,
            coordSpace = settings.coordinateSpace,
            backend = settings.renderBackend,
            samplingTargetHz = settings.samplingTargetHz,
        )

        val ok = withTimeoutOrNull(3_000L) { ready.await() } == true
        firstFrameReadyDeferred = null
        if (!ok) {
            stop()
            watchdogStatusText = "startup_timeout_no_sample"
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
    ) {
        val app = context.applicationContext ?: context
        currentEffectConfig = effectConfig.clamped()
        currentCoordSpace = coordSpace
        currentSamplingTargetHz = samplingTargetHz

        if (fullCursorEnabled && isRunning()) {
            if (attachedDisplayId == dexDisplayId && currentRenderBackend == backend) {
                activeRenderer?.updateConfig(currentEffectConfig, fullCursor = true)
                return
            }
            // Display or backend changed in Full Overlay Mode -> controller handles safe restart/restore.
            return
        }

        val shouldRunEffects = activeEnabled &&
            currentEffectConfig.enabled &&
            currentEffectConfig.type != MotionEffectType.NONE &&
            dexDisplayId > 0 &&
            ShizukuAccess.status() == ShizukuStatus.READY &&
            Settings.canDrawOverlays(app)

        if (!shouldRunEffects) {
            stop()
            return
        }

        if (isRunning() && attachedDisplayId == dexDisplayId && currentRenderBackend == backend) {
            activeRenderer?.updateConfig(currentEffectConfig, fullCursor = false)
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
        )
    }

    fun stop() {
        samplingActive.set(false)
        samplerThread?.let { t ->
            t.interrupt()
            LockSupport.unpark(t)
        }
        samplerThread = null
        activeLeaseSessionId = null
        fullCursorEnabled = false
        healthFailureCallback = null
        firstFrameReadyDeferred?.complete(false)
        firstFrameReadyDeferred = null
        latestSample.set(null)

        val view = attachedRootView
        val wm = attachedWindowManager
        val renderer = activeRenderer
        attachedRootView = null
        attachedWindowManager = null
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

    private fun startInternal(
        app: Context,
        dexDisplayId: Int,
        effectConfig: MotionEffectConfig,
        fullCursor: Boolean,
        coordSpace: CursorCoordinateMapper.CoordinateSpace,
        backend: RenderBackend,
        samplingTargetHz: Int,
    ) {
        val dm = app.getSystemService(DisplayManager::class.java) ?: return
        val display = dm.getDisplay(dexDisplayId) ?: return
        val overlayCtx = runCatching { CorePlatform.overlayContext(app, display) }.getOrNull() ?: return
        val wm = overlayCtx.getSystemService(WindowManager::class.java) ?: return

        val dmMetrics = overlayCtx.resources.displayMetrics
        val mode = display.mode
        val geom = CursorCoordinateMapper.DisplayGeometry(
            displayId = dexDisplayId,
            logicalWidth = dmMetrics.widthPixels.coerceAtLeast(1),
            logicalHeight = dmMetrics.heightPixels.coerceAtLeast(1),
            physicalWidth = (mode?.physicalWidth ?: dmMetrics.widthPixels).coerceAtLeast(1),
            physicalHeight = (mode?.physicalHeight ?: dmMetrics.heightPixels).coerceAtLeast(1),
            rotation = display.rotation,
            densityDpi = dmMetrics.densityDpi,
            refreshRateHz = (mode?.refreshRate ?: display.refreshRate).coerceIn(30f, 240f),
        )

        currentGeometry = geom
        currentEffectConfig = effectConfig.clamped()
        currentCoordSpace = coordSpace
        currentRenderBackend = backend
        currentSamplingTargetHz = samplingTargetHz
        fullCursorEnabled = fullCursor
        metrics.reset(SystemClock.elapsedRealtimeNanos())
        lastRenderFrameElapsedMs = SystemClock.elapsedRealtime()
        lastValidSampleElapsedMs = SystemClock.elapsedRealtime()

        // CRITICAL LOW-LATENCY FIX: Explicitly request FLAG_HARDWARE_ACCELERATED on WindowManager overlay!
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "DexAdvancedCursorFx"
        }

        val rootView: View
        val renderer: RendererHandle
        if (backend == RenderBackend.HARDWARE_SURFACE_VIEW) {
            val sv = HardwareSurfaceCursorView(overlayCtx, geom, currentEffectConfig, fullCursor)
            rootView = sv
            renderer = sv
        } else {
            val hv = HardwareNodeCursorView(overlayCtx, geom, currentEffectConfig, fullCursor)
            rootView = hv
            renderer = hv
        }

        attachedDisplayId = dexDisplayId
        attachedWindowManager = wm
        attachedRootView = rootView
        activeRenderer = renderer

        mainHandler.post {
            if (attachedRootView !== rootView) return@post
            val added = runCatching {
                wm.addView(rootView, params)
                renderer.startLoop()
            }.isSuccess
            if (!added) {
                firstFrameReadyDeferred?.complete(false)
                stop()
            }
        }

        startDedicatedSamplerThread(dexDisplayId, renderer)
    }

    private fun startDedicatedSamplerThread(dexDisplayId: Int, renderer: RendererHandle) {
        samplingActive.set(true)
        val thread = Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                var prevX = Float.NaN
                var prevY = Float.NaN
                var prevType = Int.MIN_VALUE
                var lastMoveMs = SystemClock.elapsedRealtime()
                var lastRenewMs = SystemClock.elapsedRealtime()
                var consecutiveNullSamples = 0

                while (samplingActive.get() && attachedDisplayId == dexDisplayId) {
                    val usePhysical = currentCoordSpace == CursorCoordinateMapper.CoordinateSpace.PHYSICAL
                    val sample = CursorFxClient.readCursorFrameBlocking(dexDisplayId, usePhysical)
                    val nowMs = SystemClock.elapsedRealtime()
                    val nowNs = SystemClock.elapsedRealtimeNanos()

                    if (sample != null) {
                        metrics.recordSample(sample.binderRttNs, nowNs)
                        if (sample.validPos) {
                            consecutiveNullSamples = 0
                            lastValidSampleElapsedMs = nowMs
                            val moved = !prevX.isFinite() ||
                                hypot(sample.x - prevX, sample.y - prevY) > 0.25f ||
                                sample.pointerType != prevType
                            latestSample.set(sample)
                            if (moved) {
                                prevX = sample.x
                                prevY = sample.y
                                prevType = sample.pointerType
                                lastMoveMs = nowMs
                                renderer.wakeIfIdle()
                            }
                        } else {
                            consecutiveNullSamples++
                        }
                    } else {
                        consecutiveNullSamples++
                    }

                    // Lease renewal & health supervision for Full Cursor Overlay Mode.
                    val sid = activeLeaseSessionId
                    if (fullCursorEnabled && sid != null) {
                        val sampleStale = (nowMs - lastValidSampleElapsedMs) > COORD_STALE_FAILSAFE_MS
                        val renderStale = (nowMs - lastRenderFrameElapsedMs) > COORD_STALE_FAILSAFE_MS
                        if (sampleStale || renderStale || consecutiveNullSamples >= 40) {
                            val why = when {
                                sampleStale -> "coordinate_stream_lost"
                                renderStale -> "render_loop_stalled"
                                else -> "binder_sampling_failed"
                            }
                            watchdogStatusText = "health_fault:$why"
                            healthFailureCallback?.invoke(why)
                            break
                        }
                        if (nowMs - lastRenewMs >= LEASE_RENEW_INTERVAL_MS) {
                            lastRenewMs = nowMs
                            val ok = CursorFxClient.renewFullOverlayLeaseDirect(sid, FULL_OVERLAY_LEASE_MS)
                            if (!ok) {
                                watchdogStatusText = "lease_rejected_or_expired"
                                healthFailureCallback?.invoke("lease_expired")
                                break
                            }
                            watchdogStatusText = "healthy(lease=4s)"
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

    /**
     * Primary hardware-accelerated View + RenderNode pipeline:
     * - Cursor head drawn directly from pre-decoded [CursorRenderCache] at full VSync rate
     *   using the freshest atomic sample read INSIDE `onDraw()` (zero smoothing, zero lerp).
     * - Motion effects isolated in their own [RenderNode] with independent FPS cap and automatic
     *   overload frame-skipping so effects NEVER slow down cursor head tracking.
     */
    private class HardwareNodeCursorView(
        context: Context,
        @Volatile private var geometry: CursorCoordinateMapper.DisplayGeometry,
        @Volatile private var effectConfig: MotionEffectConfig,
        @Volatile private var drawCursorHead: Boolean,
    ) : View(context), Choreographer.FrameCallback, RendererHandle {

        private val engine = MotionEffectEngine()
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private val cursorPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val effectsNode = RenderNode("CursorFxEffects")
        private val locBuf = IntArray(2)

        @Volatile private var running = false
        @Volatile private var sleeping = false
        private var lastVsyncNs = 0L
        private var lastEffectStepMs = 0L
        private var lastDrawnSampleNs = 0L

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

        override fun updateGeometry(geometry: CursorCoordinateMapper.DisplayGeometry) {
            this.geometry = geometry
            wakeIfIdle()
        }

        override fun startLoop() {
            if (running) return
            running = true
            sleeping = false
            lastVsyncNs = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }

        override fun stopLoop() {
            running = false
            sleeping = false
            Choreographer.getInstance().removeFrameCallback(this)
            engine.reset()
            effectsNode.discardDisplayList()
        }

        override fun wakeIfIdle() {
            if (!running) return
            if (sleeping) {
                sleeping = false
                post {
                    if (running) Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (width > 0 && height > 0) {
                getLocationOnScreen(locBuf)
                geometry = geometry.copy(
                    overlayOriginX = locBuf[0],
                    overlayOriginY = locBuf[1],
                    overlayWidth = width,
                    overlayHeight = height,
                )
                currentGeometry = geometry
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val vsyncPeriodNs = (1_000_000_000.0 / geometry.refreshRateHz.coerceIn(30f, 240f)).toLong()
            val dropped = lastVsyncNs > 0L && (frameTimeNanos - lastVsyncNs) > (vsyncPeriodNs * 16L / 10L)
            lastVsyncNs = frameTimeNanos

            val sample = latestSample.get()
            val nowMs = SystemClock.uptimeMillis()
            val hasNewSample = sample != null && sample.validPos && sample.sampleTimeNs != lastDrawnSampleNs

            // Check whether ANI cursor is actively animating so we keep VSync ticking cleanly.
            val activeAsset = if (drawCursorHead && sample != null) resolveAsset(sample.pointerType) else null
            val aniTicking = activeAsset?.isAnimated == true

            val eff = effectConfig
            val effMinIntervalMs = (1000L / minOf(eff.targetFps, eff.quality.fpsCap).coerceIn(15, 60)).coerceAtLeast(16L)
            var effectsActive = false
            var effectSkipped = false
            if (eff.enabled && eff.type != MotionEffectType.NONE) {
                if (dropped) {
                    // Prioritize cursor head: skip effect update when a VSync frame was missed.
                    effectSkipped = true
                    effectsActive = engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING
                } else if (nowMs - lastEffectStepMs >= effMinIntervalMs - 2L) {
                    lastEffectStepMs = nowMs
                    val mappedPos = sample?.takeIf { it.validPos }?.let {
                        CursorCoordinateMapper.mapToOverlay(it.x, it.y, currentCoordSpace, geometry)
                    }
                    effectsActive = engine.step(nowMs, mappedPos?.localX, mappedPos?.localY, eff, density)
                    recordEffectsRenderNode(nowMs, eff)
                } else {
                    effectsActive = engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING
                }
            }

            if (hasNewSample || effectsActive || aniTicking) {
                invalidate()
            }

            if (sample != null && sample.validPos) {
                lastRenderFrameElapsedMs = SystemClock.elapsedRealtime()
                val ageNs = (SystemClock.elapsedRealtimeNanos() - sample.sampleTimeNs).coerceAtLeast(0L)
                metrics.recordRenderFrame(ageNs, dropped, effectSkipped, engine.activeParticleCount, SystemClock.elapsedRealtimeNanos())
            }

            if (hasNewSample || effectsActive || aniTicking) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                sleeping = true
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
            // 1. Draw isolated effects RenderNode underneath cursor head.
            if (effectConfig.enabled && effectConfig.type != MotionEffectType.NONE && effectsNode.hasDisplayList() && canvas.isHardwareAccelerated) {
                canvas.drawRenderNode(effectsNode)
            } else if (effectConfig.enabled && effectConfig.type != MotionEffectType.NONE) {
                engine.draw(canvas, SystemClock.uptimeMillis(), effectConfig, density)
            }

            // 2. Draw cursor head using the ABSOLUTE LATEST atomic sample (zero smoothing/lerp).
            if (!drawCursorHead) return
            val sample = latestSample.get() ?: return
            if (!sample.validPos) return
            lastDrawnSampleNs = sample.sampleTimeNs

            val cache = renderCacheRef.get() ?: return
            val resolution = CursorRoleRegistry.resolve(sample.pointerType, cache.oemRoleOverrides)
            if (resolution is CursorRoleRegistry.RoleResolution.Hidden) {
                signalFirstFrameReady()
                return
            }
            val role = (resolution as CursorRoleRegistry.RoleResolution.Mapped).role
            val asset = cache.assetFor(role) ?: return
            val frame = asset.frameAt(SystemClock.uptimeMillis())
            if (frame.bitmap.isRecycled) return

            val mapped = CursorCoordinateMapper.mapToOverlay(
                rawX = sample.x,
                rawY = sample.y,
                space = currentCoordSpace,
                geometry = geometry,
                hotspotX = frame.hotspotX,
                hotspotY = frame.hotspotY,
            )
            canvas.drawBitmap(frame.bitmap, mapped.drawLeft, mapped.drawTop, cursorPaint)
            signalFirstFrameReady()
        }

        private fun resolveAsset(pointerType: Int): CursorRenderCache.CachedRoleAsset? {
            val cache = renderCacheRef.get() ?: return null
            val res = CursorRoleRegistry.resolve(pointerType, cache.oemRoleOverrides) as? CursorRoleRegistry.RoleResolution.Mapped ?: return null
            return cache.assetFor(res.role)
        }
    }

    /**
     * Experimental off-UI-thread Hardware SurfaceView pipeline (`lockHardwareCanvas()`):
     * isolates cursor rendering completely from Android main thread Compose UI work.
     */
    private class HardwareSurfaceCursorView(
        context: Context,
        @Volatile private var geometry: CursorCoordinateMapper.DisplayGeometry,
        @Volatile private var effectConfig: MotionEffectConfig,
        @Volatile private var drawCursorHead: Boolean,
    ) : SurfaceView(context), SurfaceHolder.Callback, RendererHandle {

        private val engine = MotionEffectEngine()
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private val cursorPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val locBuf = IntArray(2)

        private var renderThread: HandlerThread? = null
        private var renderHandler: Handler? = null
        @Volatile private var surfaceReady = false
        @Volatile private var running = false
        @Volatile private var sleeping = false
        private var lastVsyncNs = 0L
        private var lastEffectStepMs = 0L
        private var lastDrawnSampleNs = 0L

        private val frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                renderTick(frameTimeNanos)
            }
        }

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

        override fun updateGeometry(geometry: CursorCoordinateMapper.DisplayGeometry) {
            this.geometry = geometry
            wakeIfIdle()
        }

        override fun startLoop() {
            if (running) return
            running = true
            val ht = HandlerThread("cursorfx_hw_surface", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
            renderThread = ht
            renderHandler = Handler(ht.looper)
            wakeIfIdle()
        }

        override fun stopLoop() {
            running = false
            sleeping = false
            renderHandler?.post {
                runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
                engine.reset()
            }
            renderThread?.quitSafely()
            renderThread = null
            renderHandler = null
        }

        override fun wakeIfIdle() {
            if (!running || !surfaceReady) return
            if (sleeping || lastVsyncNs == 0L) {
                sleeping = false
                renderHandler?.post {
                    if (running && surfaceReady) {
                        Choreographer.getInstance().postFrameCallback(frameCallback)
                    }
                }
            }
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceReady = true
            getLocationOnScreen(locBuf)
            geometry = geometry.copy(
                overlayOriginX = locBuf[0],
                overlayOriginY = locBuf[1],
                overlayWidth = width.coerceAtLeast(1),
                overlayHeight = height.coerceAtLeast(1),
            )
            currentGeometry = geometry
            wakeIfIdle()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            getLocationOnScreen(locBuf)
            geometry = geometry.copy(
                overlayOriginX = locBuf[0],
                overlayOriginY = locBuf[1],
                overlayWidth = width.coerceAtLeast(1),
                overlayHeight = height.coerceAtLeast(1),
            )
            currentGeometry = geometry
            wakeIfIdle()
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
        }

        private fun renderTick(frameTimeNanos: Long) {
            if (!running || !surfaceReady) return
            val vsyncPeriodNs = (1_000_000_000.0 / geometry.refreshRateHz.coerceIn(30f, 240f)).toLong()
            val dropped = lastVsyncNs > 0L && (frameTimeNanos - lastVsyncNs) > (vsyncPeriodNs * 16L / 10L)
            lastVsyncNs = frameTimeNanos

            val sample = latestSample.get()
            val nowMs = SystemClock.uptimeMillis()
            val eff = effectConfig
            var effectsActive = false
            var effectSkipped = false
            if (eff.enabled && eff.type != MotionEffectType.NONE) {
                val effMinMs = (1000L / minOf(eff.targetFps, eff.quality.fpsCap).coerceIn(15, 60)).coerceAtLeast(16L)
                if (dropped) {
                    effectSkipped = true
                    effectsActive = engine.activeParticleCount > 0
                } else if (nowMs - lastEffectStepMs >= effMinMs - 2L) {
                    lastEffectStepMs = nowMs
                    val mapped = sample?.takeIf { it.validPos }?.let {
                        CursorCoordinateMapper.mapToOverlay(it.x, it.y, currentCoordSpace, geometry)
                    }
                    effectsActive = engine.step(nowMs, mapped?.localX, mapped?.localY, eff, density)
                } else {
                    effectsActive = engine.activeParticleCount > 0 || eff.type == MotionEffectType.NEON_GLOW || eff.type == MotionEffectType.HIGHLIGHT_RING
                }
            }

            val hasNewSample = sample != null && sample.validPos && sample.sampleTimeNs != lastDrawnSampleNs
            val cache = renderCacheRef.get()
            val roleRes = sample?.let { CursorRoleRegistry.resolve(it.pointerType, cache?.oemRoleOverrides ?: emptyMap()) }
            val asset = if (drawCursorHead && roleRes is CursorRoleRegistry.RoleResolution.Mapped) cache?.assetFor(roleRes.role) else null
            val aniTicking = asset?.isAnimated == true

            if (hasNewSample || effectsActive || aniTicking) {
                val canvas = runCatching { holder.lockHardwareCanvas() }.getOrNull()
                if (canvas != null) {
                    try {
                        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                        if (eff.enabled && eff.type != MotionEffectType.NONE) {
                            engine.draw(canvas, nowMs, eff, density)
                        }
                        if (drawCursorHead && sample != null && sample.validPos && asset != null) {
                            lastDrawnSampleNs = sample.sampleTimeNs
                            val frame = asset.frameAt(nowMs)
                            if (!frame.bitmap.isRecycled) {
                                val mapped = CursorCoordinateMapper.mapToOverlay(
                                    sample.x, sample.y, currentCoordSpace, geometry, frame.hotspotX, frame.hotspotY,
                                )
                                canvas.drawBitmap(frame.bitmap, mapped.drawLeft, mapped.drawTop, cursorPaint)
                            }
                            signalFirstFrameReady()
                        } else if (drawCursorHead && roleRes is CursorRoleRegistry.RoleResolution.Hidden && sample != null && sample.validPos) {
                            lastDrawnSampleNs = sample.sampleTimeNs
                            signalFirstFrameReady()
                        }
                    } finally {
                        runCatching { holder.unlockCanvasAndPost(canvas) }
                    }
                }
                if (sample != null && sample.validPos) {
                    lastRenderFrameElapsedMs = SystemClock.elapsedRealtime()
                    val ageNs = (SystemClock.elapsedRealtimeNanos() - sample.sampleTimeNs).coerceAtLeast(0L)
                    metrics.recordRenderFrame(ageNs, dropped, effectSkipped, engine.activeParticleCount, SystemClock.elapsedRealtimeNanos())
                }
                Choreographer.getInstance().postFrameCallback(frameCallback)
            } else {
                sleeping = true
            }
        }
    }

    private fun signalFirstFrameReady() {
        val d = firstFrameReadyDeferred
        if (d != null && !d.isCompleted) {
            d.complete(true)
        }
    }
}
