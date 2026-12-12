package com.kingzcheung.xime.settings

import android.content.Context

/**
 * 空格两侧两个标点键的符号自定义：中文、英文各一套，每个键两个字段。
 *
 * 键面与滑动怎么分配见 [com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey]：
 * `primary` 是点按上屏的主符号，`alternate` 是滑动（上滑）上屏的那个。
 * 没写（或写空）的字段一律回退到 [com.kingzcheung.xime.ui.keyboard.spacePunctuationKeys] 按开关推导的默认值，
 * 所以老用户不改就完全照旧。
 *
 * 存储格式照 [LetterSwipeBindings]：[slot] 是 `"left.primary"` 这样的字符串，[StringSet] 里每项是 `"slot\t值"`。
 */
internal object PunctuationKeySymbols {
    const val CHINESE = "punctuation_key_symbols_zh"
    const val ENGLISH = "punctuation_key_symbols_en"

    /** 两个键 */
    val columns = listOf("left" to "左侧", "right" to "右侧")

    /** 每个键的两个字段：主符号（点按）与上滑符号 */
    val fields = listOf("primary" to "主符号", "alternate" to "上滑符号")

    fun key(english: Boolean) = if (english) ENGLISH else CHINESE

    fun slotIds(): List<String> = columns.flatMap { (column, _) -> fields.map { (field, _) -> "$column.$field" } }

    /**
     * 解析存下的条目。空值不要（等于没自定义）；单条超过 16 个字符的丢掉（标点键上一格写不下，
     * 多半是误粘贴），不认识的 slot 忽略。
     */
    internal fun parse(entries: Set<String>): Map<String, String> = buildMap {
        val allowed = slotIds().toSet()
        for (entry in entries) {
            val slot = entry.substringBefore('\t')
            val value = entry.substringAfter('\t', "")
            if (slot in allowed && value.isNotEmpty() && value.length <= MAX_VALUE_LENGTH) put(slot, value)
        }
    }

    private fun encode(values: Map<String, String>): Set<String> =
        values.filterValues { it.isNotEmpty() }.map { (slot, value) -> "$slot\t$value" }.toSet()

    /** 槽位名给人看：`left.primary` → 「左侧 主符号」。 */
    fun label(slot: String): String {
        val column = columns.firstOrNull { it.first == slot.substringBefore('.') }?.second
        val field = fields.firstOrNull { it.first == slot.substringAfter('.', "") }?.second
        return listOfNotNull(column, field).joinToString(" ").ifEmpty { slot }
    }

    fun load(context: Context, english: Boolean): Map<String, String> =
        parse(SettingsPreferences.getPrefsPublic(context).getStringSet(key(english), null).orEmpty())

    fun save(context: Context, english: Boolean, values: Map<String, String>) {
        SettingsPreferences.getPrefsPublic(context).edit()
            .putStringSet(key(english), encode(values)).apply()
        KeysConfigHelper.loadConfig(context)
    }

    /** 恢复默认：删掉这套的条目。 */
    fun clear(context: Context, english: Boolean) {
        SettingsPreferences.getPrefsPublic(context).edit().remove(key(english)).apply()
        KeysConfigHelper.loadConfig(context)
    }

    /**
     * 把用户写的主符号/上滑符号盖在 [spacePunctuationKeys] 推导出的两个键上。纯函数，单测直接调。
     *
     * [values] 是 `load` 出来的那一套（空 = 全部默认）。某一格没写就用默认值；某个键一个字都没写时，
     * 键本身也保持 [default] 的样子（可能是 null，即这个键不存在，例如只关了左侧逗号键）。
     */
    fun override(
        default: Pair<com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey?, com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey?>,
        values: Map<String, String>,
    ): Pair<com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey?, com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey?> {
        if (values.isEmpty()) return default
        fun apply(column: String, base: com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey?) =
            custom(column, values)?.let { (writtenPrimary, writtenAlternate) ->
                com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey(
                    primary = writtenPrimary ?: base?.primary.orEmpty(),
                    alternate = writtenAlternate ?: base?.alternate.orEmpty(),
                )
            } ?: base
        return Pair(apply("left", default.first), apply("right", default.second))
    }

    /** 这一列用户写了几个字段；一个都没写返回 null（这个键完全用默认值）。 */
    private fun custom(column: String, values: Map<String, String>): Pair<String?, String?>? {
        val primary = values["$column.primary"]?.takeIf { it.isNotEmpty() }
        val alternate = values["$column.alternate"]?.takeIf { it.isNotEmpty() }
        return if (primary == null && alternate == null) null else primary to alternate
    }

    /** 一格最多这么多字符（一个颜色 emoji 也算一个码点）。标点键一格放不下更长的。 */
    const val MAX_VALUE_LENGTH = 16

    /** 这个键上用户写了什么：没写的字段为 null，整个键没写返回 null。设置页小框用它填初值。 */
    fun written(values: Map<String, String>, column: String): Pair<String?, String?>? = custom(column, values)
}
