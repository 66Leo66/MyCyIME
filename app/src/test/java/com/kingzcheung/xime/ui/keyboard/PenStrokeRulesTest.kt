package com.kingzcheung.xime.ui.keyboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 笔在键盘上：点键还是写字、防手掌（12-13 他：手指打字、笔写字）。 */
class PenStrokeRulesTest {
    @Test fun penTapWithJitterStaysATap() {
        val claim = PenStrokeClaim(claimPx = 30f, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(105f, 104f, 40))
        assertFalse(claim.claimed)
    }

    @Test fun penMovingFarEnoughIsWriting() {
        val claim = PenStrokeClaim(claimPx = 30f, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(115f, 100f, 30))
        assertTrue(claim.move(131f, 100f, 60))
        assertTrue(claim.claimed)
        assertFalse("只在确认那一下返回 true", claim.move(160f, 100f, 80))
    }

    @Test fun holdThenMoveIsLeftToLongPress() {
        val claim = PenStrokeClaim(claimPx = 30f, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(140f, 100f, 400))
        assertTrue(claim.abandoned)
        assertFalse(claim.move(200f, 100f, 420))
        assertFalse(claim.claimed)
    }

    @Test fun palmIsRejectedWhilePenIsDownAndShortlyAfter() {
        val palm = KeyboardPalmGuard(windowMs = 400)
        assertFalse(palm.rejectsTouch(1_000))
        palm.pen(pressed = true, now = 1_000)
        assertTrue(palm.rejectsTouch(5_000))
        palm.pen(pressed = false, now = 5_000)
        assertTrue(palm.rejectsTouch(5_300))
        assertFalse("写完马上用手指点空格要能点", palm.rejectsTouch(5_400))
    }

    @Test fun hoveringPenRejectsPalm() {
        val palm = KeyboardPalmGuard(windowMs = 400)
        palm.pen(pressed = false, now = 2_000)
        assertTrue(palm.rejectsTouch(2_100))
        assertFalse(palm.rejectsTouch(2_500))
    }

    @Test fun penClaimThresholdCatchesShortFirstStrokesWithoutEatingTaps() {
        // 5.5dp 接管阈值：短首笔（如 6dp 的点/撇）立即可起笔，微抖点按（2dp）仍算点键
        assertTrue(PEN_CLAIM_DP in 4.5f..6.5f)
        val density = 3f
        val claim = PenStrokeClaim(claimPx = PEN_CLAIM_DP * density, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(104f, 103f, 20))
        assertTrue(claim.move(118f, 102f, 45))
    }
}
