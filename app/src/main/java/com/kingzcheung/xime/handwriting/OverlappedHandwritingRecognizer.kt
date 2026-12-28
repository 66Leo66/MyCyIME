package com.kingzcheung.xime.handwriting

/**
 * 叠写（连写）识别引擎：在单字识别模型之上实现多字连笔切分。
 *
 * 原理：过分割 + 动态规划组合打分。把笔画序列按所有可能的切分点切段，
 * 每段送单字模型识别，DP 求全局最优切分。段间比较用"段均分 + 切分惩罚"，
 * 解决部件成字问题（如"张" = 弓 + 长，两者都是独立汉字）：
 * 未写完时即使被切成 [弓][卜]，写完后合并段"张"的分数更高，均分比较
 * 会切回单段，上屏内容随之替换纠正。
 *
 * 缓存约定：笔画序列只允许尾部追加（前缀不变），段推理结果跨笔画复用；
 * 笔画缓冲被裁剪/清空时必须调用 [reset] 使缓存失效。
 *
 * 推理成本：每追加一笔，仅新增 ≤ [maxStrokesPerSegment] 次单字 ONNX 推理
 * （其余段全部命中缓存），后台线程调用即可。
 */
class OverlappedHandwritingRecognizer(
    /** 活动笔画最多同时叠写的字数，超过后由调用方固化最早的字。 */
    private val maxSegments: Int = DEFAULT_MAX_SEGMENTS,
    /** 单个字允许的最大笔画数（超出视为不可识别为单字）。 */
    private val maxStrokesPerSegment: Int = DEFAULT_MAX_STROKES_PER_SEGMENT,
    /**
     * 并排书写：新的一段整体落在前面所有笔迹右边、中间留出明显空隙时，当作换字（和停顿同等的切分信号）。
     * 日语、英文手写打开；中文习惯叠写在同一处，不打开（左右结构的字不会被拆开）。
     */
    private val sideBySide: Boolean = false,
    /**
     * 英文字母：一个字母的笔画在左右方向大多连着或重叠（i、j 的点在竖上方），左右断开得越宽越可能是两个字母，
     * 按空隙大小罚分，不让 c、o 这样挨着写的两个字母合成 O；但 H 的横常常不碰两竖，小空隙不罚。
     * 另外按字母高矮区分 o/O、c/C 这类只差大小的字母。假名不能这样做（い、ハ 的两笔本身就左右分开）。
     */
    private val lettersApart: Boolean = false,
    /**
     * 英文字母每切一段的成本（[lettersApart] 时用）：一段的分数高过它才值得单独成一个字母。
     * 按打分的尺度定：字母模板的余弦约 0.85，汉字模型里字母的概率低得多，约 0.1。
     */
    private val letterCost: Float = TEMPLATE_LETTER_COST,
    /**
     * 中文：整段笔迹宽是高的这么多倍以上时，当作从左往右并排写了几个字，按位置切（同日语），
     * 只有整段像一个字的分数够高时才仍当一个字。0 = 不看（一直按叠写）。
     * 12-07 评测（训练后才来的 324 人，留出一半人验证）：两字词首选 33.0→38.0%，常用字不变。
     */
    private val hanWideRatio: Float = 0f,
    /**
     * 日语并排连写模式：
     * - 剪枝超宽/跨明显字间隙的无效子段，把 14 笔（如「あなたは」）的段评估从 105 次压到约 15～25 次，消除 2 秒卡顿；
     * - 禁止顶部小浊点/半浊点（゛/゜）独立成字，彻底杜绝单字「だ」被劈成「アニい」；
     * - 提高多段切分惩罚（0.14）并在明显水平间隙（≥0.14 行高）给换字加分，保护「な/た/は/だ」左右部件不被拆碎；
     * - 多字平假名串里对形近汉字/片假名（二↔こ、ニ↔こ、リ↔り、入↔へ）做平假名连贯纠偏。
     */
    private val japaneseSideBySide: Boolean = false,
) {
    /**
     * 单个切分段（一个字）。
     *
     * @param startStroke 段起始笔画索引（0-based，相对本次 recognize 输入）。
     * @param strokeCount 段内笔画数。
     * @param candidates 候选字列表（降序，非空）。
     */
    data class Segment(
        val startStroke: Int,
        val strokeCount: Int,
        val candidates: List<HandwritingCandidate>,
        /** 公式模式：整段笔迹重新识别的结果，替换掉之前未上屏的候选，而不是接在后面。 */
        val replacesPending: Boolean = false,
        /** 中文叠写仅末段携带，供用户用一个字替换本次识别的全部切分段。 */
        val wholeCandidates: List<HandwritingCandidate> = emptyList(),
        /** 这一段的笔画（中文末段才带）：停顿后接着写同一个字时，和下一批笔画合起来重认（见 [HandwritingJoin]）。 */
        val ink: List<List<Pair<Float, Float>>> = emptyList(),
        /** 和候选队列里的这一段（上一批的最后一个字）合成了一个字：上屏前替换掉它。 */
        val joins: Segment? = null,
        /** 合并前这一段自己的候选：队列末尾已经不是 [joins]（已上屏、已删除）时退回用它。 */
        val separate: List<HandwritingCandidate> = emptyList(),
    )

    /**
     * 识别结果。
     *
     * @param segments 最优切分（时间序）：最后一段为"当前正在写的字"，
     *                 前面的段已可固化上屏。段候选非空。
     * @param totalScore 最优切分的识别分总和。
     * @param avgScore 段均分（切分比较依据）。
     */
    data class Result(
        val segments: List<Segment>,
        val totalScore: Float,
        val avgScore: Float,
    )

    private val segCache = HashMap<Long, List<HandwritingCandidate>>()

    /**
     * 对笔画序列做叠写识别。
     *
     * @param strokes 笔画序列（时间序，前缀不可变；超长时自动裁剪并清缓存）。
     * @param gaps 笔间时间间隔（毫秒）：gaps[j] = 第 j 笔起笔与第 j-1 笔收笔的
     *             间隔（gaps[0] 恒为 0）。分割信号：停顿处倾向切分、连笔处压制切分。
     *             与 strokes 长度一致或为空（视为无间隔信息）。
     * @param predictFn 单字识别函数，生产环境用 [HandwritingEngine.predict]；
     *                  测试注入假模型。
     */
    fun recognize(
        strokes: List<List<Pair<Float, Float>>>,
        gaps: List<Long> = emptyList(),
        predictFn: (List<List<Pair<Float, Float>>>, Int) -> List<HandwritingCandidate> =
            { s, k -> HandwritingEngine.predict(s, k) }
    ): Result {
        val bounded = if (strokes.size > maxSegments * maxStrokesPerSegment) {
            reset()
            strokes.takeLast(maxSegments * maxStrokesPerSegment)
        } else {
            strokes
        }
        val n = bounded.size
        if (n == 0) return Result(emptyList(), 0f, 0f)
        val layout = when {
            japaneseSideBySide -> SideBySide(bounded)
            sideBySide || lettersApart -> SideBySide(bounded)
            hanWideRatio > 0f && n >= 2 -> SideBySide(bounded).takeIf { it.aspect >= hanWideRatio }
            else -> null
        }
        // 中文写得很宽：按并排切，但整段像一个字时仍当一个字（左右结构的字也会写得偏宽）
        val hanWide = layout != null && !sideBySide && !lettersApart && !japaneseSideBySide
        val startedAt = System.nanoTime()
        val cachedBefore = segCache.size

        // 日语单字快速通道：整段不宽且没有清晰字间隙时（含写完「た」短停再点「゛」成「だ」），整字置信度够高直接返回单字。
        if (japaneseSideBySide && layout != null && layout.aspect < JA_SINGLE_MAX_ASPECT && !layout.hasJapaneseGap()) {
            val merged = segmentCandidates(0, n, bounded, predictFn)
            val mergedScore = merged.firstOrNull()?.score ?: 0f
            if (mergedScore >= JA_SINGLE_MIN_SCORE) {
                return Result(listOf(Segment(0, n, merged)), mergedScore, mergedScore)
            }
        }

        // 叠写（中文）先认整段：没有换字停顿、整段当一个字的分数够高时，下面的 DP 不管怎么切，
        // 最后都会被“一个字”先验改回这一整段（见 DP 之后的合并判断），结果完全一样。
        // 先认这一段就够了，不必把每个子段都送模型（n 笔要认 n(n+1)/2 次，10 笔 55 次）。
        if ((layout == null || hanWide) && !hasPauseBoundary(gaps)) {
            val merged = segmentCandidates(0, n, bounded, predictFn)
            val mergedScore = merged.firstOrNull()?.score ?: 0f
            if (mergedScore >= MERGED_CHAR_MIN_SCORE) {
                android.util.Log.i(
                    "HandwritingChain",
                    "recognize→single char first strokes=$n score=$mergedScore predicts=${segCache.size - cachedBefore}" +
                        " ms=${(System.nanoTime() - startedAt) / 1_000_000}"
                )
                return Result(listOf(Segment(0, n, merged)), mergedScore, mergedScore)
            }
        }

        val neg = Float.NEGATIVE_INFINITY
        // best[k][i]：前 i 笔切成 k 段的最大识别分总和（含时间间隔偏置）
        val best = Array(maxSegments + 1) { FloatArray(n + 1) { neg } }
        val back = Array(maxSegments + 1) { IntArray(n + 1) { -1 } }
        best[0][0] = 0f

        for (k in 1..maxSegments) {
            for (i in 1..n) {
                val minJ = (i - maxStrokesPerSegment).coerceAtLeast(0)
                for (j in minJ until i) {
                    val prev = best[k - 1][j]
                    if (prev == neg) continue
                    if (japaneseSideBySide && layout != null) {
                        val isWhole = j == 0 && i == n
                        if (!isWhole && layout.isJapaneseSmallMark(j, i)) continue
                        if (!isWhole && i - j > 1 && layout.widthRatio(j, i) > JA_MAX_CHAR_WIDTH_RATIO) continue
                        if (i - j > 1 && layout.hasWideInternalGap(j, i, JA_INTERNAL_GAP_CUTOFF)) continue
                    }
                    val candidates = letterDots(layout, j, i, segmentCandidates(j, i, bounded, predictFn))
                    if (candidates.isEmpty()) continue
                    // 时间偏置：j>0 时新段起笔与上一段收笔的间隔影响切分倾向
                    // 英文字母之间和字母内部的笔间隔一样短，连笔压制只会把 ti 合成 t：字母只认停顿加分
                    val gapBias = if (j > 0 && j < gaps.size) {
                        gapBias(gaps[j]).let {
                            when {
                                lettersApart -> it.coerceAtLeast(0f)
                                japaneseSideBySide -> it * 0.5f
                                else -> it
                            }
                        }
                    } else 0f
                    // 位置偏置：并排书写时，这一段整体在前面笔迹右边并留出空隙，倾向在此换字
                    val spaceBias = when {
                        j <= 0 || layout == null -> 0f
                        japaneseSideBySide && layout.isJapaneseBoundary(j, i) -> JA_GAP_SPLIT_BONUS
                        !japaneseSideBySide && layout.isBoundary(j, i) -> GAP_SPLIT_BONUS
                        else -> 0f
                    }
                    val spanPenalty = if (lettersApart) layout?.spanPenalty(j, i) ?: 0f else 0f
                    // 假名、汉字大致方正：比行高窄很多的一段多半是半个字（い 的一笔被认成 し）
                    val narrowPenalty = if (!lettersApart) layout?.narrowPenalty(j, i) ?: 0f else 0f
                    // 从左往右写时，下一个字不会退回去压在前面的字上（に 的右半被认成 ト、し）；停顿后叠写不算
                    val pausedHere = j < gaps.size && gaps[j] >= GAP_SPLIT_MS
                    val overlapPenalty = if (j > 0 && (!pausedHere || japaneseSideBySide)) layout?.overlapPenalty(j, i) ?: 0f else 0f
                    val score = prev + candidates[0].score + gapBias + spaceBias - spanPenalty - narrowPenalty - overlapPenalty
                    if (best[k][i] == neg || score > best[k][i]) {
                        best[k][i] = score
                        back[k][i] = j
                    }
                }
            }
        }

        // 段间比较：段均分 - 每多切一段的惩罚。均分避免"两段低分字之和
        // 虚高压过单段高分字"；惩罚避免"多一刀白赚分数"。
        var bestK = 0
        var bestNorm = neg
        for (k in 1..maxSegments) {
            val total = best[k][n]
            if (total == neg) continue
            // 英文字母：比总分减去每个字母的成本。均分会让两个都认得好的字母（pp）合成一个勉强像的（P）
            val segPenalty = if (japaneseSideBySide) JA_SEGMENT_PENALTY else SEGMENT_PENALTY
            val norm = if (lettersApart) total - letterCost * k else total / k - segPenalty * (k - 1)
            if (norm > bestNorm) {
                bestNorm = norm
                bestK = k
            }
        }
        if (bestK == 0) return Result(emptyList(), 0f, 0f)

        // 最小诊断日志（2026-09-25 手写“第1/3字”排查）：把切分决策的输入与结论一次打出来
        android.util.Log.i(
            "HandwritingChain",
            "recognize strokes=$n gaps=$gaps bestK=$bestK norm=$bestNorm pauseBoundary=${hasPauseBoundary(gaps)}" +
                " sideBySide=${layout?.hasBoundary()} predicts=${segCache.size - cachedBefore}" +
                " ms=${(System.nanoTime() - startedAt) / 1_000_000}"
        )

        // "一个字"先验：DP 选出多段时，必须存在"显著换字停顿"才信任切分。
        // 显著性用相对阈值判定——边界间隔显著高于窗口内笔间间隔中位数
        // （慢写者字内间隔本身高，绝对阈值会把匀速书写的复杂字拆开；
        //   快写者字间间隔虽小但相对突出，仍能正确检出）。
        // 无显著停顿时按单字处理（合并段识别），输入框始终只显示一个字；
        // 连笔写多字词时合并段分数必然极低（跨字笔迹不成字），仍尊重 DP 切分。
        // 并排书写（日语、英文）不走这条：靠上面的位置判断（空隙、偏窄、压回前字）切分。
        var wholeCandidates = emptyList<HandwritingCandidate>()
        if (bestK >= 2 && !hasPauseBoundary(gaps) && layout == null) {
            val merged = segmentCandidates(0, n, bounded, predictFn)
            val mergedScore = merged.firstOrNull()?.score ?: 0f
            var end = n
            var confidentFragments = true
            for (k in bestK downTo 1) {
                val start = back[k][end]
                if ((segmentCandidates(start, end, bounded, predictFn).firstOrNull()?.score ?: 0f) < MERGED_CHAR_MIN_SCORE) {
                    confidentFragments = false
                }
                end = start
            }
            // Weak Han fragments must not multiply an uncertain single character into several.
            // Keep clear multi-character results and explicit inter-character pauses intact.
            if (merged.isNotEmpty() && (mergedScore >= MERGED_CHAR_MIN_SCORE ||
                    n <= maxStrokesPerSegment && !confidentFragments)) {
                android.util.Log.i(
                    "HandwritingChain",
                    "recognize→merged single char score=$mergedScore bestK=$bestK strokes=$n"
                )
                return Result(listOf(Segment(0, n, merged)), mergedScore, mergedScore)
            }
            // 例如「炤」的两个部件都能独立成字。复用已按语言和字表过滤的整字结果，保留原切分首选。
            if (n <= maxStrokesPerSegment) wholeCandidates = merged
        } else if (bestK >= 2 && !sideBySide && !lettersApart && n <= maxStrokesPerSegment) {
            // 中文有换字停顿、或按并排切开时：整段当一个字的结果也放进备选（不改首选；候选栏排在连写前三名之后）。
            // 12-07 评测：常用字前五 84.9→87.2%，生僻字前五 75.9→81.6%，首选和两字词不变。
            wholeCandidates = segmentCandidates(0, n, bounded, predictFn)
        }

        val segments = mutableListOf<Segment>()
        var i = n
        for (k in bestK downTo 1) {
            val j = back[k][i]
            val candidates = letterDots(layout, j, i, segmentCandidates(j, i, bounded, predictFn))
            segments.add(0, Segment(j, i - j, candidates, wholeCandidates = if (i == n) wholeCandidates else emptyList()))
            i = j
        }
        if (lettersApart && layout != null && segments.size >= 2) {
            // 同一行里比最高的字母矮很多的是小写，和矮字母并排、自己一样高的是大写（o/O、c/C、s/S…只差大小）
            val heights = segments.map { layout.height(it.startStroke, it.startStroke + it.strokeCount) }
            val tallest = heights.max().coerceAtLeast(1f)
            val hasSmall = heights.any { it / tallest < SMALL_LETTER_RATIO }
            for (s in segments.indices) {
                val ratio = heights[s] / tallest
                val want = when {
                    ratio < SMALL_LETTER_RATIO -> false
                    hasSmall && ratio >= TALL_LETTER_RATIO -> true
                    else -> null
                } ?: continue
                segments[s] = segments[s].copy(candidates = byCase(segments[s].candidates, upper = want))
            }
        }
        if (japaneseSideBySide && segments.size >= 2) {
            refineJapaneseKanaCoherence(segments)
        }
        val total = best[bestK][n]
        android.util.Log.i(
            "HandwritingChain",
            "recognize→segments=${segments.size} counts=${segments.map { it.strokeCount }} " +
                "heads=${segments.map { it.candidates.firstOrNull()?.char }}"
        )
        return Result(segments, total, total / bestK)
    }

    /**
     * 英文字母上的点：点在一竖正上方的两笔是 i（模型把 j 排在 i 前面时是 j），模型常认成 1、l；
     * 写在半行以上、单独成段的点不是一个字母（是 i、j 的点），压低分数让它和下面的竖合成一段。
     */
    private fun letterDots(layout: SideBySide?, j: Int, i: Int, candidates: List<HandwritingCandidate>): List<HandwritingCandidate> {
        if (!lettersApart || layout == null || candidates.isEmpty()) return candidates
        if (layout.dottedStem(j, i)) {
            val letter = candidates.firstOrNull { it.char == "i" || it.char == "j" }?.char ?: "i"
            val score = (candidates[0].score + DOTTED_STEM_BONUS).coerceAtMost(1f)
            return listOf(HandwritingCandidate(letter, score)) + candidates.filter { it.char != letter }
        }
        if (i - j == 1 && layout.isRaisedDot(j)) return candidates.map { it.copy(score = it.score - RAISED_DOT_PENALTY) }
        return candidates
    }

    /** 笔画缓冲被裁剪或清空时调用，使段缓存失效。 */
    fun reset() {
        segCache.clear()
    }

    private fun segmentCandidates(
        j: Int,
        i: Int,
        strokes: List<List<Pair<Float, Float>>>,
        predictFn: (List<List<Pair<Float, Float>>>, Int) -> List<HandwritingCandidate>
    ): List<HandwritingCandidate> {
        val key = j.toLong() * 1000L + i
        segCache[key]?.let { return it }
        val segment = strokes.subList(j, i).map { stroke ->
            stroke.map { Pair(it.first, it.second) }
        }
        val candidates = predictFn(segment, SEGMENT_TOP_K).take(SEGMENT_TOP_K)
        segCache[key] = candidates
        return candidates
    }

    /**
     * 切分点时间偏置：笔间停顿是分字的最强信号——
     * 明显停顿（≥500ms）倾向在此切分（加分）；
     * 连笔（≤150ms）压制切分（减分），避免单字中途被拆出部件字。
     */
    private fun gapBias(gapMs: Long): Float = when {
        gapMs >= GAP_SPLIT_MS -> GAP_SPLIT_BONUS
        gapMs <= GAP_JOIN_MS -> GAP_JOIN_MALUS
        else -> 0f
    }

    /**
     * 显著换字停顿检测（相对阈值）：
     * - 窗口内笔间间隔样本少（<3 个）时用绝对阈值 [GAP_SPLIT_MS]（无中位数参照）；
     * - 否则边界间隔 ≥ max(中位数×2, [GAP_PAUSE_MIN_MS]) 才算换字。
     * 匀速慢写的复杂字（字内间隔均匀偏高）无显著边界 → 判定单字；
     * 快写多字词（字间间隔相对突出）→ 正确检出边界。
     */
    private fun hasPauseBoundary(gaps: List<Long>): Boolean {
        val inner = gaps.drop(1)
        if (inner.isEmpty()) return false
        val threshold = if (inner.size < 3) {
            GAP_SPLIT_MS
        } else {
            val median = inner.sorted()[inner.size / 2]
            maxOf(median * 2, GAP_PAUSE_MIN_MS)
        }
        return inner.any { it >= threshold }
    }

    /**
     * 并排书写的位置判断：第 j 笔起的一段（到第 i 笔前）最左边，比前面所有笔迹最右边还靠右，
     * 且空隙不小于整行高度的 [SIDE_GAP_RATIO]，就算换字。字内部件之间的空隙通常更小，不会触发。
     */
    private class SideBySide(strokes: List<List<Pair<Float, Float>>>) {
        private val minX = FloatArray(strokes.size) { s -> strokes[s].minOfOrNull { it.first } ?: Float.MAX_VALUE }
        private val maxX = FloatArray(strokes.size) { s -> strokes[s].maxOfOrNull { it.first } ?: -Float.MAX_VALUE }
        private val minY = FloatArray(strokes.size) { s -> strokes[s].minOfOrNull { it.second } ?: Float.MAX_VALUE }
        private val maxY = FloatArray(strokes.size) { s -> strokes[s].maxOfOrNull { it.second } ?: -Float.MAX_VALUE }
        private val gapNeeded: Float = strokes.flatten().let { pts ->
            if (pts.isEmpty()) Float.MAX_VALUE
            else (pts.maxOf { it.second } - pts.minOf { it.second }).coerceAtLeast(1f) * SIDE_GAP_RATIO
        }
        private val prefixMaxX = FloatArray(strokes.size + 1).also { a ->
            a[0] = -Float.MAX_VALUE
            for (s in strokes.indices) a[s + 1] = maxOf(a[s], maxX[s])
        }

        private val lineHeight = gapNeeded / SIDE_GAP_RATIO

        /** 整段笔迹的宽高比（中文按这个判断是不是并排写了几个字）。 */
        val aspect: Float = run {
            val left = minX.minOrNull() ?: 0f
            val right = maxX.maxOrNull() ?: 0f
            if (right < left) 0f else (right - left) / lineHeight
        }
        private val letterGap = lineHeight * LETTER_GAP_RATIO

        /** 这一段没往右推进，或最左边退回到前面笔迹最右边以内超过 [OVERLAP_FREE_RATIO] 行高时，退得越多罚得越多（最多 [OVERLAP_PENALTY]）。 */
        fun overlapPenalty(j: Int, i: Int): Float {
            var left = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            for (s in j until i) { left = minOf(left, minX[s]); right = maxOf(right, maxX[s]) }
            // 整段都没越过前面笔迹的右边（i 上的点、字里补的一笔），不是下一个字
            if (right - prefixMaxX[j] < ADVANCE_MIN_RATIO * lineHeight) return OVERLAP_PENALTY
            val back = (prefixMaxX[j] - left) / lineHeight - OVERLAP_FREE_RATIO
            return if (back <= 0f) 0f else OVERLAP_PENALTY * (back / OVERLAP_FULL_RATIO).coerceAtMost(1f)
        }

        /** 这一段的宽度不到行高的 [NARROW_RATIO] 时，越窄罚得越多（最多 [NARROW_PENALTY]）。 */
        fun narrowPenalty(j: Int, i: Int): Float {
            var left = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            for (s in j until i) { left = minOf(left, minX[s]); right = maxOf(right, maxX[s]) }
            val ratio = (right - left) / lineHeight
            return if (ratio >= NARROW_RATIO) 0f else NARROW_PENALTY * (1f - ratio.coerceAtLeast(0f) / NARROW_RATIO)
        }

        /** 第 j 到 i-1 笔在左右方向上有没有断开（按横向范围排序后，相邻两块之间空隙够大）。 */
        fun spanPenalty(j: Int, i: Int): Float {
            if (i - j < 2) return 0f
            val order = (j until i).sortedBy { minX[it] }
            var right = maxX[order[0]]
            var gap = 0f
            for (s in order.drop(1)) {
                gap = maxOf(gap, minX[s] - right)
                right = maxOf(right, maxX[s])
            }
            return LETTER_SPAN_PENALTY * ((gap - letterGap) / (lineHeight * LETTER_GAP_FULL_RATIO)).coerceIn(0f, 1f)
        }

        private val lineTop = minY.minOrNull() ?: 0f

        /** 很小的一笔（i、j 上的点）。 */
        fun isDot(s: Int): Boolean = maxOf(maxX[s] - minX[s], maxY[s] - minY[s]) < DOT_RATIO * lineHeight

        /** 写在整行上半部分的点（i、j 的点；句号在下面，不算）。 */
        fun isRaisedDot(s: Int): Boolean = isDot(s) && (minY[s] + maxY[s]) / 2 - lineTop < lineHeight / 2

        /** 第 j、j+1 笔是一个点加一竖，点在竖的上方、左右对得上。 */
        fun dottedStem(j: Int, i: Int): Boolean {
            if (i - j != 2) return false
            val (dot, stem) = when {
                isDot(j) && !isDot(j + 1) -> j to j + 1
                isDot(j + 1) && !isDot(j) -> j + 1 to j
                else -> return false
            }
            val dotX = (minX[dot] + maxX[dot]) / 2
            val dotY = (minY[dot] + maxY[dot]) / 2
            val slack = DOT_SIDE_SLACK_RATIO * lineHeight
            return maxX[stem] - minX[stem] < STEM_WIDTH_RATIO * lineHeight && dotY < minY[stem] + slack &&
                dotX >= minX[stem] - slack && dotX <= maxX[stem] + slack
        }

        fun height(j: Int, i: Int): Float {
            var top = Float.MAX_VALUE
            var bottom = -Float.MAX_VALUE
            for (s in j until i) { top = minOf(top, minY[s]); bottom = maxOf(bottom, maxY[s]) }
            return bottom - top
        }

        fun isBoundary(j: Int, i: Int): Boolean {
            var left = Float.MAX_VALUE
            for (s in j until i) left = minOf(left, minX[s])
            return left - prefixMaxX[j] >= gapNeeded
        }

        /** 日语并排换字间隙：自然手写字间距约 0.14～0.30 行高，远小于中文叠写阈值 0.40。 */
        fun isJapaneseBoundary(j: Int, i: Int): Boolean {
            var left = Float.MAX_VALUE
            for (s in j until i) left = minOf(left, minX[s])
            return left - prefixMaxX[j] >= lineHeight * JA_SIDE_GAP_RATIO
        }

        fun hasJapaneseGap(): Boolean = (1 until minX.size).any { isJapaneseBoundary(it, minX.size) }

        fun widthRatio(j: Int, i: Int): Float {
            var left = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            for (s in j until i) { left = minOf(left, minX[s]); right = maxOf(right, maxX[s]) }
            return if (right < left) 0f else (right - left) / lineHeight
        }

        /** 段内是否跨越明显空白字间隙（跨了则一定是两个字，不再白做推理）。 */
        fun hasWideInternalGap(j: Int, i: Int, ratio: Float): Boolean {
            if (i - j < 2) return false
            val needed = lineHeight * ratio
            var runMax = maxX[j]
            for (s in j + 1 until i) {
                var remMin = Float.MAX_VALUE
                for (t in s until i) remMin = minOf(remMin, minX[t])
                if (remMin - runMax >= needed) return true
                runMax = maxOf(runMax, maxX[s])
            }
            return false
        }

        /** 顶部小浊点/半浊点（゛/゜，1～2 笔且矮小靠上）：绝不能拆成独立字符（防「だ → アニい」）。 */
        fun isJapaneseSmallMark(j: Int, i: Int): Boolean {
            if (i - j !in 1..2) return false
            var left = Float.MAX_VALUE; var right = -Float.MAX_VALUE
            var top = Float.MAX_VALUE; var bottom = -Float.MAX_VALUE
            for (s in j until i) {
                left = minOf(left, minX[s]); right = maxOf(right, maxX[s])
                top = minOf(top, minY[s]); bottom = maxOf(bottom, maxY[s])
            }
            val w = right - left
            val h = bottom - top
            val cy = (top + bottom) / 2f - lineTop
            return h < JA_SMALL_MARK_H_RATIO * lineHeight && w < JA_SMALL_MARK_W_RATIO * lineHeight && cy < 0.68f * lineHeight
        }

        /** 整段笔迹里有没有一处是并排换字（从那一笔起到最后都在前面笔迹右边）。 */
        fun hasBoundary(): Boolean = (1 until minX.size).any { isBoundary(it, minX.size) }
    }

    companion object {
        /** 中文：笔迹宽是高的这么多倍以上才按并排写看（12-07 评测选的，1.4 时两字词只到 34.5%）。 */
        const val HAN_WIDE_RATIO = 1.2f

        /** 并排书写时，字与字之间的空隙至少为整行高度的这个比例才算换字。 */
        const val SIDE_GAP_RATIO = 0.4f

        /** 假名、汉字：一段的宽度不到行高的这个比例就算偏窄（小写的っゃ约 0.4，几乎不罚）。 */
        const val NARROW_RATIO = 0.4f

        /** 偏窄的最大罚分（宽度趋近 0 时）。 */
        const val NARROW_PENALTY = 0.3f

        /** 后一个字压回前面笔迹里不超过行高的这个比例不罚（前一个字的收笔常伸到下一个字下面）。 */
        const val OVERLAP_FREE_RATIO = 0.15f

        /** 压回超出免罚部分达到行高的这个比例时罚满。 */
        const val OVERLAP_FULL_RATIO = 0.3f

        /** 后一个字至少要越过前面笔迹右边行高的这个比例。 */
        const val ADVANCE_MIN_RATIO = 0.1f

        /** 压回前面笔迹的最大罚分。 */
        const val OVERLAP_PENALTY = 0.3f

        /** 英文一段笔迹左右断开的空隙超过行高的这个比例才开始罚（H 的横离两竖约 0.15）。 */
        const val LETTER_GAP_RATIO = 0.2f

        /** 空隙再宽出行高的这个比例时罚满。 */
        const val LETTER_GAP_FULL_RATIO = 0.3f

        /** 一段英文笔迹左右断开时的最大罚分。 */
        const val LETTER_SPAN_PENALTY = 0.5f

        /** 字母模板打分（余弦）时每个字母的成本：电脑回放你写的 11 条英文词句，0.8～0.9 最好，单个字母也不被拆开。 */
        const val TEMPLATE_LETTER_COST = 0.85f

        /** 汉字模型里的字母（概率）每个字母的成本。 */
        const val MODEL_LETTER_COST = 0.1f

        /** 一笔的宽高都不到行高的这个比例算一个点。 */
        const val DOT_RATIO = 0.15f

        /** i、j 的竖最宽为行高的这个比例（j 带钩）。 */
        const val STEM_WIDTH_RATIO = 0.35f

        /** 点可以偏离竖的左右范围、低于竖顶端行高的这个比例。 */
        const val DOT_SIDE_SLACK_RATIO = 0.25f

        /** 点加一竖认成 i、j 时比模型首选多的分数。 */
        const val DOTTED_STEM_BONUS = 0.1f

        /** 单独成段的点（i、j 的点）的罚分。 */
        const val RAISED_DOT_PENALTY = 0.5f

        /** 字母高度不到同一行最高字母的这个比例算小写。 */
        const val SMALL_LETTER_RATIO = 0.7f

        /** 有小写字母时，高度达到最高字母这个比例的算大写。 */
        const val TALL_LETTER_RATIO = 0.85f

        /** 大小写只差大小的字母（数字 0 写得矮时当 o）。 */
        private const val SIZE_ONLY_CASE = "cosuvwxz"

        /** 首选是只差大小的字母时，按要的大小写换成另一种写法（分数沿用首选的），原来那个往后放。 */
        internal fun byCase(candidates: List<HandwritingCandidate>, upper: Boolean): List<HandwritingCandidate> {
            val top = candidates.firstOrNull() ?: return candidates
            val c = top.char.singleOrNull() ?: return candidates
            val lower = if (c == '0' && !upper) 'o' else c.lowercaseChar()
            if (lower !in SIZE_ONLY_CASE) return candidates
            val target = (if (upper) lower.uppercaseChar() else lower).toString()
            if (target == top.char) return candidates
            return listOf(HandwritingCandidate(target, top.score)) + candidates.filter { it.char != target }
        }

        /**
         * 活动笔画最多同时叠写的字数。
         * 5 段上限保证单字书写中途的临时多段切分（如"在"写到 3 笔时的
         * [一][丿][丨]）不会被误当作多字而触发固化——写完后合并段分数
         * 更高会自动切回单段替换。
         */
        const val DEFAULT_MAX_SEGMENTS = 5
        const val DEFAULT_MAX_STROKES_PER_SEGMENT = 20
        private const val SEGMENT_PENALTY = 0.02f
        private const val SEGMENT_TOP_K = 8

        /** 笔间停顿达到此值视为"换字"切分点（加分）。 */
        const val GAP_SPLIT_MS = 500L
        /** 笔间间隔小于此值视为连笔（压制切分）。 */
        const val GAP_JOIN_MS = 150L
        private const val GAP_SPLIT_BONUS = 0.15f
        private const val GAP_JOIN_MALUS = -0.08f

        /**
         * 合并段（全窗口单字识别）分数达到此值视为"笔迹整体像一个字"：
         * 无显著停顿时强制按单字处理（上屏 1 个字），防止单字中途被拆成多字上屏。
         */
        private const val MERGED_CHAR_MIN_SCORE = 0.35f

        /** 相对停顿检测的绝对下限（ms）：中位数极低（极快连写）时防止阈值过低。 */
        private const val GAP_PAUSE_MIN_MS = 250L

        private const val JA_SINGLE_MAX_ASPECT = 1.48f
        private const val JA_SINGLE_MIN_SCORE = 0.55f
        private const val JA_MAX_CHAR_WIDTH_RATIO = 1.85f
        private const val JA_INTERNAL_GAP_CUTOFF = 0.30f
        private const val JA_SIDE_GAP_RATIO = 0.14f
        private const val JA_GAP_SPLIT_BONUS = 0.16f
        private const val JA_SEGMENT_PENALTY = 0.14f
        private const val JA_SMALL_MARK_H_RATIO = 0.46f
        private const val JA_SMALL_MARK_W_RATIO = 0.52f

        private val JA_LOOKALIKE_HIRAGANA = mapOf(
            "二" to "こ", "ニ" to "こ", "工" to "こ",
            "リ" to "り", "入" to "へ", "ヘ" to "へ",
            "力" to "か", "カ" to "か", "ハ" to "は", "八" to "は",
        )

        private fun isHiragana(s: String): Boolean =
            s.length == 1 && s[0] in '\u3041'..'\u3096'

        /** 多字日语平假名连写里，把被形近汉字/片假名误占首位的「こ/り/へ/か/は」纠回平假名（如「二れは → これは」）。 */
        internal fun refineJapaneseKanaCoherence(segments: MutableList<Segment>) {
            val hiraganaCount = segments.count { seg -> seg.candidates.firstOrNull()?.char?.let(::isHiragana) == true }
            if (hiraganaCount == 0) return
            for (idx in segments.indices) {
                val seg = segments[idx]
                val top = seg.candidates.firstOrNull() ?: continue
                val preferred = JA_LOOKALIKE_HIRAGANA[top.char] ?: continue
                val hitIdx = seg.candidates.indexOfFirst { it.char == preferred }
                if (hitIdx in 1..3) {
                    val alt = seg.candidates[hitIdx]
                    if (alt.score >= top.score * 0.35f || top.score - alt.score <= 0.30f) {
                        val reordered = listOf(alt.copy(score = top.score)) +
                            seg.candidates.filterIndexed { i, _ -> i != hitIdx }
                        segments[idx] = seg.copy(candidates = reordered)
                    }
                }
            }
        }
    }
}
