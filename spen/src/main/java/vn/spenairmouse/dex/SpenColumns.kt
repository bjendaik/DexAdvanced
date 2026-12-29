package vn.spenairmouse.dex

import android.content.Context
import android.widget.LinearLayout
import kotlin.math.roundToInt

/**
 * Responsive two-column layout matching Display Control's DisplayColumns pattern:
 * stacks into one vertical column on phones / narrow windows and splits into
 * two side-by-side columns on Samsung DeX / wide windows without recreating
 * child views or interrupting active S Pen sessions.
 */
internal class SpenColumns(context: Context) : LinearLayout(context) {
    val left: LinearLayout
    val right: LinearLayout

    var isTwoColumn: Boolean = false
        private set

    init {
        orientation = VERTICAL
        isBaselineAligned = false
        left = LinearLayout(context).apply { orientation = VERTICAL }
        right = LinearLayout(context).apply { orientation = VERTICAL }
        addView(left, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(right, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val columns = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            fitsSideBySide(width, resources.displayMetrics.density)
        val desiredOrientation = if (columns) HORIZONTAL else VERTICAL
        if (orientation != desiredOrientation) {
            isTwoColumn = columns
            orientation = desiredOrientation
            val childWidth = if (columns) 0 else LayoutParams.MATCH_PARENT
            val leftParams = LayoutParams(childWidth, LayoutParams.WRAP_CONTENT, if (columns) 1f else 0f)
            if (columns) leftParams.marginEnd = (COLUMN_GAP_DP * resources.displayMetrics.density).roundToInt()
            left.layoutParams = leftParams
            right.layoutParams = LayoutParams(childWidth, LayoutParams.WRAP_CONTENT, if (columns) 1f else 0f)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    companion object {
        const val TWO_COLUMN_WIDTH_DP = 560
        private const val COLUMN_GAP_DP = 16

        fun fitsSideBySide(availableWidthPx: Int, density: Float): Boolean {
            if (availableWidthPx <= 0 || !density.isFinite() || density <= 0f) return false
            return availableWidthPx >= (TWO_COLUMN_WIDTH_DP * density).roundToInt()
        }
    }
}
