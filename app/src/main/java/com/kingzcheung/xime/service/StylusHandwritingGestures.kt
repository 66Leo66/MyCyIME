package com.kingzcheung.xime.service

import android.graphics.PointF
import android.graphics.RectF
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.DeleteGesture
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.HandwritingGesture
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InsertGesture
import android.view.inputmethod.JoinOrSplitGesture
import android.view.inputmethod.RemoveSpaceGesture
import android.view.inputmethod.SelectGesture
import androidx.annotation.RequiresApi
import com.kingzcheung.xime.handwriting.StrokePoint
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

internal data class ScreenPoint(val x: Float, val y: Float)

internal data class ScreenRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val isValid: Boolean
        get() = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            right > left && bottom > top
}

internal enum class StylusGestureKind {
    DELETE,
    INSERT,
    JOIN_OR_SPLIT,
    REMOVE_SPACE,
    SELECT,
}

/**
 * 输入框当前的屏幕排版快照，用于把「在已有文字上画的 S Pen 编辑手势」与「在空白处正常写字（一、1、v、n、0）」严格区分开。
 */
internal data class StylusEditorSnapshot(
    val supported: Set<StylusGestureKind> = emptySet(),
    val visibleLines: List<ScreenRect> = emptyList(),
    val caret: ScreenRect? = null,
    val editorBounds: ScreenRect? = null,
    val hasExistingText: Boolean = false,
    val hasTextAfterCursor: Boolean = false,
) {
    /**
     * 优先用宿主上报的真实可见文字行（Android 14 TextView / Compose / Chrome 地址栏均提供）；
     * 若自定义控件或 WebView 未报 visibleLineBounds、但光标在段尾且有光标坐标，则由左边界到光标合成当前行。
     */
    fun effectiveLines(density: Float): List<ScreenRect> {
        val reported = visibleLines.filter { it.isValid }
        if (reported.isNotEmpty()) return reported
        val c = caret ?: return emptyList()
        if (!hasExistingText || hasTextAfterCursor || !(c.bottom > c.top)) return emptyList()
        val leftEdge = editorBounds?.takeIf { it.isValid }?.left ?: 0f
        if (c.left <= leftEdge + 4f * density) return emptyList()
        return listOf(ScreenRect(leftEdge, c.top, c.left, c.bottom))
    }
}

internal sealed interface StylusGesturePlan {
    /** 横划删字（Galaxy ~~S Pen~~ → Galaxy）或来回涂抹删字（Galaxy ≋S Pen≋ → Galaxy）。 */
    data class Delete(val area: ScreenRect, val isScribble: Boolean) : StylusGesturePlan

    /** 竖线分词或合词（S|Pen → S Pen；S | Pen → SPen）。 */
    data class JoinOrSplit(val point: ScreenPoint) : StylusGesturePlan

    /** 弧线连接合词（Gal ⌒ axy → Galaxy），不支持 RemoveSpace 时可退回中点 JoinOrSplit。 */
    data class RemoveSpace(
        val start: ScreenPoint,
        val end: ScreenPoint,
        val fallbackJoinPoint: ScreenPoint?,
    ) : StylusGesturePlan

    /** 单独画 ∨ 插入空格（SPen → S Pen）。 */
    data class InsertSpace(val point: ScreenPoint) : StylusGesturePlan

    /** 画 ∨ 后在上方补写文字并插入尖端指向处（Galaxy Pen + ∨ + S → Galaxy S Pen）。 */
    data class InsertHandwrittenText(val point: ScreenPoint) : StylusGesturePlan

    /** 圈选已有文字（○ → 选中圈内字词）。 */
    data class Select(val area: ScreenRect) : StylusGesturePlan
}

internal enum class SpaceBalanceFix { NONE, PREPEND_SPACE, APPEND_SPACE }

/**
 * S Pen 输入框直写编辑手势几何分类器（纯屏幕坐标计算，不依赖框架对象，便于单测精确验证所有边界）。
 */
internal object StylusHandwritingGestures {
    /** 画完单个 ∨ 后多留一点落笔窗口，方便接着在 ∨ 上方写要插入的字（如 ∨ + S）。 */
    const val CARET_FOLLOW_UP_PAUSE_MS = 850L

    internal data class CaretShape(
        val box: ScreenRect,
        val apex: ScreenPoint,
    )

