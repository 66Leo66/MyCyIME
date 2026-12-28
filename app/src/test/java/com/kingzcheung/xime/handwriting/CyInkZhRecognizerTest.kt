package com.kingzcheung.xime.handwriting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class CyInkZhRecognizerTest {

    private fun buildMetaBytes(
        vocab: List<String>,
        priors: FloatArray,
        ochCount: Int = minOf(vocab.size, 4),
        topMSplits: Int = 3,
        skipTau: Float = 0.08f,
        wBase: Float = 0.50f,
        wUncert: Float = 0.10f,
        bcLo: Float = 0.08f,
        bcHi: Float = 0.35f,
        v13Temp: Float = 1.5f,
        priorWeight: Float = 0.60f,
        rankerWeights: FloatArray = floatArrayOf(1.1f, 0.72f, -1.8f, 0.55f, 0.25f, 0.45f, -0.35f, 3.6f),
        word2Entries: List<Triple<Int, Int, Int>> = emptyList(),
    ): ByteArray {
        val sortedW2 = word2Entries.map { (c0, c1, q) -> ((c0 shl 16) or c1) to q }.sortedBy { it.first }
        val vocabBytes = vocab.joinToString("\n").toByteArray(Charsets.UTF_8)
        val total = 24 + 24 + 4 + rankerWeights.size * 4 + priors.size * 4 + 4 + vocabBytes.size + 4 + sortedW2.size * 5
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(CyInkZhRecognizer.MAGIC)
        buf.putShort(CyInkZhRecognizer.META_VERSION.toShort())
        buf.putShort(0)
        buf.putInt(vocab.size)
        buf.putInt(ochCount)
        buf.putInt(topMSplits)
        buf.putFloat(skipTau)
        buf.putFloat(wBase)
        buf.putFloat(wUncert)
        buf.putFloat(bcLo)
        buf.putFloat(bcHi)
        buf.putFloat(v13Temp)
        buf.putFloat(priorWeight)
        buf.putInt(rankerWeights.size)
        for (w in rankerWeights) buf.putFloat(w)
        for (p in priors) buf.putFloat(p)
        buf.putInt(vocabBytes.size)
        buf.put(vocabBytes)
        buf.putInt(sortedW2.size)
        for ((k, _) in sortedW2) buf.putInt(k)
        for ((_, q) in sortedW2) buf.put(q.toByte())
        return buf.array()
    }

    @Test fun render5chIsStrictlyInvariantToStrokeOrderAndPointReversal() {
        val strokes = listOf(
            listOf(10f to 20f, 50f to 22f, 90f to 20f),
            listOf(50f to 5f, 50f to 95f),
            listOf(25f to 50f, 75f to 85f),
            listOf(82f to 14f), // single-point dot
        )
        val orig = CyInkZhRecognizer.render5ch(strokes, blurPasses = 1)
        val revOrder = CyInkZhRecognizer.render5ch(strokes.reversed(), blurPasses = 1)
        val revPts = CyInkZhRecognizer.render5ch(strokes.map { it.reversed() }, blurPasses = 1)
        val revBoth = CyInkZhRecognizer.render5ch(strokes.reversed().map { it.reversed() }, blurPasses = 1)

        assertEquals(5 * 64 * 64, orig.size)
        var maxDiffOrder = 0f
        var maxDiffPts = 0f
        var maxDiffBoth = 0f
        for (i in orig.indices) {
            assertTrue("non-finite at $i", orig[i].isFinite())
            maxDiffOrder = maxOf(maxDiffOrder, abs(orig[i] - revOrder[i]))
            maxDiffPts = maxOf(maxDiffPts, abs(orig[i] - revPts[i]))
            maxDiffBoth = maxOf(maxDiffBoth, abs(orig[i] - revBoth[i]))
        }
        assertTrue("reversed stroke order diff=$maxDiffOrder", maxDiffOrder < 1e-5f)
        assertTrue("reversed point order diff=$maxDiffPts", maxDiffPts < 1e-5f)
        assertTrue("reversed both diff=$maxDiffBoth", maxDiffBoth < 1e-5f)
    }

    @Test fun render5chPreservesTinyDotsAndCrossingOrientations() {
        val cross = listOf(
            listOf(0f to 50f, 100f to 50f),
            listOf(50f to 0f, 50f to 100f),
        )
        val t = CyInkZhRecognizer.render5ch(cross, blurPasses = 1)
        val plane = 64 * 64
        val center = 32 * 64 + 32
        assertTrue("center ink should be strong", t[center] > 0.7f)
        assertTrue("0-deg horizontal bin preserved", t[1 * plane + center] > 0.4f)
        assertTrue("90-deg vertical bin preserved", t[3 * plane + center] > 0.4f)

        val withDot = listOf(
            listOf(0f to 0f, 100f to 0f),
            listOf(80f to 80f),
        )
        val td = CyInkZhRecognizer.render5ch(withDot, blurPasses = 1)
        var lowerRight = 0f
        for (y in 44 until 62) for (x in 44 until 62) {
            lowerRight = maxOf(lowerRight, td[y * 64 + x])
        }
        assertTrue("tiny dot ink must be preserved, got $lowerRight", lowerRight > 0.35f)
    }

    @Test fun extractAllBoundariesSeparatesWideAndOverlappedLayouts() {
        // Two side-by-side characters: left [0..50], right [70..120], height [0..60]
        val sideBySide = listOf(
            listOf(0f to 10f, 50f to 10f),
            listOf(25f to 0f, 25f to 60f),
            listOf(70f to 10f, 120f to 10f),
            listOf(95f to 0f, 95f to 60f),
        )
        val b = CyInkZhRecognizer.extractAllBoundaries(sideBySide)
        assertEquals(3, b.count)
        assertEquals(3 * 2 * 32 * 32, b.imgs.size)
        assertEquals(3 * 22, b.geos.size)
        // Split j=2 (index 1) has positive horizontal gap (rx0 - lx1 > 0) and zero IoU
        val g1 = 1 * 22
        assertTrue("true side-by-side split has positive x gap: ${b.geos[g1 + 12]}", b.geos[g1 + 12] > 0.1f)
        assertEquals("true side-by-side split has 0 IoU", 0f, b.geos[g1 + 16], 1e-5f)

        // Overlapped two characters: same bounding box -> high IoU at j=2
        val overlapped = listOf(
            listOf(0f to 10f, 60f to 10f),
            listOf(30f to 0f, 30f to 60f),
            listOf(0f to 50f, 60f to 50f),
            listOf(10f to 0f, 50f to 60f),
        )
        val bo = CyInkZhRecognizer.extractAllBoundaries(overlapped)
        assertTrue("overlapped split captures high IoU: ${bo.geos[1 * 22 + 16]}", bo.geos[1 * 22 + 16] > 0.5f)
    }

    @Test fun bhattacharyyaGateProtectsReversedOrderAndPreserves8105OovClasses() {
        // Indices 0..3 are in ochwpro (ochCount=4), index 4 ("𪨶") is an 8105 OOV class beyond ochCount!
        val vocab = listOf("你", "好", "我", "他", "𪨶")
        val meta = CyInkZhRecognizer.parseMeta(
            buildMetaBytes(vocab, floatArrayOf(0f, 0f, 0f, 0f, 0f), ochCount = 4, priorWeight = 0f),
        )!!

        // Case 1: Reversed stroke order -> 2D confident on "你" (0), v1.3 wrong on "他" (3) -> BC ≈ 0 -> 2D wins!
        val l2Rev = floatArrayOf(8f, -5f, -5f, -5f, -5f)
        val v13Rev = listOf(HandwritingRawCandidate("他", 3, 0.99f))
        val revLp = CyInkZhRecognizer.fuseDualLogProbs(l2Rev, v13Rev, meta)
        assertTrue("2D anchor wins on reversed order", revLp[0] > revLp[3])

        // Case 2: Cursive normal order -> 2D uncertain between "你" (0) and "好" (1), v1.3 confident on "你" (0)
        val l2Cur = floatArrayOf(2.0f, 2.3f, -5f, -5f, -5f)
        val v13Cur = listOf(
            HandwritingRawCandidate("你", 0, 0.92f),
            HandwritingRawCandidate("好", 1, 0.06f),
        )
        val curLp = CyInkZhRecognizer.fuseDualLogProbs(l2Cur, v13Cur, meta)
        assertTrue("v1.3 rescues uncertain 2D in normal stroke order", curLp[0] > curLp[1])

        // Case 3: 8105 OOV rare char (idx 4 >= ochCount) must NEVER be penalized by v1.3 tail floor!
        val l2Oov = floatArrayOf(1.5f, -5f, -5f, -5f, 3.2f)
        val v13Oov = listOf(
            HandwritingRawCandidate("你", 0, 0.75f),
            HandwritingRawCandidate("好", 1, 0.20f),
        )
        val oovLp = CyInkZhRecognizer.fuseDualLogProbs(l2Oov, v13Oov, meta)
        assertTrue("8105 OOV class preserved over v1.3 fallback", oovLp[4] > oovLp[0])
    }

    @Test fun parseMetaRoundTripsAndUnifiedRankerCombinesSingleAndWordWithLexicon() {
        assertNull(CyInkZhRecognizer.parseMeta(ByteArray(16)))
        val vocab = listOf("你", "好", "保", "您")
        val bytes = buildMetaBytes(
            vocab = vocab,
            priors = floatArrayOf(0f, 0f, 0f, 0f),
            ochCount = 4,
            word2Entries = listOf(Triple(0, 1, 240)), // "你好" high-frequency word
        )
        val meta = CyInkZhRecognizer.parseMeta(bytes)
        assertNotNull(meta)
        assertEquals(4, meta!!.numClasses)
        assertEquals(1, meta.w2Keys.size)
        assertTrue("known 2-char word has bonus > 0.9", CyInkZhRecognizer.lookupWord2Bonus(meta, 0, 1) > 0.9f)
        assertEquals("unknown 2-char pair has 0 bonus", 0f, CyInkZhRecognizer.lookupWord2Bonus(meta, 2, 3), 1e-6f)

        // Two-char word "你好" with strong split logit beats uncertain single char "保"
        val wholeLp = floatArrayOf(-3.0f, -3.5f, -1.8f, -4.0f)
        val leftLp = floatArrayOf(-0.15f, -4.0f, -4.0f, -2.5f)
        val rightLp = floatArrayOf(-4.0f, -0.12f, -4.0f, -4.0f)
        val split = CyInkZhRecognizer.SplitPick(j = 3, splitLogit = 2.8f, multiLogit = 2.4f, prob = 0.94f)
        val wordOut = CyInkZhRecognizer.rankUnifiedCandidates(
            wholeLp = wholeLp,
            splitLps = listOf(Triple(split, leftLp, rightLp)),
            aspect = 1.65f,
            meta = meta,
            topK = 5,
        )
        assertEquals("你好", wordOut.first().char)
        assertTrue("single-char backup still available in top-5", wordOut.any { it.char == "保" })

        // Confident single char "保" with negative boundary logit beats false split
        val singleWhole = floatArrayOf(-5.0f, -5.0f, -0.05f, -5.0f)
        val badSplit = CyInkZhRecognizer.SplitPick(j = 2, splitLogit = -2.8f, multiLogit = -2.2f, prob = 0.06f)
        val singleOut = CyInkZhRecognizer.rankUnifiedCandidates(
            wholeLp = singleWhole,
            splitLps = listOf(Triple(badSplit, floatArrayOf(-1.2f, -3f, -3f, -3f), floatArrayOf(-3f, -1.2f, -3f, -3f))),
            aspect = 0.95f,
            meta = meta,
            topK = 5,
        )
        assertEquals("保", singleOut.first().char)
    }

    @Test fun matchesPythonReference5chBoundaryAndFusionExact() {
        val strokes = listOf(
            listOf(10f to 20f, 50f to 22f, 90f to 20f),
            listOf(50f to 5f, 50f to 95f),
            listOf(25f to 50f, 75f to 85f),
            listOf(82f to 14f),
        )
        val img = CyInkZhRecognizer.render5ch(strokes, blurPasses = 1)
        val expected5chSums = floatArrayOf(227.23581f, 115.29568f, 68.09184f, 110.96796f, 6.72698f)
        val expected5chCenter = floatArrayOf(0.59343f, 0.0f, 0.0f, 0.698806f, 0.0f)
        val plane = 64 * 64
        for (c in 0 until 5) {
            var s = 0.0
            for (p in 0 until plane) s += img[c * plane + p]
            assertEquals("5ch sum ch=$c", expected5chSums[c].toDouble(), s, 0.05)
            assertEquals("5ch center ch=$c", expected5chCenter[c], img[c * plane + 32 * 64 + 32], 1e-3f)
        }

        val b = CyInkZhRecognizer.extractAllBoundaries(strokes)
        assertEquals(3, b.count)
        val bPlane = 32 * 32
        val expImg0 = floatArrayOf(36.89098f, 71.32152f)
        val expImg1 = floatArrayOf(76.9677f, 31.78328f)
        for (c in 0 until 2) {
            var s0 = 0.0; var s1 = 0.0
            for (p in 0 until bPlane) {
                s0 += b.imgs[c * bPlane + p]
                s1 += b.imgs[2 * bPlane + c * bPlane + p]
            }
            assertEquals("b_img0 ch=$c", expImg0[c].toDouble(), s0, 0.05)
            assertEquals("b_img1 ch=$c", expImg1[c].toDouble(), s1, 0.05)
        }
        val expGeo1 = floatArrayOf(
            0.459839f, 0.444444f, 0.5f, 0.5f, 0.888889f, 1.0f, 0.444444f,
            0.633333f, 0.788889f, 0.401408f, 0.038889f, -0.005556f, -0.722222f, -0.9f,
            1.0f, 1.0f, 0.562083f, -0.277778f, -0.5f, 0.571979f, 0.735941f, 0.389387f,
        )
        for (d in 0 until 22) {
            assertEquals("b_geo1[$d]", expGeo1[d], b.geos[22 + d], 1e-4f)
        }

        // Exact Bhattacharyya dual fusion parity (7,360 classes with ochCount=7356 & OOV class 7358)
        val priors = FloatArray(7360)
        priors[0] = 0.2f; priors[1] = -0.1f; priors[7358] = 0.4f
        val vocab = List(7360) { i -> "c$i" }
        val meta = CyInkZhRecognizer.parseMeta(
            buildMetaBytes(
                vocab = vocab, priors = priors, ochCount = 7356,
                wBase = 0.50f, wUncert = 0.10f, bcLo = 0.08f, bcHi = 0.35f, v13Temp = 1.5f, priorWeight = 0.60f,
            ),
        )!!
        val l2 = FloatArray(7360) { -6.0f }
        l2[0] = 2.0f; l2[1] = 2.3f; l2[2] = -0.5f; l2[7358] = 2.6f
        val v13 = listOf(
            HandwritingRawCandidate("c0", 0, 0.72f),
            HandwritingRawCandidate("c1", 1, 0.21f),
            HandwritingRawCandidate("c2", 2, 0.05f),
        )
        val fused = CyInkZhRecognizer.fuseDualLogProbs(l2, v13, meta)
        assertEquals(-1.0963f, fused[0], 1e-3f)
        assertEquals(-1.618757f, fused[1], 1e-3f)
        assertEquals(-3.302759f, fused[2], 1e-3f)
        assertEquals(-1.19547f, fused[7358], 1e-3f)
    }
}
