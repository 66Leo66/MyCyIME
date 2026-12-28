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
import kotlin.math.sqrt

/**
 * 中文手写边界引导双流神经识别引擎（CyInk-Zh）：
 * - 2D 笔顺与笔画方向完全无关主干（cyink_zh_2d.onnx，64×64×5 无向方向张量 SE-ResNet + 余弦头，INT8 约 9.9 MB）：
 *   100% 免疫倒笔顺、逆笔画与拆笔，原生覆盖 8,555 类（含通用规范汉字表 8,105 字 + Big5 繁体 + 标点数字）；
 * - 轻量神经切分与叠写边界检测网络（cyink_zh_boundary.onnx，32×32×2 前后墨量 CNN + 22 维几何 MLP，约 380 KB，<0.5 ms）：
 *   同时覆盖并排连写、紧挤窄写、上下连写与原位叠写，简单单字快速短路跳过切分推理；
 * - 巴氏系数（Bhattacharyya）平滑门控融合：正常笔顺与 `ochwpro` 1D 时序分支并行互补增强（OOV 8105 新字不扣分），
 *   倒笔顺两分支分歧时自动平滑回落至 2D 锚点；
 * - 统一单/多字联合词频排序：单字 Top-8 与边界切分 Top-8×Top-8 组合结合 12.7 万两字词频表联合裁决，
 *   并在检测到 ≥2 个高置信边界时无缝切换为 3～6 字连写多段输出。
 *
 * 模型包放置于 `ModelStorage.getModelDir(context, MODEL_ID)` 或外部私有目录 `handwriting_models/chinese_neural/`；
 * 未安装时自动回退至既有 `ochwpro` + [OverlappedHandwritingRecognizer] 管线。
 */
object CyInkZhRecognizer {
    private const val TAG = "CyInkZhRecognizer"
    const val MODEL_ID = "handwriting-chinese-neural"
    private const val EXTERNAL_DIR = "handwriting_models/chinese_neural"
    const val FILE_2D = "cyink_zh_2d.onnx"
    const val FILE_BOUNDARY = "cyink_zh_boundary.onnx"
    const val FILE_META = "cyink_zh_meta.bin"

    internal const val MAGIC = 0x4E5A5943 // "CYZN" little-endian
    internal const val META_VERSION = 2
    internal const val IMG_SIZE = 64
    internal const val IMG_CHANNELS = 5
    internal const val B_IMG_SIZE = 32
    internal const val GEO_DIM = 22
    private const val V13_TOP_K = 16
    private const val MULTI_STRONG_PROB = 0.55f
    private const val MULTI_MAX_SEGMENTS = 6

    internal data class Meta(
        val numClasses: Int,
        val ochCount: Int,
        val topMSplits: Int,
        val skipTau: Float,
        val wBase: Float,
        val wUncert: Float,
        val bcLo: Float,
        val bcHi: Float,
        val v13Temp: Float,
        val priorWeight: Float,
        val rankerWeights: FloatArray,
        val priors: FloatArray,
        val vocab: Array<String>,
        val w2Keys: IntArray,
        val w2Vals: ByteArray,
    )

    internal class BoundaryInput(val imgs: FloatArray, val geos: FloatArray, val count: Int)
    internal data class SplitPick(val j: Int, val splitLogit: Float, val multiLogit: Float, val prob: Float)

    private var env: OrtEnvironment? = null
    private var session2d: OrtSession? = null
    private var sessionBoundary: OrtSession? = null
    private var meta: Meta? = null

