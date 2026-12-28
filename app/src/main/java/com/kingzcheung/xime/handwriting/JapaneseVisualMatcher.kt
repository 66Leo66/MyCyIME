package com.kingzcheung.xime.handwriting

import android.content.Context
import android.util.Log
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 日语手写 2D 笔顺容错字形匹配器（MOJi 式笔顺无关 / 笔画数容错核心引擎）。
 *
 * 原理：把用户笔迹投影到长宽比混合归一化的 8×8×4 无向笔段方向网格（0°/45°/90°/135°），
 * 经 3×3 空间平滑、开方压缩、L2 归一化与 256→128 白化投影后，与预先由 KanjiVG 骨架构建的
 * ~3,450 个日语常用漢字／人名用漢字／JIS 第 1 水准漢字／全部假名的 int8 模板做点积。
 *
 * 特性：
 * - 100% 笔顺无关（完全倒笔顺写 込/駅/広/図/辺/態/鯖/あ/ツ/シ 仍可命中）；
 * - 笔画数容错（拆笔、连笔仍保持高空间方向相似度）；
 * - 纯 Kotlin 整数/浮点运算，无额外神经网络开销，单次匹配 < 2 ms。
 *
 * 数据文件：`assets/handwriting/japanese_visual_v1.bin`（由 tools/handwriting_training/build_japanese_handwriting_v2.py 生成）。
 */
internal object JapaneseVisualMatcher {
    private const val TAG = "JapaneseVisualMatcher"
    const val ASSET = "handwriting/japanese_visual_v1.bin"
    private const val MAGIC = 0x564A5943 // "CYJV" little-endian
    private const val FREQUENCY_WEIGHT = 0.03f
    private const val MAX_RANK = 3500

    internal class Bank(
        val grid: Int,
        val projDim: Int,
        val aspectPad: Float,
        val aspectBlend: Float,
        val mu: FloatArray,
        /** Row-major [rawDim * projDim] projection matrix decoded from fp16. */
        val proj: FloatArray,
        val scales: FloatArray,
        val ranks: IntArray,
        val labels: Array<String>,
        /** Row-major [count * projDim] int8 quantized templates. */
        val vectors: ByteArray,
    ) {
        val rawDim: Int get() = grid * grid * 4
        val count: Int get() = labels.size

        /** 对笔迹做 2D 无向方向匹配，返回按分数降序的前 [topK] 个 (字, 分数)。 */
        fun match(strokes: List<List<Pair<Float, Float>>>, topK: Int = 80): List<Pair<String, Float>> {
            if (strokes.isEmpty() || count == 0 || topK <= 0) return emptyList()
            val raw = extractRawFeature(strokes, grid, aspectPad, aspectBlend)
            val q = projectQuery(raw) ?: return emptyList()

            val k = min(topK, count)
            val topIdx = IntArray(k) { -1 }
            val topVal = FloatArray(k) { Float.NEGATIVE_INFINITY }
            val logMax = ln(MAX_RANK.toFloat())
            val dim = projDim
            val vecs = vectors
            val sc = scales
            val rk = ranks

            var minPos = 0
            var minVal = Float.NEGATIVE_INFINITY
            var filled = 0

            for (i in 0 until count) {
                val base = i * dim
                var dot = 0f
                var j = 0
                while (j < dim) {
                    dot += q[j] * vecs[base + j]
                    j++
                }
                var score = dot * (sc[i] / 127f)
                val r = rk[i]
                if (r > 0) {
                    val clamped = r.coerceIn(1, MAX_RANK)
                    score += FREQUENCY_WEIGHT * (1f - ln(clamped.toFloat()) / logMax)
                }
                if (filled < k) {
                    topIdx[filled] = i
                    topVal[filled] = score
                    filled++
                    if (filled == k) {
                        minPos = 0
                        minVal = topVal[0]
                        for (t in 1 until k) {
                            if (topVal[t] < minVal) { minVal = topVal[t]; minPos = t }
                        }
                    }
                } else if (score > minVal) {
                    topIdx[minPos] = i
                    topVal[minPos] = score
                    minPos = 0
                    minVal = topVal[0]
                    for (t in 1 until k) {
                        if (topVal[t] < minVal) { minVal = topVal[t]; minPos = t }
                    }
                }
            }

            val out = ArrayList<Pair<String, Float>>(filled)
            for (t in 0 until filled) {
                val idx = topIdx[t]
                if (idx >= 0) out.add(labels[idx] to topVal[t])
            }
            out.sortByDescending { it.second }
            return out
        }

        private fun projectQuery(raw: FloatArray): FloatArray? {
            val rDim = rawDim
            val pDim = projDim
            val out = FloatArray(pDim)
            val m = mu
            val w = proj
            for (r in 0 until rDim) {
                val v = raw[r] - m[r]
                if (v == 0f) continue
                val rowOff = r * pDim
                var c = 0
                while (c < pDim) {
                    out[c] += v * w[rowOff + c]
                    c++
                }
            }
            var normSq = 0f
            for (c in 0 until pDim) normSq += out[c] * out[c]
            val norm = sqrt(normSq)
            if (norm <= 1e-9f || !norm.isFinite()) return null
            val inv = 1f / norm
            for (c in 0 until pDim) out[c] *= inv
            return out
        }
    }

