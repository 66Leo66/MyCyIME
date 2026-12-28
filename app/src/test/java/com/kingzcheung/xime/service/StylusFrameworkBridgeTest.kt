package com.kingzcheung.xime.service

import android.app.Application
import android.graphics.Matrix
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.DeleteGesture
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.HandwritingGesture
import android.view.inputmethod.InsertGesture
import android.view.inputmethod.JoinOrSplitGesture
import android.view.inputmethod.RemoveSpaceGesture
import android.view.inputmethod.SelectGesture
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class StylusFrameworkBridgeTest {

    @Test
    fun `supportedKinds maps Android 14 EditorInfo handwriting gesture classes`() {
        val info = EditorInfo().apply {
            supportedHandwritingGestures = listOf(
                DeleteGesture::class.java,
                InsertGesture::class.java,
                JoinOrSplitGesture::class.java,
                RemoveSpaceGesture::class.java,
                SelectGesture::class.java,
            )
        }
        val kinds = StylusGestureFrameworkBridge.supportedKinds(info)
        assertEquals(
            setOf(
                StylusGestureKind.DELETE,
                StylusGestureKind.INSERT,
                StylusGestureKind.JOIN_OR_SPLIT,
                StylusGestureKind.REMOVE_SPACE,
                StylusGestureKind.SELECT,
            ),
            kinds,
        )
    }

    @Test
    fun `visibleLinesOnScreen transforms local line bounds by CursorAnchorInfo matrix`() {
        val matrix = Matrix().apply { setTranslate(40f, 120f) }
        val anchor = CursorAnchorInfo.Builder()
            .setMatrix(matrix)
            .addVisibleLineBounds(10f, 20f, 310f, 68f)
            .build()
        val lines = StylusGestureFrameworkBridge.visibleLinesOnScreen(anchor)
        assertEquals(1, lines.size)
        assertEquals(ScreenRect(50f, 140f, 350f, 188f), lines[0])
    }

    @Test
    fun `buildGesture constructs framework gestures without polluting fallbackText`() {
        val del = StylusGestureFrameworkBridge.buildGesture(
            StylusGesturePlan.Delete(ScreenRect(10f, 20f, 100f, 50f), isScribble = false),
        ) as DeleteGesture
        assertEquals(HandwritingGesture.GRANULARITY_CHARACTER, del.granularity)
        assertNull(del.fallbackText)
        assertEquals(10f, del.deletionArea.left, 0.01f)
        assertEquals(100f, del.deletionArea.right, 0.01f)

        val join = StylusGestureFrameworkBridge.buildGesture(
            StylusGesturePlan.JoinOrSplit(ScreenPoint(88f, 44f)),
        ) as JoinOrSplitGesture
        assertEquals(88f, join.joinOrSplitPoint.x, 0.01f)
        assertEquals(44f, join.joinOrSplitPoint.y, 0.01f)
        assertNull(join.fallbackText)

        val rem = StylusGestureFrameworkBridge.buildGesture(
            StylusGesturePlan.RemoveSpace(ScreenPoint(60f, 44f), ScreenPoint(95f, 44f), ScreenPoint(77.5f, 44f)),
        ) as RemoveSpaceGesture
        assertEquals(60f, rem.startPoint.x, 0.01f)
        assertEquals(95f, rem.endPoint.x, 0.01f)

        val insSpace = StylusGestureFrameworkBridge.buildGesture(
            StylusGesturePlan.InsertSpace(ScreenPoint(72f, 44f)),
        ) as InsertGesture
        assertEquals(" ", insSpace.textToInsert)

        val insWord = StylusGestureFrameworkBridge.buildGesture(
            StylusGesturePlan.InsertHandwrittenText(ScreenPoint(72f, 44f)),
            insertedText = "S",
        ) as InsertGesture
        assertEquals("S", insWord.textToInsert)

        val sel = StylusGestureFrameworkBridge.buildGesture(
            StylusGesturePlan.Select(ScreenRect(30f, 20f, 120f, 50f)),
        ) as SelectGesture
        assertEquals(HandwritingGesture.GRANULARITY_CHARACTER, sel.granularity)
    }

    @Test
    fun `applyWordSpaceBalanceIfNeeded repairs GalaxyS Pen and Galaxy SPen into Galaxy S Pen`() {
        val view = View(ApplicationProvider.getApplicationContext())

        // Case A: 宿主把 "S" 插在空格左边 → "GalaxyS Pen"（光标在 S 后、空格前）
        val editableLeft = SpannableStringBuilder("GalaxyS Pen")
        Selection.setSelection(editableLeft, 7)
        val icLeft = object : BaseInputConnection(view, true) {
            override fun getEditable() = editableLeft
        }
        StylusGestureFrameworkBridge.applyWordSpaceBalanceIfNeeded(icLeft, "S")
        assertEquals("Galaxy S Pen", editableLeft.toString())

        // Case B: 宿主把 "S" 插在空格右边 → "Galaxy SPen"（光标在 S 后、P 前）
        val editableRight = SpannableStringBuilder("Galaxy SPen")
        Selection.setSelection(editableRight, 8)
        val icRight = object : BaseInputConnection(view, true) {
            override fun getEditable() = editableRight
        }
        StylusGestureFrameworkBridge.applyWordSpaceBalanceIfNeeded(icRight, "S")
        assertEquals("Galaxy S Pen", editableRight.toString())

        // Case C: 单词内部补字母（"Gaxy" 插 "al" → "Galaxy"）绝不加多余空格
        val editableInWord = SpannableStringBuilder("Galaxy")
        Selection.setSelection(editableInWord, 3)
        val icInWord = object : BaseInputConnection(view, true) {
            override fun getEditable() = editableInWord
        }
        StylusGestureFrameworkBridge.applyWordSpaceBalanceIfNeeded(icInWord, "al")
        assertEquals("Galaxy", editableInWord.toString())
    }

    @Test
    fun `TrackedInputConnection invalidates EditorTextMemory on performHandwritingGesture`() {
        val view = View(ApplicationProvider.getApplicationContext())
        val editable = SpannableStringBuilder("Galaxy S Pen")
        Selection.setSelection(editable, editable.length)
        val raw = object : BaseInputConnection(view, true) {
            override fun getEditable() = editable
        }
        val tracked = TrackedInputConnection(raw)
        tracked.memory.started(editable.length, editable.length, enabled = true)
        assertEquals("Galaxy S Pen", tracked.getTextBeforeCursor(20, 0)?.toString())

        // 模拟宿主通过手写手势删掉了 " S Pen"
        val gesture = DeleteGesture.Builder()
            .setGranularity(HandwritingGesture.GRANULARITY_CHARACTER)
            .setDeletionArea(android.graphics.RectF(0f, 0f, 100f, 40f))
            .build()
        tracked.performHandwritingGesture(gesture, null, null)
        editable.delete(6, 12)
        Selection.setSelection(editable, 6)

        // 若未调用 memory.edited()，此处会读到过期的 "Galaxy S Pen"
        assertEquals("Galaxy", tracked.getTextBeforeCursor(20, 0)?.toString())
        assertTrue(true)
    }
}
