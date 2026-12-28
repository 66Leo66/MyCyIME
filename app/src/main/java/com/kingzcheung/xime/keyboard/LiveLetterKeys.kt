package com.kingzcheung.xime.keyboard

import kotlin.math.sqrt

/**
 * 正在显示的键盘上每个字母键在屏幕上的位置（LetterGeometry 量出来的），给不走引擎的纠错用（英文、法德西意俄等直接输入，
 * 见 association/TypoCorrection.kt）：按偏的代价按这块键盘上两个键的实际距离算，分体、折叠屏、自建布局、换了排列都跟着变，
 * 不写死 QWERTY 表。还没量到（键盘没显示过）或这个字母不在键盘上时为 null，纠错按「按错远处的键」算。
 *
 * 只记单个字母的键（含 ä ñ й 这类），合并键不记（同一个键上的字母不是按偏）。主线程写，后台线程读。
 */
object LiveLetterKeys {
    @Volatile private var keys: Map<Char, LetterKeyRect> = emptyMap()
    @Volatile private var unit: Float = 0f

    fun publish(measured: Map<Char, LetterKeyRect>) {
        val clean = measured.filterValues {
            it.x.isFinite() && it.y.isFinite() && it.width.isFinite() && it.height.isFinite() && it.width > 0f && it.height > 0f
        }
        unit = pitch(clean.values)
        keys = clean.toMap()
    }

    /**
     * 距离的单位：同一排左右挨着的两个键中心相隔多远（中位数），也就是一个键连同键间空隙占的宽度。手指落在空隙里也算按到
     * 最近的键，所以按偏的远近要按这个量；以前按画出来的键宽（不含空隙）量，键间空隙大的平板上所有距离都偏大约三成，
     * 正左右挨着的 r→e 也算成 1.3 个键，thr 的 the 排到了 through 后面（12-14 平板实测）。量不出（只有一排一个键）时退回键宽。
     */
    internal fun pitch(rects: Collection<LetterKeyRect>): Float {
        val list = rects.toList()
        val gaps = list.mapNotNull { a ->
            val ay = a.y + a.height / 2
            list.asSequence().filter { b -> b !== a && kotlin.math.abs((b.y + b.height / 2) - ay) < a.height / 2 }
                .map { b -> (b.x + b.width / 2) - (a.x + a.width / 2) }.filter { it > 0.5f }.minOrNull()
        }.sorted()
        if (gaps.isNotEmpty()) return gaps[gaps.size / 2]
        val widths = list.map { it.width }.sorted()
        return if (widths.isEmpty()) 0f else widths[widths.size / 2]
    }

    /** 两个字母键中心的距离，单位是一个键距（[pitch]）；横竖都按屏幕上的实际长度，行比键距高就远。 */
    fun distance(a: Char, b: Char): Float? {
        val width = unit.takeIf { it > 0f } ?: return null
        val pa = keys[a.lowercaseChar()] ?: return null
        val pb = keys[b.lowercaseChar()] ?: return null
        val dx = (pa.x + pa.width / 2) - (pb.x + pb.width / 2)
        val dy = (pa.y + pa.height / 2) - (pb.y + pb.height / 2)
        return sqrt(dx * dx + dy * dy) / width
    }

    /** 有没有量到这几个字母（测试和「量到了才用实测」的判断用）。 */
    fun has(letters: String): Boolean = letters.all { it.lowercaseChar() in keys }
}
