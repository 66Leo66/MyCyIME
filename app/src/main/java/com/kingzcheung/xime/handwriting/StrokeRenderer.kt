package com.kingzcheung.xime.handwriting

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/** A pen, not a variable-radius marker. Width is density independent and bounded on tablets. */
fun DrawScope.renderStrokes(
    strokes: List<List<StrokePoint>>,
    currentStroke: List<StrokePoint>,
    color: Color,
    transparentPaper: Boolean = false,
    penColor: Color = color,
) {
    val width = 3.5.dp.toPx()
    // 手写笔的笔画用 S Pen 蓝色，手指书写保持主题墨色。
    fun inkOf(stroke: List<StrokePoint>) = if (stroke.firstOrNull()?.pen == true) penColor else color
    fun draw(stroke: List<StrokePoint>) =
        if (stroke.firstOrNull()?.pen == true) drawSPenStroke(stroke, penColor, transparentPaper)
        else drawPenStroke(stroke, inkOf(stroke), width, transparentPaper)
    strokes.forEach(::draw)
    draw(currentStroke)
}

/** 压感宽度：轻触细、重压粗，兼顾轻笔清晰度与三星笔记压感过渡。 */
internal fun sPenWidthFactor(pressure: Float): Float = .62f + .72f * pressure.coerceIn(0f, 1f)

/** S Pen 笔迹：平滑二次贝塞尔曲线 + 压感滤波逐段变宽；壁纸/透明底加柔和描边护底，避免暗底发灰。 */
private fun DrawScope.drawSPenStroke(points: List<StrokePoint>, color: Color, transparentPaper: Boolean) {
    if (points.isEmpty()) return
    val base = 3.4.dp.toPx()
    val solid = color.copy(alpha = 1f)
    if (points.size == 1) {
        val r = base * sPenWidthFactor(points[0].pressure) / 2f
        if (transparentPaper) {
            val sep = if (solid.luminance() > .35f) Color.Black else Color.White
            drawCircle(sep.copy(alpha = .45f), radius = r + 0.6.dp.toPx(), center = Offset(points[0].x, points[0].y))
        }
        drawCircle(solid, radius = r, center = Offset(points[0].x, points[0].y))
        return
    }
    // 压感指数平滑，消除高频采样的粗细锯齿抖动
    val smoothP = FloatArray(points.size)
    smoothP[0] = points[0].pressure.coerceIn(0f, 1f)
    for (i in 1 until points.size) {
        smoothP[i] = smoothP[i - 1] * 0.6f + points[i].pressure.coerceIn(0f, 1f) * 0.4f
    }
    // 构建平滑二次贝塞尔离散曲线点列 (x, y, width)
    val curve = ArrayList<Float>(points.size * 6)
    fun push(x: Float, y: Float, w: Float) { curve.add(x); curve.add(y); curve.add(w) }
    push(points[0].x, points[0].y, base * sPenWidthFactor(smoothP[0]))
    if (points.size == 2) {
        push(points[1].x, points[1].y, base * sPenWidthFactor(smoothP[1]))
    } else {
        var sx = points[0].x; var sy = points[0].y; var sw = base * sPenWidthFactor(smoothP[0])
        for (i in 1 until points.lastIndex) {
            val cx = points[i].x; val cy = points[i].y
            val ex = (cx + points[i + 1].x) * 0.5f; val ey = (cy + points[i + 1].y) * 0.5f
            val ew = base * sPenWidthFactor((smoothP[i] + smoothP[i + 1]) * 0.5f)
            // 3 段细分二次贝塞尔，保证转弯顺滑且无多边形折角
            for (step in 1..3) {
                val t = step / 3f; val inv = 1f - t
                val px = inv * inv * sx + 2f * inv * t * cx + t * t * ex
                val py = inv * inv * sy + 2f * inv * t * cy + t * t * ey
                val pw = sw + (ew - sw) * t
                push(px, py, pw)
            }
            sx = ex; sy = ey; sw = ew
        }
        val last = points.last()
        push(last.x, last.y, base * sPenWidthFactor(smoothP.last()))
    }
    val count = curve.size / 3
    val separation = if (solid.luminance() > .35f) Color.Black else Color.White
    val haloExtra = 1.1.dp.toPx()
    for (pass in if (transparentPaper) 0..1 else 1..1) {
        val drawCol = if (pass == 0) separation.copy(alpha = .45f) else solid
        for (i in 1 until count) {
            val aIdx = (i - 1) * 3; val bIdx = i * 3
            val w = (curve[aIdx + 2] + curve[bIdx + 2]) * 0.5f
            drawLine(
                color = drawCol,
                start = Offset(curve[aIdx], curve[aIdx + 1]),
                end = Offset(curve[bIdx], curve[bIdx + 1]),
                strokeWidth = if (pass == 0) w + haloExtra else w,
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun DrawScope.drawPenStroke(points: List<StrokePoint>, color: Color, width: Float, transparentPaper: Boolean) {
    if (points.isEmpty()) return
    val first = Offset(points.first().x, points.first().y)
    if (points.size == 1) {
        drawCircle(color.copy(alpha = color.alpha * .72f), radius = width / 2, center = first)
        return
    }
    val path = Path().apply {
        moveTo(first.x, first.y)
        for (i in 1 until points.lastIndex) {
            val point = points[i]
            val next = points[i + 1]
            quadraticBezierTo(point.x, point.y, (point.x + next.x) / 2, (point.y + next.y) / 2)
        }
        lineTo(points.last().x, points.last().y)
    }
    val bounds = path.getBounds()
    // A bounding-box direction also works for closed loops where start == end.
    val start = bounds.topLeft
    val end = bounds.bottomRight.let { if ((it - start).getDistance() < 1f) start + Offset(1f, 1f) else it }
    if (transparentPaper) {
        // Only unknown host/image backgrounds get a narrow translucent separation layer.
        // Solid keyboard paper has no rim, black outline, highlight or glow.
        val separation = if (color.luminance() > .35f) Color.Black else Color.White
        drawPath(path, separation.copy(alpha = color.alpha * .55f),
            style = Stroke(width + 1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    // A low-alpha shoulder gives the edge a soft transition without a hard contour.
    // Compose Canvas uses anti-aliased Paint; render at the device density, never into a tiny bitmap.
    drawPath(path, color.copy(alpha = color.alpha * .14f),
        style = Stroke(width + 1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    val brush = Brush.linearGradient(
        0f to color.copy(alpha = color.alpha * .55f),
        .22f to color.copy(alpha = color.alpha * .92f),
        .72f to color.copy(alpha = color.alpha * .96f),
        1f to color.copy(alpha = color.alpha * .65f),
        start = start, end = end,
    )
    drawPath(path, brush, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
    // A restrained inner tint separates the pen face from its shoulder, without a white rim.
    val center = androidx.compose.ui.graphics.lerp(color, Color.White, .16f)
    drawPath(path, center.copy(alpha = color.alpha * .16f),
        style = Stroke(width * .38f, cap = StrokeCap.Round, join = StrokeJoin.Round))
}
