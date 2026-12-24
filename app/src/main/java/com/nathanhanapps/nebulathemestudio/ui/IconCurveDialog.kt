package com.nathanhanapps.nebulathemestudio.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.nebula.glass.CurvePoint
import dev.nebula.glass.GrayscaleCurve
import dev.nebula.glass.IconCurve
import dev.nebula.glass.ui.L
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Non-destructive preview: cancellation leaves both the icon assignment and its saved curve untouched. */
@Composable
fun IconCurveDialog(app: IndividualApp, busy: Boolean, onDismiss: () -> Unit, onSave: (GrayscaleCurve) -> Unit) {
    var curve by remember(app.component) { mutableStateOf(app.curve) }
    val histogram by produceState<IntArray?>(null, app.baseIcon) {
        value = withContext(Dispatchers.Default) { IconCurve.histogram(app.baseIcon) }
    }
    val preview by produceState(app.icon, app.baseIcon, curve) {
        value = withContext(Dispatchers.Default) { IconCurve.apply(app.baseIcon, curve) }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(L("Edit tone curve")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Image(preview.asImageBitmap(), app.app.label, Modifier.size(58.dp))
                    Column(Modifier.weight(1f)) {
                        Text(app.app.label, style = MaterialTheme.typography.titleSmall)
                        Text(L("Preview shows artwork before the selected appearance."), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text(L("Tap to add points, drag to adjust, and long-press a point to remove it."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                CurveEditor(curve.points, histogram, enabled = !busy) { curve = GrayscaleCurve(it) }
            }
        },
        dismissButton = {
            Row {
                TextButton(enabled = !busy, onClick = { curve = GrayscaleCurve() }) { Text(L("Reset")) }
                TextButton(enabled = !busy, onClick = onDismiss) { Text(L("Cancel")) }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { onSave(curve) }) { Text(L("Done")) } },
    )
}

private val CurveInset = 16.dp
private val CurveHitRadius = 22.dp

@Composable
private fun CurveEditor(points: List<CurvePoint>, histogram: IntArray?, enabled: Boolean, onChange: (List<CurvePoint>) -> Unit) {
    val latestPoints by rememberUpdatedState(points)
    val latestChange by rememberUpdatedState(onChange)
    val histColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val curveColor = MaterialTheme.colorScheme.primary
    val pointCenterColor = MaterialTheme.colorScheme.onPrimary
    val maxCount = remember(histogram) { (histogram?.maxOrNull() ?: 0).coerceAtLeast(1) }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(
            Modifier.size(200.dp).background(MaterialTheme.colorScheme.surface)
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    var dragged: Int? = null
                    val inset = CurveInset.toPx()
                    val radius = CurveHitRadius.toPx()
                    detectDragGestures(
                        onDragStart = { position -> dragged = nearestPoint(latestPoints, position, plotRect(size.toSize(), inset), radius) },
                        onDragEnd = { dragged = null },
                        onDragCancel = { dragged = null },
                    ) { change, _ ->
                        val index = dragged ?: return@detectDragGestures
                        change.consume()
                        latestChange(movePoint(latestPoints, index, change.position, plotRect(size.toSize(), inset)))
                    }
                }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    val inset = CurveInset.toPx()
                    val radius = CurveHitRadius.toPx()
                    detectTapGestures(
                        onTap = { position ->
                            val current = latestPoints
                            val plot = plotRect(size.toSize(), inset)
                            if (current.size < GrayscaleCurve.MAX_POINTS && nearestPoint(current, position, plot, radius) == null) {
                                val added = pointAt(position, plot)
                                if (current.all { kotlin.math.abs(it.x - added.x) >= GrayscaleCurve.MIN_SPACING }) {
                                    latestChange((current + added).sortedBy { it.x })
                                }
                            }
                        },
                        onLongPress = { position ->
                            val current = latestPoints
                            val index = nearestPoint(current, position, plotRect(size.toSize(), inset), radius)
                            if (index != null && index != 0 && index != current.lastIndex) {
                                latestChange(current.filterIndexed { i, _ -> i != index })
                            }
                        },
                    )
                },
        ) {
            val plot = plotRect(size, CurveInset.toPx())
            drawRect(borderColor, topLeft = plot.topLeft, size = plot.size, style = Stroke(width = 1.5f))
            histogram?.forEachIndexed { level, count ->
                val height = plot.height * count.toFloat() / maxCount
                if (height > 0f) drawRect(histColor, Offset(plot.left + level / 255f * plot.width, plot.bottom - height),
                    Size((plot.width / 256f).coerceAtLeast(1f), height))
            }
            drawLine(gridColor, Offset(plot.left, plot.center.y), Offset(plot.right, plot.center.y), strokeWidth = 1f)
            drawLine(gridColor, Offset(plot.center.x, plot.top), Offset(plot.center.x, plot.bottom), strokeWidth = 1f)
            val path = Path()
            GrayscaleCurve(points).lut().forEachIndexed { level, value ->
                val x = plot.left + level / 255f * plot.width
                val y = plot.bottom - value / 255f * plot.height
                if (level == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, curveColor, style = Stroke(width = 7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            points.forEach { point ->
                val center = pointOffset(point, plot)
                drawCircle(curveColor, radius = 11f, center = center)
                drawCircle(pointCenterColor, radius = 4.5f, center = center)
            }
        }
    }
}

private fun plotRect(size: Size, inset: Float) = Rect(
    inset, inset, (size.width - inset).coerceAtLeast(inset + 1f), (size.height - inset).coerceAtLeast(inset + 1f),
)
private fun pointOffset(point: CurvePoint, plot: Rect) = Offset(plot.left + point.x * plot.width, plot.bottom - point.y * plot.height)
private fun pointAt(offset: Offset, plot: Rect) = CurvePoint(
    ((offset.x - plot.left) / plot.width).coerceIn(0f, 1f),
    ((plot.bottom - offset.y) / plot.height).coerceIn(0f, 1f),
)
private fun nearestPoint(points: List<CurvePoint>, offset: Offset, plot: Rect, radius: Float): Int? {
    var best: Int? = null
    var distance = radius
    points.forEachIndexed { i, point ->
        val d = (pointOffset(point, plot) - offset).getDistance()
        if (d <= distance) { distance = d; best = i }
    }
    return best
}
private fun movePoint(points: List<CurvePoint>, index: Int, offset: Offset, plot: Rect): List<CurvePoint> {
    val point = pointAt(offset, plot)
    val min = if (index == 0) 0f else points[index - 1].x + GrayscaleCurve.MIN_SPACING
    val max = if (index == points.lastIndex) 1f else points[index + 1].x - GrayscaleCurve.MIN_SPACING
    return points.toMutableList().apply { this[index] = point.copy(x = point.x.coerceIn(min.coerceAtMost(max), max.coerceAtLeast(min))) }
}