    private data class StrokeBox(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val pathLength: Float,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    fun offsetStrokesToScreen(
        strokes: List<List<StrokePoint>>,
        offsetX: Float,
        offsetY: Float,
    ): List<List<StrokePoint>> {
        if (offsetX == 0f && offsetY == 0f) return strokes
        return strokes.map { stroke ->
            stroke.map { p -> p.copy(x = p.x + offsetX, y = p.y + offsetY) }
        }
    }

    fun needsCaretFollowUpWait(strokes: List<List<StrokePoint>>, density: Float): Boolean =
        strokes.size == 1 && detectCaret(strokes[0], density.coerceAtLeast(0.5f)) != null

    fun classify(
        screenStrokes: List<List<StrokePoint>>,
        density: Float,
        editor: StylusEditorSnapshot,
    ): StylusGesturePlan? {
        if (screenStrokes.isEmpty() || editor.supported.isEmpty() || !editor.hasExistingText) return null
        val d = density.coerceAtLeast(0.5f)
        fun dp(v: Float) = v * d
        val lines = editor.effectiveLines(d)

        // 多笔场景：仅「第一笔是 ∨ 插入符 + 后续笔画写在 ∨ 上方」（Galaxy Pen + ∨ + S → Galaxy S Pen）。
        if (screenStrokes.size >= 2) {
            if (StylusGestureKind.INSERT !in editor.supported) return null
            val caret = detectCaret(screenStrokes[0], d) ?: return null
            val contentStrokes = screenStrokes.drop(1)
            val contentBox = boundsOfStrokes(contentStrokes) ?: return null
            val firstContentBox = boundsOf(contentStrokes.first()) ?: return null
            // 补写的字必须在 ∨ 开口上方且从 ∨ 上方起笔（区别于同行并排连写 "ve" / "very" 时后续字母落在右侧同一高度）。
            val caretH = caret.box.height.coerceAtLeast(dp(6f))
            val aboveCaret = contentBox.centerY <= caret.box.top + 0.25f * caretH &&
                contentBox.bottom <= caret.apex.y - 0.10f * caretH
            val anchoredOverCaret = firstContentBox.left <= caret.box.right + dp(12f) &&
                contentBox.right >= caret.box.left - dp(12f)
            if (!aboveCaret || !anchoredOverCaret) return null
            val targetLine = findTargetLineForCaret(caret, lines, d, allowLineEdges = true)
            val targetY = targetLine?.centerY ?: (caret.apex.y + maxOf(dp(10f), 0.65f * caretH))
            return StylusGesturePlan.InsertHandwrittenText(ScreenPoint(caret.apex.x, targetY))
        }

        // 以下均为单笔编辑手势。
        val stroke = screenStrokes[0]
        if (stroke.size < 2) return null
        val box = boundsOf(stroke) ?: return null

        // 1. 来回涂抹删字（Galaxy ≋S Pen≋ → Galaxy）
        if (StylusGestureKind.DELETE in editor.supported) {
            val scribbleLine = findOverlappingTextLine(box, lines, minOverlapDp = 8f, minOverlapLineRatio = 0.35f, d = d)
            if (isScribbleStroke(stroke, box, d, hasVerifiedLineOverlap = scribbleLine != null, linesKnown = lines.isNotEmpty())) {
                val top = scribbleLine?.let { minOf(box.top, it.centerY - 0.25f * it.height) } ?: box.top
                val bottom = scribbleLine?.let { maxOf(box.bottom, it.centerY + 0.25f * it.height) } ?: box.bottom
                return StylusGesturePlan.Delete(
                    area = ScreenRect(box.left, top, box.right, bottom.coerceAtLeast(top + 1f)),
                    isScribble = true,
                )
            }
        }

        // 2. 圈选已有文字（○ → SelectGesture）
        if (StylusGestureKind.SELECT in editor.supported && lines.isNotEmpty()) {
            detectCircleSelect(stroke, box, lines, d)?.let { return it }
        }

        // 3. 竖线分词 / 合词（S|Pen → S Pen；S | Pen → SPen）
        if (StylusGestureKind.JOIN_OR_SPLIT in editor.supported && lines.isNotEmpty()) {
            detectVerticalJoinOrSplit(stroke, box, lines, d)?.let { return it }
        }

        // 4. 单独画 ∨ 插入空格（SPen → S Pen）
        if (StylusGestureKind.INSERT in editor.supported && lines.isNotEmpty()) {
            val caret = detectCaret(stroke, d)
            if (caret != null) {
                val line = findTargetLineForCaret(caret, lines, d, allowLineEdges = false)
                if (line != null && caret.box.top <= line.centerY) {
                    return StylusGesturePlan.InsertSpace(ScreenPoint(caret.apex.x, line.centerY))
                }
            }
        }

        // 5. 向上弧线 ⌒ 合词删空格（Gal ⌒ axy → Galaxy）
        if ((StylusGestureKind.REMOVE_SPACE in editor.supported || StylusGestureKind.JOIN_OR_SPLIT in editor.supported) &&
            lines.isNotEmpty()
        ) {
            detectArchRemoveSpace(stroke, box, lines, editor.supported, d)?.let { return it }
        }

        // 6. 单横线划除（Galaxy ~~S Pen~~ → Galaxy）
        if (StylusGestureKind.DELETE in editor.supported && lines.isNotEmpty()) {
            detectStrikethroughDelete(stroke, box, lines, d)?.let { return it }
        }

        return null
    }

    internal fun detectCaret(stroke: List<StrokePoint>, density: Float): CaretShape? {
        if (stroke.size < 3) return null
        fun dp(v: Float) = v * density
        val box = boundsOf(stroke) ?: return null
        if (box.width !in dp(6f)..dp(96f) || box.height !in dp(5f)..dp(84f)) return null
        val ratio = box.width / box.height.coerceAtLeast(1f)
        if (ratio !in 0.32f..3.4f) return null

        var apexIdx = 0
        for (i in 1 until stroke.size) {
            if (stroke[i].y > stroke[apexIdx].y) apexIdx = i
        }
        if (apexIdx <= 0 || apexIdx >= stroke.lastIndex) return null
        val start = stroke.first()
        val end = stroke.last()
        val apex = stroke[apexIdx]

        // 起止点均须明显高于底部尖端，开口在水平方向展开。
        val minDrop = maxOf(dp(4f), 0.55f * box.height)
        if (apex.y - start.y < minDrop || apex.y - end.y < minDrop) return null
        if (abs(end.x - start.x) < maxOf(dp(5f), 0.55f * box.width)) return null
        val leftX = minOf(start.x, end.x)
        val rightX = maxOf(start.x, end.x)
        if (apex.x !in (leftX + 0.12f * box.width)..(rightX - 0.12f * box.width)) return null
        if (box.top < minOf(start.y, end.y) - 0.18f * box.height - dp(2f)) return null

        // 两臂应接近直线折角且底部 20% 区域收尖（直线 ∨ 在 20% 高度处宽仅 0.20w，而半圆/圆底 U 宽 ≥ 0.55w）。
        val leg1 = hypot(apex.x - start.x, apex.y - start.y)
        val leg2 = hypot(end.x - apex.x, end.y - apex.y)
        if (leg1 < dp(4f) || leg2 < dp(4f)) return null
        if (box.pathLength > 1.25f * (leg1 + leg2)) return null
        if (maxPerpendicularDeviation(stroke, 0, apexIdx) > 0.15f * leg1 + dp(0.8f)) return null
        if (maxPerpendicularDeviation(stroke, apexIdx, stroke.lastIndex) > 0.15f * leg2 + dp(0.8f)) return null
        val tipY = apex.y - 0.20f * box.height
        val tipPoints = stroke.filter { it.y >= tipY }
        if (tipPoints.size >= 2) {
            val tipSpan = tipPoints.maxOf { it.x } - tipPoints.minOf { it.x }
            if (tipSpan > 0.42f * box.width) return null
        }

        return CaretShape(
            box = ScreenRect(box.left, box.top, box.right, box.bottom),
            apex = ScreenPoint(apex.x, apex.y),
        )
    }

    private fun findTargetLineForCaret(
        caret: CaretShape,
        lines: List<ScreenRect>,
        d: Float,
        allowLineEdges: Boolean,
    ): ScreenRect? {
        fun dp(v: Float) = v * d
        return lines.filter { line ->
            val lineH = line.height.coerceAtLeast(dp(12f))
            val yMatch = caret.apex.y in (line.top - 1.05f * lineH)..(line.bottom + 0.30f * lineH)
            val xMatch = if (allowLineEdges) {
                caret.apex.x in (line.left - 0.45f * lineH)..(line.right + 0.45f * lineH)
            } else {
                caret.apex.x in (line.left + dp(2f))..(line.right - dp(2f))
            }
            yMatch && xMatch
        }.minByOrNull { line -> abs(caret.apex.y - line.top) }
    }

    private fun isScribbleStroke(
        stroke: List<StrokePoint>,
        box: StrokeBox,
        d: Float,
        hasVerifiedLineOverlap: Boolean,
        linesKnown: Boolean,
    ): Boolean {
        if (stroke.size < 6) return false
        fun dp(v: Float) = v * d
        if (box.width < dp(14f) || box.height > dp(68f)) return false
        val aspect = box.width / box.height.coerceAtLeast(dp(1f))
        if (aspect < 1.25f) return false
        val stepMin = maxOf(dp(6f), 0.22f * box.width)
        val reversals = countHorizontalReversals(stroke, stepMin)
        if (box.pathLength < 2.1f * box.width) return false
        // 避免把单字 Z / 3 / 乙（最多 2 次水平折返且宽高比接近正方形）误判成涂抹删字。
        if (linesKnown && !hasVerifiedLineOverlap) return false
        return if (hasVerifiedLineOverlap) {
            reversals >= 3 || (reversals >= 2 && aspect >= 1.9f)
        } else {
            reversals >= 3 && aspect >= 1.85f
        }
    }

    private fun detectStrikethroughDelete(
        stroke: List<StrokePoint>,
        box: StrokeBox,
        lines: List<ScreenRect>,
        d: Float,
    ): StylusGesturePlan.Delete? {
        fun dp(v: Float) = v * d
        val line = findOverlappingTextLine(box, lines, minOverlapDp = 10f, minOverlapLineRatio = 0.55f, d = d)
            ?: return null
        val lineH = line.height.coerceAtLeast(dp(12f))
        if (box.width < maxOf(dp(18f), 0.85f * lineH)) return null
        if (box.width < 3.1f * box.height.coerceAtLeast(dp(1f))) return null
        val diag = hypot(box.width, box.height)
        if (box.pathLength > 1.25f * diag) return null
        val start = stroke.first()
        val end = stroke.last()
        if (abs(end.x - start.x) < 0.88f * box.width) return null
        // 必须穿过字身高度区域，避免下划线误删文字。
        if (box.centerY !in (line.top + 0.08f * lineH)..(line.bottom - 0.05f * lineH)) return null
        val top = minOf(box.top, line.centerY - 0.25f * lineH)
        val bottom = maxOf(box.bottom, line.centerY + 0.25f * lineH)
        return StylusGesturePlan.Delete(
            area = ScreenRect(box.left, top, box.right, bottom.coerceAtLeast(top + 1f)),
            isScribble = false,
        )
    }

    private fun detectVerticalJoinOrSplit(
        stroke: List<StrokePoint>,
        box: StrokeBox,
        lines: List<ScreenRect>,
        d: Float,
    ): StylusGesturePlan.JoinOrSplit? {
        fun dp(v: Float) = v * d
        if (box.height < dp(12f) || box.height < 2.5f * box.width.coerceAtLeast(dp(1f))) return null
        val diag = hypot(box.width, box.height)
        if (box.pathLength > 1.32f * diag) return null
        val start = stroke.first()
        val end = stroke.last()
        if (abs(end.y - start.y) < 0.78f * box.height) return null

        val line = lines.firstOrNull { candidate ->
            val lineH = candidate.height.coerceAtLeast(dp(12f))
            box.height >= 0.55f * lineH &&
                box.top <= candidate.centerY + 0.22f * lineH &&
                box.bottom >= candidate.centerY - 0.22f * lineH &&
                box.centerX in (candidate.left + dp(2f))..(candidate.right - dp(2f))
        } ?: return null

        return StylusGesturePlan.JoinOrSplit(ScreenPoint(box.centerX, line.centerY))
    }

    private fun detectArchRemoveSpace(
        stroke: List<StrokePoint>,
        box: StrokeBox,
        lines: List<ScreenRect>,
        supported: Set<StylusGestureKind>,
        d: Float,
    ): StylusGesturePlan? {
        if (stroke.size < 5) return null
        fun dp(v: Float) = v * d
        if (box.width !in dp(10f)..dp(130f) || box.height !in dp(4f)..dp(70f)) return null
        if (box.width < 1.1f * box.height) return null
        val start = stroke.first()
        val end = stroke.last()
        if (abs(end.x - start.x) < 0.68f * box.width) return null
        if (abs(start.y - end.y) > maxOf(dp(6f), 0.48f * box.height)) return null
        // 向上拱起的弧线 ⌒：最低点即两端点附近，顶点在中间并明显高于两端点。
        if (box.bottom - maxOf(start.y, end.y) > maxOf(dp(3f), 0.18f * box.height)) return null
        val peak = stroke.minByOrNull { it.y } ?: return null
        if (peak.x !in (box.left + 0.18f * box.width)..(box.right - 0.18f * box.width)) return null
        if (minOf(start.y, end.y) - peak.y < maxOf(dp(3.5f), 0.52f * box.height)) return null
        if (box.pathLength > 2.3f * box.width) return null
        if (countHorizontalReversals(stroke, maxOf(dp(4f), 0.2f * box.width)) > 0) return null

        val line = lines.filter { candidate ->
            val lineH = candidate.height.coerceAtLeast(dp(12f))
            box.bottom in (candidate.top - 0.65f * lineH)..(candidate.bottom + 0.20f * lineH) &&
                peak.y <= candidate.centerY &&
                box.centerX in (candidate.left + dp(3f))..(candidate.right - dp(3f))
        }.minByOrNull { candidate -> abs(box.bottom - candidate.top) } ?: return null

        val leftPt = ScreenPoint(minOf(start.x, end.x), line.centerY)
        val rightPt = ScreenPoint(maxOf(start.x, end.x), line.centerY)
        val midPt = ScreenPoint(box.centerX, line.centerY)
        return if (StylusGestureKind.REMOVE_SPACE in supported) {
            StylusGesturePlan.RemoveSpace(
                start = leftPt,
                end = rightPt,
                fallbackJoinPoint = midPt.takeIf { StylusGestureKind.JOIN_OR_SPLIT in supported },
            )
        } else {
            StylusGesturePlan.JoinOrSplit(midPt)
        }
    }

    private fun detectCircleSelect(
        stroke: List<StrokePoint>,
        box: StrokeBox,
        lines: List<ScreenRect>,
        d: Float,
    ): StylusGesturePlan.Select? {
        if (stroke.size < 10) return null
        fun dp(v: Float) = v * d
        if (box.width < dp(22f) || box.height < dp(14f)) return null
        val start = stroke.first()
        val end = stroke.last()
        val gap = hypot(end.x - start.x, end.y - start.y)
        if (gap > 0.42f * maxOf(box.width, box.height)) return null

        val cx = box.centerX
        val cy = box.centerY
        var totalAngle = 0f
        var prevAngle = atan2(stroke[0].y - cy, stroke[0].x - cx)
        for (i in 1 until stroke.size) {
            val a = atan2(stroke[i].y - cy, stroke[i].x - cx)
            var delta = a - prevAngle
            while (delta > Math.PI.toFloat()) delta -= (2.0 * Math.PI).toFloat()
            while (delta < -Math.PI.toFloat()) delta += (2.0 * Math.PI).toFloat()
            totalAngle += delta
            prevAngle = a
        }
        val sweep = abs(totalAngle)
        if (sweep !in 4.7f..8.5f) return null

        val line = lines.firstOrNull { candidate ->
            val lineH = candidate.height.coerceAtLeast(dp(12f))
            val overlap = minOf(box.right, candidate.right) - maxOf(box.left, candidate.left)
            box.width >= 0.95f * lineH &&
                box.height >= 0.65f * lineH &&
                box.top <= candidate.centerY - 0.15f * lineH &&
                box.bottom >= candidate.centerY + 0.15f * lineH &&
                overlap >= maxOf(dp(18f), 0.85f * lineH)
        } ?: return null

        val lineH = line.height.coerceAtLeast(dp(12f))
        val insetX = 0.06f * box.width
        val left = (box.left + insetX).coerceAtMost(box.centerX - 1f)
        val right = (box.right - insetX).coerceAtLeast(box.centerX + 1f)
        return StylusGesturePlan.Select(
            ScreenRect(left, line.centerY - 0.25f * lineH, right, line.centerY + 0.25f * lineH),
        )
    }

    private fun findOverlappingTextLine(
        box: StrokeBox,
        lines: List<ScreenRect>,
        minOverlapDp: Float,
        minOverlapLineRatio: Float,
        d: Float,
    ): ScreenRect? {
        fun dp(v: Float) = v * d
        return lines.filter { line ->
            val lineH = line.height.coerceAtLeast(dp(12f))
            val verticalMatch = box.centerY in (line.top - 0.30f * lineH)..(line.bottom + 0.30f * lineH)
            val horizontalOverlap = minOf(box.right, line.right) - maxOf(box.left, line.left)
            verticalMatch && horizontalOverlap >= maxOf(dp(minOverlapDp), minOverlapLineRatio * lineH)
        }.minByOrNull { line -> abs(box.centerY - line.centerY) }
    }

    internal fun countHorizontalReversals(stroke: List<StrokePoint>, stepMin: Float): Int {
        if (stroke.size < 3 || stepMin <= 0f) return 0
        var extremeX = stroke[0].x
        var dir = 0
        var reversals = 0
        for (i in 1 until stroke.size) {
            val x = stroke[i].x
            when (dir) {
                0 -> if (abs(x - extremeX) >= stepMin) {
                    dir = if (x > extremeX) 1 else -1
                    extremeX = x
                }
                1 -> if (x > extremeX) {
                    extremeX = x
                } else if (extremeX - x >= stepMin) {
                    dir = -1
                    extremeX = x
                    reversals++
                }
                -1 -> if (x < extremeX) {
                    extremeX = x
                } else if (x - extremeX >= stepMin) {
                    dir = 1
                    extremeX = x
                    reversals++
                }
            }
        }
        return reversals
    }

    private fun maxPerpendicularDeviation(stroke: List<StrokePoint>, fromIdx: Int, toIdx: Int): Float {
        if (toIdx <= fromIdx + 1) return 0f
        val a = stroke[fromIdx]
        val b = stroke[toIdx]
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy)
        if (len < 1e-3f) return 0f
        var maxDist = 0f
        for (i in (fromIdx + 1) until toIdx) {
            val p = stroke[i]
            val dist = abs((p.x - a.x) * dy - (p.y - a.y) * dx) / len
            if (dist > maxDist) maxDist = dist
        }
        return maxDist
    }

