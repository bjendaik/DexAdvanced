package com.chargingdisplay.display

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.chargingdisplay.data.ChargingSample
import kotlin.math.roundToInt

enum class OverlayAlignment(val label: String) { START("Trái"), CENTER("Giữa"), END("Phải") }

data class OverlayOptions(
    val xDp: Int = 0,
    val bottomDp: Int = 88,
    val textSp: Int = 17,
    val color: Int = Color.WHITE,
    val opacity: Float = 0.80f,
    val alignment: OverlayAlignment = OverlayAlignment.CENTER,
    val background: Boolean = true,
)

class ChargingOverlay(
    private val context: Context,
    private val scope: String,
    private val log: DisplayLog,
) {
    private var panel: Panel? = null
    private var lastFailure: String? = null

    fun show(display: Display, options: OverlayOptions, sample: ChargingSample): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            hide()
            reportOnce(Evidence.DENIED, "Settings.canDrawOverlays=false")
            return false
        }
        try {
            if (panel?.displayId != display.displayId) {
                hide()
                panel = attach(display, options, sample)
                log.record(scope, Evidence.API_OK, "WindowManager.addView · TYPE_APPLICATION_OVERLAY · displayId=${display.displayId}")
                log.record(scope, Evidence.UNVERIFIED, "Cần quan sát vị trí và nội dung trên màn hình đích")
            } else {
                panel?.let { current ->
                    current.render(sample, options)
                    current.manager.updateViewLayout(current.root, current.layout(options))
                }
            }
            lastFailure = null
            return true
        } catch (error: Exception) {
            hide()
            reportOnce(if (error is SecurityException) Evidence.DENIED else Evidence.ERROR,
                "WindowManager · ${error.javaClass.simpleName} · ${error.message.orEmpty()}")
            return false
        }
    }

    fun hide() {
        val current = panel ?: return
        panel = null
        try {
            current.manager.removeViewImmediate(current.root)
        } catch (error: Exception) {
            log.failure(scope, "WindowManager.removeViewImmediate", error)
        }
    }

    private fun reportOnce(evidence: Evidence, message: String) {
        if (lastFailure == message) return
        lastFailure = message
        log.record(scope, evidence, message)
    }

    private fun attach(display: Display, options: OverlayOptions, sample: ChargingSample): Panel {
        val windowContext = context.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        val current = Panel(windowContext, display.displayId)
        current.render(sample, options)
        current.manager.addView(current.root, current.layout(options))
        return current
    }

    private class Panel(private val context: Context, val displayId: Int) {
        val manager: WindowManager = context.getSystemService(WindowManager::class.java)
        private val title = TextView(context)
        private val subtitle = TextView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(title)
            addView(subtitle)
        }
        private val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            setFitInsetsTypes(0)
            setTitle("Charging Display")
        }

        fun render(sample: ChargingSample, options: OverlayOptions) {
            val alignment = when (options.alignment) {
                OverlayAlignment.START -> Gravity.LEFT
                OverlayAlignment.CENTER -> Gravity.CENTER_HORIZONTAL
                OverlayAlignment.END -> Gravity.RIGHT
            }
            root.gravity = alignment
            title.text = chargingMessage(context, sample.title)
            subtitle.text = chargingMessage(context, sample.displayDetails)
            title.typeface = Typeface.DEFAULT_BOLD
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, options.textSp.toFloat())
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, (options.textSp - 3).coerceAtLeast(11).toFloat())
            title.setTextColor(options.color)
            subtitle.setTextColor(options.color)
            if (options.background) {
                root.background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(0xEE132124.toInt())
                }
                title.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                subtitle.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            } else {
                root.background = null
                title.setShadowLayer(dp(4).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
                subtitle.setShadowLayer(dp(4).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            }
        }

        fun layout(options: OverlayOptions): WindowManager.LayoutParams {
            val metrics = manager.maximumWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val left = insets.left + dp(8)
            val right = (metrics.bounds.width() - insets.right - dp(8)).coerceAtLeast(left + 1)
            val top = insets.top + dp(8)
            val bottom = (metrics.bounds.height() - insets.bottom - dp(8)).coerceAtLeast(top + 1)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(right - left, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(bottom - top, View.MeasureSpec.AT_MOST),
            )
            val maxX = right - root.measuredWidth
            val maxY = bottom - root.measuredHeight
            val originX = when (options.alignment) {
                OverlayAlignment.START -> left
                OverlayAlignment.CENTER -> (left + maxX) / 2
                OverlayAlignment.END -> maxX
            }
            params.width = root.measuredWidth
            params.height = root.measuredHeight
            params.x = (originX + dp(options.xDp)).coerceIn(left, maxX)
            params.y = (maxY - dp(options.bottomDp)).coerceIn(top, maxY)
            params.alpha = options.opacity.coerceIn(0.15f, 0.80f)
            return params
        }

        private fun dp(value: Int): Int = (context.resources.displayMetrics.density * value).roundToInt()
    }
}
