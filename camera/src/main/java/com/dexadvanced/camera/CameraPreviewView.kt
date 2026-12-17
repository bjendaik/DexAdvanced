package com.dexadvanced.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/**
 * Direct GPU-backed TextureView wrapper for camera output.
 * Never steals keyboard/mouse focus and applies rotation/flip/scale-mode transforms via Matrix without Bitmap copies.
 */
@SuppressLint("ViewConstructor")
class CameraPreviewView(
    context: Context,
    private val onSurfaceAvailable: (SurfaceTexture, Surface) -> Unit,
    private val onSurfaceSizeChanged: (SurfaceTexture) -> Unit,
    private val onFrameRendered: (SurfaceTexture) -> Unit,
    private val onSurfaceDestroyed: (SurfaceTexture) -> Unit,
    private val onHostDisplayChanged: (Int, Int) -> Unit,
) : FrameLayout(context), TextureView.SurfaceTextureListener {

    private var textureView = newTextureView()
    private val transformMatrix = Matrix()
    private var previewTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private val previewTarget = MutableStateFlow<Pair<SurfaceTexture, Surface>?>(null)
    private var recovery: Pair<SurfaceTexture, (SurfaceTexture, Surface) -> Unit>? = null
    private var bufferWidth = 1280
    private var bufferHeight = 720
    private var totalRotationDegrees = 0
    private var flipHorizontal = false
    private var flipVertical = false
    private var scaleMode = CameraScaleMode.FIT

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun newTextureView() = TextureView(context).apply {
        isFocusable = false
        isFocusableInTouchMode = false
        surfaceTextureListener = this@CameraPreviewView
    }

    /** A blocked native producer must never keep Camera2 attached to its old buffer queue. */
    fun replacePreviewTarget() {
        releaseResources()
        recreateTextureView()
    }

    /** Keep the consumer window, transforms and owner while abandoning a dead producer's queue. */
    internal fun replacePreviewTargetForRecovery(
        expected: SurfaceTexture,
        onReplacement: (SurfaceTexture, Surface) -> Unit,
    ): Boolean {
        if (previewTexture !== expected) return false
        recovery = expected to onReplacement
        textureView.surfaceTextureListener = null
        releasePreviewTarget(notifyDestroyed = false)
        recreateTextureView()
        return true
    }

    internal fun currentPreviewTarget() = previewTarget.value

    internal suspend fun awaitPreviewTarget() = previewTarget.filterNotNull().first()

    private fun recreateTextureView() {
        val old = textureView
        removeView(old)
        textureView = newTextureView()
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun currentHostDisplayId(): Int = display?.displayId ?: Display.DEFAULT_DISPLAY

    fun currentDisplayRotationDegrees(): Int =
        CameraGeometry.displayRotationDegrees(display?.rotation ?: Surface.ROTATION_0)

    fun updateTransform(
        streamWidth: Int,
        streamHeight: Int,
        totalRotationDegrees: Int,
        flipHorizontal: Boolean,
        flipVertical: Boolean,
        scaleMode: CameraScaleMode = this.scaleMode,
    ) {
        if (streamWidth > 0 && streamHeight > 0) {
            this.bufferWidth = streamWidth
            this.bufferHeight = streamHeight
        }
        this.totalRotationDegrees = CameraGeometry.normalizeRotation(totalRotationDegrees)
        this.flipHorizontal = flipHorizontal
        this.flipVertical = flipVertical
        this.scaleMode = scaleMode
        applyTransformNow()
    }

    fun applyTransformNow() {
        val vw = textureView.width
        val vh = textureView.height
        if (vw <= 0 || vh <= 0) return
        if (CameraGeometry.applyTextureTransform(
                matrix = transformMatrix,
                viewWidth = vw,
                viewHeight = vh,
                bufferWidth = bufferWidth,
                bufferHeight = bufferHeight,
                totalRotationDegrees = totalRotationDegrees,
                flipHorizontal = flipHorizontal,
                flipVertical = flipVertical,
                scaleMode = scaleMode,
            )
        ) {
            textureView.setTransform(transformMatrix)
        }
    }

    fun releaseResources() {
        textureView.surfaceTextureListener = null
        recovery?.first?.let(onSurfaceDestroyed)
        recovery = null
        releasePreviewTarget()
    }

    private fun releasePreviewTarget(notifyDestroyed: Boolean = true) {
        if (notifyDestroyed) previewTexture?.let(onSurfaceDestroyed)
        previewTexture = null
        previewSurface?.release()
        previewSurface = null
        previewTarget.value = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        onHostDisplayChanged(currentHostDisplayId(), currentDisplayRotationDegrees())
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        onHostDisplayChanged(currentHostDisplayId(), currentDisplayRotationDegrees())
        applyTransformNow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransformNow()
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        releasePreviewTarget()
        val surface = Surface(surfaceTexture)
        previewTexture = surfaceTexture
        previewSurface = surface
        applyTransformNow()
        val replacement = recovery?.second
        recovery = null
        if (replacement != null) replacement(surfaceTexture, surface)
        previewTarget.value = surfaceTexture to surface
        if (replacement == null) onSurfaceAvailable(surfaceTexture, surface)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        applyTransformNow()
        onSurfaceSizeChanged(surfaceTexture)
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        if (previewTexture === surfaceTexture) onFrameRendered(surfaceTexture)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        if (previewTexture === surfaceTexture) releasePreviewTarget()
        return true
    }
}