    private fun boundsOf(stroke: List<StrokePoint>): StrokeBox? {
        if (stroke.isEmpty()) return null
        var left = Float.POSITIVE_INFINITY
        var top = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        var len = 0f
        for (i in stroke.indices) {
            val p = stroke[i]
            if (!p.x.isFinite() || !p.y.isFinite()) return null
            if (p.x < left) left = p.x
            if (p.y < top) top = p.y
            if (p.x > right) right = p.x
            if (p.y > bottom) bottom = p.y
            if (i > 0) len += hypot(p.x - stroke[i - 1].x, p.y - stroke[i - 1].y)
        }
        return StrokeBox(left, top, right, bottom, len)
    }

    private fun boundsOfStrokes(strokes: List<List<StrokePoint>>): StrokeBox? {
        val boxes = strokes.mapNotNull(::boundsOf)
        if (boxes.isEmpty()) return null
        return StrokeBox(
            left = boxes.minOf { it.left },
            top = boxes.minOf { it.top },
            right = boxes.maxOf { it.right },
            bottom = boxes.maxOf { it.bottom },
            pathLength = boxes.sumOf { it.pathLength.toDouble() }.toFloat(),
        )
    }

    /**
     * 在两个英文词之间的空格处用 ∨ 插入新词时（如 Galaxy Pen → Galaxy S Pen），宿主 getOffsetForPosition
     * 会落在该空格左侧（GalaxyS Pen）或右侧（Galaxy SPen），补齐另一侧的单个词间空格；词内补字母或中文插字不动。
     */
    fun computeInsertedWordSpaceFix(
        insertedText: String,
        charBeforeInserted: Char?,
        charAfterInserted: Char?,
    ): SpaceBalanceFix {
        if (insertedText.isEmpty() || !insertedText.all { it.isAsciiWordChar() }) return SpaceBalanceFix.NONE
        val beforeWord = charBeforeInserted?.isAsciiWordChar() == true
        val afterWord = charAfterInserted?.isAsciiWordChar() == true
        return when {
            beforeWord && charAfterInserted == ' ' -> SpaceBalanceFix.PREPEND_SPACE
            charBeforeInserted == ' ' && afterWord -> SpaceBalanceFix.APPEND_SPACE
            else -> SpaceBalanceFix.NONE
        }
    }

