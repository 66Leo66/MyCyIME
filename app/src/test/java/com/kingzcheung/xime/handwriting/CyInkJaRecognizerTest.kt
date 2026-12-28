package com.kingzcheung.xime.handwriting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class CyInkJaRecognizerTest {

    private fun buildMetaBytes(
        vocab: List<String>,
        priors: FloatArray,
        kanaCount: Int = 2,
        wBase: Float = 0.50f,
        wUncert: Float = 0.22f,
        bcLo: Float = 0.08f,
        bcHi: Float = 0.30f,
        priorWeight: Float = 0.45f,
    ): ByteArray {
        val vocabBytes = vocab.joinToString("\n").toByteArray(Charsets.UTF_8)
        val total = 4 + 2 + 2 + 4 + 4 + 5 * 4 + priors.size * 4 + 4 + vocabBytes.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(CyInkJaRecognizer.MAGIC)
        buf.putShort(1)
        buf.putShort(0)
        buf.putInt(vocab.size)
        buf.putInt(kanaCount)
        buf.putFloat(wBase)
        buf.putFloat(wUncert)
        buf.putFloat(bcLo)
        buf.putFloat(bcHi)
        buf.putFloat(priorWeight)
        for (p in priors) buf.putFloat(p)
        buf.putInt(vocabBytes.size)
        buf.put(vocabBytes)
        return buf.array()
    }

    @Test fun render7chIsStrictlyInvariantToStrokePermutation() {
        val strokes = listOf(
            listOf(10f to 20f, 50f to 22f, 90f to 20f),
            listOf(50f to 5f, 50f to 95f),
            listOf(25f to 50f, 75f to 85f),
            listOf(82f to 14f), // single-point dot
        )
        val a = CyInkJaRecognizer.render7ch(strokes, blurPasses = 1)
        val b = CyInkJaRecognizer.render7ch(strokes.reversed(), blurPasses = 1)
        val c = CyInkJaRecognizer.render7ch(listOf(strokes[2], strokes[0], strokes[3], strokes[1]), blurPasses = 1)
        assertEquals(7 * 64 * 64, a.size)
        var maxDiffAB = 0f
        var maxDiffAC = 0f
        for (i in a.indices) {
            maxDiffAB = maxOf(maxDiffAB, abs(a[i] - b[i]))
            maxDiffAC = maxOf(maxDiffAC, abs(a[i] - c[i]))
            assertTrue("non-finite value at $i", a[i].isFinite())
        }
        assertTrue("reversed stroke order diff=$maxDiffAB", maxDiffAB < 1e-5f)
        assertTrue("permuted stroke order diff=$maxDiffAC", maxDiffAC < 1e-5f)
    }

    @Test fun render7chPreservesTinyDotsAndSeparatesCrossingDirections() {
        // Horizontal + vertical crossing at center (十) must populate BOTH 0-deg and 90-deg bins without cancellation
        val cross = listOf(
            listOf(0f to 50f, 100f to 50f),
            listOf(50f to 0f, 50f to 100f),
        )
        val t = CyInkJaRecognizer.render7ch(cross, blurPasses = 1)
        val plane = 64 * 64
        val center = 32 * 64 + 32
        assertTrue("ink at crossing should be strong", t[center] > 0.7f)
        assertTrue("horizontal bin (ch 1) at crossing should be preserved", t[1 * plane + center] > 0.4f)
        assertTrue("vertical bin (ch 3) at crossing should be preserved", t[3 * plane + center] > 0.4f)

        // Single-point dot inside a character must still deposit meaningful ink mass
        val withDot = listOf(
            listOf(0f to 0f, 100f to 0f),
            listOf(80f to 80f),
        )
        val td = CyInkJaRecognizer.render7ch(withDot, blurPasses = 1)
        var lowerRightInk = 0f
        for (y in 44 until 62) for (x in 44 until 62) {
            lowerRightInk = maxOf(lowerRightInk, td[y * 64 + x])
        }
        assertTrue("tiny dot ink must be preserved, got $lowerRightInk", lowerRightInk > 0.35f)
    }

    @Test fun extract14chEncodesPenUpJumpAndAspectRatio() {
        val strokes = listOf(
            listOf(0f to 0f, 100f to 0f),   // horizontal top stroke
            listOf(0f to 50f, 100f to 50f), // horizontal bottom stroke (width=100, height=50 -> aspectW=1.0, aspectH=0.5)
        )
        val seq = CyInkJaRecognizer.extract14ch(strokes)
        assertEquals(CyInkJaRecognizer.SEQ_LEN * CyInkJaRecognizer.SEQ_FEAT, seq.features.size)
        assertEquals(CyInkJaRecognizer.HALF_LEN, seq.mask64.size)
        assertTrue("first mask64 slot active", seq.mask64[0])
        assertEquals(1.0f, seq.features[12], 1e-4f)
        assertEquals(0.5f, seq.features[13], 1e-4f)

        // Find the pen-up point of stroke 0 and verify non-zero jump vector toward stroke 1 start (-2, +1)
        var foundJump = false
        for (i in 0 until CyInkJaRecognizer.SEQ_LEN - 1) {
            val off = i * CyInkJaRecognizer.SEQ_FEAT
            if (seq.features[off + 9] > 0.5f) {
                val jdx = seq.features[off + 4]
                val jdy = seq.features[off + 5]
                if (jdx < -1.5f && jdy > 0.8f) {
                    foundJump = true
                    break
                }
            }
        }
        assertTrue("pen-up air jump vector (jdx, jdy) must be populated between strokes", foundJump)
    }

    @Test fun bhattacharyyaGateProtectsReversedStrokeOrderAndBoostsNormalOrder() {
        val vocab = listOf("あ", "シ", "駅", "仮", "作")
        val meta = CyInkJaRecognizer.parseMeta(
            buildMetaBytes(vocab, floatArrayOf(0f, 0f, 0f, 0f, 0f), priorWeight = 0f),
        )!!

        // Case 1: Reversed stroke order -> 2D strongly predicts 駅 (idx 2), 1D strongly predicts 作 (idx 4) -> BC ≈ 0
        val lg2dRev = floatArrayOf(-5f, -5f, 8.0f, -5f, -5f)
        val lg1dRev = floatArrayOf(-5f, -5f, -6.0f, -5f, 10.0f)
        val revOut = CyInkJaRecognizer.fuseDualLogits(lg2dRev, lg1dRev, meta, topK = 3)
        assertEquals("2D anchor must win when 1D disagrees on reversed order", "駅", revOut.first().first)
        assertTrue("mapped score stays in [0.5, 1.0]", revOut.first().second in 0.5f..1.0f)

        // Case 2: Cursive normal order -> 2D is uncertain between 仮 (idx 3) and 作 (idx 4), 1D is confident on 仮 -> BC > bcLo
        val lg2dCur = floatArrayOf(-5f, -5f, -5f, 2.0f, 2.3f)
        val lg1dCur = floatArrayOf(-5f, -5f, -5f, 6.0f, 0.5f)
        val curOut = CyInkJaRecognizer.fuseDualLogits(lg2dCur, lg1dCur, meta, topK = 3)
        assertEquals("1D cursive expert rescues uncertain 2D", "仮", curOut.first().first)

        // Case 3: 2D-only fallback when 1D logits are null
        val only2d = CyInkJaRecognizer.fuseDualLogits(lg2dRev, null, meta, topK = 2)
        assertEquals("駅", only2d.first().first)
    }

    @Test fun parseMetaRejectsCorruptHeaderAndRoundTripsValidBinary() {
        assertNull(CyInkJaRecognizer.parseMeta(ByteArray(12)))
        val bytes = buildMetaBytes(listOf("あ", "い", "駅"), floatArrayOf(1.7f, 1.7f, 1.2f))
        val parsed = CyInkJaRecognizer.parseMeta(bytes)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.numClasses)
        assertEquals("駅", parsed.vocab[2])
        assertEquals(1.2f, parsed.priors[2], 1e-5f)
    }

    @Test fun matchesPythonReferenceRender7chAndExtract14chExact() {
        val strokes = listOf(
            listOf(10f to 20f, 50f to 22f, 90f to 20f),
            listOf(50f to 5f, 50f to 95f),
            listOf(25f to 50f, 75f to 85f),
            listOf(82f to 14f),
        )
        val img = CyInkJaRecognizer.render7ch(strokes, blurPasses = 1)
        val expectedChSums = floatArrayOf(227.23581f, 115.29568f, 68.09184f, 110.96796f, 6.72698f, 155.75839f, 151.2811f)
        val expectedCenter = floatArrayOf(0.59343f, 0.0f, 0.0f, 0.698806f, 0.0f, 0.0f, 0.675676f)
        val plane = 64 * 64
        for (c in 0 until 7) {
            var s = 0.0
            for (p in 0 until plane) s += img[c * plane + p]
            assertEquals("img ch $c sum mismatch", expectedChSums[c].toDouble(), s, 0.05)
            assertEquals("img ch $c center mismatch", expectedCenter[c], img[c * plane + 32 * 64 + 32], 1e-3f)
        }

        val seq = CyInkJaRecognizer.extract14ch(strokes)
        val expectedColSums = floatArrayOf(
            0.71111f, -15.95607f, 71.80023f, 68.44778f,
            -1.28889f, -2.91111f, 0.0f, -0.09988f,
            124.0f, 4.0f, 4.0f, 64.0f, 113.7778f, 128.0f,
        )
        assertEquals(64, seq.mask64.count { it })
        for (col in 0 until 14) {
            var s = 0.0
            for (t in 0 until CyInkJaRecognizer.SEQ_LEN) s += seq.features[t * 14 + col]
            assertEquals("seq col $col sum mismatch", expectedColSums[col].toDouble(), s, 0.05)
        }
    }
}
