package com.kingzcheung.xime.rime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** 统一辅助码（12-01）：键盘这边记的条件，和字表算出的“对得上的字”。引擎那边见 tools/ime_lab/host_replay/AuxCodeProbe.java。 */
class AuxCodeSessionTest {
    // 这个问题我们需要再讨论一下（全拼）：zai 结束在第 23 个字母。
    private val sentence = "zhegewentiwomenxuyaozaitaolunyixia"
    private val upToZai = sentence.substring(0, 23)

    @Test fun conditionSitsAtTheSyllableWhereAuxWasPressed() {
        val s = AuxCodeSession()
        assertTrue(s.toggle(upToZai))
        assertTrue(s.isOpen)
        assertTrue(s.add('k')); assertTrue(s.add('y'))
        assertFalse("形码最多两码", s.add('x'))
        s.close()
        assertEquals(listOf(AuxCodeSession.Condition(23, "ky")), s.conditions())
        assertEquals("23\tKY", s.spec { it.uppercase() })
        // 接着打后面的拼音，条件还在原处。
        assertFalse(s.prune(sentence))
        assertEquals(23, s.conditions().single().offset)
    }

    /** 12-13（GitHub 991）：键盘上划的笔画、展开页笔画行走同一条条件，不打开补码态，后面的字母照常是拼音，退格一笔一笔退。 */
    @Test fun swipedStrokesJoinTheSameConditionWithoutOpeningAux() {
        val s = AuxCodeSession()
        assertTrue(s.addStrokeAtEnd("zai", 'H'))
        assertTrue(s.addStrokeAtEnd("zai", 'S'))
        assertFalse(s.isOpen)
        assertEquals(listOf(AuxCodeSession.Condition(3, "HS")), s.conditions())
        assertEquals("辅 一丨", s.label())
        assertFalse(s.addStrokeAtEnd("zai", 'x'))
        assertFalse(s.addStrokeAtEnd("", 'H'))
        // 接着打下一个字：条件留在「在」上。
        assertTrue(s.addStrokeAtEnd("zaitao", 'P'))
        assertEquals(listOf(AuxCodeSession.Condition(3, "HS"), AuxCodeSession.Condition(6, "P")), s.conditions())
        assertTrue(s.backspace("zaitao"))
        assertEquals(listOf(AuxCodeSession.Condition(3, "HS")), s.conditions())
        // 「辅」开着时划的笔画加进开着的那条。
        val open = AuxCodeSession()
        assertTrue(open.toggle("zai"))
        assertTrue(open.addStrokeAtEnd("zai", 'N'))
        assertTrue(open.isOpen)
        assertEquals(listOf(AuxCodeSession.Condition(3, "N")), open.conditions())
    }

    @Test fun padStaysOpenAcrossDeletingPinyin() {
        // 12-13 走查 N3：小键盘删空码后不收，删拼音后在新的结尾重开（控制器按 openCodesEmpty 决定，prune+toggle 挪位置）。
        val s = AuxCodeSession()
        assertTrue(s.toggle("shi"))
        assertTrue(s.openCodesEmpty())
        assertTrue(s.add('P'))
        assertFalse(s.openCodesEmpty())
        assertTrue(s.backspace("shi"))
        assertTrue(s.isOpen)
        assertTrue(s.openCodesEmpty())
        assertEquals("辅 _", s.label())
        // 控制器把这一下交给拼音：删成 sh，条件位置够不着，收起；再在新结尾开。
        assertTrue(s.prune("sh"))
        assertFalse(s.isOpen)
        assertFalse(s.openCodesEmpty())
        assertTrue(s.toggle("sh"))
        assertEquals(2, s.openOffset)
        // 上屏后（输入为空）全部清掉，标签为空。
        assertTrue(s.prune(""))
        assertTrue(s.isEmpty)
        assertEquals("", s.label())
    }

    @Test fun backspacePastTheConditionDropsIt() {
        val s = AuxCodeSession()
        s.toggle(upToZai); s.add('4'); s.close()
        assertTrue(s.prune(upToZai.dropLast(1)))
        assertTrue(s.isEmpty)
        // 再打回来也不会回来。
        assertFalse(s.prune(upToZai))
        assertTrue(s.isEmpty)
    }

    @Test fun changedInputBeforeTheConditionDropsIt() {
        val s = AuxCodeSession()
        s.toggle(upToZai); s.add('4'); s.close()
        assertTrue(s.prune("x" + upToZai.drop(1)))
        assertTrue(s.isEmpty)
    }

    @Test fun commitClearsEverything() {
        val s = AuxCodeSession()
        s.toggle(upToZai); s.add('H')
        assertTrue(s.prune(""))
        assertTrue(s.isEmpty)
        assertEquals("", s.label())
    }

