package com.kingzcheung.xime.service

import com.kingzcheung.xime.handwriting.StrokePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class StylusHandwritingGesturesTest {
    private val density = 2f

    // 模拟屏幕上的一行已输入文字（如 "Galaxy S Pen"：x = 100..420, y = 200..256）
    private val textLine = ScreenRect(left = 100f, top = 200f, right = 420f, bottom = 256f)

    private val allSupported = setOf(
        StylusGestureKind.DELETE,
        StylusGestureKind.INSERT,
        StylusGestureKind.JOIN_OR_SPLIT,
        StylusGestureKind.REMOVE_SPACE,
        StylusGestureKind.SELECT,
    )

    private val populatedEditor = StylusEditorSnapshot(
        supported = allSupported,
        visibleLines = listOf(textLine),
        hasExistingText = true,
    )

    private fun pt(x: Float, y: Float, t: Long = 0L) = StrokePoint(x, y, t, pen = true, pressure = 0.6f)

    private fun lineStroke(x0: Float, y0: Float, x1: Float, y1: Float, steps: Int = 12): List<StrokePoint> =
        (0..steps).map { i ->
            val f = i.toFloat() / steps
            pt(x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, i * 8L)
        }

    private fun caretStroke(centerX: Float, topY: Float, apexY: Float, halfWidth: Float = 18f): List<StrokePoint> =
        lineStroke(centerX - halfWidth, topY, centerX, apexY, steps = 6) +
            lineStroke(centerX, apexY, centerX + halfWidth, topY + 2f, steps = 6).drop(1)

    @Test
    fun `row 1 - horizontal strikethrough over text classifies as DeleteGesture`() {
        // Galaxy ~~S Pen~~ → Galaxy
        val stroke = lineStroke(260f, 228f, 415f, 230f)
        val plan = StylusHandwritingGestures.classify(listOf(stroke), density, populatedEditor)
        assertTrue("Expected Delete, got $plan", plan is StylusGesturePlan.Delete)
        val del = plan as StylusGesturePlan.Delete
        assertFalse(del.isScribble)
        assertEquals(260f, del.area.left, 0.5f)
        assertEquals(415f, del.area.right, 0.5f)
        assertTrue(del.area.top <= textLine.centerY && del.area.bottom >= textLine.centerY)
    }

    @Test
    fun `row 2 - back and forth scribble over text classifies as scribble DeleteGesture`() {
        // Galaxy ≋S Pen≋ → Galaxy
        val stroke = lineStroke(260f, 220f, 410f, 222f, 6) +
            lineStroke(410f, 222f, 265f, 232f, 6).drop(1) +
            lineStroke(265f, 232f, 408f, 240f, 6).drop(1) +
            lineStroke(408f, 240f, 270f, 246f, 6).drop(1)
        val plan = StylusHandwritingGestures.classify(listOf(stroke), density, populatedEditor)
        assertTrue("Expected scribble Delete, got $plan", plan is StylusGesturePlan.Delete)
        assertTrue((plan as StylusGesturePlan.Delete).isScribble)
    }

    @Test
    fun `rows 3 and 4 - vertical line inside text classifies as JoinOrSplitGesture`() {
        // S|Pen → S Pen 以及 S | Pen → SPen
        val stroke = lineStroke(285f, 192f, 286f, 264f)
        val plan = StylusHandwritingGestures.classify(listOf(stroke), density, populatedEditor)
        assertTrue("Expected JoinOrSplit, got $plan", plan is StylusGesturePlan.JoinOrSplit)
        val joinOrSplit = plan as StylusGesturePlan.JoinOrSplit
        assertEquals(285.5f, joinOrSplit.point.x, 1f)
        assertEquals(textLine.centerY, joinOrSplit.point.y, 0.5f)
    }

    @Test
    fun `row 5 - standalone caret above text waits for follow-up and inserts space`() {
        // SPen 上方画 ∨ → S Pen
        val caret = caretStroke(centerX = 250f, topY = 172f, apexY = 204f)
        assertTrue(StylusHandwritingGestures.needsCaretFollowUpWait(listOf(caret), density))
        val plan = StylusHandwritingGestures.classify(listOf(caret), density, populatedEditor)
        assertTrue("Expected InsertSpace, got $plan", plan is StylusGesturePlan.InsertSpace)
        val ins = plan as StylusGesturePlan.InsertSpace
        assertEquals(250f, ins.point.x, 0.5f)
        assertEquals(textLine.centerY, ins.point.y, 0.5f)
    }

    @Test
    fun `row 6 - caret plus handwritten S above inserts handwritten text and balances word spaces`() {
        // Galaxy Pen 上方画 ∨ 再在上方写 S → Galaxy S Pen
        val caret = caretStroke(centerX = 260f, topY = 170f, apexY = 202f)
        val letterS = listOf(
            pt(268f, 120f), pt(252f, 124f), pt(250f, 134f),
            pt(266f, 144f), pt(268f, 154f), pt(250f, 160f),
        )
        assertFalse(StylusHandwritingGestures.needsCaretFollowUpWait(listOf(caret, letterS), density))
        val plan = StylusHandwritingGestures.classify(listOf(caret, letterS), density, populatedEditor)
        assertTrue("Expected InsertHandwrittenText, got $plan", plan is StylusGesturePlan.InsertHandwrittenText)
        val ins = plan as StylusGesturePlan.InsertHandwrittenText
        assertEquals(260f, ins.point.x, 0.5f)
        assertEquals(textLine.centerY, ins.point.y, 0.5f)

        // 词间空格两侧对齐：落点偏左 ("GalaxyS Pen") 或偏右 ("Galaxy SPen") 均补成 "Galaxy S Pen"
        assertEquals(
            SpaceBalanceFix.PREPEND_SPACE,
            StylusHandwritingGestures.computeInsertedWordSpaceFix("S", charBeforeInserted = 'y', charAfterInserted = ' '),
        )
        assertEquals(
            SpaceBalanceFix.APPEND_SPACE,
            StylusHandwritingGestures.computeInsertedWordSpaceFix("S", charBeforeInserted = ' ', charAfterInserted = 'P'),
        )
        // 词内补字母（如 Gaxy → Galaxy）与中文插字绝不乱加空格
        assertEquals(
            SpaceBalanceFix.NONE,
            StylusHandwritingGestures.computeInsertedWordSpaceFix("al", charBeforeInserted = 'G', charAfterInserted = 'x'),
        )
        assertEquals(
            SpaceBalanceFix.NONE,
            StylusHandwritingGestures.computeInsertedWordSpaceFix("好", charBeforeInserted = '天', charAfterInserted = '气'),
        )
    }

    @Test
    fun `row 7 - upward arch above space classifies as RemoveSpaceGesture with JoinOrSplit fallback`() {
        // Gal ⌒ axy → Galaxy
        val arch = (0..16).map { i ->
            val t = i.toFloat() / 16f
            val x = 220f + 44f * t
            val y = 202f - 22f * sin(Math.PI * t).toFloat()
            pt(x, y, i * 8L)
        }
        val plan = StylusHandwritingGestures.classify(listOf(arch), density, populatedEditor)
        assertTrue("Expected RemoveSpace, got $plan", plan is StylusGesturePlan.RemoveSpace)
        val rem = plan as StylusGesturePlan.RemoveSpace
        assertEquals(220f, rem.start.x, 0.5f)
        assertEquals(264f, rem.end.x, 0.5f)
        assertEquals(textLine.centerY, rem.start.y, 0.5f)
        assertNotNull(rem.fallbackJoinPoint)

        // 若宿主只声明了 JoinOrSplitGesture，则自动退回中点 JoinOrSplit
        val joinOnlyEditor = populatedEditor.copy(supported = setOf(StylusGestureKind.JOIN_OR_SPLIT))
        val fallbackPlan = StylusHandwritingGestures.classify(listOf(arch), density, joinOnlyEditor)
        assertTrue("Expected JoinOrSplit fallback, got $fallbackPlan", fallbackPlan is StylusGesturePlan.JoinOrSplit)
    }

    @Test
    fun `circle enclosing text on line classifies as SelectGesture`() {
        // 圈选已有文字（A92）
        val loop = (0..24).map { i ->
            val angle = (2.0 * Math.PI * i / 24.0).toFloat()
            pt(310f + 56f * cos(angle), 228f + 26f * sin(angle), i * 8L)
        }
        val plan = StylusHandwritingGestures.classify(listOf(loop), density, populatedEditor)
        assertTrue("Expected Select, got $plan", plan is StylusGesturePlan.Select)
        val sel = plan as StylusGesturePlan.Select
        assertTrue(sel.area.left >= 254f && sel.area.right <= 366f)
    }

    @Test
    fun `normal characters in empty field or empty space after text are never hijacked as gestures`() {
        val emptyEditor = populatedEditor.copy(visibleLines = emptyList(), hasExistingText = false)

        // 空输入框写「一」「1」「v」「n」「0」全部走正常文字识别
        assertNull(StylusHandwritingGestures.classify(listOf(lineStroke(150f, 228f, 260f, 228f)), density, emptyEditor))
        assertNull(StylusHandwritingGestures.classify(listOf(lineStroke(200f, 195f, 200f, 260f)), density, emptyEditor))
        assertNull(StylusHandwritingGestures.classify(listOf(caretStroke(200f, 195f, 240f)), density, emptyEditor))

        // 已有文字右侧空白处（x > 420）接着写「一」「1」「v」「very」「0」「Z」全部走正常文字识别
        assertNull(StylusHandwritingGestures.classify(listOf(lineStroke(435f, 228f, 520f, 228f)), density, populatedEditor))
        assertNull(StylusHandwritingGestures.classify(listOf(lineStroke(450f, 195f, 450f, 260f)), density, populatedEditor))
        assertNull(StylusHandwritingGestures.classify(listOf(caretStroke(455f, 205f, 245f)), density, populatedEditor))

        // 连写 "ve"（第二笔在右侧同一水平线上，不在 ∨ 正上方）绝不误触发插入符
        val vInWord = caretStroke(260f, 210f, 248f)
        val eBesideV = lineStroke(290f, 228f, 315f, 228f)
        assertNull(StylusHandwritingGestures.classify(listOf(vInWord, eBesideV), density, populatedEditor))

        // 写字母 "Z"（虽有两次水平转向但宽高接近正方形）绝不误判成涂抹删除
        val letterZ = lineStroke(260f, 204f, 300f, 204f, 5) +
            lineStroke(300f, 204f, 260f, 250f, 5).drop(1) +
            lineStroke(260f, 250f, 300f, 250f, 5).drop(1)
        assertNull(StylusHandwritingGestures.classify(listOf(letterZ), density, populatedEditor))

        // 写圆底字母 "U" 绝不误判成尖角插入符 ∨
        val letterU = (0..16).map { i ->
            val angle = (Math.PI * i / 16.0).toFloat()
            pt(250f - 18f * cos(angle), 180f + 26f * sin(angle), i * 8L)
        }
        assertNull(StylusHandwritingGestures.detectCaret(letterU, density))
    }

    @Test
    fun `webview fallback synthesizes active line from editorBounds and caret when visibleLineBounds omitted`() {
        val webViewEditor = StylusEditorSnapshot(
            supported = allSupported,
            visibleLines = emptyList(),
            caret = ScreenRect(left = 420f, top = 200f, right = 422f, bottom = 256f),
            editorBounds = ScreenRect(left = 100f, top = 180f, right = 800f, bottom = 280f),
            hasExistingText = true,
            hasTextAfterCursor = false,
        )
        // 光标左侧已有文字上横划 → 删除
        val strikeLeft = lineStroke(250f, 228f, 390f, 228f)
        assertTrue(StylusHandwritingGestures.classify(listOf(strikeLeft), density, webViewEditor) is StylusGesturePlan.Delete)

        // 光标右侧空白处写「一」→ 正常认字（null）
        val oneRight = lineStroke(435f, 228f, 510f, 228f)
        assertNull(StylusHandwritingGestures.classify(listOf(oneRight), density, webViewEditor))
    }

    @Test
    fun `window offset shifts view-local strokes into screen coordinates`() {
        // 状态栏/分屏下墨迹窗左上角在屏幕 (0, 80)，View 内 y=148 对应屏幕 y=228（命中 textLine 200..256）
        val localStroke = lineStroke(260f, 148f, 410f, 148f)
        val screenStrokes = StylusHandwritingGestures.offsetStrokesToScreen(listOf(localStroke), 0f, 80f)
        val plan = StylusHandwritingGestures.classify(screenStrokes, density, populatedEditor)
        assertTrue("Expected Delete after screen offset, got $plan", plan is StylusGesturePlan.Delete)
    }
}
