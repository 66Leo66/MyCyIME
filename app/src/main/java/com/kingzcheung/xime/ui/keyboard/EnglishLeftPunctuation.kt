package com.kingzcheung.xime.ui.keyboard

import android.content.Context
import com.kingzcheung.xime.settings.SettingsPreferences

/**
 * 英文键盘空格左侧那一格放什么（中文键盘不受影响，永远按「空格左侧逗号键」开关走）。
 *
 * 只有英文键盘（英文直接输入、西德法意等字母语言，见 [com.kingzcheung.xime.settings.InputProfile.typesLettersDirectly]）
 * 用这个；英文单词方案不开 ascii 也算英文键盘，和底排标点保持一致。
 */
enum class EnglishLeftPunctuation(val id: String, val label: String, val description: String) {
    COMMA("comma", "逗号键", "和现在一样，左侧是逗号键"),
    PREDICTION("prediction", "联想开关", "切换英文联想；关掉后英文状态不显示候选，候选栏换成工具栏"),
    HIDDEN("hidden", "不显示", "空格向左加宽，左侧不放键");

    companion object {
        /** 存进偏好的值；读不到或认不出就是 [COMMA]（老用户照旧）。 */
        fun fromId(id: String?): EnglishLeftPunctuation = entries.firstOrNull { it.id == id } ?: COMMA

        fun read(context: Context): EnglishLeftPunctuation =
            fromId(SettingsPreferences.getPrefsPublic(context).getString(KEY, null))

        fun write(context: Context, value: EnglishLeftPunctuation) {
            SettingsPreferences.getPrefsPublic(context).edit().putString(KEY, value.id).apply()
        }

        /** 偏好键；[KeyboardInputPreferences.watchedKeys] 里有它，改完键盘立即重组。 */
        const val KEY = "english_left_punctuation"
    }
}
