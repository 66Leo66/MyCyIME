package com.kingzcheung.xime.settings

import android.content.Context

internal object LetterSwipeBindings {
    const val CHINESE = "letter_swipes_zh"
    const val ENGLISH = "letter_swipes_en"
    val directions = mapOf("left" to "左滑", "right" to "右滑", "up" to "上滑", "down" to "下滑")
    /**
     * 字母键某一滑能做的事。`arrow_*` 是移光标：左右按字（一个码点，不会切进 emoji 代理对），
     * 上下按行（多行框交给宿主的方向键，单行框按段落）。名字和编辑面板方向键用的动作名一致，
     * 直接交给 [com.kingzcheung.xime.service.ImeSchemaController.handleToolbarEditingAction] 执行。
     */
    val actions = mapOf("undo" to "撤销", "select_all" to "全选", "copy" to "复制", "cut" to "剪切", "paste" to "粘贴",
        "clipboard" to "剪贴板历史", "home" to "段首", "end" to "段尾",
        "arrow_left" to "光标左移", "arrow_right" to "光标右移",
        "arrow_up" to "光标上移", "arrow_down" to "光标下移")

    /**
     * 原「按键与手势 › Z X C V 角标做撤销、剪切、复制、粘贴」开关（10-31 加，默认关）。11-02 用户：和 Ctrl 的逻辑不搭，
     * 并进「按键符号」成为一个预设；开过的人第一次读取时换成同样的滑动动作，再删掉这个键。
     */
    const val LEGACY_ZXCV_KEY = "zxcv_edit_shortcuts"

    /** Z X C V 预设：上方角标那个方向分别撤销、剪切、复制、粘贴。 */
    val editPresetActions = mapOf("z" to "undo", "x" to "cut", "c" to "copy", "v" to "paste")

    fun key(english: Boolean) = if (english) ENGLISH else CHINESE

    /**
     * 九键 1～9 下方角标那一滑做的事（#297）：键是 "2.lower"，值是 [actions] 里的一个。默认空，照旧。
     * 上方角标那一滑是数字；下方角标往哪边滑见 [lowerDirection]（默认上滑，「反转上下滑方向」时下滑）。
     */
    const val T9 = "t9_swipes"
    val t9Digits = ('1'..'9').map { it.toString() }

    fun loadT9(context: Context): Map<String, String> =
        parseT9(SettingsPreferences.getPrefsPublic(context).getStringSet(T9, null).orEmpty())

    fun saveT9(context: Context, bindings: Map<String, String>) {
        SettingsPreferences.getPrefsPublic(context).edit().putStringSet(T9, encode(bindings.filterValues { it.isNotEmpty() })).apply()
    }

    internal fun parseT9(entries: Set<String>): Map<String, String> = buildMap {
        for (entry in entries) {
            val slot = entry.substringBefore('\t')
            val value = entry.substringAfter('\t', "")
            if (slot.substringBefore('.') in t9Digits && slot.substringAfter('.', "") == "lower" && value in actions) put(slot, value)
        }
    }

    /** 手指往哪边滑输入上方角标：默认下滑，「反转上下滑方向」打开时上滑。长按输入时这个方向空着，也用它。 */
    fun upperDirection(reverse: Boolean) = if (reverse) "up" else "down"
    fun lowerDirection(reverse: Boolean) = if (reverse) "down" else "up"

    fun label(value: String?): String? = value?.let { actions[it] ?: it.removePrefix("text:") }

    /**
     * 键面上要不要写这个动作的名字。[cursorActions] 里的移光标动作不写：
     * 光标上移/下移对用户没有信息量（方向就是动作本身），写在键面上只把键帽撑乱
     * （用户 12-02：G 键设成四向移光标后，键上不要「光标上」「光标下」）。
     * 动作照旧生效，只是角标不画。
     */
    private val cursorActions = setOf("arrow_left", "arrow_right", "arrow_up", "arrow_down")

    /** 键面/预览上要不要写这个动作的名字：移光标动作为 null（不写），其余照 [label]。 */
    fun cornerHint(value: String?): String? =
        value?.takeUnless { it in cursorActions }?.let(::label)

    /** 键面上方、下方角标位置该写的动作名；那个方向没设动作、或设的是移光标时为 null，照常写符号。 */
    fun cornerLabels(bindings: Map<String, String>, letter: String, reverse: Boolean): Pair<String?, String?> {
        if (bindings.isEmpty()) return null to null
        val lower = letter.lowercase()
        return cornerHint(bindings["$lower.${upperDirection(reverse)}"]) to
            cornerHint(bindings["$lower.${lowerDirection(reverse)}"])
    }

