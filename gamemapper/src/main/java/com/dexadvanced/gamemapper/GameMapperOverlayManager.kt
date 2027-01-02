package com.dexadvanced.gamemapper

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.dexadvanced.notifications.HoverTooltips
import com.dexadvanced.shizuku.CorePlatform
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Manages both overlays on the target game display:
 * 1. Non-blocking Gameplay HUD Overlay (`FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`) showing mapped key badges.
 * 2. Live Interactive Mapping Editor directly over the live game window, absorbing all edit interactions
 *    so nothing leaks down to the game while editing.
 */
object GameMapperOverlayManager {

    private data class OverlayPalette(
        val dark: Boolean,
        val surface: Int,
        val surfaceVariant: Int,
        val border: Int,
        val primary: Int,
        val onPrimary: Int,
        val onSurface: Int,
        val onSurfaceMuted: Int,
        val danger: Int,
        val warning: Int,
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    // Gameplay HUD state
    private var hudWindowManager: WindowManager? = null
    private var hudView: HudOverlayView? = null
    private var hudDisplayId: Int = Display.INVALID_DISPLAY

    // Mapping Editor state
    private var editorWindowManager: WindowManager? = null
    private var editorRoot: FrameLayout? = null
    @Volatile private var editorOpen: Boolean = false

    fun isEditorOpen(): Boolean = editorOpen

    fun showOrUpdateHud(
        context: Context,
        displayId: Int,
        bounds: GameBounds?,
        controls: List<MappingControl>,
        visible: Boolean,
    ) {
        runOnMain {
            if (!visible || editorOpen || bounds == null || !bounds.isReliable || controls.isEmpty()) {
                hideHudInternal()
                return@runOnMain
            }
            if (!Settings.canDrawOverlays(context)) {
                hideHudInternal()
                return@runOnMain
            }
            val display = findDisplay(context, displayId) ?: run {
                hideHudInternal()
                return@runOnMain
            }
            val content = bounds.contentBounds
            val existing = hudView
            val existingWm = hudWindowManager
            if (existing != null && existingWm != null && hudDisplayId == displayId) {
                existing.updateData(controls, content.width, content.height)
                val lp = existing.layoutParams as? WindowManager.LayoutParams
                if (lp != null && (lp.x != content.left || lp.y != content.top || lp.width != content.width || lp.height != content.height)) {
                    lp.x = content.left
                    lp.y = content.top
                    lp.width = content.width
                    lp.height = content.height
                    runCatching { existingWm.updateViewLayout(existing, lp) }
                }
                return@runOnMain
            }

            hideHudInternal()
            runCatching {
                val overlayCtx = CorePlatform.overlayContext(context.applicationContext, display)
                val wm = overlayCtx.getSystemService(WindowManager::class.java) ?: return@runOnMain
                val view = HudOverlayView(overlayCtx).apply {
                    updateData(controls, content.width, content.height)
                }
                val lp = WindowManager.LayoutParams(
                    content.width,
                    content.height,
                    content.left,
                    content.top,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                wm.addView(view, lp)
                hudWindowManager = wm
                hudView = view
                hudDisplayId = displayId
            }
        }
    }

    fun hideHud() {
        runOnMain { hideHudInternal() }
    }

    fun openEditor(
        context: Context,
        displayId: Int,
        bounds: GameBounds,
        profile: GameProfile,
        onSave: (List<MappingControl>) -> Unit,
        onCancel: () -> Unit,
    ): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        val display = findDisplay(context, displayId) ?: return false
        runOnMain {
            closeEditorInternal()
            hideHudInternal()
            val overlayCtx = runCatching {
                CorePlatform.overlayContext(context.applicationContext, display)
            }.getOrNull() ?: return@runOnMain
            val wm = overlayCtx.getSystemService(WindowManager::class.java) ?: return@runOnMain
            val palette = resolvePalette(context)
            val content = bounds.contentBounds

            val session = EditorOverlaySession(
                resContext = context,
                overlayCtx = overlayCtx,
                palette = palette,
                profile = profile,
                widthPx = content.width,
                heightPx = content.height,
                onSave = { updated ->
                    closeEditorInternal()
                    onSave(updated)
                },
                onCancel = {
                    closeEditorInternal()
                    onCancel()
                },
            )
            val root = session.buildRootView()
            val lp = WindowManager.LayoutParams(
                content.width,
                content.height,
                content.left,
                content.top,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            }
            val added = runCatching { wm.addView(root, lp); true }.getOrDefault(false)
            if (added) {
                editorWindowManager = wm
                editorRoot = root
                editorOpen = true
                root.requestFocus()
            }
        }
        return true
    }

    fun closeEditor() {
        runOnMain { closeEditorInternal() }
    }

    fun teardownAll() {
        runOnMain {
            closeEditorInternal()
            hideHudInternal()
        }
    }

    private fun hideHudInternal() {
        val v = hudView
        val wm = hudWindowManager
        hudView = null
        hudWindowManager = null
        hudDisplayId = Display.INVALID_DISPLAY
        if (v != null && wm != null) {
            runCatching { wm.removeViewImmediate(v) }
        }
    }

    private fun closeEditorInternal() {
        val v = editorRoot
        val wm = editorWindowManager
        editorRoot = null
        editorWindowManager = null
        editorOpen = false
        if (v != null && wm != null) {
            runCatching { wm.removeViewImmediate(v) }
        }
    }

    private fun findDisplay(context: Context, displayId: Int): Display? {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return null
        return dm.getDisplay(displayId)
    }

    private fun resolvePalette(context: Context): OverlayPalette {
        val prefs = context.applicationContext.getSharedPreferences(HoverTooltips.PREFS_NAME, Context.MODE_PRIVATE)
        val theme = prefs.getString("theme", null)
        val dark = when (theme) {
            "DARK", "AMOLED" -> true
            "LIGHT" -> false
            else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
        return if (dark) {
            OverlayPalette(
                dark = true,
                surface = Color.parseColor("#EE1A1F29"),
                surfaceVariant = Color.parseColor("#FF252D3B"),
                border = Color.parseColor("#FF3B4454"),
                primary = Color.parseColor("#FF5CA4FF"),
                onPrimary = Color.parseColor("#FF0B1829"),
                onSurface = Color.parseColor("#FFF1F5F9"),
                onSurfaceMuted = Color.parseColor("#FF94A3B8"),
                danger = Color.parseColor("#FFF87171"),
                warning = Color.parseColor("#FFFBBF24"),
            )
        } else {
            OverlayPalette(
                dark = false,
                surface = Color.parseColor("#F2FFFFFF"),
                surfaceVariant = Color.parseColor("#FFF1F5F9"),
                border = Color.parseColor("#FFCBD5E1"),
                primary = Color.parseColor("#FF2563EB"),
                onPrimary = Color.WHITE,
                onSurface = Color.parseColor("#FF0F172A"),
                onSurfaceMuted = Color.parseColor("#FF475569"),
                danger = Color.parseColor("#FFDC2626"),
                warning = Color.parseColor("#FFD97706"),
            )
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    // ---- Non-blocking Gameplay HUD Canvas ----

    private class HudOverlayView(context: Context) : View(context) {
        private var controls: List<MappingControl> = emptyList()
        private var contentW: Int = 1
        private var contentH: Int = 1

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(92, 15, 23, 42)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(185, 241, 245, 249)
        }
        private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(150, 96, 165, 250)
            pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(6f)), 0f)
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 255, 255, 255)
            textSize = sp(12f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 226, 232, 240)
            textSize = sp(10.5f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        fun updateData(newControls: List<MappingControl>, w: Int, h: Int) {
            controls = newControls
            contentW = w.coerceAtLeast(1)
            contentH = h.coerceAtLeast(1)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.coerceAtLeast(contentW).toFloat()
            val h = height.coerceAtLeast(contentH).toFloat()
            val shortEdge = min(w, h)

            for (control in controls) {
                when (control) {
                    is MappingControl.Wasd -> drawWasd(canvas, control, w, h, shortEdge)
                    is MappingControl.TapHold -> drawTapHold(canvas, control, w, h, shortEdge)
                    is MappingControl.Look -> drawLook(canvas, control, w, h)
                    is MappingControl.Swipe -> drawSwipe(canvas, control, w, h)
                }
            }
        }

        private fun drawWasd(canvas: Canvas, c: MappingControl.Wasd, w: Float, h: Float, shortEdge: Float) {
            val cx = c.centerX * w
            val cy = c.centerY * h
            val r = (shortEdge * c.radiusNorm).coerceAtLeast(dp(26f))
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)
            val offset = r * 0.62f
            drawCenteredText(canvas, c.keyUp.label, cx, cy - offset, smallTextPaint)
            drawCenteredText(canvas, c.keyDown.label, cx, cy + offset, smallTextPaint)
            drawCenteredText(canvas, c.keyLeft.label, cx - offset, cy, smallTextPaint)
            drawCenteredText(canvas, c.keyRight.label, cx + offset, cy, smallTextPaint)
        }

        private fun drawTapHold(canvas: Canvas, c: MappingControl.TapHold, w: Float, h: Float, shortEdge: Float) {
            val cx = c.centerX * w
            val cy = c.centerY * h
            val r = (shortEdge * c.radiusNorm).coerceAtLeast(dp(18f))
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)
            drawCenteredText(canvas, c.binding.label, cx, cy, textPaint)
        }

