package com.kingzcheung.xime.settings

import com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 空格两侧标点键的自定义符号：解析、覆盖、以及「没写就回退默认」。 */
class PunctuationKeySymbolsTest {

    @Test fun parseKeepsKnownSlotsAndDropsBadEntries() {
        val parsed = PunctuationKeySymbols.parse(setOf(
            "left.primary\t；",
            "left.alternate\t：",
            "right.primary\t？",
            "right.alternate\t！",
            "left.unknown\t，",          // 不认识的字段
            "middle.primary\t，",        // 不认识的列
            "left.primary\t",            // 空值等于没自定义
            "left.primary\t" + "x".repeat(PunctuationKeySymbols.MAX_VALUE_LENGTH + 1),
            "noTabAtAll",
        ))
        // 同 slot 后面那条被丢掉（超长），先到的有效
        assertEquals("；", parsed["left.primary"])
        assertEquals("：", parsed["left.alternate"])
        assertEquals("？", parsed["right.primary"])
        assertEquals("！", parsed["right.alternate"])
        assertEquals(4, parsed.size)
    }

    @Test fun parseAllowsExactlyTheMaxLength() {
        val value = "x".repeat(PunctuationKeySymbols.MAX_VALUE_LENGTH)
        assertEquals(value, PunctuationKeySymbols.parse(setOf("right.primary\t$value"))["right.primary"])
    }

    @Test fun emptyValuesLeaveTheDefaultsAlone() {
        val default = SpacePunctuationKey("，", "。") to SpacePunctuationKey("。", "，")
        assertEquals(default, PunctuationKeySymbols.override(default, emptyMap()))
    }

    @Test fun onlyWrittenFieldsAreOverridden() {
        val left = SpacePunctuationKey("，", "。")
        val right = SpacePunctuationKey("。", "，")
        // 只改左侧主符号：左侧上滑仍是默认的 。，右侧整键不动
        val (newLeft, newRight) = PunctuationKeySymbols.override(left to right, mapOf("left.primary" to "；"))
        assertEquals(SpacePunctuationKey("；", "。"), newLeft)
        assertEquals(right, newRight)
    }

    @Test fun bothFieldsCanBeReplaced() {
        val (newLeft, newRight) = PunctuationKeySymbols.override(
            SpacePunctuationKey("，", "。") to SpacePunctuationKey("。", "，"),
            mapOf("left.primary" to "、", "left.alternate" to "…", "right.primary" to "?", "right.alternate" to "!"))
        assertEquals(SpacePunctuationKey("、", "…"), newLeft)
        assertEquals(SpacePunctuationKey("?", "!"), newRight)
    }

    @Test fun aKeyThatDoesNotExistStaysAbsentUnlessWritten() {
        // 只开了右侧句号键：左侧是 null
        val (absent, present) = PunctuationKeySymbols.override(
            null to SpacePunctuationKey(".", ","), mapOf("right.primary" to "!"))
        assertNull(absent)
        assertEquals(SpacePunctuationKey("!", ","), present)
    }

    @Test fun writingTheAbsentSideBringsTheKeyBack() {
        // 用户给左侧写了符号：即使推导出来是 null，也要按他写的画出来
        val (left, right) = PunctuationKeySymbols.override(
            null to SpacePunctuationKey(".", ","),
            mapOf("left.primary" to "；", "left.alternate" to "："))
        assertEquals(SpacePunctuationKey("；", "："), left)
        assertEquals(SpacePunctuationKey(".", ","), right)
    }

    @Test fun writtenReportsOnlyTheFieldsTheUserTyped() {
        val values = mapOf("left.primary" to "；")
        assertEquals("；" to null, PunctuationKeySymbols.written(values, "left"))
        assertNull(PunctuationKeySymbols.written(values, "right"))
    }

    @Test fun labelsReadLikeTheSettingsPage() {
        assertEquals("左侧 主符号", PunctuationKeySymbols.label("left.primary"))
        assertEquals("右侧 上滑符号", PunctuationKeySymbols.label("right.alternate"))
    }

    @Test fun slotsCoverBothKeysAndBothFields() {
        assertEquals(listOf("left.primary", "left.alternate", "right.primary", "right.alternate"),
            PunctuationKeySymbols.slotIds())
    }
}
