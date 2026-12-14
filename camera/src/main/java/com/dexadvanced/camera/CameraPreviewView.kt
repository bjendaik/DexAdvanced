package com.dexadvanced.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout

/**
 * Direct GPU-backed TextureView wrapper for Camera2 output.
 * Never steals keyboard/mouse focus and applies rotation/flip/aspect-fit transforms via Matrix without Bitmap copies.
 */
@SuppressLint("ViewConstructor")
class CameraPreviewView(
    context: Context,
    private val onSurfaceAvailable: (SurfaceTexture, Surface) -> Unit,
    private val onSurfaceSizeChanged: (SurfaceTexture) -> Unit,
    private val onFrameRendered: () -> Unit,
    private val onSurfaceDestroyed: () -> Unit,
    private val onHostDisplayChanged: (Int, Int) -> Unit,
) : FrameLayout(context), TextureView.SurfaceTextureListener {

    private val textureView = TextureView(context)
    private val transformMatrix = Matrix()
    private var previewSurface: Surface? = null
    private var bufferWidth = 1280
    private var bufferHeight = 720
    private var totalRotationDegrees = 0
    private var flipHorizontal = false
    private var flipVertical = false

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        textureView.isFocusable = false
        textureView.isFocusableInTouchMode = false
        textureView.surfaceTextureListener = this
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
    ) {
        if (streamWidth > 0 && streamHeight > 0) {
            this.bufferWidth = streamWidth
            this.bufferHeight = streamHeight
        }
        this.totalRotationDegrees = CameraGeometry.normalizeRotation(totalRotationDegrees)
        this.flipHorizontal = flipHorizontal
        this.flipVertical = flipVertical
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
            )
        ) {
            textureView.setTransform(transformMatrix)
        }
    }

    fun currentSurfaceTexture(): SurfaceTexture? =
        textureView.surfaceTexture?.takeIf { textureView.isAvailable }

    fun currentSurface(): Surface? = previewSurface?.takeIf { it.isValid }

    fun releaseResources() {
        textureView.surfaceTextureListener = null
        previewSurface?.release()
        previewSurface = null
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
        previewSurface?.release()
        val surface = Surface(surfaceTexture)
        previewSurface = surface
        applyTransformNow()
        onSurfaceAvailable(surfaceTexture, surface)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        applyTransformNow()
        onSurfaceSizeChanged(surfaceTexture)
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        onFrameRendered()
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        onSurfaceDestroyed()
        previewSurface?.release()
        previewSurface = null
        return true
    }
}
