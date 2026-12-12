package com.kingzcheung.xime.ui.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 候选行右边缘淡出（用户反馈：三个字的候选最后那个字被切在栏边，看成两个字）。
 * 只测纯几何：淡出多宽、什么时候该画。
 */
class CandidateEdgeFadeTest {
    @Test fun scrollEndAndPaddingDoNotObscureTheLastWord() {
        assertFalse(candidateTailClipped(2, 3, 275, 4, 300))
        assertFalse(candidateTailClipped(2, 3, 304, 4, 300))
        assertTrue(candidateTailClipped(2, 3, 305, 4, 300))
        assertTrue(candidateTailClipped(0, 1, 400, 4, 300))
        assertTrue(candidateTailClipped(1, 3, 280, 4, 300))
    }


    @Test fun fadeWidthIsTheConfiguredWidthWhenTheRowIsWideEnough() {
        assertEquals(44f, candidateEdgeFadeWidthPx(rowWidthPx = 600f, fadeWidthPx = 44f), 0f)
    }

    @Test fun fadeNeverExceedsTheRowItself() {
        // 很窄的候选行（悬浮小窗）：淡出缩到整行宽，不会画到行外
        assertEquals(20f, candidateEdgeFadeWidthPx(rowWidthPx = 20f, fadeWidthPx = 44f), 0f)
    }

    @Test fun degenerateInputsYieldNoFade() {
        assertEquals(0f, candidateEdgeFadeWidthPx(0f, 44f), 0f)
        assertEquals(0f, candidateEdgeFadeWidthPx(-10f, 44f), 0f)
        assertEquals(0f, candidateEdgeFadeWidthPx(600f, 0f), 0f)
        assertEquals(0f, candidateEdgeFadeWidthPx(Float.NaN, 44f), 0f)
        assertEquals(0f, candidateEdgeFadeWidthPx(600f, Float.POSITIVE_INFINITY), 0f)
    }

    @Test fun fadeIsDrawnOnlyWhenTheTailIsActuallyClipped() {
        // 关掉（候选全部放得下）：不画，否则会把最后一个候选也擦淡
        assertFalse(candidateEdgeFadeVisible(enabled = false, rowWidthPx = 600f, fadeWidthPx = 44f))
        // 开着（右边还有被裁的内容）：画
        assertTrue(candidateEdgeFadeVisible(enabled = true, rowWidthPx = 600f, fadeWidthPx = 44f))
    }

    @Test fun fadeIsNotDrawnOnADegenerateRow() {
        assertFalse(candidateEdgeFadeVisible(enabled = true, rowWidthPx = 0f, fadeWidthPx = 44f))
        assertFalse(candidateEdgeFadeVisible(enabled = true, rowWidthPx = 600f, fadeWidthPx = 0f))
    }
}
