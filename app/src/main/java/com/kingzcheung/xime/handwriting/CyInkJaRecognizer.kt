package com.kingzcheung.xime.handwriting

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.kingzcheung.xime.model.ModelStorage
import com.kingzcheung.xime.util.FileLogger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 日语手写双流神经识别引擎（CyInk-Ja）：
 * - 2D 笔顺无关空间方向分支（cyink_ja_2d.onnx，64×64×7 SE-ResNet + 余弦头）：
 *   100% 笔顺无关、抗拆笔与倒笔顺，覆盖 6,692 个日语假名／常用漢字／人名用漢字／JIS 第一・第二水准漢字；
 * - 1D 时序连笔分支（cyink_ja_1d.onnx，128×14 等弧长 + 抬笔跳跃向量 + Stride-2 Conv1D/TCN + BiGRU）：
 *   专攻草书连笔与方向敏感假名（シ/ツ、ソ/ン、オ/才、ロ/口）；
 * - 巴氏系数（Bhattacharyya）平滑门控融合：正常笔顺联合增强，倒笔顺两分支分歧时自动平滑回落至 2D 锚点，
 *   配合日语常用度先验与浊点/半浊点几何校验（[KanaMarks]）。
 *
 * 模型包放置于 `ModelStorage.getModelDir(context, MODEL_ID)` 或外部私有目录 `handwriting_models/japanese_neural/`；
 * 未安装时由 [HandwritingTemplates] 自动回退到内置 2D 字形库 + ochwpro 模板。
 */
object CyInkJaRecognizer {
    private const val TAG = "CyInkJaRecognizer"
    const val MODEL_ID = "handwriting-japanese-neural"
    private const val EXTERNAL_DIR = "handwriting_models/japanese_neural"
    const val FILE_2D = "cyink_ja_2d.onnx"
    const val FILE_1D = "cyink_ja_1d.onnx"
    const val FILE_META = "cyink_ja_meta.bin"

    internal const val MAGIC = 0x4E4A5943 // "CYJN" little-endian
    internal const val IMG_SIZE = 64
    internal const val IMG_CHANNELS = 7
    internal const val SEQ_LEN = 128
    internal const val HALF_LEN = 64
    internal const val SEQ_FEAT = 14

    internal data class Meta(
        val numClasses: Int,
        val kanaCount: Int,
        val wBase: Float,
        val wUncert: Float,
        val bcLo: Float,
        val bcHi: Float,
        val priorWeight: Float,
        val priors: FloatArray,
        val vocab: Array<String>,
    )

    internal class SeqInput(val features: FloatArray, val mask64: BooleanArray)