        private fun drawLook(canvas: Canvas, c: MappingControl.Look, w: Float, h: Float) {
            val halfW = c.widthNorm * w * 0.5f
            val halfH = c.heightNorm * h * 0.5f
            val cx = c.centerX * w
            val cy = c.centerY * h
            val rect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            canvas.drawRoundRect(rect, dp(12f), dp(12f), dashPaint)
            canvas.drawCircle(cx, cy, dp(14f), fillPaint)
            canvas.drawCircle(cx, cy, dp(14f), strokePaint)
            drawCenteredText(canvas, "+", cx, cy, textPaint)
        }

        private fun drawSwipe(canvas: Canvas, c: MappingControl.Swipe, w: Float, h: Float) {
            val sx = c.startX * w
            val sy = c.startY * h
            val ex = c.endX * w
            val ey = c.endY * h
            canvas.drawLine(sx, sy, ex, ey, strokePaint)
            drawArrowHead(canvas, sx, sy, ex, ey, strokePaint, dp(10f))
            canvas.drawCircle(sx, sy, dp(16f), fillPaint)
            canvas.drawCircle(sx, sy, dp(16f), strokePaint)
            drawCenteredText(canvas, c.binding.label, sx, sy, smallTextPaint)
        }

        private fun dp(value: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

        private fun sp(value: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
    }

    // ---- Interactive Live Overlay Mapping Editor ----

    private class EditorOverlaySession(
        private val resContext: Context,
        private val overlayCtx: Context,
        private val palette: OverlayPalette,
        private val profile: GameProfile,
        private val widthPx: Int,
        private val heightPx: Int,
        private val onSave: (List<MappingControl>) -> Unit,
        private val onCancel: () -> Unit,
    ) {
        private val controls = profile.controls.toMutableList()
        private var selectedId: String? = null
        private var pendingAddType: ControlType? = null
        private var awaitingKeySlot: String? = null // "binding", "up", "down", "left", "right"

        private lateinit var rootFrame: FrameLayout
        private lateinit var canvasView: EditorCanvasView
        private lateinit var topToolbarHost: FrameLayout
        private lateinit var hintBanner: TextView
        private lateinit var btnEditControl: View
        private lateinit var btnRemoveControl: View
        private lateinit var addMenuHost: FrameLayout
        private lateinit var inspectorContainer: FrameLayout

        private var latestInsets = EditorLayoutGeometry.InsetsPx()
        private var currentToolbarMode: EditorLayoutGeometry.ToolbarLayoutMode? = null
        private var currentAddMenuMode: EditorLayoutGeometry.AddMenuLayoutMode? = null
        private var currentInspectorMaxHeightPx: Int = 0

        fun buildRootView(): FrameLayout {
            rootFrame = object : FrameLayout(overlayCtx) {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val slot = awaitingKeySlot
                        if (slot != null) {
                            val bound = InputBindings.byAndroidKeyCode(event.keyCode)
                            if (bound != null) {
                                applyRebind(slot, bound)
                                return true
                            }
                        } else if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                            onCancel()
                            return true
                        }
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                setBackgroundColor(Color.argb(42, 0, 0, 0))
            }

            // 1. Full-area interactive canvas directly over live game screen (coordinates untouched)
            canvasView = EditorCanvasView(overlayCtx)
            rootFrame.addView(
                canvasView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )

            // 2. Unified top floating toolbar host: Edit mappings | Add | Edit | Remove | Cancel | Save
            topToolbarHost = FrameLayout(overlayCtx)
            rootFrame.addView(
                topToolbarHost,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ),
            )

            // 3. Placement / capture mode hint banner (opens below unified top toolbar)
            hintBanner = TextView(overlayCtx).apply {
                setTextColor(palette.onPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = roundedBox(palette.primary, palette.primary, 10f)
                visibility = View.GONE
            }
            rootFrame.addView(
                hintBanner,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ),
            )

            // 4. Downward Add Control menu host (opens directly below top toolbar, never clipped)
            addMenuHost = FrameLayout(overlayCtx).apply { visibility = View.GONE }
            rootFrame.addView(
                addMenuHost,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ),
            )

            // 5. Floating Inspector Card (anchored below top toolbar, no obsolete bottom toolbar margin)
            inspectorContainer = FrameLayout(overlayCtx).apply { visibility = View.GONE }
            rootFrame.addView(
                inspectorContainer,
                FrameLayout.LayoutParams(
                    dp(320),
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ),
            )

            // Apply initial responsive layout before first draw
            applyResponsiveChromeLayout(widthPx, heightPx, measuredToolbarHeight = 0)

