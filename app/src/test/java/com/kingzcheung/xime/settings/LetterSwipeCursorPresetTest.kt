package com.kingzcheung.xime.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G 键四向滑动移光标（用户 12-02）：左/右移一个字、上/下移一行。
 * 只测绑定逻辑：预设怎么填、怎么取消、不影响别的键。
 */
class LetterSwipeCursorPresetTest {

    @Test fun cursorActionsAreOfferableInTheDropdown() {
        // 设置页的下拉直接读这个表，四个动作必须在里面
        for (action in listOf("arrow_left", "arrow_right", "arrow_up", "arrow_down")) {
            assertTrue("缺少动作 $action", LetterSwipeBindings.actions.containsKey(action))
        }
        assertEquals("光标左移", LetterSwipeBindings.actions["arrow_left"])
        assertEquals("光标右移", LetterSwipeBindings.actions["arrow_right"])
        assertEquals("光标上移", LetterSwipeBindings.actions["arrow_up"])
        assertEquals("光标下移", LetterSwipeBindings.actions["arrow_down"])
    }

    @Test fun presetFillsAllFourDirectionsOnG() {
        val bound = LetterSwipeBindings.withCursorPreset(emptyMap())
        assertEquals("arrow_left", bound["g.left"])
        assertEquals("arrow_right", bound["g.right"])
        assertEquals("arrow_up", bound["g.up"])
        assertEquals("arrow_down", bound["g.down"])
        assertTrue(LetterSwipeBindings.hasCursorPreset(bound))
    }

    @Test fun presetSurvivesTheParser() {
        // 预设写进去的值必须能通过 parse（否则重启后失效）
        val encoded = LetterSwipeBindings.withCursorPreset(emptyMap())
            .map { (slot, value) -> "$slot\t$value" }.toSet()
        val parsed = LetterSwipeBindings.parseForTest(encoded)
        assertEquals(encoded, parsed.map { (slot, value) -> "$slot\t$value" }.toSet())
        assertTrue(LetterSwipeBindings.hasCursorPreset(parsed))
    }

    @Test fun presetDoesNotTouchOtherKeys() {
        val existing = mapOf("z.down" to "undo", "g.left" to "copy", "x.up" to "paste")
        val bound = LetterSwipeBindings.withCursorPreset(existing)
        // 别的键、别的方向原样
        assertEquals("undo", bound["z.down"])
        assertEquals("paste", bound["x.up"])
        // G 自己的四个方向被覆盖（连原来那个 copy 也换掉）
        assertEquals("arrow_left", bound["g.left"])
        assertEquals("arrow_down", bound["g.down"])
    }

    @Test fun disablingRemovesOnlyTheCursorBindings() {
        val bound = LetterSwipeBindings.withCursorPreset(mapOf("z.down" to "undo"))
        val cleared = LetterSwipeBindings.withoutCursorPreset(bound)
        assertFalse(LetterSwipeBindings.hasCursorPreset(cleared))
        assertTrue("G" in listOf("G") && cleared.keys.none { it.startsWith("g.") })
        assertEquals("undo", cleared["z.down"])
    }

    @Test fun hasCursorPresetIsFalseWhenOnlySomeDirectionsAreSet() {
        val partial = mapOf("g.left" to "arrow_left", "g.right" to "arrow_right")
        assertFalse(LetterSwipeBindings.hasCursorPreset(partial))
        assertFalse(LetterSwipeBindings.hasCursorPreset(emptyMap()))
    }

    @Test fun cursorPresetIgnoresTheReverseSymbolSwipeSetting() {
        // 上下滑就是上下移，不跟「反转上下滑方向」：四个方向固定
        assertEquals("arrow_up", LetterSwipeBindings.cursorPresetActions["up"])
        assertEquals("arrow_down", LetterSwipeBindings.cursorPresetActions["down"])
    }

    /** 用户 12-02：G 键设成四向移光标后，键上不要「光标上」「光标下」这些标签。 */
    @Test fun cursorActionsWriteNoLabelOnTheKey() {
        val bound = LetterSwipeBindings.withCursorPreset(emptyMap())
        for (reverse in listOf(false, true)) {
            val (up, down) = LetterSwipeBindings.cornerLabels(bound, "g", reverse)
            // 上下两个角标位置都不写动作名（照常显示符号）
            assertNull("reverse=$reverse 上方不该写动作名", up)
            assertNull("reverse=$reverse 下方不该写动作名", down)
        }
        // 滑动时的键面提示也是空的
        assertNull(LetterSwipeBindings.cornerHint("arrow_left"))
        assertNull(LetterSwipeBindings.cornerHint("arrow_right"))
        assertNull(LetterSwipeBindings.cornerHint("arrow_up"))
        assertNull(LetterSwipeBindings.cornerHint("arrow_down"))
    }

    /** 别的动作照旧写名字，不受影响。 */
    @Test fun otherActionsStillWriteTheirLabel() {
        assertEquals("撤销", LetterSwipeBindings.cornerHint("undo"))
        assertEquals("复制", LetterSwipeBindings.cornerHint("copy"))
        assertEquals("自定义", LetterSwipeBindings.cornerHint("text:自定义"))
        assertNull(LetterSwipeBindings.cornerHint(null))
        // cornerLabels 返回的是「键面上方角标, 键面下方角标」，方向由 reverse 决定：
        // 默认（reverse=false）上方角标对应下滑、下方角标对应上滑。
        val mixed = mapOf("g.up" to "arrow_up", "g.down" to "undo")
        val (upper, lower) = LetterSwipeBindings.cornerLabels(mixed, "g", reverse = false)
        assertEquals("上方角标是下滑那格 → 撤销", "撤销", upper)
        assertNull("下方角标是上滑那格 → 移光标不写", lower)
    }
}
