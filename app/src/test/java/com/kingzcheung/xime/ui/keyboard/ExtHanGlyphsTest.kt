package com.kingzcheung.xime.ui.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 候选里手机字体缺字形的字才换补字字体（12-14：𰻝𰻝面 在九键展开候选里是方框）。 */
class ExtHanGlyphsTest {
    @Test fun ordinaryCandidatesSkipFontLookup() {
        assertFalse(ExtHanGlyphs.mayNeed("常常面"))
        assertFalse(ExtHanGlyphs.mayNeed("abc 你好"))
        assertTrue(ExtHanGlyphs.mayNeed("𰻝𰻝面")) // 𰻝𰻝面
        assertTrue(ExtHanGlyphs.mayNeed("鿶"))
    }

    @Test fun onlyMissingGlyphsAreMarkedAndNeighboursMerge() {
        val biang = "𰻝" // 𰻝 U+30EDD
        var asked = 0
        val ranges = ExtHanGlyphs.missingRanges("$biang${biang}面") { asked++; it == 0x30EDD }
        assertEquals(listOf(0 until 4), ranges)
        assertEquals(2, asked)
        // 系统字体有的扩展区字（𬌗 在 Noto CJK 里）不换。
        assertEquals(emptyList<IntRange>(), ExtHanGlyphs.missingRanges("𬌗") { false })
        // 编号前缀（实体键盘候选「1 𰻝」）后面的下标要对。
        assertEquals(listOf(2 until 4), ExtHanGlyphs.missingRanges("1 $biang") { true })
    }
}
