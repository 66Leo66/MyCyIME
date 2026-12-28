package com.kingzcheung.xime.handwriting

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class JapaneseVisualAndReadingsTest {
    private fun asset(name: String): File =
        listOf("src/main/assets/handwriting/$name", "app/src/main/assets/handwriting/$name")
            .map(::File).first { it.isFile }

    private val bank by lazy {
        JapaneseVisualMatcher.parseBytes(asset("japanese_visual_v1.bin").readBytes())!!
    }

    private val readings by lazy {
        asset("japanese_kanji_readings.tsv").useLines(Charsets.UTF_8) { JapaneseKanjiReadings.parse(it) }
    }

    private fun loadFirstStrokeVariant(file: String, ch: String): List<List<Pair<Float, Float>>> {
        val chars = JSONObject(asset(file).readText(Charsets.UTF_8)).getJSONObject("chars")
        val st = chars.getJSONArray(ch).getJSONArray(0)
        return (0 until st.length()).map { j ->
            val pts = st.getJSONArray(j)
            (0 until pts.length()).map { k ->
                pts.getJSONArray(k).let { p -> p.getDouble(0).toFloat() to p.getDouble(1).toFloat() }
            }
        }
    }

    @Test fun visualBankCoversCoreJapaneseKanjiAndKana() {
        assertTrue("visual bank should have >= 3400 chars, got ${bank.count}", bank.count >= 3400)
        val labelSet = bank.labels.toHashSet()
        for (ch in listOf("込", "働", "辻", "駅", "広", "図", "辺", "態", "鯖", "気", "楽", "発", "漢", "語", "車", "あ", "ぬ", "ツ", "シ")) {
            assertTrue("missing $ch from visual bank", ch in labelSet)
        }
    }

    @Test fun visualMatcherIsStrokeOrderAndDirectionInvariant() {
        val testCases = listOf(
            "japanese_kanji_strokes.json" to "込",
            "japanese_kanji_strokes.json" to "働",
            "japanese_kanji_strokes.json" to "辻",
            "kana_default_strokes.json" to "あ",
            "kana_default_strokes.json" to "ぬ",
            "kana_default_strokes.json" to "ツ",
            "kana_default_strokes.json" to "シ",
        )
        for ((file, ch) in testCases) {
            val canonical = loadFirstStrokeVariant(file, ch)
            val reversedOrder = canonical.reversed()
            val reversedDirs = canonical.map { it.reversed() }.reversed()
            val splitStrokes = canonical.flatMap { s ->
                if (s.size >= 4) {
                    val mid = s.size / 2
                    listOf(s.subList(0, mid + 1), s.subList(mid, s.size))
                } else listOf(s)
            }

            assertEquals("$ch canonical top1", ch, bank.match(canonical, 5).first().first)
            assertEquals("$ch reversed-order top1", ch, bank.match(reversedOrder, 5).first().first)
            assertEquals("$ch reversed-dir top1", ch, bank.match(reversedDirs, 5).first().first)
            val splitTop5 = bank.match(splitStrokes, 5).map { it.first }
            assertTrue("$ch split-strokes should be in top5, got $splitTop5", ch in splitTop5)
        }
    }

    @Test fun shinjitaiPrecomputedTemplatesDecodeAndCoverMissingJapaneseKanji() {
        val metaText = asset("japanese_shinjitai_och.json").readText(Charsets.UTF_8)
        val bin = asset("japanese_shinjitai_och.bin").readBytes()
        val sha = JSONObject(metaText).let { o ->
            o.optJSONArray("model_sha256")?.getString(0) ?: o.getString("model_sha256")
        }
        val rows = HandwritingTemplates.decodePrecomputed(metaText, bin, sha)
        assertNotNull("shinjitai templates failed to decode", rows)
        val labels = rows!!.map { it.first }.toSet()
        assertTrue("expected >= 1000 shinjitai kanji, got ${labels.size}", labels.size >= 1000)
        for (ch in listOf("駅", "広", "図", "辺", "態", "鯖", "気", "楽", "発", "漢", "語", "読", "車")) {
            assertTrue("missing shinjitai template for $ch", ch in labels)
        }
    }

    @Test fun adaptiveFusionRescuesReversedOrderAndWorksWithout1D() {
        // 1) No 1D scores (e.g., ochwpro not installed): 2D visual still works
        val visOnly = HandwritingTemplates.fuseJapanese(
            scores1d = emptyMap(),
            visual2d = listOf("込" to 0.92f, "辺" to 0.71f),
            topK = 5,
        )
        assertEquals("込", visOnly.first().first)
        assertTrue(visOnly.first().second in 0.5f..1.0f)

        // 2) Low-confidence noisy 1D (simulating reversed stroke order) + strong 2D: rescues 2D top1 into top-3
        val rescued = HandwritingTemplates.fuseJapanese(
            scores1d = mapOf("甲" to 0.55f, "乙" to 0.54f, "丙" to 0.53f, "丁" to 0.52f),
            visual2d = listOf("込" to 0.88f, "迅" to 0.50f),
            topK = 5,
        )
        assertTrue("2D top1 should be rescued into top3, got $rescued", rescued.take(3).any { it.first == "込" })

        // 3) High-confidence agreeing 1D + 2D ranks top1 cleanly
        val agreed = HandwritingTemplates.fuseJapanese(
            scores1d = mapOf("駅" to 0.86f, "駄" to 0.62f),
            visual2d = listOf("駅" to 0.85f, "駆" to 0.60f),
            topK = 5,
        )
        assertEquals("駅", agreed.first().first)
    }

    @Test fun kanjiReadingsProvideShortCommentsAndDetailedInfo() {
        val komu = readings.lookup("込".codePointAt(0))
        assertNotNull(komu)
        assertEquals(5, komu!!.strokes)
        assertTrue(komu.kunReadings.contains("こ.む"))

        val eki = readings.lookup("駅".codePointAt(0))
        assertNotNull(eki)
        assertTrue(eki!!.onReadings.contains("エキ"))

        val saba = readings.lookup("鯖".codePointAt(0))
        assertNotNull(saba)
        assertTrue(saba!!.kunReadings.contains("さば"))

        // Kana returns empty comment so kana candidates stay clean
        assertEquals("", JapaneseKanjiReadings.shortComment(readings, "あ"))
        assertTrue(JapaneseKanjiReadings.shortComment(readings, "広").isNotEmpty())
    }
}
