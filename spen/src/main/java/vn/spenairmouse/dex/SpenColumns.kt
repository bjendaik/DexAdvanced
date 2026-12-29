package vn.spenairmouse.dex

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import kotlin.math.roundToInt

internal data class SpenColumnLayoutSpec(
    val twoColumn: Boolean,
    val leftWeight: Float,
    val rightWeight: Float,
    val gapPx: Int,
)

/**
 * Responsive two-column layout matching Display Control's DisplayColumns pattern:
 * stacks into one vertical column on phones / narrow windows and splits into
 * two side-by-side columns (1 : 1.2 ratio) on Samsung DeX / wide windows without
 * recreating child views or interrupting active S Pen sessions.
 */
internal class SpenColumns(context: Context) : LinearLayout(context) {
    val left: LinearLayout
    val right: LinearLayout

    var isTwoColumn: Boolean = false
        private set

    init {
        orientation = VERTICAL
        isBaselineAligned = false
        gravity = Gravity.TOP
        left = LinearLayout(context).apply { orientation = VERTICAL }
        right = LinearLayout(context).apply { orientation = VERTICAL }
        addView(left, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(right, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val density = resources.displayMetrics.density
        val spec = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            resolveLayoutSpec(0, density)
        } else {
            resolveLayoutSpec(width, density)
        }
        val desiredOrientation = if (spec.twoColumn) HORIZONTAL else VERTICAL
        if (orientation != desiredOrientation || isTwoColumn != spec.twoColumn) {
            isTwoColumn = spec.twoColumn
            orientation = desiredOrientation
            val childWidth = if (spec.twoColumn) 0 else LayoutParams.MATCH_PARENT
            val leftParams = LayoutParams(childWidth, LayoutParams.WRAP_CONTENT, spec.leftWeight)
            if (spec.twoColumn) leftParams.marginEnd = spec.gapPx
            left.layoutParams = leftParams
            right.layoutParams = LayoutParams(childWidth, LayoutParams.WRAP_CONTENT, spec.rightWeight)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    companion object {
        const val TWO_COLUMN_WIDTH_DP = 560
        const val COLUMN_GAP_DP = 16
        const val LEFT_COLUMN_WEIGHT = 1f
        const val RIGHT_COLUMN_WEIGHT = 1.2f

        fun fitsSideBySide(availableWidthPx: Int, density: Float): Boolean {
            if (availableWidthPx <= 0 || !density.isFinite() || density <= 0f) return false
            return availableWidthPx >= (TWO_COLUMN_WIDTH_DP * density).roundToInt()
        }

        fun resolveLayoutSpec(availableWidthPx: Int, density: Float): SpenColumnLayoutSpec {
            val twoColumn = fitsSideBySide(availableWidthPx, density)
            return if (twoColumn) {
                SpenColumnLayoutSpec(
                    twoColumn = true,
                    leftWeight = LEFT_COLUMN_WEIGHT,
                    rightWeight = RIGHT_COLUMN_WEIGHT,
                    gapPx = (COLUMN_GAP_DP * density).roundToInt().coerceAtLeast(1),
                )
            } else {
                SpenColumnLayoutSpec(
                    twoColumn = false,
                    leftWeight = 0f,
                    rightWeight = 0f,
                    gapPx = 0,
                )
            }
        }

        fun dividerHeightPx(density: Float): Int {
            if (!density.isFinite() || density <= 0f) return 1
            return (density * 1f + 0.5f).toInt().coerceAtLeast(1)
        }
    }
}