    @Test fun backspaceRemovesAuxCodesBeforePinyin() {
        val s = AuxCodeSession()
        s.toggle(upToZai); s.add('H'); s.add('S'); s.add('3')
        assertTrue(s.backspace(upToZai))
        assertEquals("HS", s.conditions().single().codes)
        assertTrue(s.backspace(upToZai)); assertTrue(s.backspace(upToZai))
        assertTrue("退空后再退一次收起", s.backspace(upToZai))
        assertFalse(s.isOpen)
        assertFalse("没东西可退，删拼音", s.backspace(upToZai))
        // 收起的条件就在输入结尾：退格先退它。
        s.toggle(upToZai); s.add('4'); s.close()
        assertTrue(s.backspace(upToZai))
        assertTrue(s.isEmpty)
        // 数字键直接打声调（如 ma3 / ma8）：退格第一下只删声调、不删字母，第二下才返回 false 让引擎删字母。
        assertTrue(s.addToneAtEnd("ma", '3'))
        assertEquals("辅 ˇ", s.label())
        assertTrue(s.backspace("ma"))
        assertTrue(s.isEmpty)
        assertFalse(s.backspace("ma"))
        // 大写字母直接打形码（如 xiaoLD）：两码形码按退格逐码回删，两下后才返回 false 删字母。
        assertTrue(s.addShapeAtEnd("xiao", 'l'))
        assertTrue(s.addShapeAtEnd("xiao", 'd'))
        assertEquals("辅 ld", s.label())
        assertTrue(s.backspace("xiao"))
        assertEquals("辅 l", s.label())
        assertTrue(s.backspace("xiao"))
        assertTrue(s.isEmpty)
        assertFalse(s.backspace("xiao"))
        // 分号引导输满两码自动收起（如 he;dn）：第一下退格删 n 并重开补码（可立即改输 k），第二下删 d，第三下退出引导态。
        assertTrue(s.toggle("he"))
        assertTrue(s.add('d')); assertTrue(s.add('n')); s.autoClose()
        assertFalse(s.isOpen)
        assertEquals("辅 dn", s.label())
        assertTrue(s.backspace("he"))
        assertTrue("自动收起后退格重开补码，可直接改第二码", s.isOpen)
        assertEquals("辅 d_", s.label())
        assertTrue(s.backspace("he"))
        assertEquals("辅 _", s.label())
        assertTrue(s.backspace("he"))
        assertTrue(s.isEmpty)
        assertFalse(s.backspace("he"))
    }

    @Test fun toneReplacesToneAndTwoConditionsCoexist() {
        val s = AuxCodeSession()
        s.toggle(sentence.substring(0, 17)); s.add('2'); s.add('1'); s.close()
        s.toggle(upToZai); s.add('4'); s.close()
        assertEquals(listOf(AuxCodeSession.Condition(17, "1"), AuxCodeSession.Condition(23, "4")), s.conditions())
        assertEquals("辅 ˉ·ˋ", s.label())
        assertTrue(s.addToneAtEnd(upToZai, '3'))
        assertEquals("3", s.conditions().last().codes)
    }

    @Test fun labelShowsStrokesTonesAndTheOpenOne() {
        val s = AuxCodeSession()
        s.toggle(upToZai)
        assertEquals("辅 _", s.label())
        s.add('H'); s.add('N'); s.add('4')
        assertEquals("辅 一丶ˋ_", s.label())
        s.close()
        assertEquals("辅 一丶ˋ", s.label())
    }

    @Test fun emptyOpenConditionWritesNothing() {
        val s = AuxCodeSession()
        s.toggle(upToZai)
        assertEquals("", s.spec { it })
        s.close()
        assertTrue(s.isEmpty)
    }

    private fun asset(path: String): java.io.InputStream {
        val generated = File("build/generated/stroke-assets/$path")
        if (generated.isFile) return generated.inputStream()
        val file = File("src/main/assets/$path")
        return if (file.isFile) file.inputStream() else java.io.ByteArrayInputStream(ByteArray(0))
    }

    @Test fun toneTableReadsEveryReading() {
        assertEquals("在" to (1 shl 4), AuxCodeTables.parseToneLine("在\tzài"))
        assertEquals(5, AuxCodeTables.toneOf("de"))
        val bits = AuxCodeTables.parseToneLine("了\tle/liǎo")!!.second
        assertEquals((1 shl 5) or (1 shl 3), bits)
        assertNull(AuxCodeTables.parseToneLine("# 注释"))
    }

    @Test fun tonesFilterCharacters() {
        val t = AuxCodeTables.load(::asset, null)
        val fourth = t.allowed("4")!!
        assertTrue('在' in fourth && '再' in fourth && '是' in fourth)
        assertFalse('时' in fourth)
        assertNull("没选形码表时形码对不上任何字", t.allowed("ky"))
        assertNull(t.allowed(""))
    }

    @Test fun shapeTablesFilterCharacters() {
        val zrm = AuxCodeTables.load(::asset, "cyime_aux_zrm")
        assertTrue(zrm.hasShapes)
        assertTrue('好' in zrm.allowed("nz")!!)   // 自然码：女子
        val flypy = AuxCodeTables.load(::asset, "cyime_aux_flypy")
        assertTrue('我' in flypy.allowed("pd")!!)
        assertTrue('好' in flypy.allowed("nz")!!)
        // 形码 + 声调一起：3 声的 hao 留着好，4 声的号去掉。
        val both = flypy.allowed("n3")!!
        assertTrue('好' in both)
    }

    @Test fun autoTableListsTwoLetterAndFirstLetterCodes() {
        val rows = AuxCodeTables.load(::asset, "cyime_aux_flypy").autoTable().lineSequence()
            .filter { it.isNotEmpty() }.associate { it.substringBefore('\t') to it.substringAfter('\t') }
        assertTrue('再' in rows.getValue("ar"))   // 小鹤形码：再 ar
        assertTrue('再' in rows.getValue("a"))
        assertTrue(rows.keys.all { it.length in 1..2 && it.all { c -> c in 'a'..'z' } })
        assertEquals("", AuxCodeTables.load(::asset, null).autoTable())
    }

    @Test fun strokesFilterCharacters() {
        assumeTrue("笔画表是构建时生成的", File("build/generated/stroke-assets/rime_chinese/stroke.dict.yaml").isFile)
        val t = AuxCodeTables.load(::asset, null)
        assertTrue('再' in t.allowed("H")!!)
        assertFalse('再' in t.allowed("S")!!)
        assertTrue('再' in t.allowed("HS4")!!)
    }
}
