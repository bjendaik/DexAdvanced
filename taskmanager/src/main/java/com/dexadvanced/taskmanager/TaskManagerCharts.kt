package com.dexadvanced.taskmanager

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.max

/**
 * 60-second real-time line chart drawn strictly from actual timestamped samples.
 * Gaps (null values) break the path rather than inserting fake zero points.
 */
@Composable
internal fun LiveMetricChart(
    points: List<TimeSeriesPoint>,
    lineColor: Color,
    minValue: Double,
    maxValue: Double?,
    unitSuffix: String,
    windowLabel: String,
    emptyLabel: String,
    modifier: Modifier = Modifier,
    symmetricZero: Boolean = false,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val zeroColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val validValues = points.mapNotNull { it.value?.takeIf { v -> v.isFinite() } }
    val hasData = validValues.isNotEmpty()

    val (resolvedMin, resolvedMax) = if (symmetricZero) {
        val absMax = max(1.0, validValues.maxOfOrNull { abs(it) } ?: 5.0) * 1.15
        -absMax to absMax
    } else {
        val hi = maxValue ?: max(minValue + 1.0, (validValues.maxOrNull() ?: 10.0) * 1.15)
        minValue to hi
    }
    val span = (resolvedMax - resolvedMin).coerceAtLeast(0.01)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = String.format(java.util.Locale.US, "%.0f%s", resolvedMax, unitSuffix),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = windowLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(4.dp))
        if (!hasData) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp),
            ) {
                for (i in 0..2) {
                    val y = size.height * (i / 2f)
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
                }
            }
            Text(
                text = emptyLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val endMs = points.maxOf { it.timestampMs }
            val startMs = endMs - TaskPowerTelemetry.HISTORY_WINDOW_MS
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp),
            ) {
                val w = size.width
                val h = size.height
                for (i in 0..4) {
                    val y = h * (i / 4f)
                    drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
                }
                if (symmetricZero) {
                    val zeroY = h * ((resolvedMax - 0.0) / span).toFloat()
                    drawLine(zeroColor, Offset(0f, zeroY), Offset(w, zeroY), strokeWidth = 1.2.dp.toPx())
                }

                val stroke = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                var currentPath = Path()
                var fillPath = Path()
                var segmentOpen = false
                var firstX = 0f
                var lastX = 0f
                var lastPoint: Offset? = null
                val baselineY = if (symmetricZero) {
                    h * ((resolvedMax - 0.0) / span).toFloat()
                } else {
                    h
                }

                fun flushSegment() {
                    if (!segmentOpen) return
                    drawPath(path = currentPath, color = lineColor, style = stroke)
                    if (lastX > firstX) {
                        fillPath.lineTo(lastX, baselineY)
                        fillPath.lineTo(firstX, baselineY)
                        fillPath.close()
                        drawPath(
                            path = fillPath,
                            brush = Brush.verticalGradient(
                                colors = listOf(lineColor.copy(alpha = 0.22f), lineColor.copy(alpha = 0.02f)),
                            ),
                        )
                    }
                    currentPath = Path()
                    fillPath = Path()
                    segmentOpen = false
                }

                for (pt in points) {
                    val v = pt.value?.takeIf { it.isFinite() }
                    if (v == null) {
                        flushSegment()
                        continue
                    }
                    val xFraction = ((pt.timestampMs - startMs).toDouble() / TaskPowerTelemetry.HISTORY_WINDOW_MS.toDouble())
                        .coerceIn(0.0, 1.0)
                    val yFraction = ((resolvedMax - v.coerceIn(resolvedMin, resolvedMax)) / span).coerceIn(0.0, 1.0)
                    val x = (xFraction * w).toFloat()
                    val y = (yFraction * h).toFloat()
                    if (!segmentOpen) {
                        currentPath.moveTo(x, y)
                        fillPath.moveTo(x, y)
                        firstX = x
                        segmentOpen = true
                    } else {
                        currentPath.lineTo(x, y)
                        fillPath.lineTo(x, y)
                    }
                    lastX = x
                    lastPoint = Offset(x, y)
                }
                flushSegment()
                lastPoint?.let {
                    drawCircle(color = lineColor, radius = 3.8.dp.toPx(), center = it)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = String.format(java.util.Locale.US, "%.0f%s", resolvedMin, unitSuffix),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Normal,
            )
            Text(
                text = "0s",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