    private val parallelV13Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cyink-zh-v13").apply { isDaemon = true }
    }

    private fun hasMinimumFiles(d: File): Boolean =
        File(d, FILE_2D).isFile && File(d, FILE_META).isFile

    /** 优先使用统一模型目录；未找到时回退至外部私有目录 `handwriting_models/chinese_neural/`。 */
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
            val (s2, sb) = OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(2)
                opts.setInterOpNumThreads(1)
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                opts.addConfigEntry("session.inter_op.allow_spinning", "0")
                val m2 = e.createSession(File(d, FILE_2D).path, opts)
                val fb = File(d, FILE_BOUNDARY)
                val mb = if (fb.isFile) e.createSession(fb.path, opts) else null
                m2 to mb
            }
            env = e
            session2d = s2
            sessionBoundary = sb
            meta = parsed
            true
        } catch (t: Throwable) {
            Log.e(TAG, "load CyInk-Zh failed", t)
            FileLogger.e(TAG, "load CyInk-Zh failed", t)
            release()
            false
        }
    }

    @Synchronized
    fun release() {
        runCatching { session2d?.close() }
        runCatching { sessionBoundary?.close() }
        session2d = null
        sessionBoundary = null
        meta = null
    }

    /** 单字双流识别（供 [HandwritingJoin] 停顿合字等单字场景复用），分数为校准后概率 `(0, 1]`。 */
    @Synchronized
    fun recognizeSingle(
        context: Context,
        strokes: List<List<Pair<Float, Float>>>,
        topK: Int = 8,
    ): List<HandwritingCandidate> {
        val clean = strokes.filter { it.isNotEmpty() }
        if (clean.isEmpty() || topK <= 0) return emptyList()
        if (!ensureLoaded(context)) return emptyList()
        val e = env ?: return emptyList()
        val s2 = session2d ?: return emptyList()
        val m = meta ?: return emptyList()
        return try {
            val lp = runDualSingle(e, s2, clean, m)
            topSingleCandidates(lp, m.vocab, topK)
        } catch (t: Throwable) {
            Log.e(TAG, "CyInk-Zh recognizeSingle failed", t)
            FileLogger.e(TAG, "CyInk-Zh recognizeSingle failed", t)
            emptyList()
        }
    }

    /**
     * 中文手写统一入口（单字 / 两字并排・紧挤・上下・叠写 / 3+ 字连写）。
     * [checkActive] 在重型切分推理前调用，用于响应协程取消。
     */
    @Synchronized
    fun recognizeUnified(
        context: Context,
        strokes: List<List<Pair<Float, Float>>>,
        topK: Int = 10,
        filter: (List<HandwritingCandidate>) -> List<HandwritingCandidate> = { it },
        checkActive: () -> Unit = {},
    ): List<OverlappedHandwritingRecognizer.Segment> {
        val clean = strokes.filter { it.isNotEmpty() }
        if (clean.isEmpty() || topK <= 0) return emptyList()
        if (!ensureLoaded(context)) return emptyList()
        val e = env ?: return emptyList()
        val s2 = session2d ?: return emptyList()
        val m = meta ?: return emptyList()
        return try {
            checkActive()
            val wholeLp = runDualSingle(e, s2, clean, m)
            val sb = sessionBoundary
            if (clean.size < 2 || sb == null) {
                val cands = filter(topSingleCandidates(wholeLp, m.vocab, topK))
                return if (cands.isEmpty()) emptyList()
                else listOf(OverlappedHandwritingRecognizer.Segment(0, clean.size, cands))
            }

            checkActive()
            val bOut = runBoundary(e, sb, clean)
            val nSplits = clean.size - 1
            val sLogits = FloatArray(nSplits) { bOut[it][0] }
            val mLogits = FloatArray(nSplits) { bOut[it][1] }
            val probs = FloatArray(nSplits) { sigmoid(sLogits[it]) }
            var maxProb = 0f
            for (p in probs) if (p > maxProb) maxProb = p
            var s1Best = Float.NEGATIVE_INFINITY
            for (v in wholeLp) if (v > s1Best) s1Best = v

            // 明显单字快速短路：免去所有切分推理
            if (maxProb < m.skipTau && s1Best > -1.2f) {
                val cands = filter(topSingleCandidates(wholeLp, m.vocab, topK))
                return if (cands.isEmpty()) emptyList()
                else listOf(OverlappedHandwritingRecognizer.Segment(0, clean.size, cands))
            }

            // 3+ 字连写检测：存在 ≥2 个高置信切分点且整段不像单个汉字时，按边界切分为多段输出
            val strongCuts = collectStrongMultiCuts(clean.size, probs, mLogits)
            if (strongCuts.size >= 2 && s1Best < -1.0f) {
                checkActive()
                val wholeBackup = filter(topSingleCandidates(wholeLp, m.vocab, 8))
                val segs = recognizeMultiSegments(e, s2, clean, strongCuts, wholeBackup, m, filter, checkActive)
                if (segs.isNotEmpty()) return segs
            }

            // 标准 1-vs-2 边界引导统一解码（覆盖并排、紧挤、上下、叠写）
            val order = (0 until nSplits).sortedByDescending { sLogits[it] }
            val picked = ArrayList<SplitPick>(m.topMSplits)
            for (idx in order) {
                if (picked.size >= m.topMSplits) break
                if (picked.isEmpty() || probs[idx] >= 0.03f) {
                    picked.add(SplitPick(idx + 1, sLogits[idx], mLogits[idx], probs[idx]))
                }
            }
            if (picked.isEmpty()) {
                val cands = filter(topSingleCandidates(wholeLp, m.vocab, topK))
                return if (cands.isEmpty()) emptyList()
                else listOf(OverlappedHandwritingRecognizer.Segment(0, clean.size, cands))
            }

            checkActive()
            val crops = ArrayList<List<List<Pair<Float, Float>>>>(picked.size * 2)
            for (sp in picked) {
                crops.add(clean.subList(0, sp.j))
                crops.add(clean.subList(sp.j, clean.size))
            }
            val cropLps = runDualBatch(e, s2, crops, m, checkActive)
            val splitPairs = ArrayList<Triple<SplitPick, FloatArray, FloatArray>>(picked.size)
            for (i in picked.indices) {
                splitPairs.add(Triple(picked[i], cropLps[2 * i], cropLps[2 * i + 1]))
            }
            val ranked = rankUnifiedCandidates(
                wholeLp = wholeLp,
                splitLps = splitPairs,
                aspect = strokeAspect(clean),
                meta = m,
                topK = topK,
            )
            val filtered = filter(ranked)
            if (filtered.isEmpty()) emptyList()
            else listOf(OverlappedHandwritingRecognizer.Segment(0, clean.size, filtered))
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.e(TAG, "CyInk-Zh recognizeUnified failed", t)
            FileLogger.e(TAG, "CyInk-Zh recognizeUnified failed", t)
            emptyList()
        }
    }

    private fun collectStrongMultiCuts(nStrokes: Int, probs: FloatArray, mLogits: FloatArray): List<Int> {
        if (nStrokes < 4) return emptyList()
        val cuts = ArrayList<Int>()
        for (i in probs.indices) {
            if (probs[i] >= MULTI_STRONG_PROB && mLogits[i] > 0f) {
                cuts.add(i + 1)
            }
        }
        if (cuts.size < 2) return emptyList()
        // 最多保留 MULTI_MAX_SEGMENTS - 1 个最高置信边界并按笔画序排列
        return if (cuts.size > MULTI_MAX_SEGMENTS - 1) {
            cuts.sortedByDescending { probs[it - 1] }.take(MULTI_MAX_SEGMENTS - 1).sorted()
        } else {
            cuts
        }
    }

    private fun recognizeMultiSegments(
        e: OrtEnvironment,
        s2: OrtSession,
        strokes: List<List<Pair<Float, Float>>>,
        cuts: List<Int>,
        wholeBackup: List<HandwritingCandidate>,
        meta: Meta,
        filter: (List<HandwritingCandidate>) -> List<HandwritingCandidate>,
        checkActive: () -> Unit,
    ): List<OverlappedHandwritingRecognizer.Segment> {
        val bounds = ArrayList<Pair<Int, Int>>(cuts.size + 1)
        var start = 0
        for (c in cuts) {
            if (c > start) {
                bounds.add(start to c)
                start = c
            }
        }
        if (strokes.size > start) bounds.add(start to strokes.size)
        if (bounds.size < 2) return emptyList()

        val slices = bounds.map { (a, b) -> strokes.subList(a, b) }
        val lps = runDualBatch(e, s2, slices, meta, checkActive)
        val out = ArrayList<OverlappedHandwritingRecognizer.Segment>(bounds.size)
        for (i in bounds.indices) {
            val (a, b) = bounds[i]
            val cands = filter(topSingleCandidates(lps[i], meta.vocab, 8))
            if (cands.isEmpty()) return emptyList()
            val isLast = i == bounds.lastIndex
            out.add(
                OverlappedHandwritingRecognizer.Segment(
                    startStroke = a,
                    strokeCount = b - a,
                    candidates = cands,
                    wholeCandidates = if (isLast) wholeBackup else emptyList(),
                ),
            )
        }
        return out
    }

    private fun runDualSingle(
        e: OrtEnvironment,
        s2: OrtSession,
        strokes: List<List<Pair<Float, Float>>>,
        meta: Meta,
    ): FloatArray {
        val futureV13 = if (HandwritingEngine.isInitialized() && meta.wBase > 0f) {
            parallelV13Executor.submit<List<HandwritingRawCandidate>> {
                runCatching { HandwritingEngine.predictRaw(strokes, V13_TOP_K) }.getOrDefault(emptyList())
            }
        } else {
            null
        }
        val logits2d = try {
            run2dBatch(e, s2, listOf(strokes))[0]
        } catch (t: Throwable) {
            futureV13?.cancel(false)
            runCatching { futureV13?.get() }
            throw t
        }
        val v13Raw = futureV13?.let { runCatching { it.get() }.getOrDefault(emptyList()) }.orEmpty()
        return fuseDualLogProbs(logits2d, v13Raw, meta)
    }

    private fun runDualBatch(
        e: OrtEnvironment,
        s2: OrtSession,
        strokeList: List<List<List<Pair<Float, Float>>>>,
        meta: Meta,
        checkActive: () -> Unit,
    ): Array<FloatArray> {
        if (strokeList.isEmpty()) return emptyArray()
        val useV13 = HandwritingEngine.isInitialized() && meta.wBase > 0f
        val futureV13 = if (useV13) {
            parallelV13Executor.submit<Array<List<HandwritingRawCandidate>>> {
                Array(strokeList.size) { i ->
                    runCatching { HandwritingEngine.predictRaw(strokeList[i], V13_TOP_K) }.getOrDefault(emptyList())
                }
            }
        } else {
            null
        }
        val logits2d = try {
            checkActive()
            run2dBatch(e, s2, strokeList)
        } catch (t: Throwable) {
            futureV13?.cancel(false)
            runCatching { futureV13?.get() }
            throw t
        }
        val v13All = futureV13?.let { runCatching { it.get() }.getOrNull() }
        return Array(strokeList.size) { i ->
            fuseDualLogProbs(logits2d[i], v13All?.getOrNull(i).orEmpty(), meta)
        }
    }

    private fun run2dBatch(
        e: OrtEnvironment,
        s2: OrtSession,
        strokeList: List<List<List<Pair<Float, Float>>>>,
    ): Array<FloatArray> {
        val batch = strokeList.size
        val singleLen = IMG_CHANNELS * IMG_SIZE * IMG_SIZE
        val buf = FloatArray(batch * singleLen)
        for (b in 0 until batch) {
            val img = render5ch(strokeList[b], blurPasses = 1)
            System.arraycopy(img, 0, buf, b * singleLen, singleLen)
        }
        return OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(buf),
            longArrayOf(batch.toLong(), IMG_CHANNELS.toLong(), IMG_SIZE.toLong(), IMG_SIZE.toLong()),
        ).use { tImg ->
            s2.run(mapOf("img" to tImg)).use { out ->
                @Suppress("UNCHECKED_CAST")
                out[0].value as Array<FloatArray>
            }
        }
    }

    private fun runBoundary(
        e: OrtEnvironment,
        sb: OrtSession,
        strokes: List<List<Pair<Float, Float>>>,
    ): Array<FloatArray> {
        val input = extractAllBoundaries(strokes)
        if (input.count <= 0) return emptyArray()
        return OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(input.imgs),
            longArrayOf(input.count.toLong(), 2L, B_IMG_SIZE.toLong(), B_IMG_SIZE.toLong()),
        ).use { tImg ->
            OnnxTensor.createTensor(
                e,
                FloatBuffer.wrap(input.geos),
                longArrayOf(input.count.toLong(), GEO_DIM.toLong()),
            ).use { tGeo ->
                sb.run(mapOf("img" to tImg, "geo" to tGeo)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    out[0].value as Array<FloatArray>
                }
            }
        }
    }

    internal fun parseMeta(bytes: ByteArray): Meta? {
        if (bytes.size < 56) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC) return null
        val version = buf.short.toInt() and 0xFFFF
        if (version != META_VERSION) return null
        buf.short // reserved flags
        val numClasses = buf.int
        val ochCount = buf.int
        val topMSplits = buf.int
        val skipTau = buf.float
        if (numClasses <= 0 || ochCount < 0 || ochCount > numClasses || topMSplits <= 0) return null
        val wBase = buf.float
        val wUncert = buf.float
        val bcLo = buf.float
        val bcHi = buf.float
        val v13Temp = buf.float
        val priorWeight = buf.float
        if (buf.remaining() < 4) return null
        val rwLen = buf.int
        if (rwLen < 8 || buf.remaining() < rwLen * 4 + numClasses * 4 + 4) return null
        val rankerWeights = FloatArray(rwLen) { buf.float }
        val priors = FloatArray(numClasses) { buf.float }
        val vocabLen = buf.int
        if (vocabLen <= 0 || buf.remaining() < vocabLen + 4) return null
        val vocabBytes = ByteArray(vocabLen)
        buf.get(vocabBytes)
        val vocab = String(vocabBytes, Charsets.UTF_8).split('\n').toTypedArray()
        if (vocab.size != numClasses) return null
        val w2Count = buf.int
        if (w2Count < 0 || buf.remaining() < w2Count * 5) return null
        val w2Keys = IntArray(w2Count) { buf.int }
        val w2Vals = ByteArray(w2Count)
        buf.get(w2Vals)
        return Meta(
            numClasses = numClasses,
            ochCount = ochCount,
            topMSplits = topMSplits,
            skipTau = skipTau,
            wBase = wBase,
            wUncert = wUncert,
            bcLo = bcLo,
            bcHi = bcHi,
            v13Temp = v13Temp,
            priorWeight = priorWeight,
            rankerWeights = rankerWeights,
            priors = priors,
            vocab = vocab,
            w2Keys = w2Keys,
            w2Vals = w2Vals,
        )
    }

    /** 在排序紧凑两字词表里 O(log N) 查找 `c0+c1` 的归一化词频加分（`0.55..1.0`，未命中返回 `0`）。 */
    internal fun lookupWord2Bonus(meta: Meta, c0: Int, c1: Int): Float {
        if (c0 < 0 || c1 < 0 || c0 > 0x7FFF || c1 > 0xFFFF || meta.w2Keys.isEmpty()) return 0f
        val key = (c0 shl 16) or c1
        val pos = meta.w2Keys.binarySearch(key)
        if (pos < 0) return 0f
        val q = meta.w2Vals[pos].toInt() and 0xFF
        return if (q <= 0) 0f else 0.55f + 0.45f * ((q - 1) / 254f)
    }

    /**
     * 与 `zh_features.render_single_5ch` 逐项一致的 64×64×5 严格无向特征渲染：
     * - 对笔画顺序置换 100% 不变；
     * - 对任意单笔/全部笔画点序反转 100% 不变（规范化方向角到 `[0, π)` 且中点对称采样）。
     */
    internal fun render5ch(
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
        val maxC = IMG_SIZE - 1.001f

        val mass = FloatArray(IMG_CHANNELS * plane)

        for (st in strokes) {
            val n = st.size
            if (n == 0) continue
            if (n == 1) {
                splatDot5ch(mass, plane, st[0].first * scale + ox, st[0].second * scale + oy, maxC)
                continue
            }
            val xs = FloatArray(n) { st[it].first * scale + ox }
            val ys = FloatArray(n) { st[it].second * scale + oy }
            var totalLen = 0f
            for (i in 0 until n - 1) {
                totalLen += hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i])
            }
            if (totalLen < 0.70f) {
                var sx = 0f
                var sy = 0f
                for (i in 0 until n) {
                    sx += xs[i]
                    sy += ys[i]
                }
                splatDot5ch(mass, plane, sx / n, sy / n, maxC)
                continue
            }
            for (i in 0 until n - 1) {
                val x0 = xs[i]
                val y0 = ys[i]
                val dx = xs[i + 1] - x0
                val dy = ys[i + 1] - y0
                val sl = hypot(dx, dy)
                if (sl <= 1e-5f) continue
                val flip = (dx < 0f) || (dx == 0f && dy < 0f)
                val cdx = if (flip) -dx else dx
                val cdy = if (flip) -dy else dy
                var ang = atan2(cdy.toDouble(), cdx.toDouble())
                if (ang < 0.0) ang += PI
                if (ang >= PI) ang -= PI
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

                for (s in 0 until steps) {
                    val t = (s + 0.5f) / steps.toFloat()
                    val px = x0 + dx * t
                    val py = y0 + dy * t
                    if (px < 0f || px > maxC || py < 0f || py > maxC) continue
                    val ix = px.toInt()
                    val iy = py.toInt()
                    val fx = px - ix
                    val fy = py - iy
                    val idx00 = iy * IMG_SIZE + ix
                    val w00 = wStep * (1f - fx) * (1f - fy)
                    val w01 = wStep * fx * (1f - fy)
                    val w10 = wStep * (1f - fx) * fy
                    val w11 = wStep * fx * fy

                    accum4(mass, idx00, IMG_SIZE, w00, w01, w10, w11)
                    accum4(mass, baseO0 + idx00, IMG_SIZE, w00 * ow0, w01 * ow0, w10 * ow0, w11 * ow0)
                    accum4(mass, baseO1 + idx00, IMG_SIZE, w00 * ow1, w01 * ow1, w10 * ow1, w11 * ow1)
                }
            }
        }

        var cur = mass
        if (blurPasses > 0) {
            val tmp = FloatArray(IMG_CHANNELS * plane)
            val dst = FloatArray(IMG_CHANNELS * plane)
            repeat(blurPasses) {
                blur3x3Sep(cur, tmp, dst, IMG_CHANNELS, IMG_SIZE)
                cur = dst.copyOf()
            }
        }

        for (p in 0 until plane) {
            out[p] = 1f - exp(-cur[p] * 2.4f)
            for (c in 1 until IMG_CHANNELS) {
                out[c * plane + p] = 1f - exp(-cur[c * plane + p] * 3.2f)
            }
        }
        return out
    }

    /** 与 `train_cyink_zh_boundary.extract_all_boundaries` 逐项一致的切分特征提取。 */
    internal fun extractAllBoundaries(strokes: List<List<Pair<Float, Float>>>): BoundaryInput {
        val n = strokes.size
        if (n < 2) return BoundaryInput(FloatArray(0), FloatArray(0), 0)
        val count = n - 1
        val bPlane = B_IMG_SIZE * B_IMG_SIZE
        val imgs = FloatArray(count * 2 * bPlane)
        val geos = FloatArray(count * GEO_DIM)

        val (wx0, wy0, wx1, wy1) = bboxXy(strokes)
        val bw = max(wx1 - wx0, 1e-3f)
        val bh = max(wy1 - wy0, 1e-3f)
        val side = max(max(bw, bh), 1e-3f)
        val scale = (B_IMG_SIZE - 1f) / (side * 1.18f)
        val ox = (B_IMG_SIZE - 1f) * 0.5f - 0.5f * (wx0 + wx1) * scale
        val oy = (B_IMG_SIZE - 1f) * 0.5f - 0.5f * (wy0 + wy1) * scale

        val sLens = FloatArray(n) { strokeLength(strokes[it]) }
        var totLen = 0f
        for (sl in sLens) totLen += sl
        if (totLen < 1e-3f) totLen = 1e-3f
        var prefixLen = 0f

        for (j in 1 until n) {
            val idx = j - 1
            prefixLen += sLens[j - 1]
            val lSts = strokes.subList(0, j)
            val rSts = strokes.subList(j, n)
            val lImg = rasterize1ch(lSts, B_IMG_SIZE, scale, ox, oy)
            val rImg = rasterize1ch(rSts, B_IMG_SIZE, scale, ox, oy)
            val imgBase = idx * 2 * bPlane
            System.arraycopy(lImg, 0, imgs, imgBase, bPlane)
            System.arraycopy(rImg, 0, imgs, imgBase + bPlane, bPlane)

            val (lx0, ly0, lx1, ly1) = bboxXy(lSts)
            val (rx0, ry0, rx1, ry1) = bboxXy(rSts)
            val lw = max(lx1 - lx0, 1e-3f)
            val lh = max(ly1 - ly0, 1e-3f)
            val rw = max(rx1 - rx0, 1e-3f)
            val rh = max(ry1 - ry0, 1e-3f)
            val lcx = 0.5f * (lx0 + lx1)
            val lcy = 0.5f * (ly0 + ly1)
            val rcx = 0.5f * (rx0 + rx1)
            val rcy = 0.5f * (ry0 + ry1)

            val ix = max(0f, min(lx1, rx1) - max(lx0, rx0))
            val iy = max(0f, min(ly1, ry1) - max(ly0, ry0))
            val inter = ix * iy
            val union = max(lw * lh + rw * rh - inter, 1e-3f)
            val iou = inter / union
            val xOv = ix / max(min(lw, rw), 1e-3f)
            val yOv = iy / max(min(lh, rh), 1e-3f)

            val pPrev = strokes[j - 1].last()
            val pNext = strokes[j].first()
            val jdx = (pNext.first - pPrev.first) / side
            val jdy = (pNext.second - pPrev.second) / side
            val jdist = hypot(jdx, jdy)

            val gBase = idx * GEO_DIM
            geos[gBase + 0] = ln(1f + n.toFloat()) / 3.5f
            geos[gBase + 1] = min(bw / bh, 4f) / 2f
            geos[gBase + 2] = j.toFloat() / max(n, 1).toFloat()
            geos[gBase + 3] = min(j, n - j).toFloat() / max(n, 1).toFloat()
            geos[gBase + 4] = lw / side
            geos[gBase + 5] = lh / side
            geos[gBase + 6] = min(lw / lh, 3f) / 2f
            geos[gBase + 7] = rw / side
            geos[gBase + 8] = rh / side
            geos[gBase + 9] = min(rw / rh, 3f) / 2f
            geos[gBase + 10] = (rcx - lcx) / side
            geos[gBase + 11] = (rcy - lcy) / side
            geos[gBase + 12] = (rx0 - lx1) / side
            geos[gBase + 13] = (ry0 - ly1) / side
            geos[gBase + 14] = min(xOv, 1f)
            geos[gBase + 15] = min(yOv, 1f)
            geos[gBase + 16] = min(iou, 1f)
            geos[gBase + 17] = jdx.coerceIn(-2f, 2f)
            geos[gBase + 18] = jdy.coerceIn(-2f, 2f)
            geos[gBase + 19] = min(jdist, 2.5f)
            geos[gBase + 20] = prefixLen / totLen
            geos[gBase + 21] = sLens[j - 1] / totLen
        }
        return BoundaryInput(imgs, geos, count)
    }

    private fun rasterize1ch(
        strokes: List<List<Pair<Float, Float>>>,
        size: Int,
        scale: Float,
        ox: Float,
        oy: Float,
    ): FloatArray {
        val plane = size * size
        val mass = FloatArray(plane)
        val maxC = size - 1.001f
        for (st in strokes) {
            val n = st.size
            if (n == 0) continue
            if (n == 1) {
                val gx = (st[0].first * scale + ox).coerceIn(0f, maxC)
                val gy = (st[0].second * scale + oy).coerceIn(0f, maxC)
                mass[gy.toInt() * size + gx.toInt()] += 2f
                continue
            }
            for (i in 0 until n - 1) {
                val x0 = st[i].first * scale + ox
                val y0 = st[i].second * scale + oy
                val dx = (st[i + 1].first * scale + ox) - x0
                val dy = (st[i + 1].second * scale + oy) - y0
                val sl = hypot(dx, dy)
                if (sl <= 1e-4f) continue
                val steps = max(1, ceil(sl * 1.5f).toInt())
                val wStep = sl / steps.toFloat()
                for (s in 0 until steps) {
                    val t = (s + 0.5f) / steps.toFloat()
                    val px = x0 + dx * t
                    val py = y0 + dy * t
                    if (px < 0f || px > maxC || py < 0f || py > maxC) continue
                    val ix = px.toInt()
                    val iy = py.toInt()
                    val fx = px - ix
                    val fy = py - iy
                    val idx00 = iy * size + ix
                    accum4(
                        mass, idx00, size,
                        wStep * (1f - fx) * (1f - fy),
                        wStep * fx * (1f - fy),
                        wStep * (1f - fx) * fy,
                        wStep * fx * fy,
                    )
                }
            }
        }
        val tmp = FloatArray(plane)
        val dst = FloatArray(plane)
        blur3x3Sep(mass, tmp, dst, 1, size)
        for (p in 0 until plane) {
            dst[p] = 1f - exp(-dst[p] * 2.2f)
        }
        return dst
    }

    /**
     * 巴氏系数平滑门控双流融合（返回全词表归一化 log-prob）：
     * - `v13Raw` 来自 `HandwritingEngine.predictRaw`（softmax 后概率），经精确温度重标定 `p^(1/T)/Z`；
     * - 仅对 `0 until ochCount`（7,356 类）执行混合，`ochCount until numClasses`（1,199 个 8105/Big5 新字）
     *   保留完整 2D 分数不扣分；
     * - 倒笔顺时 `bc <= bcLo` 触发 `wb = 0`，100% 保护 2D 笔顺无关锚点。
     */
    internal fun fuseDualLogProbs(
        logits2d: FloatArray,
        v13Raw: List<HandwritingRawCandidate>,
        meta: Meta,
    ): FloatArray {
        val n = min(meta.numClasses, logits2d.size)
        val p2 = softmax(logits2d, n)
        val lp2 = FloatArray(n) { ln(max(p2[it], 1e-7f)) }
        val row = FloatArray(n)
        val validV13 = if (meta.wBase > 0f) {
            v13Raw.filter { it.index in 0 until meta.ochCount && it.score.isFinite() }
        } else {
            emptyList()
        }

        if (validV13.isEmpty()) {
            for (i in 0 until n) row[i] = lp2[i] + meta.priorWeight * meta.priors[i]
            return logSoftmaxInPlace(row)
        }

        val invT = 1.0 / max(meta.v13Temp.toDouble(), 1e-4)
        val q = DoubleArray(validV13.size)
        var sumQ = 0.0
        for (k in validV13.indices) {
            val pk = max(validV13[k].score.toDouble(), 1e-6)
            val v = exp(ln(pk) * invT)
            q[k] = v
            sumQ += v
        }
        val invSumQ = 1.0 / max(sumQ, 1e-12)
        val p1Top = FloatArray(validV13.size) { max((q[it] * invSumQ).toFloat(), 1e-7f) }

        var bc = 0.0
        for (k in validV13.indices) {
            val idx = validV13[k].index
            bc += sqrt((p2[idx] * p1Top[k]).toDouble())
        }
        var max2 = 0f
        for (i in 0 until n) if (p2[i] > max2) max2 = p2[i]

        val span = max(meta.bcHi - meta.bcLo, 1e-4f)
        val gate = ((bc.toFloat() - meta.bcLo) / span).coerceIn(0f, 1f)
        val wb = gate * (meta.wBase + meta.wUncert * (1f - max2)).coerceIn(0f, 0.72f)
        if (wb <= 1e-5f) {
            for (i in 0 until n) row[i] = lp2[i] + meta.priorWeight * meta.priors[i]
            return logSoftmaxInPlace(row)
        }

        val w2 = 1f - wb
        val tailLp1 = ln(1e-5f)
        val ochLim = min(meta.ochCount, n)
        for (i in 0 until ochLim) {
            row[i] = w2 * lp2[i] + wb * tailLp1
        }
        for (k in validV13.indices) {
            val idx = validV13[k].index
            row[idx] = w2 * lp2[idx] + wb * ln(p1Top[k])
        }
        for (i in ochLim until n) {
            row[i] = lp2[i]
        }
        for (i in 0 until n) {
            row[i] += meta.priorWeight * meta.priors[i]
        }
        return logSoftmaxInPlace(row)
    }

    /** 统一单/两字联合打分并输出校准概率候选列表。 */
    internal fun rankUnifiedCandidates(
        wholeLp: FloatArray,
        splitLps: List<Triple<SplitPick, FloatArray, FloatArray>>,
        aspect: Float,
        meta: Meta,
        topK: Int,
    ): List<HandwritingCandidate> {
        val rw = meta.rankerWeights
        val t1Ids = topIndices(wholeLp, 8)
        if (t1Ids.isEmpty()) return emptyList()
        val s1Best = wholeLp[t1Ids[0]]
        val aspC = min(aspect, 3f)

        val scores = LinkedHashMap<String, Float>(64)
        for (cid in t1Ids) {
            val txt = meta.vocab[cid]
            scores[txt] = wholeLp[cid] * rw[0]
        }

        for ((sp, lLp, rLp) in splitLps) {
            val lt = topIndices(lLp, 8)
            val rt = topIndices(rLp, 8)
            val base = rw[2] + sp.splitLogit * rw[3] + sp.multiLogit * rw[4] + aspC * rw[5] + s1Best * rw[6]
            for (c0 in lt) {
                val ch0 = meta.vocab[c0]
                val p0 = lLp[c0]
                for (c1 in rt) {
                    val txt = ch0 + meta.vocab[c1]
                    val pairLp = p0 + rLp[c1]
                    val lmB = lookupWord2Bonus(meta, c0, c1)
                    val sc = pairLp * rw[1] + base + lmB * rw[7]
                    val prev = scores[txt]
                    if (prev == null || sc > prev) {
                        scores[txt] = sc
                    }
                }
            }
        }

        val sorted = scores.entries.sortedByDescending { it.value }
        val limit = min(topK, sorted.size)
        if (limit <= 0) return emptyList()
        val picked = sorted.take(limit).toMutableList()
        // 保留至少 1 个整字备选在候选栏末尾：防偶发误切时无需回删即可一键选回单字，不改变前排排序
        if (limit >= 5 && picked.none { it.key.length == 1 }) {
            val bestSingle = sorted.firstOrNull { it.key.length == 1 }
            if (bestSingle != null) picked[limit - 1] = bestSingle
        }
        val topVals = FloatArray(limit) { picked[it].value }
        val probs = softmax(topVals, limit)
        return List(limit) { i ->
            HandwritingCandidate(picked[i].key, probs[i].coerceIn(1e-6f, 1f))
        }
    }

    private fun topSingleCandidates(lp: FloatArray, vocab: Array<String>, topK: Int): List<HandwritingCandidate> {
        val ids = topIndices(lp, topK)
        return ids.map { id -> HandwritingCandidate(vocab[id], exp(lp[id]).coerceIn(1e-6f, 1f)) }
    }

    private fun topIndices(arr: FloatArray, k: Int): IntArray {
        val n = arr.size
        val lim = min(k, n)
        if (lim <= 0) return IntArray(0)
        val idx = IntArray(lim) { -1 }
        val vals = FloatArray(lim) { Float.NEGATIVE_INFINITY }
        var filled = 0
        var minPos = 0
        var minVal = Float.NEGATIVE_INFINITY
        for (i in 0 until n) {
            val v = arr[i]
            if (filled < lim) {
                idx[filled] = i
                vals[filled] = v
                filled++
                if (filled == lim) {
                    minPos = 0
                    minVal = vals[0]
                    for (t in 1 until lim) if (vals[t] < minVal) { minVal = vals[t]; minPos = t }
                }
            } else if (v > minVal) {
                idx[minPos] = i
                vals[minPos] = v
                minPos = 0
                minVal = vals[0]
                for (t in 1 until lim) if (vals[t] < minVal) { minVal = vals[t]; minPos = t }
            }
        }
        // 简单插入排序按降序排好前 lim 个
        for (i in 1 until filled) {
            val ti = idx[i]
            val tv = vals[i]
            var j = i - 1
            while (j >= 0 && vals[j] < tv) {
                idx[j + 1] = idx[j]
                vals[j + 1] = vals[j]
                j--
            }
            idx[j + 1] = ti
            vals[j + 1] = tv
        }
        return idx
    }

    private fun strokeAspect(strokes: List<List<Pair<Float, Float>>>): Float {
        val (x0, y0, x1, y1) = bboxXy(strokes)
        return (x1 - x0) / max(y1 - y0, 1e-3f)
    }

    private fun strokeLength(st: List<Pair<Float, Float>>): Float {
        if (st.size < 2) return 0f
        var len = 0f
        for (i in 0 until st.size - 1) {
            len += hypot(st[i + 1].first - st[i].first, st[i + 1].second - st[i].second)
        }
        return len
    }

    private fun bboxXy(strokes: List<List<Pair<Float, Float>>>): FloatArray {
        var x0 = Float.POSITIVE_INFINITY
        var y0 = Float.POSITIVE_INFINITY
        var x1 = Float.NEGATIVE_INFINITY
        var y1 = Float.NEGATIVE_INFINITY
        var any = false
        for (s in strokes) for ((x, y) in s) {
            any = true
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
        }
        return if (any) floatArrayOf(x0, y0, x1, y1) else floatArrayOf(0f, 0f, 0f, 0f)
    }

    private fun accum4(buf: FloatArray, idx00: Int, width: Int, w00: Float, w01: Float, w10: Float, w11: Float) {
        buf[idx00] += w00
        buf[idx00 + 1] += w01
        buf[idx00 + width] += w10
        buf[idx00 + width + 1] += w11
    }

    private fun splatDot5ch(mass: FloatArray, plane: Int, mx: Float, my: Float, maxC: Float) {
        val gx = mx.coerceIn(0f, maxC)
        val gy = my.coerceIn(0f, maxC)
        val ix = gx.toInt()
        val iy = gy.toInt()
        val fx = gx - ix
        val fy = gy - iy
        val idx00 = iy * IMG_SIZE + ix
        val w00 = 3f * (1f - fx) * (1f - fy)
        val w01 = 3f * fx * (1f - fy)
        val w10 = 3f * (1f - fx) * fy
        val w11 = 3f * fx * fy
        accum4(mass, idx00, IMG_SIZE, w00, w01, w10, w11)
        val q00 = w00 * 0.25f
        val q01 = w01 * 0.25f
        val q10 = w10 * 0.25f
        val q11 = w11 * 0.25f
        for (c in 1 until IMG_CHANNELS) {
            accum4(mass, c * plane + idx00, IMG_SIZE, q00, q01, q10, q11)
        }
    }

    private fun blur3x3Sep(src: FloatArray, tmp: FloatArray, dst: FloatArray, channels: Int, size: Int) {
        val plane = size * size
        for (c in 0 until channels) {
            val base = c * plane
            for (y in 0 until size) {
                val row = base + y * size
                for (x in 0 until size) {
                    val left = if (x > 0) src[row + x - 1] else 0f
                    val mid = src[row + x]
                    val right = if (x + 1 < size) src[row + x + 1] else 0f
                    tmp[row + x] = 0.25f * left + 0.50f * mid + 0.25f * right
                }
            }
            for (y in 0 until size) {
                val row = base + y * size
                for (x in 0 until size) {
                    val up = if (y > 0) tmp[row - size + x] else 0f
                    val mid = tmp[row + x]
                    val dn = if (y + 1 < size) tmp[row + size + x] else 0f
                    dst[row + x] = 0.25f * up + 0.50f * mid + 0.25f * dn
                }
            }
        }
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp((-x.coerceIn(-20f, 20f)).toDouble()))).toFloat()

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

    private fun logSoftmaxInPlace(arr: FloatArray): FloatArray {
        var mx = Float.NEGATIVE_INFINITY
        for (v in arr) if (v > mx) mx = v
        var sum = 0.0
        for (v in arr) sum += exp((v - mx).toDouble())
        val lse = mx + ln(max(sum, 1e-12)).toFloat()
        for (i in arr.indices) arr[i] -= lse
        return arr
    }
}