    @Volatile
    private var cachedBank: Bank? = null
    private val lock = Any()

    fun hasAsset(context: Context): Boolean = runCatching {
        context.assets.open(ASSET).use { true }
    }.getOrDefault(false)

    fun bank(context: Context): Bank? {
        cachedBank?.let { return it }
        synchronized(lock) {
            cachedBank?.let { return it }
            val loaded = runCatching {
                context.assets.open(ASSET).use { parse(it) }
            }.onFailure { Log.w(TAG, "japanese visual bank load failed: ${it.message}") }.getOrNull()
            if (loaded != null) cachedBank = loaded
            return loaded
        }
    }

    fun match(context: Context, strokes: List<List<Pair<Float, Float>>>, topK: Int = 80): List<Pair<String, Float>> =
        bank(context)?.match(strokes, topK).orEmpty()

    internal fun parse(stream: InputStream): Bank? = parseBytes(stream.readBytes())

    internal fun parseBytes(bytes: ByteArray): Bank? {
        if (bytes.size < 24) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.int
        if (magic != MAGIC) return null
        val version = buf.short.toInt() and 0xffff
        if (version != 1) return null
        val grid = buf.short.toInt() and 0xffff
        val projDim = buf.short.toInt() and 0xffff
        val count = buf.int
        val aspectPad = buf.float
        val aspectBlend = buf.float
        if (grid !in 4..16 || projDim !in 16..512 || count <= 0) return null
        val rawDim = grid * grid * 4

        val mu = FloatArray(rawDim) { buf.float }
        val proj = FloatArray(rawDim * projDim) { halfToFloat(buf.short.toInt() and 0xffff) }
        val scales = FloatArray(count) { buf.float }
        val ranks = IntArray(count) { buf.short.toInt() and 0xffff }
        val labelLen = buf.int
        if (labelLen < 0 || buf.remaining() < labelLen + count * projDim) return null
        val labelBytes = ByteArray(labelLen)
        buf.get(labelBytes)
        val labels = String(labelBytes, Charsets.UTF_8).split('\n').toTypedArray()
        if (labels.size != count) return null
        val vectors = ByteArray(count * projDim)
        buf.get(vectors)
        return Bank(grid, projDim, aspectPad, aspectBlend, mu, proj, scales, ranks, labels, vectors)
    }

