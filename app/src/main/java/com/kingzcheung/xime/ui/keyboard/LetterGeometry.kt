package com.kingzcheung.xime.ui.keyboard

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Rect
import com.kingzcheung.xime.keyboard.LetterKeyRect
import com.kingzcheung.xime.keyboard.SpellingKeyGeometry
import com.kingzcheung.xime.keyboard.encodeLetterNeighbors

/**
 * Main-thread layout collector. Only immutable encoded maps cross into the input queue.
 *
 * [spreadMergedKeys]：自建布局里的合并键（a、s 合一个键）。以前只认一个字母的键，合并键不登记，凑不齐 26 个字母，
 * 邻键表交空的，「邻键纠错」开着也不纠（「按到旁边的键时也能出想打的词」做不到）。开了这个时合并键上的每个字母
 * 都记在这个键的位置：同一个键上的字母距离为 0，不互为邻键；按偏到旁边的键照常纠。只给邻键表用，滑行的键位（[snapshot]）不变。
 * 14 键按 [com.kingzcheung.xime.keyboard.FOURTEEN_KEY_NEIGHBORS] 量键位（12-14 起），不走这里。
 */
class LetterGeometry(
    private val publish: (String) -> Unit,
    private val spelling: SpellingKeyGeometry? = null,
    private val spreadMergedKeys: Boolean = false,
    private val glideSemicolon: Boolean = false,
) {
    private val keys = mutableMapOf<Char, LetterKeyRect>()
    private var semicolon: LetterKeyRect? = null
    private val spellingKeys = mutableMapOf<Char, LetterKeyRect>()
    private val mergedKeys = mutableMapOf<Char, LetterKeyRect>()
    /** 所有单个字母的键（含 ä ñ й），给不走引擎的纠错量距离用，见 [com.kingzcheung.xime.keyboard.LiveLetterKeys]。 */
    private val letterKeys = mutableMapOf<Char, LetterKeyRect>()

    /** [group]：这个键上的字母（合并键是整组，如 "as"），没有时按 [text]。 */
    fun place(text: String, rect: Rect, group: String? = null) {
        if (spelling != null) {
            val code = group?.let { spelling.codeOfGroup?.invoke(it) } ?: spelling.code(text) ?: return
            val measured = LetterKeyRect(rect.left, rect.top, rect.width, rect.height)
            if (spellingKeys.put(code, measured) != measured) publish(spelling.encode(spellingKeys))
            return
        }
        val measured = LetterKeyRect(rect.left, rect.top, rect.width, rect.height)
        text.lowercase().singleOrNull()?.takeIf { it.isLetter() }?.let { letter ->
            if (letterKeys.put(letter, measured) != measured) com.kingzcheung.xime.keyboard.LiveLetterKeys.publish(letterKeys)
        }
        // 微软双拼的 ing 键可能显示为全角「；」。按原键值登记，只参与滑行，不改邻键表。
        if (glideSemicolon && group == ";") {
            semicolon = measured
            return
        }
        val key = text.lowercase().singleOrNull()?.takeIf { it in 'a'..'z' }
        if (key != null) {
            if (keys.put(key, measured) != measured) publishNeighbors()
            return
        }
        val letters = group?.lowercase()?.takeIf { spreadMergedKeys && it.length > 1 && it.all { c -> c in 'a'..'z' } } ?: return
        var changed = false
        for (letter in letters) if (mergedKeys.put(letter, measured) != measured) changed = true
        if (changed) publishNeighbors()
    }

    private fun publishNeighbors() = publish(encodeLetterNeighbors(if (mergedKeys.isEmpty()) keys else mergedKeys + keys))

    /** 当前各字母键的根坐标矩形（滑行识别用）。 */
    fun snapshot(): Map<Char, LetterKeyRect> =
        semicolon?.takeIf { keys.size == 26 }?.let { keys + (';' to it) } ?: keys.toMap()
}

val LocalLetterGeometry = staticCompositionLocalOf<LetterGeometry?> { null }