    private fun Char.isAsciiWordChar(): Boolean = code in 0x21..0x7E && isLetterOrDigit()
}

@RequiresApi(34)
internal object StylusGestureFrameworkBridge {
    fun supportedKinds(info: EditorInfo?): Set<StylusGestureKind> {
        val classes = info?.supportedHandwritingGestures ?: return emptySet()
        if (classes.isEmpty()) return emptySet()
        val out = mutableSetOf<StylusGestureKind>()
        for (cls in classes) {
            when (cls) {
                DeleteGesture::class.java -> out += StylusGestureKind.DELETE
                InsertGesture::class.java -> out += StylusGestureKind.INSERT
                JoinOrSplitGesture::class.java -> out += StylusGestureKind.JOIN_OR_SPLIT
                RemoveSpaceGesture::class.java -> out += StylusGestureKind.REMOVE_SPACE
                SelectGesture::class.java -> out += StylusGestureKind.SELECT
            }
        }
        return out
    }

    fun visibleLinesOnScreen(info: CursorAnchorInfo): List<ScreenRect> =
        info.visibleLineBounds.mapNotNull { local ->
            val mapped = RectF(local)
            info.matrix.mapRect(mapped)
            ScreenRect(mapped.left, mapped.top, mapped.right, mapped.bottom).takeIf { it.isValid }
        }