    private var env: OrtEnvironment? = null
    private var session2d: OrtSession? = null
    private var session1d: OrtSession? = null
    private var meta: Meta? = null
    private val parallel1dExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cyink-ja-1d").apply { isDaemon = true }
    }

    private fun hasMinimumFiles(d: File): Boolean =
        File(d, FILE_2D).isFile && File(d, FILE_META).isFile

    /** 优先用模型下载目录；没有时读外部私有目录 `handwriting_models/japanese_neural/`。 */
    fun dir(context: Context): File =
        ModelStorage.getModelDir(context, MODEL_ID).takeIf(::hasMinimumFiles)
            ?: File(context.getExternalFilesDir(null) ?: context.filesDir, EXTERNAL_DIR)

    fun isAvailable(context: Context): Boolean = hasMinimumFiles(dir(context))

    @Synchronized
    fun ensureLoaded(context: Context): Boolean {
        if (session2d != null && meta != null) return true
        if (!isAvailable(context)) return false
        return try {
            val d = dir(context)
            val parsed = parseMeta(File(d, FILE_META).readBytes()) ?: return false
            val e = OrtEnvironment.getEnvironment()
            val (s2, s1) = OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(2)
                opts.setInterOpNumThreads(1)
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                opts.addConfigEntry("session.inter_op.allow_spinning", "0")
                val m2 = e.createSession(File(d, FILE_2D).path, opts)
                val f1 = File(d, FILE_1D)
                val m1 = if (f1.isFile) e.createSession(f1.path, opts) else null
                m2 to m1
            }
            env = e
            session2d = s2
            session1d = s1
            meta = parsed
            true
        } catch (t: Throwable) {
            Log.e(TAG, "load CyInk-Ja failed", t)
            FileLogger.e(TAG, "load CyInk-Ja failed", t)
            release()
            false
        }
    }

    @Synchronized
    fun release() {
        runCatching { session2d?.close() }
        runCatching { session1d?.close() }
        session2d = null
        session1d = null
        meta = null
    }

    /**
     * 识别单个日语手写字符（假名或漢字），返回按分数降序的前 [topK] 个 `(字, 分数)`。
     * 分数映射到 `[0.5, 1.0]`，与 [HandwritingTemplates] 保持一致，以便叠写切分还原 `(2*score - 1) ∈ [0, 1]`。
     */
    @Synchronized
    fun recognize(
        context: Context,
        strokes: List<List<Pair<Float, Float>>>,
        topK: Int = 8,
    ): List<Pair<String, Float>> {
        if (strokes.isEmpty() || topK <= 0) return emptyList()
        if (!ensureLoaded(context)) return emptyList()
        val e = env ?: return emptyList()
        val s2 = session2d ?: return emptyList()
        val m = meta ?: return emptyList()
        return try {
            val s1 = session1d
            // 并行执行 1D 与 2D 分支（各自持有独立 OrtSession），端到端耗时约等于 max(T_2D, T_1D)
            val future1d = if (s1 != null) {
                parallel1dExecutor.submit<FloatArray?> { run1d(e, s1, strokes) }
            } else {
                null
            }
            val logits2d = try {
                run2d(e, s2, strokes)
            } catch (t: Throwable) {
                future1d?.cancel(false)
                runCatching { future1d?.get() }
                throw t
            }
            val logits1d = future1d?.get()
            val fused = fuseDualLogits(logits2d, logits1d, m, topK)
            KanaMarks.fix(fused, strokes)
        } catch (t: Throwable) {
            Log.e(TAG, "CyInk-Ja recognize failed", t)
            FileLogger.e(TAG, "CyInk-Ja recognize failed", t)
            emptyList()
        }
    }

    private fun run2d(e: OrtEnvironment, s2: OrtSession, strokes: List<List<Pair<Float, Float>>>): FloatArray {
        val img = render7ch(strokes, blurPasses = 1)
        return OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(img),
            longArrayOf(1, IMG_CHANNELS.toLong(), IMG_SIZE.toLong(), IMG_SIZE.toLong()),
        ).use { tImg ->
            s2.run(mapOf("img" to tImg)).use { out ->
                @Suppress("UNCHECKED_CAST")
                (out[0].value as Array<FloatArray>)[0]
            }
        }
    }

    private fun run1d(e: OrtEnvironment, s1: OrtSession, strokes: List<List<Pair<Float, Float>>>): FloatArray {
        val seqIn = extract14ch(strokes)
        return OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(seqIn.features),
            longArrayOf(1, SEQ_LEN.toLong(), SEQ_FEAT.toLong()),
        ).use { tSeq ->
            OnnxTensor.createTensor(e, arrayOf(seqIn.mask64)).use { tMask ->
                s1.run(mapOf("seq" to tSeq, "mask" to tMask)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    (out[0].value as Array<FloatArray>)[0]
                }
            }
        }
    }

    internal fun parseMeta(bytes: ByteArray): Meta? {
        if (bytes.size < 40) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC) return null
        val version = buf.short.toInt() and 0xffff
        if (version != 1) return null
        buf.short // reserved flags
        val numClasses = buf.int
        val kanaCount = buf.int
        if (numClasses <= 0 || kanaCount < 0 || kanaCount > numClasses) return null
        val wBase = buf.float
        val wUncert = buf.float
        val bcLo = buf.float
        val bcHi = buf.float
        val priorWeight = buf.float
        if (buf.remaining() < numClasses * 4 + 4) return null
        val priors = FloatArray(numClasses) { buf.float }
        val vocabLen = buf.int
        if (vocabLen <= 0 || buf.remaining() < vocabLen) return null
        val vocabBytes = ByteArray(vocabLen)
        buf.get(vocabBytes)
        val vocab = String(vocabBytes, Charsets.UTF_8).split('\n').toTypedArray()
        if (vocab.size != numClasses) return null
        return Meta(numClasses, kanaCount, wBase, wUncert, bcLo, bcHi, priorWeight, priors, vocab)
    }

    /**
     * 与训练脚本 `cyink_features.render_strokes_7ch` 逐项一致的 64×64×7 笔顺无关特征渲染。
     * 通道：0 软抗锯齿墨量，1..4 无向四方向直方图（0°/45°/90°/135°），5..6 有向归一化切向量 (dx, dy)。
     */
    internal fun render7ch(
        strokes: List<List<Pair<Float, Float>>>,
        blurPasses: Int = 1,
    ): FloatArray {
        val plane = IMG_SIZE * IMG_SIZE
        val out = FloatArray(IMG_CHANNELS * plane)
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var hasPoint = false
        for (st in strokes) {
            for ((x, y) in st) {
                hasPoint = true
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (!hasPoint) return out

        val side = max(max(maxX - minX, maxY - minY), 1e-3f)
        val scale = (IMG_SIZE - 1f) / (side * 1.20f)
        val ox = (IMG_SIZE - 1f) * 0.5f - 0.5f * (minX + maxX) * scale
        val oy = (IMG_SIZE - 1f) * 0.5f - 0.5f * (minY + maxY) * scale

        val mass = FloatArray(IMG_CHANNELS * plane)

        for (st in strokes) {
            val n = st.size
            if (n == 0) continue
            if (n == 1) {
                splatDot(mass, plane, st[0].first * scale + ox, st[0].second * scale + oy)
                continue
            }
            val xs = FloatArray(n) { st[it].first * scale + ox }
            val ys = FloatArray(n) { st[it].second * scale + oy }
            var totalLen = 0f
            for (i in 0 until n - 1) {
                totalLen += hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i])
            }
            if (totalLen < 0.75f) {
                var sx = 0f
                var sy = 0f
                for (i in 0 until n) {
                    sx += xs[i]
                    sy += ys[i]
                }
                splatDot(mass, plane, sx / n, sy / n)
                continue
            }
            for (i in 0 until n - 1) {
                val x0 = xs[i]
                val y0 = ys[i]
                val dx = xs[i + 1] - x0
                val dy = ys[i + 1] - y0
                val sl = hypot(dx, dy)
                if (sl <= 1e-5f) continue
                val ux = dx / sl
                val uy = dy / sl
                var ang = atan2(dy.toDouble(), dx.toDouble())
                if (ang < 0.0) ang += PI
                val ob = (ang / PI) * 4.0
                val fl = floor(ob)
                val o0 = fl.toInt() and 3
                val o1 = (o0 + 1) and 3
                val ow1 = (ob - fl).toFloat()
                val ow0 = 1f - ow1
                val steps = max(1, ceil(sl * 2f).toInt())
                val wStep = sl / steps.toFloat()
                val baseO0 = (1 + o0) * plane
                val baseO1 = (1 + o1) * plane
                val base5 = 5 * plane
                val base6 = 6 * plane

                for (s in 0 until steps) {
                    val t = (s + 0.5f) / steps.toFloat()
                    val px = x0 + dx * t
                    val py = y0 + dy * t
                    if (px < 0f || px > 62.999f || py < 0f || py > 62.999f) continue
                    val ix = px.toInt()
                    val iy = py.toInt()
                    val fx = px - ix
                    val fy = py - iy
                    val idx00 = iy * IMG_SIZE + ix
                    val w00 = wStep * (1f - fx) * (1f - fy)
                    val w01 = wStep * fx * (1f - fy)
                    val w10 = wStep * (1f - fx) * fy
                    val w11 = wStep * fx * fy

                    accum4(mass, idx00, w00, w01, w10, w11)
                    accum4(mass, baseO0 + idx00, w00 * ow0, w01 * ow0, w10 * ow0, w11 * ow0)
                    accum4(mass, baseO1 + idx00, w00 * ow1, w01 * ow1, w10 * ow1, w11 * ow1)
                    accum4(mass, base5 + idx00, w00 * ux, w01 * ux, w10 * ux, w11 * ux)
                    accum4(mass, base6 + idx00, w00 * uy, w01 * uy, w10 * uy, w11 * uy)
                }
            }
        }

        var cur = mass
        if (blurPasses > 0) {
            val tmp = FloatArray(IMG_CHANNELS * plane)
            val dst = FloatArray(IMG_CHANNELS * plane)
            repeat(blurPasses) {
                blur3x3Sep(cur, tmp, dst)
                cur = dst.copyOf()
            }
        }

        for (p in 0 until plane) {
            val ink = cur[p]
            out[p] = 1f - exp(-ink * 2.4f)
            for (c in 1..4) {
                out[c * plane + p] = 1f - exp(-cur[c * plane + p] * 3.2f)
            }
            val denom = ink + 0.18f
            out[5 * plane + p] = (cur[5 * plane + p] / denom).coerceIn(-1f, 1f)
            out[6 * plane + p] = (cur[6 * plane + p] / denom).coerceIn(-1f, 1f)
        }
        return out
    }

    private fun accum4(buf: FloatArray, idx00: Int, w00: Float, w01: Float, w10: Float, w11: Float) {
        buf[idx00] += w00
        buf[idx00 + 1] += w01
        buf[idx00 + IMG_SIZE] += w10
        buf[idx00 + IMG_SIZE + 1] += w11
    }

    private fun splatDot(mass: FloatArray, plane: Int, mx: Float, my: Float) {
        val gx = mx.coerceIn(0f, 62.999f)
        val gy = my.coerceIn(0f, 62.999f)
        val ix = gx.toInt()
        val iy = gy.toInt()
        val fx = gx - ix
        val fy = gy - iy
        val idx00 = iy * IMG_SIZE + ix
        val w00 = 3f * (1f - fx) * (1f - fy)
        val w01 = 3f * fx * (1f - fy)
        val w10 = 3f * (1f - fx) * fy
        val w11 = 3f * fx * fy
        accum4(mass, idx00, w00, w01, w10, w11)
        val q00 = w00 * 0.25f
        val q01 = w01 * 0.25f
        val q10 = w10 * 0.25f
        val q11 = w11 * 0.25f
        for (c in 1..4) {
            accum4(mass, c * plane + idx00, q00, q01, q10, q11)
        }
    }

    private fun blur3x3Sep(src: FloatArray, tmp: FloatArray, dst: FloatArray) {
        val s = IMG_SIZE
        val plane = s * s
        for (c in 0 until IMG_CHANNELS) {
            val base = c * plane
            for (y in 0 until s) {
                val row = base + y * s
                for (x in 0 until s) {
                    val left = if (x > 0) src[row + x - 1] else 0f
                    val mid = src[row + x]
                    val right = if (x + 1 < s) src[row + x + 1] else 0f
                    tmp[row + x] = 0.25f * left + 0.50f * mid + 0.25f * right
                }
            }
            for (y in 0 until s) {
                val row = base + y * s
                for (x in 0 until s) {
                    val up = if (y > 0) tmp[row - s + x] else 0f
                    val mid = tmp[row + x]
                    val dn = if (y + 1 < s) tmp[row + s + x] else 0f
                    dst[row + x] = 0.25f * up + 0.50f * mid + 0.25f * dn
                }
            }
        }
    }

    /**
     * 与训练脚本 `train_cyink_1d_v2_fast.strokes_to_arclen_14ch` 逐项一致的 128×14 等弧长 + 抬笔跳跃特征提取。
     */
    internal fun extract14ch(strokes: List<List<Pair<Float, Float>>>): SeqInput {
        val raw = strokes.filter { it.isNotEmpty() }
        val feat = FloatArray(SEQ_LEN * SEQ_FEAT)
        val mask128 = BooleanArray(SEQ_LEN)
        val mask64 = BooleanArray(HALF_LEN)
        if (raw.isEmpty()) return SeqInput(feat, mask64)

        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (s in raw) for ((x, y) in s) {
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        val bw = maxX - minX
        val bh = maxY - minY
        val side = max(max(bw, bh), 1e-3f)
        val aspectW = bw / side
        val aspectH = bh / side
        val cx = 0.5f * (minX + maxX)
        val cy = 0.5f * (minY + maxY)
        val invHalf = 2f / side

        val normSts = raw.map { s ->
            Array(s.size) { i -> ((s[i].first - cx) * invHalf) to ((s[i].second - cy) * invHalf) }
        }
        val sLens = FloatArray(normSts.size)
        var totalLen = 0f
        for (si in normSts.indices) {
            val s = normSts[si]
            var sl = 0f
            for (i in 0 until s.size - 1) {
                sl += hypot(s[i + 1].first - s[i].first, s[i + 1].second - s[i].second)
            }
            sLens[si] = sl
            totalLen += sl
        }

        val minReq = sLens.sumOf { if (it < 1e-4f) 1 else 2 }
        val useCount: Int
        val alloc: IntArray
        if (minReq > SEQ_LEN) {
            useCount = min(normSts.size, SEQ_LEN)
            alloc = IntArray(useCount) { 1 }
        } else {
            useCount = normSts.size
            val rem = SEQ_LEN - minReq
            alloc = IntArray(useCount) { i ->
                val base = if (sLens[i] < 1e-4f) 1 else 2
                val extra = if (totalLen > 1e-5f) (rem * (sLens[i] / totalLen)).roundToInt() else 0
                base + extra
            }
            var sumA = alloc.sum()
            while (sumA > SEQ_LEN) {
                var iMax = 0
                for (i in 1 until useCount) if (alloc[i] > alloc[iMax]) iMax = i
                if (alloc[iMax] <= 1) break
                alloc[iMax]--
                sumA--
            }
        }

        val px = FloatArray(SEQ_LEN)
        val py = FloatArray(SEQ_LEN)
        val pd = FloatArray(SEQ_LEN)
        val pu = FloatArray(SEQ_LEN)
        val ps = FloatArray(SEQ_LEN)
        var count = 0

        for (si in 0 until useCount) {
            if (count >= SEQ_LEN) break
            val s = normSts[si]
            val k = alloc[si]
            val sl = sLens[si]
            if (k <= 1 || s.size == 1 || sl < 1e-4f) {
                var mx = 0f
                var my = 0f
                for (p in s) { mx += p.first; my += p.second }
                px[count] = mx / s.size
                py[count] = my / s.size
                pd[count] = 0f
                pu[count] = 1f
                ps[count] = 1f
                count++
                continue
            }
            val cum = FloatArray(s.size)
            for (i in 0 until s.size - 1) {
                cum[i + 1] = cum[i] + hypot(s[i + 1].first - s[i].first, s[i + 1].second - s[i].second)
            }
            val totalS = cum[s.size - 1]
            var j = 0
            for (ik in 0 until k) {
                if (count >= SEQ_LEN) break
                val target = (ik.toFloat() / (k - 1).toFloat()) * totalS
                while (j < s.size - 2 && cum[j + 1] < target) j++
                val segL = cum[j + 1] - cum[j]
                val alpha = if (segL > 1e-6f) (target - cum[j]) / segL else 0f
                px[count] = s[j].first + alpha * (s[j + 1].first - s[j].first)
                py[count] = s[j].second + alpha * (s[j + 1].second - s[j].second)
                val isLast = ik == k - 1
                val isFirst = ik == 0
                pd[count] = if (isLast) 0f else 1f
                pu[count] = if (isLast) 1f else 0f
                ps[count] = if (isFirst) 1f else 0f
                count++
            }
        }

        if (count == 0) return SeqInput(feat, mask64)
        val dx = FloatArray(count)
        val dy = FloatArray(count)
        val jdx = FloatArray(count)
        val jdy = FloatArray(count)
        for (i in 0 until count) {
            val vx: Float
            val vy: Float
            if (i + 1 < count && pd[i] > 0.5f) {
                vx = px[i + 1] - px[i]; vy = py[i + 1] - py[i]
            } else if (i > 0 && ps[i] < 0.5f) {
                vx = px[i] - px[i - 1]; vy = py[i] - py[i - 1]
            } else {
                vx = 0f; vy = 0f
            }
            val n = hypot(vx, vy)
            if (n > 1e-5f) {
                dx[i] = vx / n
                dy[i] = vy / n
            }
            if (pu[i] > 0.5f && i + 1 < count) {
                jdx[i] = (px[i + 1] - px[i]).coerceIn(-2f, 2f)
                jdy[i] = (py[i + 1] - py[i]).coerceIn(-2f, 2f)
            }
        }

        for (i in 0 until count) {
            val off = i * SEQ_FEAT
            val ddx = if (i > 0 && ps[i] < 0.5f) dx[i] - dx[i - 1] else 0f
            val ddy = if (i > 0 && ps[i] < 0.5f) dy[i] - dy[i - 1] else 0f
            val prog = if (count > 1) i.toFloat() / (count - 1).toFloat() else 0f
            feat[off + 0] = px[i]
            feat[off + 1] = py[i]
            feat[off + 2] = dx[i]
            feat[off + 3] = dy[i]
            feat[off + 4] = jdx[i]
            feat[off + 5] = jdy[i]
            feat[off + 6] = ddx
            feat[off + 7] = ddy
            feat[off + 8] = pd[i]
            feat[off + 9] = pu[i]
            feat[off + 10] = ps[i]
            feat[off + 11] = prog
            feat[off + 12] = aspectW
            feat[off + 13] = aspectH
            mask128[i] = true
        }
        for (i in 0 until HALF_LEN) {
            mask64[i] = mask128[2 * i] || mask128[2 * i + 1]
        }
        return SeqInput(feat, mask64)
    }

    /**
     * 巴氏系数门控双流融合：
     * - 当 2D 与 1D 一致度 `bc = Σ sqrt(p2 * p1)` 较低（倒笔顺）时，平滑将 1D 权重降为 0，100% 保护笔顺无关 2D 锚点；
     * - 正常笔顺且 2D 不确信（草书连笔）时自动提升 1D 权重；
     * - 叠加日语常用度先验后转为校准概率并映射到 `[0.5, 1.0]`。
     */
    internal fun fuseDualLogits(
        logits2d: FloatArray,
        logits1d: FloatArray?,
        meta: Meta,
        topK: Int,
    ): List<Pair<String, Float>> {
        val n = min(meta.numClasses, logits2d.size)
        if (n <= 0 || topK <= 0) return emptyList()
        val p2 = softmax(logits2d, n)
        val comb = FloatArray(n)
        if (logits1d != null && logits1d.size >= n) {
            val p1 = softmax(logits1d, n)
            var bc = 0.0
            var max2 = 0f
            for (i in 0 until n) {
                val a = p2[i]
                if (a > max2) max2 = a
                bc += sqrt((a * p1[i]).toDouble())
            }
            val span = max(meta.bcHi - meta.bcLo, 1e-4f)
            val gate = ((bc.toFloat() - meta.bcLo) / span).coerceIn(0f, 1f)
            val wb = gate * (meta.wBase + meta.wUncert * (1f - max2)).coerceIn(0f, 0.72f)
            val w2 = 1f - wb
            for (i in 0 until n) {
                val lp2 = ln(max(p2[i], 1e-7f))
                val lp1 = ln(max(p1[i], 1e-7f))
                comb[i] = w2 * lp2 + wb * lp1 + meta.priorWeight * meta.priors[i]
            }
        } else {
            for (i in 0 until n) {
                comb[i] = ln(max(p2[i], 1e-7f)) + meta.priorWeight * meta.priors[i]
            }
        }

        // Convert combined log-scores into calibrated probabilities via full-vocab softmax
        val probs = softmax(comb, n)
        val k = min(topK, n)
        val topIdx = IntArray(k) { -1 }
        val topVal = FloatArray(k) { Float.NEGATIVE_INFINITY }
        var filled = 0
        var minPos = 0
        var minVal = Float.NEGATIVE_INFINITY
        for (i in 0 until n) {
            val v = probs[i]
            if (filled < k) {
                topIdx[filled] = i
                topVal[filled] = v
                filled++
                if (filled == k) {
                    minPos = 0
                    minVal = topVal[0]
                    for (t in 1 until k) if (topVal[t] < minVal) { minVal = topVal[t]; minPos = t }
                }
            } else if (v > minVal) {
                topIdx[minPos] = i
                topVal[minPos] = v
                minPos = 0
                minVal = topVal[0]
                for (t in 1 until k) if (topVal[t] < minVal) { minVal = topVal[t]; minPos = t }
            }
        }
        val out = ArrayList<Pair<String, Float>>(filled)
        for (t in 0 until filled) {
            val idx = topIdx[t]
            if (idx >= 0) {
                // Map prob ∈ [0, 1] into [0.5, 1.0] so HandwritingKeyboardLayout's (2*score - 1) recovers prob cleanly.
                val mapped = (0.5f + 0.5f * topVal[t]).coerceIn(0.5001f, 1f)
                out.add(meta.vocab[idx] to mapped)
            }
        }
        out.sortByDescending { it.second }
        return out
    }

    private fun softmax(logits: FloatArray, n: Int): FloatArray {
        var mx = Float.NEGATIVE_INFINITY
        for (i in 0 until n) if (logits[i] > mx) mx = logits[i]
        val out = FloatArray(n)
        var sum = 0.0
        for (i in 0 until n) {
            val e = exp((logits[i] - mx).toDouble())
            out[i] = e.toFloat()
            sum += e
        }
        val inv = (1.0 / max(sum, 1e-12)).toFloat()
        for (i in 0 until n) out[i] *= inv
        return out
    }
}