    /** 与 build_japanese_handwriting_v2.py 的 extract_2d_dir_feature 保持逐公式一致。 */
    internal fun extractRawFeature(
        strokes: List<List<Pair<Float, Float>>>,
        grid: Int = 8,
        aspectPad: Float = 0.06f,
        aspectBlend: Float = 0.50f,
    ): FloatArray {
        val rawDim = grid * grid * 4
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var hasPoint = false
        for (s in strokes) {
            for ((x, y) in s) {
                hasPoint = true
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (!hasPoint) return FloatArray(rawDim)

        val w = max(maxX - minX, 1e-4f)
        val h = max(maxY - minY, 1e-4f)
        val cx = 0.5f * (minX + maxX)
        val cy = 0.5f * (minY + maxY)
        val maxDim = max(w, h)
        val sx = (maxDim * (1f - aspectBlend) + w * aspectBlend) * (1f + 2f * aspectPad)
        val sy = (maxDim * (1f - aspectBlend) + h * aspectBlend) * (1f + 2f * aspectPad)

        val feat = FloatArray(rawDim)
        var totalLen = 0f
        val maxGrid = grid - 1.0001f
        val pi = Math.PI.toFloat()

        for (s in strokes) {
            if (s.isEmpty()) continue
            if (s.size == 1) {
                val nx = ((s[0].first - cx) / sx + 0.5f) * (grid - 1)
                val ny = ((s[0].second - cy) / sy + 0.5f) * (grid - 1)
                val ix = nx.roundToInt().coerceIn(0, grid - 1)
                val iy = ny.roundToInt().coerceIn(0, grid - 1)
                val base = (iy * grid + ix) * 4
                feat[base] += 0.05f
                feat[base + 1] += 0.05f
                feat[base + 2] += 0.05f
                feat[base + 3] += 0.05f
                totalLen += 0.2f
                continue
            }
            for (i in 0 until s.size - 1) {
                val x0 = (s[i].first - cx) / sx + 0.5f
                val y0 = (s[i].second - cy) / sy + 0.5f
                val x1 = (s[i + 1].first - cx) / sx + 0.5f
                val y1 = (s[i + 1].second - cy) / sy + 0.5f
                val dx = x1 - x0
                val dy = y1 - y0
                val segLen = hypot(dx, dy)
                if (segLen < 1e-6f) continue
                totalLen += segLen

                var ang = atan2(dy, dx) % pi
                if (ang < 0f) ang += pi
                val bf = ang / pi * 4f
                val b0 = floor(bf).toInt() and 3
                val b1 = (b0 + 1) and 3
                val wb1 = bf - floor(bf)
                val wb0 = 1f - wb1

                val steps = max(1, ceil(segLen * grid * 2.5f).toInt())
                val wStep = segLen / steps
                for (k in 0 until steps) {
                    val t = (k + 0.5f) / steps
                    val gx = ((x0 + dx * t) * (grid - 1)).coerceIn(0f, maxGrid)
                    val gy = ((y0 + dy * t) * (grid - 1)).coerceIn(0f, maxGrid)
                    val ix = gx.toInt()
                    val iy = gy.toInt()
                    val fx = gx - ix
                    val fy = gy - iy
                    val w00 = (1f - fx) * (1f - fy) * wStep
                    val w10 = fx * (1f - fy) * wStep
                    val w01 = (1f - fx) * fy * wStep
                    val w11 = fx * fy * wStep

                    val o00 = (iy * grid + ix) * 4
                    val o10 = o00 + 4
                    val o01 = ((iy + 1) * grid + ix) * 4
                    val o11 = o01 + 4

                    feat[o00 + b0] += w00 * wb0; feat[o00 + b1] += w00 * wb1
                    feat[o10 + b0] += w10 * wb0; feat[o10 + b1] += w10 * wb1
                    feat[o01 + b0] += w01 * wb0; feat[o01 + b1] += w01 * wb1
                    feat[o11 + b0] += w11 * wb0; feat[o11 + b1] += w11 * wb1
                }
            }
        }

        if (totalLen > 1e-6f) {
            val invLen = 1f / totalLen
            for (i in 0 until rawDim) feat[i] *= invLen
        }

        // Separable 3x3 spatial blur [0.2, 0.6, 0.2] with zero padding
        val tmp = FloatArray(rawDim)
        for (y in 0 until grid) {
            for (x in 0 until grid) {
                val dst = (y * grid + x) * 4
                for (b in 0 until 4) {
                    var acc = 0.6f * feat[dst + b]
                    if (y > 0) acc += 0.2f * feat[((y - 1) * grid + x) * 4 + b]
                    if (y + 1 < grid) acc += 0.2f * feat[((y + 1) * grid + x) * 4 + b]
                    tmp[dst + b] = acc
                }
            }
        }
        val blurred = FloatArray(rawDim)
        var normSq = 0f
        for (y in 0 until grid) {
            for (x in 0 until grid) {
                val dst = (y * grid + x) * 4
                for (b in 0 until 4) {
                    var acc = 0.6f * tmp[dst + b]
                    if (x > 0) acc += 0.2f * tmp[(y * grid + x - 1) * 4 + b]
                    if (x + 1 < grid) acc += 0.2f * tmp[(y * grid + x + 1) * 4 + b]
                    val sq = if (acc > 0f) sqrt(acc) else 0f
                    blurred[dst + b] = sq
                    normSq += sq * sq
                }
            }
        }
        val norm = sqrt(normSq)
        if (norm > 1e-9f) {
            val inv = 1f / norm
            for (i in 0 until rawDim) blurred[i] *= inv
        }
        return blurred
    }

    private fun halfToFloat(h: Int): Float {
        val sign = (h ushr 15) and 1
        val exp = (h ushr 10) and 0x1f
        val mant = h and 0x3ff
        val bits = when {
            exp == 0 && mant == 0 -> sign shl 31
            exp == 0 -> {
                var e = -14
                var m = mant
                while (m and 0x400 == 0) { m = m shl 1; e-- }
                (sign shl 31) or ((e + 127) shl 23) or ((m and 0x3ff) shl 13)
            }
            exp == 31 -> (sign shl 31) or (0xff shl 23) or (mant shl 13)
            else -> (sign shl 31) or ((exp - 15 + 127) shl 23) or (mant shl 13)
        }
        return java.lang.Float.intBitsToFloat(bits)
    }
}