    fun buildGesture(plan: StylusGesturePlan, insertedText: String? = null): HandwritingGesture? = when (plan) {
        is StylusGesturePlan.Delete -> DeleteGesture.Builder()
            .setGranularity(HandwritingGesture.GRANULARITY_CHARACTER)
            .setDeletionArea(RectF(plan.area.left, plan.area.top, plan.area.right, plan.area.bottom))
            .build()
        is StylusGesturePlan.JoinOrSplit -> JoinOrSplitGesture.Builder()
            .setJoinOrSplitPoint(PointF(plan.point.x, plan.point.y))
            .build()
        is StylusGesturePlan.RemoveSpace -> RemoveSpaceGesture.Builder()
            .setPoints(PointF(plan.start.x, plan.start.y), PointF(plan.end.x, plan.end.y))
            .build()
        is StylusGesturePlan.InsertSpace -> InsertGesture.Builder()
            .setInsertionPoint(PointF(plan.point.x, plan.point.y))
            .setTextToInsert(" ")
            .build()
        is StylusGesturePlan.InsertHandwrittenText -> {
            val text = insertedText?.takeIf { it.isNotEmpty() } ?: return null
            InsertGesture.Builder()
                .setInsertionPoint(PointF(plan.point.x, plan.point.y))
                .setTextToInsert(text)
                .build()
        }
        is StylusGesturePlan.Select -> SelectGesture.Builder()
            .setGranularity(HandwritingGesture.GRANULARITY_CHARACTER)
            .setSelectionArea(RectF(plan.area.left, plan.area.top, plan.area.right, plan.area.bottom))
            .build()
    }

    fun applyWordSpaceBalanceIfNeeded(connection: InputConnection, insertedText: String) {
        if (insertedText.isEmpty()) return
        val before = runCatching { connection.getTextBeforeCursor(insertedText.length + 1, 0)?.toString() }.getOrNull()
            ?: return
        if (!before.endsWith(insertedText)) return
        val charBefore = before.dropLast(insertedText.length).lastOrNull()
        val charAfter = runCatching { connection.getTextAfterCursor(1, 0)?.firstOrNull() }.getOrNull()
        when (StylusHandwritingGestures.computeInsertedWordSpaceFix(insertedText, charBefore, charAfter)) {
            SpaceBalanceFix.PREPEND_SPACE -> runCatching {
                connection.beginBatchEdit()
                try {
                    connection.deleteSurroundingText(insertedText.length, 0)
                    connection.commitText(" $insertedText", 1)
                } finally {
                    connection.endBatchEdit()
                }
            }
            SpaceBalanceFix.APPEND_SPACE -> runCatching {
                connection.commitText(" ", 1)
            }
            SpaceBalanceFix.NONE -> Unit
        }
    }
}