            // Track live system insets (status bar, cutout, DeX taskbar) without hardcoding heights
            rootFrame.setOnApplyWindowInsetsListener { v, windowInsets ->
                val sys = windowInsets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                val updated = EditorLayoutGeometry.InsetsPx(
                    left = sys.left,
                    top = sys.top,
                    right = sys.right,
                    bottom = sys.bottom,
                )
                if (updated != latestInsets) {
                    latestInsets = updated
                    applyResponsiveChromeLayout(
                        v.width.takeIf { it > 0 } ?: widthPx,
                        v.height.takeIf { it > 0 } ?: heightPx,
                        measuredToolbarHeight = topToolbarHost.height,
                    )
                }
                windowInsets
            }

            // Recompute chrome placement dynamically on window resize or toolbar height change
            rootFrame.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width > 0 && v.height > 0) {
                    applyResponsiveChromeLayout(v.width, v.height, measuredToolbarHeight = topToolbarHost.height)
                }
            }
            topToolbarHost.addOnLayoutChangeListener { bar, _, _, _, _, _, _, _, _ ->
                if (bar.height > 0) {
                    val vw = rootFrame.width.takeIf { it > 0 } ?: widthPx
                    val vh = rootFrame.height.takeIf { it > 0 } ?: heightPx
                    applyResponsiveChromeLayout(vw, vh, measuredToolbarHeight = bar.height)
                }
            }

            refreshToolbarState()
            return rootFrame
        }

        private fun applyResponsiveChromeLayout(
            viewportW: Int,
            viewportH: Int,
            measuredToolbarHeight: Int,
        ) {
            val spec = EditorLayoutGeometry.computeChromeSpec(
                viewportWidthPx = viewportW,
                viewportHeightPx = viewportH,
                density = overlayCtx.resources.displayMetrics.density,
                insets = latestInsets,
                measuredToolbarHeightPx = measuredToolbarHeight,
            )

            // Rebuild toolbar structure only when switching between single-row and two-row mode
            if (currentToolbarMode != spec.toolbarMode) {
                currentToolbarMode = spec.toolbarMode
                topToolbarHost.removeAllViews()
                topToolbarHost.addView(buildTopToolbar(spec.toolbarMode))
                refreshToolbarState()
            }

            // Rebuild Add Control menu only when switching between 1-row and 2x2 narrow layout
            if (currentAddMenuMode != spec.addMenuMode) {
                currentAddMenuMode = spec.addMenuMode
                addMenuHost.removeAllViews()
                addMenuHost.addView(buildAddControlMenu(spec.addMenuMode))
            }

            // Position unified top toolbar within safe top and horizontal margins
            (topToolbarHost.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val targetWidth = if (spec.toolbarMode == EditorLayoutGeometry.ToolbarLayoutMode.TWO_ROW) {
                    spec.toolbarMaxWidthPx
                } else {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                }
                val changed = lp.width != targetWidth ||
                    lp.topMargin != spec.safeTopPx ||
                    lp.marginStart != spec.safeLeftPx ||
                    lp.marginEnd != spec.safeRightPx
                if (changed) {
                    lp.width = targetWidth
                    lp.topMargin = spec.safeTopPx
                    lp.marginStart = spec.safeLeftPx
                    lp.marginEnd = spec.safeRightPx
                    topToolbarHost.layoutParams = lp
                }
            }

            // Position Add Control menu downward directly below the top toolbar, clamped inside viewport
            (addMenuHost.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val targetWidth = if (spec.addMenuMode == EditorLayoutGeometry.AddMenuLayoutMode.TWO_BY_TWO) {
                    spec.addMenuMaxWidthPx
                } else {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                }
                val changed = lp.width != targetWidth ||
                    lp.topMargin != spec.addMenuTopPx ||
                    lp.marginStart != spec.safeLeftPx ||
                    lp.marginEnd != spec.safeRightPx ||
                    lp.bottomMargin != spec.safeBottomPx
                if (changed) {
                    lp.width = targetWidth
                    lp.topMargin = spec.addMenuTopPx
                    lp.marginStart = spec.safeLeftPx
                    lp.marginEnd = spec.safeRightPx
                    lp.bottomMargin = spec.safeBottomPx
                    addMenuHost.layoutParams = lp
                }
            }

            // Position hint banner below top toolbar without horizontal clipping
            (hintBanner.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val changed = lp.topMargin != spec.hintBannerTopPx ||
                    lp.marginStart != spec.safeLeftPx ||
                    lp.marginEnd != spec.safeRightPx
                if (changed) {
                    lp.topMargin = spec.hintBannerTopPx
                    lp.marginStart = spec.safeLeftPx
                    lp.marginEnd = spec.safeRightPx
                    hintBanner.layoutParams = lp
                }
            }

            // Position Inspector card strictly below top toolbar with no obsolete bottom toolbar margin
            val inspectorHeightChanged = currentInspectorMaxHeightPx != spec.inspectorMaxHeightPx
            currentInspectorMaxHeightPx = spec.inspectorMaxHeightPx
            (inspectorContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val changed = lp.width != spec.inspectorWidthPx ||
                    lp.topMargin != spec.inspectorTopPx ||
                    lp.marginEnd != spec.safeRightPx ||
                    lp.marginStart != spec.safeLeftPx ||
                    lp.bottomMargin != spec.safeBottomPx
                if (changed) {
                    lp.width = spec.inspectorWidthPx
                    lp.topMargin = spec.inspectorTopPx
                    lp.marginStart = spec.safeLeftPx
                    lp.marginEnd = spec.safeRightPx
                    lp.bottomMargin = spec.safeBottomPx
                    inspectorContainer.layoutParams = lp
                }
            }
            if (inspectorHeightChanged && inspectorContainer.visibility == View.VISIBLE) {
                rebuildInspector()
            }
        }

        private fun onAddControlClicked() {
            inspectorContainer.visibility = View.GONE
            awaitingKeySlot = null
            pendingAddType = null
            addMenuHost.visibility = if (addMenuHost.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            updateHintBanner()
        }

        private fun onEditControlClicked() {
            addMenuHost.visibility = View.GONE
            pendingAddType = null
            if (selectedId != null) {
                if (inspectorContainer.visibility == View.VISIBLE) {
                    inspectorContainer.visibility = View.GONE
                    awaitingKeySlot = null
                } else {
                    rebuildInspector()
                    inspectorContainer.visibility = View.VISIBLE
                }
                updateHintBanner()
            }
        }

        private fun onRemoveControlClicked() {
            val target = selectedId ?: return
            controls.removeAll { it.id == target }
            selectedId = null
            awaitingKeySlot = null
            inspectorContainer.visibility = View.GONE
            addMenuHost.visibility = View.GONE
            refreshToolbarState()
            canvasView.invalidate()
        }

        private fun buildTopToolbar(mode: EditorLayoutGeometry.ToolbarLayoutMode): LinearLayout {
            val title = TextView(overlayCtx).apply {
                text = str(R.string.gm_edit_mappings)
                setTextColor(palette.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val addBtn = makeCompactActionButton(
                label = str(R.string.gm_editor_action_add),
                iconRes = R.drawable.ic_gm_add,
                filled = false,
                danger = false,
                tooltipText = str(R.string.gm_tip_editor_add),
                onClick = ::onAddControlClicked,
            )

            btnEditControl = makeCompactActionButton(
                label = str(R.string.gm_editor_action_edit),
                iconRes = R.drawable.ic_gm_edit,
                filled = false,
                danger = false,
                tooltipText = str(R.string.gm_tip_editor_edit),
                onClick = ::onEditControlClicked,
            )

            btnRemoveControl = makeCompactActionButton(
                label = str(R.string.gm_editor_action_remove),
                iconRes = R.drawable.ic_gm_delete,
                filled = false,
                danger = true,
                tooltipText = str(R.string.gm_tip_editor_remove),
                onClick = ::onRemoveControlClicked,
            )

            val cancelBtn = makeCompactActionButton(
                label = str(R.string.gm_cancel),
                iconRes = R.drawable.ic_gm_close,
                filled = false,
                danger = false,
                tooltipText = str(R.string.gm_tip_editor_cancel),
            ) { onCancel() }

            val saveBtn = makeCompactActionButton(
                label = str(R.string.gm_save),
                iconRes = R.drawable.ic_gm_save,
                filled = true,
                danger = false,
                tooltipText = str(R.string.gm_tip_editor_save),
            ) { onSave(controls.toList()) }

            if (mode == EditorLayoutGeometry.ToolbarLayoutMode.SINGLE_ROW) {
                return LinearLayout(overlayCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = roundedBox(palette.surface, palette.border, 12f)
                    elevation = dp(6).toFloat()

                    addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(10)
                    })
                    addView(makeVerticalDivider(), LinearLayout.LayoutParams(dp(1), dp(20)).apply {
                        marginEnd = dp(10)
                    })
                    addView(addBtn, wrapMargins(endDp = 6))
                    addView(btnEditControl, wrapMargins(endDp = 6))
                    addView(btnRemoveControl, wrapMargins(endDp = 10))
                    addView(makeVerticalDivider(), LinearLayout.LayoutParams(dp(1), dp(20)).apply {
                        marginEnd = dp(10)
                    })
                    addView(cancelBtn, wrapMargins(endDp = 6))
                    addView(saveBtn)
                }
            }

            // Narrow window: unified top card adapted into two balanced rows (no clipping/overflow)
            return LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundedBox(palette.surface, palette.border, 12f)
                elevation = dp(6).toFloat()

                val row1 = LinearLayout(overlayCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    })
                    addView(cancelBtn, wrapMargins(endDp = 6))
                    addView(saveBtn)
                }
                addView(row1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                val row2 = LinearLayout(overlayCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(addBtn, weightedMargins(endDp = 6))
                    addView(btnEditControl, weightedMargins(endDp = 6))
                    addView(btnRemoveControl, weightedMargins(endDp = 0))
                }
                addView(
                    row2,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(7)
                    },
                )
            }
        }

        private fun buildAddControlMenu(mode: EditorLayoutGeometry.AddMenuLayoutMode): LinearLayout {
            val items = listOf(
                ControlType.WASD to R.string.gm_type_wasd,
                ControlType.TAP_HOLD to R.string.gm_type_tap_hold,
                ControlType.LOOK to R.string.gm_type_look,
                ControlType.SWIPE to R.string.gm_type_swipe,
            )

            fun makeOptionButton(type: ControlType, labelRes: Int): TextView = makeToolbarButton(
                label = str(labelRes),
                filled = false,
                danger = false,
                tooltipText = str(labelRes),
            ) {
                pendingAddType = type
                addMenuHost.visibility = View.GONE
                inspectorContainer.visibility = View.GONE
                updateHintBanner()
            }.apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            if (mode == EditorLayoutGeometry.AddMenuLayoutMode.SINGLE_ROW) {
                return LinearLayout(overlayCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = roundedBox(palette.surface, palette.border, 12f)
                    elevation = dp(8).toFloat()

                    items.forEachIndexed { idx, (type, labelRes) ->
                        addView(
                            makeOptionButton(type, labelRes),
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                if (idx > 0) marginStart = dp(6)
                            },
                        )
                    }
                }
            }

            // Narrow windows: compact 2x2 grid so Add Control menu stays inside screen bounds
            return LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundedBox(palette.surface, palette.border, 12f)
                elevation = dp(8).toFloat()

                val topRow = LinearLayout(overlayCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(makeOptionButton(items[0].first, items[0].second), weightedMargins(endDp = 6))
                    addView(makeOptionButton(items[1].first, items[1].second), weightedMargins(endDp = 0))
                }
                val bottomRow = LinearLayout(overlayCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(makeOptionButton(items[2].first, items[2].second), weightedMargins(endDp = 6))
                    addView(makeOptionButton(items[3].first, items[3].second), weightedMargins(endDp = 0))
                }
                addView(topRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(
                    bottomRow,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    },
                )
            }
        }

        private fun rebuildInspector() {
            inspectorContainer.removeAllViews()
            val sel = controls.firstOrNull { it.id == selectedId } ?: run {
                inspectorContainer.visibility = View.GONE
                return
            }

            val card = LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = roundedBox(palette.surface, palette.border, 12f)
                elevation = dp(8).toFloat()
            }

            // Header row
            val header = LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(overlayCtx).apply {
                text = when (sel) {
                    is MappingControl.Wasd -> str(R.string.gm_type_wasd)
                    is MappingControl.TapHold -> str(R.string.gm_type_tap_hold)
                    is MappingControl.Look -> str(R.string.gm_type_look)
                    is MappingControl.Swipe -> str(R.string.gm_type_swipe)
                }
                setTextColor(palette.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val closeBtn = makeToolbarButton("×", filled = false, danger = false, tooltipText = str(R.string.gm_close)) {
                inspectorContainer.visibility = View.GONE
                awaitingKeySlot = null
                updateHintBanner()
            }
            header.addView(closeBtn)
            card.addView(header)

            // Conflict warning if any bound input matches profile shortcuts
            val conflictBinding = sel.boundInputs().firstOrNull { ShortcutValidator.conflictsWithShortcuts(it, profile) }
            if (conflictBinding != null) {
                val warn = TextView(overlayCtx).apply {
                    text = str(R.string.gm_shortcut_conflict_inline, conflictBinding.label)
                    setTextColor(palette.warning)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(0, dp(6), 0, dp(4))
                }
                card.addView(warn)
            }

            when (sel) {
                is MappingControl.Wasd -> {
                    addKeyRow(card, str(R.string.gm_wasd_up), sel.keyUp.label, "up")
                    addKeyRow(card, str(R.string.gm_wasd_down), sel.keyDown.label, "down")
                    addKeyRow(card, str(R.string.gm_wasd_left), sel.keyLeft.label, "left")
                    addKeyRow(card, str(R.string.gm_wasd_right), sel.keyRight.label, "right")
                    addSliderRow(
                        parent = card,
                        label = str(R.string.gm_editor_radius),
                        valueText = "${(sel.radiusNorm * 100f).roundToInt()}%",
                        min = 5,
                        max = 24,
                        current = (sel.radiusNorm * 100f).roundToInt().coerceIn(5, 24),
                    ) { v ->
                        updateSelected { (it as MappingControl.Wasd).copy(radiusNorm = v / 100f) }
                    }
                }
                is MappingControl.TapHold -> {
                    addKeyRow(card, str(R.string.gm_editor_bind_key), sel.binding.label, "binding")
                    addQuickPickBindings(card, "binding")
                    addSliderRow(
                        parent = card,
                        label = str(R.string.gm_editor_size),
                        valueText = "${(sel.radiusNorm * 100f).roundToInt()}%",
                        min = 3,
                        max = 14,
                        current = (sel.radiusNorm * 100f).roundToInt().coerceIn(3, 14),
                    ) { v ->
                        updateSelected { (it as MappingControl.TapHold).copy(radiusNorm = v / 100f) }
                    }
                }
                is MappingControl.Look -> {
                    addSliderRow(
                        parent = card,
                        label = str(R.string.gm_editor_area_width),
                        valueText = "${(sel.widthNorm * 100f).roundToInt()}%",
                        min = 15,
                        max = 80,
                        current = (sel.widthNorm * 100f).roundToInt().coerceIn(15, 80),
                    ) { v ->
                        updateSelected { (it as MappingControl.Look).copy(widthNorm = v / 100f) }
                    }
                    addSliderRow(
                        parent = card,
                        label = str(R.string.gm_editor_area_height),
                        valueText = "${(sel.heightNorm * 100f).roundToInt()}%",
                        min = 15,
                        max = 80,
                        current = (sel.heightNorm * 100f).roundToInt().coerceIn(15, 80),
                    ) { v ->
                        updateSelected { (it as MappingControl.Look).copy(heightNorm = v / 100f) }
                    }
                    addSliderRow(
                        parent = card,
                        label = str(R.string.gm_editor_look_scale),
                        valueText = String.format(Locale.US, "%.1f×", sel.sensitivityMultiplier),
                        min = 5,
                        max = 25,
                        current = (sel.sensitivityMultiplier * 10f).roundToInt().coerceIn(5, 25),
                    ) { v ->
                        updateSelected { (it as MappingControl.Look).copy(sensitivityMultiplier = v / 10f) }
                    }
                }
                is MappingControl.Swipe -> {
                    addKeyRow(card, str(R.string.gm_editor_bind_key), sel.binding.label, "binding")
                    addQuickPickBindings(card, "binding")
                    addSwipeDirectionPresets(card, sel)
                    addSliderRow(
                        parent = card,
                        label = str(R.string.gm_editor_swipe_duration),
                        valueText = "${sel.durationMs} ms",
                        min = 6,
                        max = 100,
                        current = (sel.durationMs / 10).coerceIn(6, 100),
                    ) { v ->
                        updateSelected { (it as MappingControl.Swipe).copy(durationMs = v * 10) }
                    }
                }
            }

            val maxH = currentInspectorMaxHeightPx
            val scroll = object : ScrollView(overlayCtx) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val constrainedHeight = if (maxH > 0) {
                        MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                    } else {
                        heightMeasureSpec
                    }
                    super.onMeasure(widthMeasureSpec, constrainedHeight)
                }
            }.apply {
                isVerticalScrollBarEnabled = true
                addView(card)
            }
            inspectorContainer.addView(scroll)
        }

        private fun addKeyRow(parent: LinearLayout, label: String, currentKey: String, slot: String) {
            val row = LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(4))
            }
            val tv = TextView(overlayCtx).apply {
                text = label
                setTextColor(palette.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val listening = awaitingKeySlot == slot
            val keyBtn = makeToolbarButton(
                label = if (listening) str(R.string.gm_press_key_prompt) else currentKey,
                filled = listening,
                danger = false,
                tooltipText = str(R.string.gm_tip_rebind_key),
            ) {
                awaitingKeySlot = if (awaitingKeySlot == slot) null else slot
                rootFrame.requestFocus()
                rebuildInspector()
                updateHintBanner()
            }
            // Also allow direct mouse button click capture (RMB/MMB/MB4/MB5) when awaitingKeySlot == slot.
            keyBtn.setOnGenericMotionListener { _, _ -> false }
            row.addView(keyBtn)
            parent.addView(row)
        }

        private fun addQuickPickBindings(parent: LinearLayout, slot: String) {
            val scroll = HorizontalScrollView(overlayCtx).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, dp(4), 0, dp(6))
            }
            val strip = LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (candidate in InputBindings.QUICK_PICK_CONTROLS) {
                val chip = TextView(overlayCtx).apply {
                    text = candidate.label
                    setTextColor(palette.onSurface)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    background = roundedBox(palette.surfaceVariant, palette.border, 8f)
                    setOnClickListener { applyRebind(slot, candidate) }
                }
                HoverTooltips.bind(chip, candidate.label)
                strip.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(5)
                })
            }
            scroll.addView(strip)
            parent.addView(scroll)
        }

        private fun addSwipeDirectionPresets(parent: LinearLayout, swipe: MappingControl.Swipe) {
            val label = TextView(overlayCtx).apply {
                text = str(R.string.gm_editor_swipe_direction)
                setTextColor(palette.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(8), 0, dp(4))
            }
            parent.addView(label)

            val row = LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val presets = listOf(
                "↑" to (0f to -0.18f),
                "↓" to (0f to 0.18f),
                "←" to (-0.18f to 0f),
                "→" to (0.18f to 0f),
            )
            presets.forEachIndexed { idx, (arrow, delta) ->
                val btn = makeToolbarButton(arrow, filled = false, danger = false, tooltipText = arrow) {
                    updateSelected { current ->
                        val s = current as MappingControl.Swipe
                        s.copy(
                            endX = GameMapperConstants.clampNorm(s.startX + delta.first),
                            endY = GameMapperConstants.clampNorm(s.startY + delta.second),
                        )
                    }
                }
                row.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                })
            }
            parent.addView(row)
        }

        private fun addSliderRow(
            parent: LinearLayout,
            label: String,
            valueText: String,
            min: Int,
            max: Int,
            current: Int,
            onChanged: (Int) -> Unit,
        ) {
            val header = LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, dp(2))
            }
            val tvLabel = TextView(overlayCtx).apply {
                text = label
                setTextColor(palette.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            val tvVal = TextView(overlayCtx).apply {
                text = valueText
                setTextColor(palette.primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            header.addView(tvLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(tvVal)
            parent.addView(header)

            val seek = SeekBar(overlayCtx).apply {
                this.max = (max - min).coerceAtLeast(1)
                progress = (current - min).coerceIn(0, this.max)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val actual = min + progress
                        onChanged(actual)
                        tvVal.text = when {
                            valueText.endsWith("ms") -> "${actual * 10} ms"
                            valueText.endsWith("×") -> String.format(Locale.US, "%.1f×", actual / 10f)
                            else -> "$actual%"
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            parent.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        private fun applyRebind(slot: String, binding: InputBinding) {
            awaitingKeySlot = null
            updateSelected { c ->
                when (c) {
                    is MappingControl.Wasd -> when (slot) {
                        "up" -> c.copy(keyUp = binding)
                        "down" -> c.copy(keyDown = binding)
                        "left" -> c.copy(keyLeft = binding)
                        "right" -> c.copy(keyRight = binding)
                        else -> c
                    }
                    is MappingControl.TapHold -> c.copy(binding = binding)
                    is MappingControl.Swipe -> c.copy(binding = binding)
                    is MappingControl.Look -> c
                }
            }
            rebuildInspector()
            updateHintBanner()
        }

        private fun updateSelected(transform: (MappingControl) -> MappingControl) {
            val id = selectedId ?: return
            val idx = controls.indexOfFirst { it.id == id }
            if (idx < 0) return
            controls[idx] = transform(controls[idx])
            canvasView.invalidate()
        }

        private fun refreshToolbarState() {
            val hasSelection = selectedId != null && controls.any { it.id == selectedId }
            if (::btnEditControl.isInitialized) {
                btnEditControl.isEnabled = hasSelection
                btnEditControl.alpha = if (hasSelection) 1f else 0.42f
            }
            if (::btnRemoveControl.isInitialized) {
                btnRemoveControl.isEnabled = hasSelection
                btnRemoveControl.alpha = if (hasSelection) 1f else 0.42f
            }
            updateHintBanner()
        }

        private fun updateHintBanner() {
            val text = when {
                awaitingKeySlot != null -> str(R.string.gm_editor_hint_press_key)
                pendingAddType != null -> str(R.string.gm_editor_hint_tap_to_place)
                else -> null
            }
            if (text == null) {
                hintBanner.visibility = View.GONE
            } else {
                hintBanner.text = text
                hintBanner.visibility = View.VISIBLE
            }
        }

        private fun makeCompactActionButton(
            label: String,
            iconRes: Int,
            filled: Boolean,
            danger: Boolean,
            tooltipText: String,
            onClick: () -> Unit,
        ): LinearLayout {
            val bgColor = when {
                filled -> palette.primary
                danger -> Color.argb(if (palette.dark) 44 else 24, Color.red(palette.danger), Color.green(palette.danger), Color.blue(palette.danger))
                else -> palette.surfaceVariant
            }
            val fgColor = when {
                filled -> palette.onPrimary
                danger -> palette.danger
                else -> palette.onSurface
            }
            val borderColor = when {
                filled -> palette.primary
                danger -> Color.argb(if (palette.dark) 165 else 135, Color.red(palette.danger), Color.green(palette.danger), Color.blue(palette.danger))
                else -> palette.border
            }
            return LinearLayout(overlayCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(9), dp(6), dp(10), dp(6))
                background = roundedBox(bgColor, borderColor, 9f)
                isClickable = true
                isFocusable = false

                val drawable = runCatching { resContext.getDrawable(iconRes)?.mutate() }.getOrNull()
                if (drawable != null) {
                    drawable.setTint(fgColor)
                    val iconView = ImageView(overlayCtx).apply {
                        setImageDrawable(drawable)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    addView(
                        iconView,
                        LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                            marginEnd = dp(5)
                        },
                    )
                }

                val textView = TextView(overlayCtx).apply {
                    text = label
                    setTextColor(fgColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(textView)

                setOnClickListener {
                    if (isEnabled) onClick()
                }
                HoverTooltips.bind(this, tooltipText)
            }
        }

        private fun makeVerticalDivider(): View = View(overlayCtx).apply {
            setBackgroundColor(palette.border)
        }

        private fun wrapMargins(endDp: Int): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(endDp)
            }

        private fun weightedMargins(endDp: Int): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(endDp)
            }

        private fun makeToolbarButton(
            label: String,
            filled: Boolean,
            danger: Boolean,
            tooltipText: String,
            onClick: () -> Unit,
        ): TextView {
            val bgColor = when {
                filled -> palette.primary
                else -> palette.surfaceVariant
            }
            val fgColor = when {
                filled -> palette.onPrimary
                danger -> palette.danger
                else -> palette.onSurface
            }
            val borderColor = if (filled) palette.primary else palette.border
            return TextView(overlayCtx).apply {
                text = label
                setTextColor(fgColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = roundedBox(bgColor, borderColor, 9f)
                setOnClickListener { onClick() }
                HoverTooltips.bind(this, tooltipText)
            }
        }

        private fun roundedBox(fillColor: Int, strokeColor: Int, cornerDp: Float): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(cornerDp)
                setColor(fillColor)
                setStroke(dp(1), strokeColor)
            }

        private fun str(resId: Int, vararg args: Any): String =
            if (args.isEmpty()) resContext.getString(resId) else resContext.getString(resId, *args)

        private fun dp(v: Int): Int =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), overlayCtx.resources.displayMetrics).roundToInt()

        private fun dpF(v: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, overlayCtx.resources.displayMetrics)

        private fun sp(v: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, overlayCtx.resources.displayMetrics)

        // ---- Interactive Canvas inside Editor ----

        private inner class EditorCanvasView(context: Context) : View(context) {
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(148, 15, 23, 42)
            }
            private val selectedFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(175, 37, 99, 235)
            }
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(2f)
                color = Color.argb(220, 241, 245, 249)
            }
            private val selectedStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(3f)
                color = Color.parseColor("#FF60A5FA")
            }
            private val lookFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(56, 37, 99, 235)
            }
            private val lookDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(2f)
                color = Color.argb(220, 147, 197, 253)
                pathEffect = DashPathEffect(floatArrayOf(dpF(9f), dpF(6f)), 0f)
            }
            private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
            }
            private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(2f)
                color = palette.primary
            }
            private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = sp(12.5f)
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FFE2E8F0")
                textSize = sp(10.5f)
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }

            private var dragMode: DragMode = DragMode.NONE
            private var dragTargetId: String? = null
            private var lastTouchX = 0f
            private var lastTouchY = 0f

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.coerceAtLeast(widthPx).toFloat()
                val h = height.coerceAtLeast(heightPx).toFloat()
                val shortEdge = min(w, h)

                for (control in controls) {
                    val isSelected = control.id == selectedId
                    when (control) {
                        is MappingControl.Wasd -> drawWasd(canvas, control, isSelected, w, h, shortEdge)
                        is MappingControl.TapHold -> drawTapHold(canvas, control, isSelected, w, h, shortEdge)
                        is MappingControl.Look -> drawLook(canvas, control, isSelected, w, h)
                        is MappingControl.Swipe -> drawSwipe(canvas, control, isSelected, w, h)
                    }
                }
            }

            private fun drawWasd(canvas: Canvas, c: MappingControl.Wasd, sel: Boolean, w: Float, h: Float, shortEdge: Float) {
                val cx = c.centerX * w
                val cy = c.centerY * h
                val r = (shortEdge * c.radiusNorm).coerceAtLeast(dpF(28f))
                canvas.drawCircle(cx, cy, r, if (sel) selectedFillPaint else fillPaint)
                canvas.drawCircle(cx, cy, r, if (sel) selectedStrokePaint else strokePaint)
                val offset = r * 0.62f
                drawCenteredText(canvas, c.keyUp.label, cx, cy - offset, subTextPaint)
                drawCenteredText(canvas, c.keyDown.label, cx, cy + offset, subTextPaint)
                drawCenteredText(canvas, c.keyLeft.label, cx - offset, cy, subTextPaint)
                drawCenteredText(canvas, c.keyRight.label, cx + offset, cy, subTextPaint)
                if (sel) drawResizeHandle(canvas, cx + r, cy)
            }

            private fun drawTapHold(canvas: Canvas, c: MappingControl.TapHold, sel: Boolean, w: Float, h: Float, shortEdge: Float) {
                val cx = c.centerX * w
                val cy = c.centerY * h
                val r = (shortEdge * c.radiusNorm).coerceAtLeast(dpF(20f))
                canvas.drawCircle(cx, cy, r, if (sel) selectedFillPaint else fillPaint)
                canvas.drawCircle(cx, cy, r, if (sel) selectedStrokePaint else strokePaint)
                drawCenteredText(canvas, c.binding.label, cx, cy, textPaint)
                if (sel) drawResizeHandle(canvas, cx + r, cy)
            }

            private fun drawLook(canvas: Canvas, c: MappingControl.Look, sel: Boolean, w: Float, h: Float) {
                val cx = c.centerX * w
                val cy = c.centerY * h
                val halfW = (c.widthNorm * w * 0.5f).coerceAtLeast(dpF(36f))
                val halfH = (c.heightNorm * h * 0.5f).coerceAtLeast(dpF(36f))
                val rect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                canvas.drawRoundRect(rect, dpF(12f), dpF(12f), lookFillPaint)
                canvas.drawRoundRect(rect, dpF(12f), dpF(12f), if (sel) selectedStrokePaint else lookDashPaint)
                canvas.drawCircle(cx, cy, dpF(16f), if (sel) selectedFillPaint else fillPaint)
                canvas.drawCircle(cx, cy, dpF(16f), strokePaint)
                drawCenteredText(canvas, str(R.string.gm_badge_look), cx, cy, subTextPaint)
                if (sel) drawResizeHandle(canvas, rect.right, rect.bottom)
            }

            private fun drawSwipe(canvas: Canvas, c: MappingControl.Swipe, sel: Boolean, w: Float, h: Float) {
                val sx = c.startX * w
                val sy = c.startY * h
                val ex = c.endX * w
                val ey = c.endY * h
                val linePaint = if (sel) selectedStrokePaint else strokePaint
                canvas.drawLine(sx, sy, ex, ey, linePaint)
                drawArrowHead(canvas, sx, sy, ex, ey, linePaint, dpF(12f))
                canvas.drawCircle(sx, sy, dpF(20f), if (sel) selectedFillPaint else fillPaint)
                canvas.drawCircle(sx, sy, dpF(20f), linePaint)
                drawCenteredText(canvas, c.binding.label, sx, sy, subTextPaint)
                if (sel) {
                    drawResizeHandle(canvas, ex, ey)
                }
            }

            private fun drawResizeHandle(canvas: Canvas, x: Float, y: Float) {
                val r = dpF(8f)
                canvas.drawCircle(x, y, r, handleFillPaint)
                canvas.drawCircle(x, y, r, handleStrokePaint)
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent): Boolean {
                // Capture mouse button rebinding when user clicks canvas while listening for a binding!
                val slot = awaitingKeySlot
                if (slot != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val btn = InputBindings.byAndroidMouseButton(event.actionButton)
                    if (btn != null) {
                        applyRebind(slot, btn)
                        return true
                    }
                }

                val w = width.coerceAtLeast(widthPx).toFloat()
                val h = height.coerceAtLeast(heightPx).toFloat()
                val shortEdge = min(w, h)
                val x = event.x
                val y = event.y

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        addMenuHost.visibility = View.GONE
                        val addType = pendingAddType
                        if (addType != null) {
                            val pt = GameCoordinateMapper.localOverlayToNormalized(x, y, w.toInt(), h.toInt())
                            val created = createControlAt(addType, pt.nx, pt.ny)
                            controls.add(created)
                            selectedId = created.id
                            pendingAddType = null
                            dragTargetId = created.id
                            dragMode = if (created is MappingControl.Swipe) DragMode.SWIPE_END else DragMode.MOVE
                            lastTouchX = x
                            lastTouchY = y
                            refreshToolbarState()
                            invalidate()
                            return true
                        }

                        // Hit-test resize/end handle of currently selected control first.
                        val currentSel = controls.firstOrNull { it.id == selectedId }
                        if (currentSel != null && hitResizeHandle(currentSel, x, y, w, h, shortEdge)) {
                            dragTargetId = currentSel.id
                            dragMode = if (currentSel is MappingControl.Swipe) DragMode.SWIPE_END else DragMode.RESIZE
                            lastTouchX = x
                            lastTouchY = y
                            return true
                        }

                        // Hit-test controls (reverse z-order so top-most wins).
                        val hit = controls.asReversed().firstOrNull { hitControlBody(it, x, y, w, h, shortEdge) }
                        if (hit != null) {
                            selectedId = hit.id
                            dragTargetId = hit.id
                            dragMode = if (hit is MappingControl.Swipe &&
                                hypot((x - hit.startX * w).toDouble(), (y - hit.startY * h).toDouble()) <= dpF(26f)
                            ) {
                                DragMode.SWIPE_START
                            } else {
                                DragMode.MOVE
                            }
                            lastTouchX = x
                            lastTouchY = y
                            if (inspectorContainer.visibility == View.VISIBLE) {
                                rebuildInspector()
                            }
                            refreshToolbarState()
                            invalidate()
                            return true
                        }

                        // Tapped empty space: deselect.
                        selectedId = null
                        dragTargetId = null
                        dragMode = DragMode.NONE
                        inspectorContainer.visibility = View.GONE
                        awaitingKeySlot = null
                        refreshToolbarState()
                        invalidate()
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val tid = dragTargetId ?: return true
                        val idx = controls.indexOfFirst { it.id == tid }
                        if (idx < 0) return true
                        val dxNorm = (x - lastTouchX) / w
                        val dyNorm = (y - lastTouchY) / h
                        lastTouchX = x
                        lastTouchY = y

                        val current = controls[idx]
                        controls[idx] = when (dragMode) {
                            DragMode.MOVE -> when (current) {
                                is MappingControl.Wasd -> current.copy(
                                    centerX = GameMapperConstants.clampNorm(current.centerX + dxNorm),
                                    centerY = GameMapperConstants.clampNorm(current.centerY + dyNorm),
                                )
                                is MappingControl.TapHold -> current.copy(
                                    centerX = GameMapperConstants.clampNorm(current.centerX + dxNorm),
                                    centerY = GameMapperConstants.clampNorm(current.centerY + dyNorm),
                                )
                                is MappingControl.Look -> current.copy(
                                    centerX = GameMapperConstants.clampNorm(current.centerX + dxNorm),
                                    centerY = GameMapperConstants.clampNorm(current.centerY + dyNorm),
                                )
                                is MappingControl.Swipe -> current.shiftedBy(dxNorm, dyNorm)
                            }
                            DragMode.RESIZE -> when (current) {
                                is MappingControl.Wasd -> {
                                    val dist = hypot((x - current.centerX * w).toDouble(), (y - current.centerY * h).toDouble()).toFloat()
                                    current.copy(
                                        radiusNorm = (dist / shortEdge).coerceIn(
                                            GameMapperConstants.MIN_CONTROL_RADIUS,
                                            GameMapperConstants.MAX_CONTROL_RADIUS,
                                        ),
                                    )
                                }
                                is MappingControl.TapHold -> {
                                    val dist = hypot((x - current.centerX * w).toDouble(), (y - current.centerY * h).toDouble()).toFloat()
                                    current.copy(
                                        radiusNorm = (dist / shortEdge).coerceIn(GameMapperConstants.MIN_CONTROL_RADIUS, 0.14f),
                                    )
                                }
                                is MappingControl.Look -> {
                                    val newHalfW = abs(x - current.centerX * w) / w
                                    val newHalfH = abs(y - current.centerY * h) / h
                                    current.copy(
                                        widthNorm = (newHalfW * 2f).coerceIn(
                                            GameMapperConstants.MIN_LOOK_SIZE,
                                            GameMapperConstants.MAX_LOOK_SIZE,
                                        ),
                                        heightNorm = (newHalfH * 2f).coerceIn(
                                            GameMapperConstants.MIN_LOOK_SIZE,
                                            GameMapperConstants.MAX_LOOK_SIZE,
                                        ),
                                    )
                                }
                                is MappingControl.Swipe -> current
                            }
                            DragMode.SWIPE_START -> {
                                val s = current as MappingControl.Swipe
                                val pt = GameCoordinateMapper.localOverlayToNormalized(x, y, w.toInt(), h.toInt())
                                s.copy(startX = pt.nx, startY = pt.ny)
                            }
                            DragMode.SWIPE_END -> {
                                val s = current as MappingControl.Swipe
                                val pt = GameCoordinateMapper.localOverlayToNormalized(x, y, w.toInt(), h.toInt())
                                s.copy(endX = pt.nx, endY = pt.ny)
                            }
                            DragMode.NONE -> current
                        }
                        invalidate()
                        return true
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragMode = DragMode.NONE
                        dragTargetId = null
                        if (inspectorContainer.visibility == View.VISIBLE) {
                            rebuildInspector()
                        }
                        return true
                    }
                }
                return true
            }

            private fun hitResizeHandle(c: MappingControl, x: Float, y: Float, w: Float, h: Float, shortEdge: Float): Boolean {
                val threshold = dpF(22f)
                val (hx, hy) = when (c) {
                    is MappingControl.Wasd -> {
                        val r = (shortEdge * c.radiusNorm).coerceAtLeast(dpF(28f))
                        (c.centerX * w + r) to (c.centerY * h)
                    }
                    is MappingControl.TapHold -> {
                        val r = (shortEdge * c.radiusNorm).coerceAtLeast(dpF(20f))
                        (c.centerX * w + r) to (c.centerY * h)
                    }
                    is MappingControl.Look -> {
                        val halfW = (c.widthNorm * w * 0.5f).coerceAtLeast(dpF(36f))
                        val halfH = (c.heightNorm * h * 0.5f).coerceAtLeast(dpF(36f))
                        (c.centerX * w + halfW) to (c.centerY * h + halfH)
                    }
                    is MappingControl.Swipe -> (c.endX * w) to (c.endY * h)
                }
                return hypot((x - hx).toDouble(), (y - hy).toDouble()) <= threshold
            }

            private fun hitControlBody(c: MappingControl, x: Float, y: Float, w: Float, h: Float, shortEdge: Float): Boolean {
                return when (c) {
                    is MappingControl.Wasd -> {
                        val r = (shortEdge * c.radiusNorm).coerceAtLeast(dpF(28f))
                        hypot((x - c.centerX * w).toDouble(), (y - c.centerY * h).toDouble()) <= r + dpF(8f)
                    }
                    is MappingControl.TapHold -> {
                        val r = (shortEdge * c.radiusNorm).coerceAtLeast(dpF(20f))
                        hypot((x - c.centerX * w).toDouble(), (y - c.centerY * h).toDouble()) <= r + dpF(10f)
                    }
                    is MappingControl.Look -> {
                        val halfW = (c.widthNorm * w * 0.5f).coerceAtLeast(dpF(36f))
                        val halfH = (c.heightNorm * h * 0.5f).coerceAtLeast(dpF(36f))
                        abs(x - c.centerX * w) <= halfW && abs(y - c.centerY * h) <= halfH
                    }
                    is MappingControl.Swipe -> {
                        val sx = c.startX * w
                        val sy = c.startY * h
                        val ex = c.endX * w
                        val ey = c.endY * h
                        pointToSegmentDistance(x, y, sx, sy, ex, ey) <= dpF(24f)
                    }
                }
            }

            private fun createControlAt(type: ControlType, nx: Float, ny: Float): MappingControl = when (type) {
                ControlType.WASD -> MappingControl.Wasd(centerX = nx, centerY = ny)
                ControlType.TAP_HOLD -> {
                    val used = controls.flatMap { it.boundInputs() }.mapTo(HashSet()) { it.stableId }
                    val defaultBinding = listOf(
                        InputBindings.SPACE, InputBindings.LMB, InputBindings.RMB,
                        InputBindings.R, InputBindings.E, InputBindings.C, InputBindings.F, InputBindings.Q,
                    ).firstOrNull { it.stableId !in used } ?: InputBindings.SPACE
                    MappingControl.TapHold(centerX = nx, centerY = ny, binding = defaultBinding)
                }
                ControlType.LOOK -> MappingControl.Look(centerX = nx, centerY = ny)
                ControlType.SWIPE -> MappingControl.Swipe(
                    startX = nx,
                    startY = ny,
                    endX = GameMapperConstants.clampNorm(nx),
                    endY = GameMapperConstants.clampNorm(ny - 0.16f),
                )
            }
        }

        private enum class DragMode { NONE, MOVE, RESIZE, SWIPE_START, SWIPE_END }
    }

    private fun drawCenteredText(canvas: Canvas, text: String, x: Float, y: Float, paint: Paint) {
        val fm = paint.fontMetrics
        val baseline = y - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(text, x, baseline, paint)
    }

    private fun drawArrowHead(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float, paint: Paint, size: Float) {
        val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val path = Path().apply {
            moveTo(ex, ey)
            lineTo((ex - size * cos(angle - 0.45)).toFloat(), (ey - size * sin(angle - 0.45)).toFloat())
            moveTo(ex, ey)
            lineTo((ex - size * cos(angle + 0.45)).toFloat(), (ey - size * sin(angle + 0.45)).toFloat())
        }
        canvas.drawPath(path, paint)
    }

    private fun pointToSegmentDistance(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 0.001f) return hypot((px - x1).toDouble(), (py - y1).toDouble()).toFloat()
        val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        return hypot((px - projX).toDouble(), (py - projY).toDouble()).toFloat()
    }
}