    /** 在 [current] 上套用 Z X C V 预设；这四个键在上方角标方向原来设的动作被替换，别的不动。 */
    fun withEditPreset(current: Map<String, String>, reverse: Boolean): Map<String, String> =
        current + editPresetActions.map { (letter, action) -> "$letter.${upperDirection(reverse)}" to action }

    fun hasEditPreset(current: Map<String, String>, reverse: Boolean): Boolean =
        editPresetActions.all { (letter, action) -> current["$letter.${upperDirection(reverse)}"] == action }

    /**
     * G 键四向移光标（用户 12-02）：左滑左移一个字、右滑右移一个字、上滑上移一行、下滑下移一行。
     * 四个方向都要用，不跟「反转上下滑方向」——上下滑就是上下移，翻了反而看不懂。
     */
    const val CURSOR_PRESET_LETTER = "g"
    val cursorPresetActions = mapOf(
        "left" to "arrow_left", "right" to "arrow_right", "up" to "arrow_up", "down" to "arrow_down")

    /** 在 [current] 上套用 G 键四向移光标；这个键原来四向设的动作被替换，别的不动。 */
    fun withCursorPreset(current: Map<String, String>): Map<String, String> =
        current + cursorPresetActions.map { (direction, action) -> "$CURSOR_PRESET_LETTER.$direction" to action }

    /** G 键四向是不是都已经是移光标（菜单里显示"取消"还是"设为"）。 */
    fun hasCursorPreset(current: Map<String, String>): Boolean =
        cursorPresetActions.all { (direction, action) -> current["$CURSOR_PRESET_LETTER.$direction"] == action }

    /** 去掉 G 键四向的移光标设定（其它键、其它方向不动）。 */
    fun withoutCursorPreset(current: Map<String, String>): Map<String, String> =
        current - cursorPresetActions.keys.map { "$CURSOR_PRESET_LETTER.$it" }.toSet()

    fun previousCursorKey(english: Boolean) = key(english) + "_before_cursor"

    /** Save the old G bindings in the same transaction as the preset, once per language. */
    fun writeSwipes(prefs: android.content.SharedPreferences, edit: android.content.SharedPreferences.Editor,
        english: Boolean, next: Map<String, String>) {
        val previousKey = previousCursorKey(english)
        if (!hasCursorPreset(next)) {
            edit.remove(previousKey)
        } else {
            val old = parse(prefs.getStringSet(key(english), null).orEmpty())
            if (!hasCursorPreset(old)) {
                edit.putStringSet(previousKey, encode(old.filterKeys { it.startsWith("g.") }))
            }
        }
        edit.putStringSet(key(english), encode(next))
    }

    fun restoreCursorBindings(context: Context, english: Boolean, current: Map<String, String>): Map<String, String> {
        val stored = SettingsPreferences.getPrefsPublic(context).getStringSet(previousCursorKey(english), null)
        return withoutCursorPreset(current) + parse(stored.orEmpty()).filterKeys { it.startsWith("g.") }
    }

    fun load(context: Context, english: Boolean): Map<String, String> {
        val prefs = SettingsPreferences.getPrefsPublic(context)
        if (prefs.contains(LEGACY_ZXCV_KEY)) migrateLegacyZxcv(context)
        return parse(prefs.getStringSet(key(english), null).orEmpty())
    }

    private fun parse(entries: Set<String>): Map<String, String> = buildMap {
        for (entry in entries) {
            val slot = entry.substringBefore('\t')
            val value = entry.substringAfter('\t', "")
            if (slot.length > 2 && slot[0] in 'a'..'z' && slot[1] == '.' && slot.substring(2) in directions &&
                (value in actions || value.startsWith("text:") && value.length > 5)) put(slot, value)
        }
    }

    /** 单测用：确认预设写进去的动作能通过解析（否则重启后失效）。 */
    internal fun parseForTest(entries: Set<String>): Map<String, String> = parse(entries)

    private fun encode(bindings: Map<String, String>): Set<String> =
        bindings.map { (slot, value) -> "$slot\t$value" }.toSet()

    /** 开关开着：中英文 26 键都套用预设（已经自己设过的方向不覆盖）；关着：只删键。 */
    private fun migrateLegacyZxcv(context: Context) {
        val prefs = SettingsPreferences.getPrefsPublic(context)
        val edit = prefs.edit()
        if (prefs.getBoolean(LEGACY_ZXCV_KEY, false)) {
            val reverse = prefs.getBoolean("reverse_symbol_swipe", false)
            for (english in listOf(false, true)) {
                val current = parse(prefs.getStringSet(key(english), null).orEmpty())
                edit.putStringSet(key(english), encode(withEditPreset(emptyMap(), reverse) + current))
            }
        }
        edit.remove(LEGACY_ZXCV_KEY).apply()
    }
}
