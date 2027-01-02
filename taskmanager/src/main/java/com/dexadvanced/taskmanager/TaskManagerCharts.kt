package com.dexadvanced.taskmanager

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Real-time line chart drawn strictly from actual timestamped samples across the selected window.
 * Null gaps break the path rather than inserting fake zero points.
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
    height: Dp = 140.dp,
    symmetricZero: Boolean = false,
    windowMs: Long = TaskPowerTelemetry.HISTORY_WINDOW_MS,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val zeroColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val displayPoints = TaskPowerTelemetry.sliceAndDecimate(points, windowMs, maxPoints = 90)
    val validValues = displayPoints.mapNotNull { it.value?.takeIf { v -> v.isFinite() } }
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
                text = String.format(Locale.US, "%.0f%s", resolvedMax, unitSuffix),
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
            Canvas(modifier = Modifier.fillMaxWidth().height(height)) {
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
            val endMs = displayPoints.maxOf { it.timestampMs }
            val startMs = endMs - windowMs
            Canvas(modifier = Modifier.fillMaxWidth().height(height)) {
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
                val baselineY = if (symmetricZero) h * ((resolvedMax - 0.0) / span).toFloat() else h

                fun flush() {
                    if (!segmentOpen) return
                    drawPath(currentPath, color = lineColor, style = stroke)
                    if (lastX > firstX) {
                        fillPath.lineTo(lastX, baselineY)
                        fillPath.lineTo(firstX, baselineY)
                        fillPath.close()
                        drawPath(
                            fillPath,
                            brush = Brush.verticalGradient(listOf(lineColor.copy(alpha = 0.22f), lineColor.copy(alpha = 0.02f))),
                        )
                    }
                    currentPath = Path()
                    fillPath = Path()
                    segmentOpen = false
                }

                for (pt in displayPoints) {
                    val v = pt.value?.takeIf { it.isFinite() }
                    if (v == null) {
                        flush()
                        continue
                    }
                    val x = (((pt.timestampMs - startMs).toDouble() / windowMs).coerceIn(0.0, 1.0) * w).toFloat()
                    val y = (((resolvedMax - v.coerceIn(resolvedMin, resolvedMax)) / span).coerceIn(0.0, 1.0) * h).toFloat()
                    if (!segmentOpen) {
                        currentPath.moveTo(x, y); fillPath.moveTo(x, y); firstX = x; segmentOpen = true
                    } else {
                        currentPath.lineTo(x, y); fillPath.lineTo(x, y)
                    }
                    lastX = x
                    lastPoint = Offset(x, y)
                }
                flush()
                lastPoint?.let { drawCircle(color = lineColor, radius = 3.8.dp.toPx(), center = it) }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = String.format(Locale.US, "%.0f%s", resolvedMin, unitSuffix),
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

/** Dual-series chart for Disk Read/Write and Network Download/Upload. */
@Composable
internal fun DualMetricChart(
    points: List<DualSeriesPoint>,
    primaryColor: Color,
    secondaryColor: Color,
    primaryLabel: String,
    secondaryLabel: String,
    formatTop: (Double) -> String,
    windowLabel: String,
    emptyLabel: String,
    modifier: Modifier = Modifier,
    height: Dp = 150.dp,
    windowMs: Long = TaskPowerTelemetry.HISTORY_WINDOW_MS,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val displayPoints = TaskPowerTelemetry.sliceAndDecimateDual(points, windowMs, maxPoints = 90)
    val allVals = displayPoints.flatMap { listOfNotNull(it.primary, it.secondary) }.filter { it.isFinite() && it >= 0.0 }
    val hasData = allVals.isNotEmpty()
    val maxVal = max(1024.0, (allVals.maxOrNull() ?: 1024.0) * 1.2)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = formatTop(maxVal), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LegendDot(primaryColor, primaryLabel)
                LegendDot(secondaryColor, secondaryLabel)
            }
        }
        Spacer(Modifier.height(4.dp))
        if (!hasData) {
            Canvas(modifier = Modifier.fillMaxWidth().height(height)) {
                for (i in 0..2) {
                    val y = size.height * (i / 2f)
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
                }
            }
            Text(text = emptyLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val endMs = displayPoints.maxOf { it.timestampMs }
            val startMs = endMs - windowMs
            Canvas(modifier = Modifier.fillMaxWidth().height(height)) {
                val w = size.width
                val h = size.height
                for (i in 0..4) {
                    val y = h * (i / 4f)
                    drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
                }
                val stroke = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                fun drawSeries(color: Color, extractor: (DualSeriesPoint) -> Double?) {
                    var path = Path()
                    var open = false
                    for (pt in displayPoints) {
                        val v = extractor(pt)?.takeIf { it.isFinite() && it >= 0.0 }
                        if (v == null) {
                            if (open) { drawPath(path, color = color, style = stroke); path = Path(); open = false }
                            continue
                        }
                        val x = (((pt.timestampMs - startMs).toDouble() / windowMs).coerceIn(0.0, 1.0) * w).toFloat()
                        val y = ((1.0 - (v / maxVal).coerceIn(0.0, 1.0)) * h).toFloat()
                        if (!open) { path.moveTo(x, y); open = true } else path.lineTo(x, y)
                    }
                    if (open) drawPath(path, color = color, style = stroke)
                }
                drawSeries(secondaryColor) { it.secondary }
                drawSeries(primaryColor) { it.primary }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(text = "0", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text = windowLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(4.dp))
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Compact sparkline for resource selector cards on phone and DeX sidebar. */
@Composable
internal fun MiniSparkline(
    values: List<Double?>,
    lineColor: Color,
    maxValue: Double? = 100.0,
    modifier: Modifier = Modifier,
) {
    val bgTrack = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
    val clean = values.filterNotNull().filter { it.isFinite() && it >= 0.0 }
    val resolvedMax = maxValue ?: max(1.0, (clean.maxOrNull() ?: 1.0) * 1.15)
    Canvas(modifier = modifier.height(34.dp)) {
        drawLine(bgTrack, Offset(0f, size.height - 1f), Offset(size.width, size.height - 1f), strokeWidth = 1.dp.toPx())
        if (values.size < 2) return@Canvas
        var path = Path()
        var open = false
        val step = size.width / (values.size - 1).coerceAtLeast(1)
        values.forEachIndexed { idx, v ->
            val safe = v?.takeIf { it.isFinite() && it >= 0.0 }
            if (safe == null) {
                if (open) {
                    drawPath(path, lineColor, style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round))
                    path = Path()
                    open = false
                }
                return@forEachIndexed
            }
            val x = idx * step
            val y = ((1.0 - (safe / resolvedMax).coerceIn(0.0, 1.0)) * (size.height - 4.dp.toPx()) + 2.dp.toPx()).toFloat()
            if (!open) { path.moveTo(x, y); open = true } else path.lineTo(x, y)
        }
        if (open) drawPath(path, lineColor, style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round))
    }
}
