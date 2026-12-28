package com.kingzcheung.xime.handwriting

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 整词英文手写解码时能出的记号：字母和 . , ? !，不出数字、公式命令和其它符号。 */
class EnglishWordRecognizerTest {
    @Test fun lettersAndSentencePunctuationAreAllowed() {
        for (t in listOf("a", "Z", ".", ",", "?", "!")) assertTrue(t, EnglishWordRecognizer.allowed(t))
    }

    @Test fun digitsCommandsAndOtherSymbolsAreNot() {
        for (t in listOf("1", "\\cdot", "_", "{", "+", "=", "ab", "")) assertFalse(t, EnglishWordRecognizer.allowed(t))
    }

    @Test fun mixedChineseRescuesHighConfidenceEnglishAndKeepsStrongChinese() {
        // 场景 1：中文模式下写 "spen"，中文模型低置信误认成「蚀」→ 高置信英文 "spen" 升至首位，保留「蚀」兜底
        val weakCn = listOf(OverlappedHandwritingRecognizer.Segment(0, 4, listOf(HandwritingCandidate("蚀", 0.28f))))
        val rescued = EnglishWordRecognizer.mergeMixedEnglish(
            strokeCount = 4, chineseSegments = weakCn, englishWords = listOf("spen" to 0.89f),
            chineseTop1 = 0.28f, chineseAvg = 0.28f, aspect = 2.1f, englishTop1 = 0.89f,
        )
        org.junit.Assert.assertEquals("spen", rescued.single().candidates.first().char)
        assertTrue(rescued.single().candidates.any { it.char == "蚀" })

        // 场景 2：中文模式下写 "English"，中文碎裂成 3 段乱码 → 高置信英文 "English" 取代首位
        val brokenMulti = listOf(
            OverlappedHandwritingRecognizer.Segment(0, 2, listOf(HandwritingCandidate("区", 0.35f))),
            OverlappedHandwritingRecognizer.Segment(2, 2, listOf(HandwritingCandidate("叫", 0.40f))),
            OverlappedHandwritingRecognizer.Segment(4, 2, listOf(HandwritingCandidate("人", 0.42f))),
        )
        val rescuedEng = EnglishWordRecognizer.mergeMixedEnglish(
            strokeCount = 6, chineseSegments = brokenMulti, englishWords = listOf("English" to 0.93f),
            chineseTop1 = 0.35f, chineseAvg = 0.39f, aspect = 2.6f, englishTop1 = 0.93f,
        )
        org.junit.Assert.assertEquals("English", rescuedEng.single().candidates.first().char)

        // 场景 3：正常清晰汉字「我」高置信，绝不被英文抢首位
        val strongCn = listOf(OverlappedHandwritingRecognizer.Segment(0, 7, listOf(HandwritingCandidate("我", 0.92f))))
        val kept = EnglishWordRecognizer.mergeMixedEnglish(
            strokeCount = 7, chineseSegments = strongCn, englishWords = listOf("fe" to 0.75f),
            chineseTop1 = 0.92f, chineseAvg = 0.92f, aspect = 1.05f, englishTop1 = 0.75f,
        )
        org.junit.Assert.assertEquals("我", kept.single().candidates.first().char)
    }
}
