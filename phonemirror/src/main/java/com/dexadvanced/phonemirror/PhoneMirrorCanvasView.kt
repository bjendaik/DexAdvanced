package com.dexadvanced.phonemirror

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout

/** Interactive mirror surface capturing mouse/touch, scroll, and hardware keyboard input. */
@SuppressLint("ViewConstructor")
class PhoneMirrorCanvasView(
    context: Context,
    private val onSurfaceAvailable: (SurfaceTexture, Surface) -> Unit,
    private val onSurfaceSizeChanged: (SurfaceTexture) -> Unit,
    private val onFrameRendered: () -> Unit,
    private val onSurfaceDestroyed: () -> Unit,
    private val onHostDisplayChanged: (Int) -> Unit,
    private val onTouchMapped: (Int, Float, Float) -> Unit,
    private val onScrollMapped: (Float, Float, Float, Float) -> Unit,
    private val onKeyForward: (KeyEvent) -> Unit,
    private val onNavAction: (Int) -> Unit,
    private val onFocusStateChanged: (Boolean) -> Unit,
) : FrameLayout(context), TextureView.SurfaceTextureListener {

    private val textureView = TextureView(context)
    private var mirrorSurface: Surface? = null
    private var phoneWidth = 1080
    private var phoneHeight = 2340
    private var cornerRadiusPx = 0f
    private var primaryTouchActive = false
    private var pendingSecondaryClick = false
    private var pendingTertiaryClick = false
    var handleGenericScroll: Boolean = true
    var inputEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                primaryTouchActive = false
                pendingSecondaryClick = false
                pendingTertiaryClick = false
            }
        }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        textureView.surfaceTextureListener = this
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** Clips both this canvas container and its hardware TextureView to [radiusPx] without recreating the Surface. */
    fun setCornerRadius(radiusPx: Float) {
        val clamped = radiusPx.coerceAtLeast(0f)
        if (cornerRadiusPx == clamped) return
        cornerRadiusPx = clamped
        if (clamped > 0f) {
            val provider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, clamped)
                }
            }
            outlineProvider = provider
            clipToOutline = true
            textureView.outlineProvider = provider
            textureView.clipToOutline = true
        } else {
            clipToOutline = false
            outlineProvider = ViewOutlineProvider.BACKGROUND
            textureView.clipToOutline = false
            textureView.outlineProvider = ViewOutlineProvider.BACKGROUND
        }
        invalidateOutline()
        textureView.invalidateOutline()
    }

    fun updatePhoneDimensions(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            phoneWidth = width
            phoneHeight = height
        }
    }

    fun currentHostDisplayId(): Int = display?.displayId ?: Display.DEFAULT_DISPLAY

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        onHostDisplayChanged(currentHostDisplayId())
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        onHostDisplayChanged(currentHostDisplayId())
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        onFocusStateChanged(gainFocus)
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        mirrorSurface?.release()
        val surface = Surface(surfaceTexture)
        mirrorSurface = surface
        onSurfaceAvailable(surfaceTexture, surface)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        onSurfaceSizeChanged(surfaceTexture)
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        onFrameRendered()
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        onSurfaceDestroyed()
        mirrorSurface?.release()
        mirrorSurface = null
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!inputEnabled) return false
        val point = MirrorGeometry.mapPointer(
            event.x,
            event.y,
            width,
            height,
            phoneWidth,
            phoneHeight,
        ) ?: return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val buttons = event.buttonState
                when {
                    (buttons and MotionEvent.BUTTON_SECONDARY) != 0 -> {
                        pendingSecondaryClick = true
                        primaryTouchActive = false
                    }
                    (buttons and MotionEvent.BUTTON_TERTIARY) != 0 -> {
                        pendingTertiaryClick = true
                        primaryTouchActive = false
                    }
                    else -> {
                        primaryTouchActive = true
                        onTouchMapped(MotionEvent.ACTION_DOWN, point.x, point.y)
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (primaryTouchActive) {
                    onTouchMapped(MotionEvent.ACTION_MOVE, point.x, point.y)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                when {
                    pendingSecondaryClick -> {
                        pendingSecondaryClick = false
                        onNavAction(PhoneNavAction.BACK)
                    }
                    pendingTertiaryClick -> {
                        pendingTertiaryClick = false
                        onNavAction(PhoneNavAction.HOME)
                    }
                    primaryTouchActive -> {
                        primaryTouchActive = false
                        onTouchMapped(MotionEvent.ACTION_UP, point.x, point.y)
                        if (!hasFocus()) post { requestFocus() }
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                pendingSecondaryClick = false
                pendingTertiaryClick = false
                if (primaryTouchActive) {
                    primaryTouchActive = false
                    onTouchMapped(MotionEvent.ACTION_CANCEL, point.x, point.y)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!inputEnabled) return super.onGenericMotionEvent(event)
        val point = MirrorGeometry.mapPointer(
            event.x,
            event.y,
            width,
            height,
            phoneWidth,
            phoneHeight,
        )
        when (event.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                if (handleGenericScroll && point != null) {
                    val hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                    val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    onScrollMapped(point.x, point.y, hScroll, vScroll)
                    return true
                }
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                if (!primaryTouchActive) {
                    when (event.actionButton) {
                        MotionEvent.BUTTON_SECONDARY -> {
                            pendingSecondaryClick = true
                            return true
                        }
                        MotionEvent.BUTTON_TERTIARY -> {
                            pendingTertiaryClick = true
                            return true
                        }
                    }
                }
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                when (event.actionButton) {
                    MotionEvent.BUTTON_SECONDARY -> if (pendingSecondaryClick) {
                        pendingSecondaryClick = false
                        onNavAction(PhoneNavAction.BACK)
                        return true
                    }
                    MotionEvent.BUTTON_TERTIARY -> if (pendingTertiaryClick) {
                        pendingTertiaryClick = false
                        onNavAction(PhoneNavAction.HOME)
                        return true
                    }
                }
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (inputEnabled && MirrorGeometry.shouldForwardKeyCode(event.keyCode)) {
            onKeyForward(event)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
